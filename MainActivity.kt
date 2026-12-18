package com.rkazem.recorder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQ_PERMISSIONS = 100
        private const val REQ_CAPTURE = 101
        private const val PREFS = "rkazem"
        private const val KEY_PRESET = "preset"
        private const val KEY_ORIENTATION = "orientation"
        private const val KEY_INTERNAL = "internal_audio"
        private const val KEY_MIC = "mic"
        private const val KEY_FIRST_RUN = "first_run_done"

        private const val COLOR_BG = 0xFF0B0B0F.toInt()
        private const val COLOR_CARD = 0xFF17171D.toInt()
        private const val COLOR_STROKE = 0xFF2A2A33.toInt()
        private const val COLOR_ACCENT = 0xFFFF3B47.toInt()
        private const val COLOR_TEXT = 0xFFF2F2F5.toInt()
        private const val COLOR_MUTED = 0xFF8C8C98.toInt()
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var startButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        window.statusBarColor = COLOR_BG
        window.navigationBarColor = COLOR_BG
        setContentView(buildUi())
        showBatteryDialogOnce()
    }

    override fun onResume() {
        super.onResume()
        refreshStartButton()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(fill: Int, strokeColor: Int, strokeDp: Int, radiusDp: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dp(radiusDp).toFloat()
        d.setColor(fill)
        d.setStroke(dp(strokeDp), strokeColor)
        return d
    }

    private fun label(text: String, sizeSp: Float, color: Int, bold: Boolean): TextView {
        val t = TextView(this)
        t.text = text
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        t.setTextColor(color)
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        return t
    }

    private fun sectionTitle(text: String): TextView {
        val t = label(text, 12f, COLOR_MUTED, true)
        t.letterSpacing = 0.12f
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(28)
        lp.bottomMargin = dp(10)
        t.layoutParams = lp
        return t
    }

    private fun buildUi(): ScrollView {
        val scroll = ScrollView(this)
        scroll.setBackgroundColor(COLOR_BG)
        scroll.isFillViewport = true

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(22), dp(40), dp(22), dp(32))
        scroll.addView(
            root,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val title = label("Rkazem", 30f, COLOR_TEXT, true)
        title.gravity = Gravity.CENTER_HORIZONTAL
        root.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val subtitle = label("Low-lag screen recorder", 14f, COLOR_MUTED, false)
        subtitle.gravity = Gravity.CENTER_HORIZONTAL
        root.addView(subtitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Big start button
        startButton = Button(this)
        startButton.setTextColor(Color.WHITE)
        startButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        startButton.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        startButton.stateListAnimator = null
        startButton.setOnClickListener { onStartClicked() }
        val btnLp = LinearLayout.LayoutParams(dp(190), dp(190))
        btnLp.gravity = Gravity.CENTER_HORIZONTAL
        btnLp.topMargin = dp(36)
        btnLp.bottomMargin = dp(8)
        root.addView(startButton, btnLp)

        // Quality presets
        root.addView(sectionTitle("QUALITY"))
        val presetItems = ArrayList<Pair<String, String>>()
        for (p in Presets.ALL) presetItems.add(Pair(p.name, p.label))
        root.addView(
            chipGroup(presetItems, prefs.getInt(KEY_PRESET, 0).coerceIn(0, Presets.ALL.size - 1)) { i ->
                prefs.edit().putInt(KEY_PRESET, i).apply()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Orientation
        root.addView(sectionTitle("ORIENTATION"))
        val orientItems = listOf(
            Pair("Auto", "as screen now"),
            Pair("Landscape", "games"),
            Pair("Portrait", "apps")
        )
        root.addView(
            chipGroup(orientItems, prefs.getInt(KEY_ORIENTATION, 1).coerceIn(0, 2)) { i ->
                prefs.edit().putInt(KEY_ORIENTATION, i).apply()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Audio
        root.addView(sectionTitle("AUDIO"))
        val internalRow = switchRow(
            "Internal audio",
            "Game and media sound",
            prefs.getBoolean(KEY_INTERNAL, false)
        ) { checked -> prefs.edit().putBoolean(KEY_INTERNAL, checked).apply() }
        val rowLp1 = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(internalRow, rowLp1)

        val micRow = switchRow(
            "Microphone",
            "Your voice",
            prefs.getBoolean(KEY_MIC, false)
        ) { checked -> prefs.edit().putBoolean(KEY_MIC, checked).apply() }
        val rowLp2 = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        rowLp2.topMargin = dp(10)
        root.addView(micRow, rowLp2)

        val footer = label("Saved to Movies/Rkazem", 12f, COLOR_MUTED, false)
        footer.gravity = Gravity.CENTER_HORIZONTAL
        val footerLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        footerLp.topMargin = dp(28)
        root.addView(footer, footerLp)

        return scroll
    }

    private fun chipGroup(
        items: List<Pair<String, String>>,
        selected: Int,
        onSelect: (Int) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val cards = ArrayList<LinearLayout>()

        fun paint(sel: Int) {
            for (i in cards.indices) {
                val on = i == sel
                cards[i].background = roundedBg(
                    if (on) 0xFF2A1518.toInt() else COLOR_CARD,
                    if (on) COLOR_ACCENT else COLOR_STROKE,
                    if (on) 2 else 1,
                    14
                )
            }
        }

        for (i in items.indices) {
            val card = LinearLayout(this)
            card.orientation = LinearLayout.VERTICAL
            card.gravity = Gravity.CENTER
            card.setPadding(dp(6), dp(14), dp(6), dp(14))
            val t = label(items[i].first, 15f, COLOR_TEXT, true)
            t.gravity = Gravity.CENTER
            card.addView(t)
            if (items[i].second.isNotEmpty()) {
                val s = label(items[i].second, 11f, COLOR_MUTED, false)
                s.gravity = Gravity.CENTER
                card.addView(s)
            }
            card.setOnClickListener {
                paint(i)
                onSelect(i)
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            if (i > 0) lp.leftMargin = dp(8)
            row.addView(card, lp)
            cards.add(card)
        }
        paint(selected)
        return row
    }

    private fun switchRow(
        title: String,
        subtitle: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(16), dp(14), dp(16), dp(14))
        row.background = roundedBg(COLOR_CARD, COLOR_STROKE, 1, 14)

        val texts = LinearLayout(this)
        texts.orientation = LinearLayout.VERTICAL
        texts.addView(label(title, 16f, COLOR_TEXT, true))
        texts.addView(label(subtitle, 12f, COLOR_MUTED, false))
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val sw = Switch(this)
        sw.isChecked = checked
        sw.setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        row.addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return row
    }

    private fun refreshStartButton() {
        val recording = RecorderService.isRecording
        startButton.text = if (recording) "STOP" else "START"
        val d = GradientDrawable()
        d.shape = GradientDrawable.OVAL
        d.setColor(if (recording) 0xFF3A3A44.toInt() else COLOR_ACCENT)
        startButton.background = d
    }

    private fun onStartClicked() {
        if (RecorderService.isRecording) {
            val stop = Intent(this, RecorderService::class.java)
            stop.action = RecorderService.ACTION_STOP
            startService(stop)
            Toast.makeText(this, "Stopping…", Toast.LENGTH_SHORT).show()
            return
        }
        val wantAudio = prefs.getBoolean(KEY_INTERNAL, false) || prefs.getBoolean(KEY_MIC, false)
        val need = ArrayList<String>()
        if (wantAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isEmpty()) {
            requestCapture()
        } else {
            requestPermissions(need.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return
        for (i in permissions.indices) {
            if (permissions[i] == Manifest.permission.RECORD_AUDIO &&
                (i >= grantResults.size || grantResults[i] != PackageManager.PERMISSION_GRANTED)
            ) {
                Toast.makeText(this, "Audio permission denied: recording without audio", Toast.LENGTH_LONG).show()
            }
        }
        requestCapture()
    }

    private fun requestCapture() {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        } catch (e: Exception) {
            Toast.makeText(this, "Screen capture is not available", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "Screen capture permission was denied", Toast.LENGTH_SHORT).show()
            return
        }
        val svc = Intent(this, RecorderService::class.java)
        svc.action = RecorderService.ACTION_START
        svc.putExtra(RecorderService.EXTRA_RESULT_CODE, resultCode)
        svc.putExtra(RecorderService.EXTRA_DATA, data)
        svc.putExtra(RecorderService.EXTRA_PRESET, prefs.getInt(KEY_PRESET, 0))
        svc.putExtra(RecorderService.EXTRA_ORIENTATION, prefs.getInt(KEY_ORIENTATION, 1))
        svc.putExtra(RecorderService.EXTRA_INTERNAL, prefs.getBoolean(KEY_INTERNAL, false))
        svc.putExtra(RecorderService.EXTRA_MIC, prefs.getBoolean(KEY_MIC, false))
        try {
            startForegroundService(svc)
            moveTaskToBack(true)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start recorder: " + (e.message ?: "unknown error"), Toast.LENGTH_LONG).show()
        }
    }

    private fun showBatteryDialogOnce() {
        if (prefs.getBoolean(KEY_FIRST_RUN, false)) return
        prefs.edit().putBoolean(KEY_FIRST_RUN, true).apply()
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        builder.setTitle("Keep Rkazem alive")
        builder.setMessage(
            "On HyperOS, set battery to \"No restrictions\" for Rkazem so recording isn't killed in the background.\n\n" +
                "Settings > Apps > Manage apps > Rkazem > Battery saver > No restrictions."
        )
        builder.setPositiveButton("Open settings") { _, _ ->
            try {
                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                i.data = Uri.parse("package:$packageName")
                startActivity(i)
            } catch (e: Exception) {
                Toast.makeText(this, "Open app settings manually", Toast.LENGTH_SHORT).show()
            }
        }
        builder.setNegativeButton("Later", null)
        builder.show()
    }
}
