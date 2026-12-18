package com.rkazem.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class Preset(
    val name: String,
    val label: String,
    val shortSide: Int,
    val fps: Int,
    val bitrate: Int
)

object Presets {
    // Index 0 is the default and the fallback: Smooth 720p60.
    val ALL: List<Preset> = listOf(
        Preset("Smooth", "720p · 60 fps\n8 Mbps", 720, 60, 8_000_000),
        Preset("Sharp", "1080p · 30 fps\n10 Mbps", 1080, 30, 10_000_000),
        Preset("Lite", "540p · 60 fps\n5 Mbps", 540, 60, 5_000_000)
    )
}

private class RkException(message: String) : Exception(message)

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.rkazem.recorder.START"
        const val ACTION_STOP = "com.rkazem.recorder.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_PRESET = "preset"
        const val EXTRA_ORIENTATION = "orientation"
        const val EXTRA_INTERNAL = "internal"
        const val EXTRA_MIC = "mic"

        private const val CH_REC = "rkazem_recording"
        private const val CH_DONE = "rkazem_saved"
        private const val NOTIF_REC = 1
        private const val NOTIF_DONE = 2
        private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val SAMPLE_RATE = 44100
        private const val CHUNK_BYTES = 4096

        @Volatile
        var isRecording = false
    }

    // ---- recording objects ----
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var inputSurface: Surface? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var internalRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var outUri: Uri? = null
    private var fileName: String = ""
    private var videoThread: HandlerThread? = null
    private var audioThread: Thread? = null

    // ---- state ----
    private val lock = ReentrantLock()
    private val muxerCond = lock.newCondition()
    private val stopping = AtomicBoolean(false)
    private val videoDone = CountDownLatch(1)
    private val audioDone = CountDownLatch(1)

    @Volatile private var muxerStarted = false
    @Volatile private var audioExpected = false
    @Volatile private var videoTrack = -1
    @Volatile private var audioTrack = -1
    @Volatile private var stopRequested = false
    @Volatile private var stopDeadlineNs = 0L
    @Volatile private var recordingActive = false
    @Volatile private var hasSamples = false
    @Volatile private var errorMsg: String? = null
    @Volatile private var baseUs = 0L
    private var lastAudioPts = 0L
    private var videoThreadStarted = false
    private var audioThreadStarted = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            requestStop()
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        val rec = NotificationChannel(CH_REC, "Recording", NotificationManager.IMPORTANCE_LOW)
        rec.setShowBadge(false)
        nm.createNotificationChannel(rec)
        val done = NotificationChannel(CH_DONE, "Saved recordings", NotificationManager.IMPORTANCE_DEFAULT)
        nm.createNotificationChannel(done)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (intent != null && action == ACTION_START) {
            handleStart(intent)
        } else if (action == ACTION_STOP) {
            if (recordingActive) requestStop() else stopSelf()
        } else {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (recordingActive && stopping.compareAndSet(false, true)) {
            finalizeRecording()
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ start

    private fun handleStart(intent: Intent) {
        val micOn = intent.getBooleanExtra(EXTRA_MIC, false)
        val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (micOn && micGranted && Build.VERSION.SDK_INT >= 30) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        try {
            startForeground(NOTIF_REC, buildRecordingNotification(), type)
        } catch (e: Throwable) {
            postDone("Recording failed", "Could not start foreground service: " + (e.message ?: ""), null)
            stopSelf()
            return
        }
        if (recordingActive || stopping.get()) return

        try {
            startRecording(intent)
        } catch (e: Throwable) {
            if (errorMsg == null) errorMsg = e.message ?: e.javaClass.simpleName
            releaseAll()
            recordingActive = false
            isRecording = false
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            postDone("Recording failed", errorMsg ?: "Unknown error", null)
            stopSelf()
        }
    }

    @Suppress("DEPRECATION")
    private fun readProjectionData(i: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= 33) {
            i.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            i.getParcelableExtra<Intent>(EXTRA_DATA)
        }
    }

    @Suppress("DEPRECATION")
    private fun startRecording(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = readProjectionData(intent) ?: throw RkException("Missing screen capture permission")
        val presetIdx = intent.getIntExtra(EXTRA_PRESET, 0).coerceIn(0, Presets.ALL.size - 1)
        val orientation = intent.getIntExtra(EXTRA_ORIENTATION, 1)
        val internalOn = intent.getBooleanExtra(EXTRA_INTERNAL, false)
        val micOn = intent.getBooleanExtra(EXTRA_MIC, false)

        // 1. Projection + callback registered BEFORE the VirtualDisplay exists.
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(resultCode, data) ?: throw RkException("Screen capture permission rejected")
        projection = proj
        proj.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        // 2. Screen size
        val dm = DisplayMetrics()
        val display = (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
            ?: throw RkException("No display found")
        display.getRealMetrics(dm)

        // 3. Encoder (fallback to Smooth when unsupported)
        val encInfo = findEncoder() ?: throw RkException("No hardware H.264 encoder found")
        var preset = Presets.ALL[presetIdx]
        var size = computeSize(preset.shortSide, dm.widthPixels, dm.heightPixels, orientation)
        var codec = createVideoEncoder(encInfo, size.first, size.second, preset)
        if (codec == null && presetIdx != 0) {
            preset = Presets.ALL[0]
            size = computeSize(preset.shortSide, dm.widthPixels, dm.heightPixels, orientation)
            codec = createVideoEncoder(encInfo, size.first, size.second, preset)
        }
        if (codec == null) throw RkException("This video format is not supported by the encoder")
        videoCodec = codec
        val width = size.first
        val height = size.second

        // 4. Output file through MediaStore
        openOutput()

        // 5. Audio (optional, degrades silently to video-only)
        setupAudio(proj, internalOn, micOn)

        // 6. Start everything. The shared clock base is taken right before frames start to flow.
        val surface = codec.createInputSurface()
        inputSurface = surface
        codec.start()
        audioCodec?.start()

        baseUs = System.nanoTime() / 1000L
        val vd = proj.createVirtualDisplay(
            "Rkazem",
            width,
            height,
            dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        ) ?: throw RkException("Could not create the virtual display")
        virtualDisplay = vd

        // Active before the worker threads exist, so an early failure can always trigger a clean stop.
        recordingActive = true
        isRecording = true

        val vt = HandlerThread("rkazem-video", Process.THREAD_PRIORITY_DISPLAY)
        vt.start()
        videoThread = vt
        videoThreadStarted = true
        Handler(vt.looper).post { videoLoop() }

        if (audioCodec != null) {
            val at = Thread({ audioLoop() }, "rkazem-audio")
            audioThread = at
            audioThreadStarted = true
            at.start()
        }
    }

    private fun computeSize(preset: Int, screenW: Int, screenH: Int, orientation: Int): Pair<Int, Int> {
        val sMin = max(1, min(screenW, screenH))
        val sMax = max(screenW, screenH)
        val landscape = when (orientation) {
            1 -> true
            2 -> false
            else -> screenW > screenH
        }
        val shortSide = round16(preset.toDouble())
        val longSide = round16(preset.toDouble() * sMax.toDouble() / sMin.toDouble())
        return if (landscape) Pair(longSide, shortSide) else Pair(shortSide, longSide)
    }

    private fun round16(v: Double): Int = max(16, (v / 16.0).roundToInt() * 16)

    private fun findEncoder(): MediaCodecInfo? {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        var best: MediaCodecInfo? = null
        for (ci in infos) {
            if (!ci.isEncoder) continue
            if (ci.isSoftwareOnly) continue
            var supports = false
            for (t in ci.supportedTypes) {
                if (t.equals(VIDEO_MIME, ignoreCase = true)) supports = true
            }
            if (!supports) continue
            val current = best
            if (current == null || (ci.isHardwareAccelerated && !current.isHardwareAccelerated)) best = ci
        }
        return best
    }

    private fun createVideoEncoder(info: MediaCodecInfo, w: Int, h: Int, p: Preset): MediaCodec? {
        val caps = try {
            info.getCapabilitiesForType(VIDEO_MIME)
        } catch (e: Throwable) {
            return null
        }
        val vc = caps.videoCapabilities ?: return null
        if (!vc.isSizeSupported(w, h)) return null
        if (!vc.areSizeAndRateSupported(w, h, p.fps.toDouble())) return null

        val bitrate = p.bitrate.coerceIn(vc.bitrateRange.lower, vc.bitrateRange.upper)
        val cbr = caps.encoderCapabilities?.isBitrateModeSupported(
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        ) == true

        var highOk = false
        for (pl in caps.profileLevels) {
            if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) highOk = true
        }
        // 0 means "no profile key" as the very last resort.
        val profiles = if (highOk) {
            intArrayOf(
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                0
            )
        } else {
            intArrayOf(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, 0)
        }

        for (profile in profiles) {
            var codec: MediaCodec? = null
            try {
                val f = MediaFormat.createVideoFormat(VIDEO_MIME, w, h)
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                f.setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
                f.setInteger(MediaFormat.KEY_FRAME_RATE, p.fps)
                f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                f.setInteger(MediaFormat.KEY_PRIORITY, 0)
                f.setInteger(MediaFormat.KEY_OPERATING_RATE, p.fps)
                f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LATENCY, 1)
                f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000L)
                if (profile != 0) f.setInteger(MediaFormat.KEY_PROFILE, profile)
                codec = MediaCodec.createByCodecName(info.name)
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return codec
            } catch (e: Throwable) {
                try {
                    codec?.release()
                } catch (e2: Throwable) {
                    // ignore
                }
            }
        }
        return null
    }

    private fun openOutput() {
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            fileName = "Rkazem_$stamp.mp4"
            val values = ContentValues()
            values.put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            values.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Rkazem")
            values.put(MediaStore.Video.Media.IS_PENDING, 1)
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("MediaStore refused the new file")
            outUri = uri
            val p = contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Could not open the output file")
            pfd = p
            muxer = MediaMuxer(p.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (e: Throwable) {
            throw RkException("Storage error: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun setupAudio(proj: MediaProjection, internalOn: Boolean, micOn: Boolean) {
        if (!internalOn && !micOn) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return

        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = max(max(minBuf, 0) * 4, 32768)

        if (internalOn) {
            try {
                val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val r = AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufSize)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build()
                if (r.state == AudioRecord.STATE_INITIALIZED) internalRecord = r else r.release()
            } catch (e: Throwable) {
                internalRecord = null
            }
        }
        if (micOn) {
            try {
                val r = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufSize)
                    .build()
                if (r.state == AudioRecord.STATE_INITIALIZED) micRecord = r else r.release()
            } catch (e: Throwable) {
                micRecord = null
            }
        }
        if (internalRecord == null && micRecord == null) return

        try {
            val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2)
            af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            af.setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES)
            val ac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            try {
                ac.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Throwable) {
                ac.release()
                throw e
            }
            audioCodec = ac
            audioExpected = true
        } catch (e: Throwable) {
            audioCodec = null
            audioExpected = false
            try {
                internalRecord?.release()
            } catch (e2: Throwable) {
                // ignore
            }
            try {
                micRecord?.release()
            } catch (e3: Throwable) {
                // ignore
            }
            internalRecord = null
            micRecord = null
        }
    }

    // ------------------------------------------------------------------ muxer helpers

    private fun addTrack(format: MediaFormat, video: Boolean) {
        lock.lock()
        try {
            val m = muxer ?: return
            val t = m.addTrack(format)
            if (video) videoTrack = t else audioTrack = t
            maybeStartMuxer(m)
        } finally {
            lock.unlock()
        }
    }

    // Caller holds the lock.
    private fun maybeStartMuxer(m: MediaMuxer) {
        if (muxerStarted || videoTrack < 0) return
        if (audioExpected && audioTrack < 0) return
        m.start()
        muxerStarted = true
        muxerCond.signalAll()
    }

    private fun audioGaveUp() {
        lock.lock()
        try {
            audioExpected = false
            val m = muxer
            if (m != null && audioTrack < 0) maybeStartMuxer(m)
        } finally {
            lock.unlock()
        }
    }

    private fun waitForMuxer(): Boolean {
        if (muxerStarted) return true
        lock.lock()
        try {
            var n = 0
            while (!muxerStarted && !stopRequested && n < 60) {
                muxerCond.await(50, TimeUnit.MILLISECONDS)
                n++
            }
            return muxerStarted
        } finally {
            lock.unlock()
        }
    }

    private fun writeSample(track: Int, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        val m = muxer ?: return
        buf.position(info.offset)
        buf.limit(info.offset + info.size)
        m.writeSampleData(track, buf, info)
        hasSamples = true
    }

    private fun fail(message: String) {
        if (errorMsg == null) errorMsg = message
        requestStop()
    }

    // ------------------------------------------------------------------ video drain (own HandlerThread)

    private fun videoLoop() {
        val codec = videoCodec
        if (codec == null) {
            videoDone.countDown()
            return
        }
        val info = MediaCodec.BufferInfo()
        var lastPts = 0L
        var shiftUs = 0L
        var shiftSet = false
        try {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 10_000L)
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (stopRequested && System.nanoTime() > stopDeadlineNs) break
                    continue
                }
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    addTrack(codec.outputFormat, true)
                    continue
                }
                if (idx < 0) continue

                val flags = info.flags
                if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                if (info.size > 0) {
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null && videoTrack >= 0 && waitForMuxer()) {
                        if (!shiftSet) {
                            // Surface timestamps normally share the monotonic clock with System.nanoTime().
                            // If a device uses another base, align it once to the shared clock.
                            val nowUs = System.nanoTime() / 1000L
                            val diff = nowUs - info.presentationTimeUs
                            if (diff > 2_000_000L || diff < -2_000_000L) shiftUs = diff
                            shiftSet = true
                        }
                        var pts = info.presentationTimeUs + shiftUs - baseUs
                        if (pts < lastPts) pts = lastPts
                        lastPts = pts
                        info.presentationTimeUs = pts
                        writeSample(videoTrack, buf, info)
                    }
                }
                codec.releaseOutputBuffer(idx, false)
                if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } catch (e: Throwable) {
            fail("Storage or encoder error: " + (e.message ?: e.javaClass.simpleName))
        } finally {
            videoDone.countDown()
        }
    }

    // ------------------------------------------------------------------ audio thread

    private fun audioLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val codec = audioCodec
        if (codec == null) {
            audioGaveUp()
            audioDone.countDown()
            return
        }
        val a = internalRecord
        val b = micRecord
        val bufA = ByteBuffer.allocateDirect(CHUNK_BYTES).order(ByteOrder.nativeOrder())
        val bufB = ByteBuffer.allocateDirect(CHUNK_BYTES).order(ByteOrder.nativeOrder())
        val shA = bufA.asShortBuffer()
        val shB = bufB.asShortBuffer()
        val info = MediaCodec.BufferInfo()
        val ts = AudioTimestamp()
        var frames = 0L
        var anchorUs = Long.MIN_VALUE
        var eosSent = false
        try {
            a?.startRecording()
            b?.startRecording()
            while (true) {
                if (!eosSent) {
                    if (stopRequested) {
                        val ii = codec.dequeueInputBuffer(10_000L)
                        if (ii >= 0) {
                            val endPts = if (anchorUs == Long.MIN_VALUE) 0L
                            else max(0L, anchorUs + frames * 1_000_000L / SAMPLE_RATE - baseUs)
                            codec.queueInputBuffer(ii, 0, 0, endPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosSent = true
                        }
                    } else {
                        var n = -1
                        if (a != null) {
                            bufA.clear()
                            val r = a.read(bufA, CHUNK_BYTES)
                            if (r < 0) throw IllegalStateException("audio read error $r")
                            n = r
                        }
                        if (b != null) {
                            val dst = if (a != null) bufB else bufA
                            dst.clear()
                            val r = b.read(dst, CHUNK_BYTES)
                            if (r < 0) throw IllegalStateException("mic read error $r")
                            if (a == null) {
                                n = r
                            } else {
                                val m = min(n, r)
                                val cnt = m shr 1
                                for (i in 0 until cnt) {
                                    val s = shA.get(i) + shB.get(i)
                                    val c = if (s > 32767) 32767 else if (s < -32768) -32768 else s
                                    shA.put(i, c.toShort())
                                }
                                n = m
                            }
                        }
                        if (n > 0) {
                            val frameCount = n shr 2
                            if (anchorUs == Long.MIN_VALUE) {
                                val rec = a ?: b
                                anchorUs = if (rec != null &&
                                    rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                                ) {
                                    ts.nanoTime / 1000L - ts.framePosition * 1_000_000L / SAMPLE_RATE
                                } else {
                                    System.nanoTime() / 1000L - frameCount.toLong() * 1_000_000L / SAMPLE_RATE
                                }
                            }
                            val ii = codec.dequeueInputBuffer(20_000L)
                            if (ii >= 0) {
                                val inBuf = codec.getInputBuffer(ii)
                                if (inBuf != null) {
                                    inBuf.clear()
                                    val size = min(n, inBuf.capacity())
                                    bufA.position(0)
                                    bufA.limit(size)
                                    inBuf.put(bufA)
                                    val pts = max(0L, anchorUs + frames * 1_000_000L / SAMPLE_RATE - baseUs)
                                    codec.queueInputBuffer(ii, 0, size, pts, 0)
                                }
                            }
                            frames += frameCount.toLong()
                        }
                    }
                }
                if (drainAudio(codec, info, if (eosSent) 20_000L else 0L)) break
                if (stopRequested && System.nanoTime() > stopDeadlineNs) break
            }
        } catch (e: Throwable) {
            // Audio problems never kill the video recording.
            audioGaveUp()
        } finally {
            audioDone.countDown()
        }
    }

    private fun drainAudio(codec: MediaCodec, info: MediaCodec.BufferInfo, timeoutUs: Long): Boolean {
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, timeoutUs)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                addTrack(codec.outputFormat, false)
                continue
            }
            if (idx < 0) continue
            val flags = info.flags
            if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
            if (info.size > 0) {
                val buf = codec.getOutputBuffer(idx)
                if (buf != null && audioTrack >= 0 && waitForMuxer()) {
                    if (info.presentationTimeUs < lastAudioPts) info.presentationTimeUs = lastAudioPts
                    lastAudioPts = info.presentationTimeUs
                    writeSample(audioTrack, buf, info)
                }
            }
            codec.releaseOutputBuffer(idx, false)
            if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
        }
    }

    // ------------------------------------------------------------------ stop / release

    private fun requestStop() {
        if (!recordingActive) return
        if (!stopping.compareAndSet(false, true)) return
        Thread({ finalizeRecording() }, "rkazem-stop").start()
    }

    private fun finalizeRecording() {
        stopDeadlineNs = System.nanoTime() + 2_500_000_000L
        stopRequested = true
        try {
            videoCodec?.signalEndOfInputStream()
        } catch (e: Throwable) {
            // ignore
        }
        try {
            if (audioThreadStarted) audioDone.await(3500, TimeUnit.MILLISECONDS)
            if (videoThreadStarted) videoDone.await(3500, TimeUnit.MILLISECONDS)
        } catch (e: Throwable) {
            // ignore
        }
        val saved = releaseAll()
        recordingActive = false
        isRecording = false
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (e: Throwable) {
            // ignore
        }
        val err = errorMsg
        if (saved) {
            val text = if (err == null) fileName else "$fileName (stopped early: $err)"
            postDone("Saved", text, outUri)
        } else {
            postDone("Recording failed", err ?: "Nothing was recorded", null)
        }
        stopSelf()
    }

    // Release order: encoders, muxer, VirtualDisplay, projection. Returns true if the file was finalized.
    private fun releaseAll(): Boolean {
        stopRequested = true

        try {
            internalRecord?.stop()
        } catch (e: Throwable) {
            // ignore
        }
        try {
            micRecord?.stop()
        } catch (e: Throwable) {
            // ignore
        }
        try {
            internalRecord?.release()
        } catch (e: Throwable) {
            // ignore
        }
        try {
            micRecord?.release()
        } catch (e: Throwable) {
            // ignore
        }
        internalRecord = null
        micRecord = null

        // 1. encoders
        try {
            audioCodec?.stop()
        } catch (e: Throwable) {
            // ignore
        }
        try {
            audioCodec?.release()
        } catch (e: Throwable) {
            // ignore
        }
        audioCodec = null
        try {
            videoCodec?.stop()
        } catch (e: Throwable) {
            // ignore
        }
        try {
            videoCodec?.release()
        } catch (e: Throwable) {
            // ignore
        }
        videoCodec = null
        try {
            videoThread?.quitSafely()
        } catch (e: Throwable) {
            // ignore
        }
        videoThread = null

        // 2. muxer
        var finalized = false
        val m = muxer
        if (m != null) {
            if (muxerStarted && hasSamples) {
                try {
                    m.stop()
                    finalized = true
                } catch (e: Throwable) {
                    if (errorMsg == null) errorMsg = "Storage error while finalizing the file"
                }
            }
            try {
                m.release()
            } catch (e: Throwable) {
                // ignore
            }
        }
        muxer = null

        // 3. VirtualDisplay
        try {
            virtualDisplay?.release()
        } catch (e: Throwable) {
            // ignore
        }
        virtualDisplay = null
        try {
            inputSurface?.release()
        } catch (e: Throwable) {
            // ignore
        }
        inputSurface = null

        // 4. projection
        val proj = projection
        if (proj != null) {
            try {
                proj.unregisterCallback(projectionCallback)
            } catch (e: Throwable) {
                // ignore
            }
            try {
                proj.stop()
            } catch (e: Throwable) {
                // ignore
            }
        }
        projection = null

        // 5. file
        try {
            pfd?.close()
        } catch (e: Throwable) {
            // ignore
        }
        pfd = null
        val uri = outUri
        if (uri != null) {
            if (finalized) {
                try {
                    val v = ContentValues()
                    v.put(MediaStore.Video.Media.IS_PENDING, 0)
                    contentResolver.update(uri, v, null, null)
                } catch (e: Throwable) {
                    if (errorMsg == null) errorMsg = "Storage error while publishing the file"
                }
            } else {
                try {
                    contentResolver.delete(uri, null, null)
                } catch (e: Throwable) {
                    // ignore
                }
                outUri = null
            }
        }
        return finalized
    }

    // ------------------------------------------------------------------ notifications

    private fun buildRecordingNotification(): Notification {
        val stopIntent = Intent(this, RecorderService::class.java)
        stopIntent.action = ACTION_STOP
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Stop",
            stopPi
        ).build()
        return Notification.Builder(this, CH_REC)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Rkazem is recording")
            .setContentText("Tap Stop to finish and save")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setContentIntent(openPi)
            .addAction(stopAction)
            .build()
    }

    private fun postDone(title: String, text: String, uri: Uri?) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val b = Notification.Builder(this, CH_DONE)
                .setSmallIcon(android.R.drawable.ic_menu_save)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
            if (uri != null) {
                val view = Intent(Intent.ACTION_VIEW)
                view.setDataAndType(uri, "video/mp4")
                view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                b.setContentIntent(
                    PendingIntent.getActivity(
                        this, 2, view,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
            }
            nm.notify(NOTIF_DONE, b.build())
        } catch (e: Throwable) {
            // ignore
        }
    }
}
