package com.example.carromaim

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val reqCapture = 42
    private lateinit var rbWhite: RadioButton
    private lateinit var rbBlack: RadioButton
    private lateinit var rbBoth: RadioButton
    private lateinit var rbBack: RadioButton
    private lateinit var rbToward: RadioButton
    private lateinit var seekLen: SeekBar
    private lateinit var cbQueen: CheckBox

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        fun text(s: String, size: Float, bold: Boolean = false) = TextView(this).apply {
            text = s; textSize = size
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(6))
        }

        root.addView(text("Carrom Aim", 26f, true))
        root.addView(text(
            "How to use:\n" +
            "1. Pick your coin colour below.\n" +
            "2. Tap Start and allow screen capture.\n" +
            "3. Open your carrom game (offline / practice).\n" +
            "4. Tap Auto to find the board (or fit the yellow box by hand), then Save.\n" +
            "5. Tap Pick coin, then tap the coin you want to pot.\n" +
            "6. Only that coin gets a guide: green = best line, " +
            "orange = bank shot, cyan = alternatives. " +
            "The app finds your striker and also tries bank, 2-wall and combo shots.", 15f))

        root.addView(text("Coins I can pick", 16f, true))
        val rg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        rbWhite = RadioButton(this).apply { text = "White"; id = 101 }
        rbBlack = RadioButton(this).apply { text = "Black"; id = 102 }
        rbBoth = RadioButton(this).apply { text = "Both"; id = 103 }
        rg.addView(rbWhite); rg.addView(rbBlack); rg.addView(rbBoth)
        when (prefs.getInt("mine", 3)) {
            1 -> rbWhite.isChecked = true
            2 -> rbBlack.isChecked = true
            else -> rbBoth.isChecked = true
        }
        root.addView(rg)

        cbQueen = CheckBox(this).apply { text = "Allow picking the queen (red)"; isChecked = prefs.getBoolean("queen", true) }
        root.addView(cbQueen)

        root.addView(text("Auto-play aim gesture", 16f, true))
        val rgAim = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        rbBack = RadioButton(this).apply { text = "Drag backwards from the striker (slingshot)"; id = 201 }
        rbToward = RadioButton(this).apply { text = "Drag toward the target"; id = 202 }
        rgAim.addView(rbBack); rgAim.addView(rbToward)
        if (prefs.getInt("aimMode", 1) == 1) rbBack.isChecked = true else rbToward.isChecked = true
        root.addView(rgAim)

        val startLen = prefs.getInt("dragLen", 25)
        val lenLabel = text("Drag length: $startLen% of board width", 14f)
        root.addView(lenLabel)
        seekLen = SeekBar(this).apply { max = 50; progress = startLen - 10 }
        seekLen.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                lenLabel.text = "Drag length: ${p + 10}% of board width"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        root.addView(seekLen)

        val accBtn = Button(this).apply {
            text = "Open Accessibility settings (turn on Carrom Aim)"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        root.addView(accBtn)
        root.addView(text("If it is greyed out: Settings > Apps > Carrom Aim > 3 dots > Allow restricted settings.", 13f))

        val start = Button(this).apply {
            text = "Start aim assistant"
            setOnClickListener { startAssistant() }
        }
        root.addView(start, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })

        root.addView(text(
            "Notes: tuned for a top-down view of the board. If coins are not found, " +
            "adjust the colour thresholds in Config.kt. Use in offline or practice modes; " +
            "online games usually ban aim assistants.", 13f))

        setContentView(ScrollView(this).apply { addView(root) })
    }

    @Suppress("DEPRECATION")
    private fun startAssistant() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Allow 'Display over other apps', then tap Start again", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
            .putInt("mine", if (rbWhite.isChecked) 1 else if (rbBlack.isChecked) 2 else 3)
            .putBoolean("queen", cbQueen.isChecked)
            .putInt("aimMode", if (rbBack.isChecked) 1 else 0)
            .putInt("dragLen", seekLen.progress + 10)
            .apply()

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCapture) {
            if (resultCode == RESULT_OK && data != null) {
                val i = Intent(this, OverlayService::class.java)
                    .putExtra("code", resultCode)
                    .putExtra("data", data)
                startForegroundService(i)
                Toast.makeText(this, "Open your carrom game now", Toast.LENGTH_LONG).show()
                moveTaskToBack(true)
            } else {
                Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
