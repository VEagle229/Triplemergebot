package com.example.tripletbot

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private class Row(val status: TextView, val button: Button)

    private companion object {
        const val REQ_CAPTURE = 1001
        const val REQ_NOTIF = 1002
    }

    private lateinit var overlayRow: Row
    private lateinit var accRow: Row
    private lateinit var capRow: Row
    private lateinit var launchBtn: Button
    private val main = Handler(Looper.getMainLooper())

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(32), dp(20), dp(24))
        }

        root.addView(TextView(this).apply {
            text = "Triplet Bot setup"
            textSize = 26f
            setTextColor(Color.parseColor("#212121"))
        })
        root.addView(TextView(this).apply {
            text = "Complete all three steps, then open the game and use the floating widget."
            textSize = 14f
            setPadding(0, dp(6), 0, dp(16))
        })

        overlayRow = addRow(
            root, "1 · Draw over other apps",
            "Needed for the floating START / STOP widget and the calibration overlay.",
            "Grant"
        ) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }

        accRow = addRow(
            root, "2 · Accessibility service",
            "Enable \"Triplet Bot\" in Accessibility. It performs the taps and detects ads. " +
                "On Android 13+ with a sideloaded APK, first open App info → ⋮ → Allow restricted settings.",
            "Open settings"
        ) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }

        capRow = addRow(
            root, "3 · Screen capture",
            "Lets the bot read the board. Choose \"Entire screen\" if Android asks.",
            "Grant"
        ) { requestCapture() }

        launchBtn = Button(this).apply {
            text = "Go to game (widget is floating)"
            setOnClickListener {
                Toast.makeText(
                    this@MainActivity,
                    "Open the game, tap 🎯 SET GRID once, then ▶ START.",
                    Toast.LENGTH_LONG
                ).show()
                moveTaskToBack(true)
            }
        }
        root.addView(launchBtn, lp())

        root.addView(Button(this).apply {
            text = "Stop widget & release screen capture"
            setOnClickListener {
                startService(
                    Intent(this@MainActivity, FloatingBotService::class.java)
                        .setAction(FloatingBotService.ACTION_STOP)
                )
                main.postDelayed({ refresh() }, 500)
            }
        }, lp())

        root.addView(Button(this).apply {
            text = "Reset learned tile colours"
            setOnClickListener {
                CalibrationStore.prefs(this@MainActivity).edit().remove("palette").apply()
                Toast.makeText(
                    this@MainActivity,
                    "Colours reset. Stop and re-grant capture to reload.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }, lp())

        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun lp() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(10) }

    private fun addRow(
        parent: LinearLayout, title: String, desc: String, btn: String, onClick: () -> Unit
    ): Row {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(Color.parseColor("#F1F1F6"))
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 17f
            setTextColor(Color.parseColor("#212121"))
        })
        card.addView(TextView(this).apply {
            text = desc
            textSize = 13f
            setPadding(0, dp(4), 0, dp(6))
        })
        val status = TextView(this).apply { textSize = 15f }
        card.addView(status)
        val button = Button(this).apply {
            text = btn
            setOnClickListener { onClick() }
        }
        card.addView(button)
        parent.addView(card, lp())
        return Row(status, button)
    }

    private fun setRow(row: Row, ok: Boolean) {
        row.status.text = if (ok) "✓ Ready" else "✗ Not granted"
        row.status.setTextColor(Color.parseColor(if (ok) "#2E7D32" else "#C62828"))
    }

    private fun refresh() {
        val overlay = Settings.canDrawOverlays(this)
        val acc = AutoTapAccessibilityService.instance != null
        val cap = FloatingBotService.projectionActive
        setRow(overlayRow, overlay)
        setRow(accRow, acc)
        setRow(capRow, cap)
        launchBtn.isEnabled = overlay && acc && cap
    }

    private fun requestCapture() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant step 1 first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, FloatingBotService::class.java)
                .putExtra(FloatingBotService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(FloatingBotService.EXTRA_RESULT_DATA, data)
            startForegroundService(svc)
            main.postDelayed({ refresh() }, 800)
        } else if (requestCode == REQ_CAPTURE) {
            Toast.makeText(this, "Screen capture was not granted.", Toast.LENGTH_SHORT).show()
        }
    }
}
