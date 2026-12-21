package com.example.wordsearchsolver

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val fields = linkedMapOf<String, EditText>()
    private lateinit var autoBox: CheckBox
    private lateinit var playBox: CheckBox

    private val labels = mapOf(
        "rows" to "Grid rows",
        "cols" to "Grid columns",
        "grid_left" to "Grid area: left (% of screen)",
        "grid_top" to "Grid area: top (%)",
        "grid_width" to "Grid area: width (%)",
        "grid_height" to "Grid area: height (%)",
        "words_left" to "Word list: left (%)",
        "words_top" to "Word list: top (%)",
        "words_width" to "Word list: width (%)",
        "words_height" to "Word list: height (%)"
    )

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val screenCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val intent = Intent(this, ScreenCaptureService::class.java).apply {
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenCaptureService.EXTRA_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, intent)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        buildFields()
        requestNotificationPermissionIfNeeded()

        findViewById<Button>(R.id.btnEnableAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnStartCapture).setOnClickListener {
            saveConfig()
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mpManager.createScreenCaptureIntent())
        }

        findViewById<Button>(R.id.btnShowBubble).setOnClickListener {
            saveConfig()
            ensureOverlayAndStartBubble()
        }

        findViewById<Button>(R.id.btnSolveNow).setOnClickListener {
            saveConfig()
            val capture = ScreenCaptureService.instance
            if (capture == null || !capture.hasProjection()) {
                toast("Start Screen Capture first")
                return@setOnClickListener
            }
            toast("Switch to the puzzle now, solving in 5 seconds")
            Handler(Looper.getMainLooper()).postDelayed({
                ScreenCaptureService.instance?.solve()
            }, 5000L)
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, FloatingBubbleService::class.java))
            stopService(Intent(this, ScreenCaptureService::class.java))
        }
    }

    private fun buildFields() {
        val container = findViewById<LinearLayout>(R.id.fieldsContainer)

        autoBox = CheckBox(this).apply {
            text = "Auto-detect grid and words (recommended)"
            isChecked = Config.get(this@MainActivity, "auto") >= 0.5f
        }
        container.addView(autoBox)

        playBox = CheckBox(this).apply {
            text = "Auto play levels (tap the bubble again to stop)"
            isChecked = Config.get(this@MainActivity, "autoplay") >= 0.5f
            setOnCheckedChangeListener { _, checked ->
                Config.set(this@MainActivity, "autoplay", if (checked) 1f else 0f)
            }
        }
        container.addView(playBox)

        val manual = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (autoBox.isChecked) View.GONE else View.VISIBLE
        }
        container.addView(manual)
        autoBox.setOnCheckedChangeListener { _, checked ->
            manual.visibility = if (checked) View.GONE else View.VISIBLE
        }

        for ((key, _) in Config.DEFAULTS) {
            if (key == "auto" || key == "autoplay") continue
            val value = Config.get(this, key)
            val et = EditText(this).apply {
                hint = labels[key] ?: key
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(format(value))
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * resources.displayMetrics.density).toInt() }
            manual.addView(et, lp)
            fields[key] = et
        }
    }

    private fun format(v: Float): String =
        if (v % 1f == 0f) v.toInt().toString() else v.toString()

    private fun saveConfig() {
        Config.set(this, "auto", if (autoBox.isChecked) 1f else 0f)
        for ((key, et) in fields) {
            var v = et.text.toString().toFloatOrNull() ?: Config.DEFAULTS.getValue(key)
            if ((key == "rows" || key == "cols") && v < 2f) v = 2f
            if (key != "rows" && key != "cols") v = v.coerceIn(0f, 100f)
            Config.set(this, key, v)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun ensureOverlayAndStartBubble() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            toast("Allow 'Display over other apps', then press the button again")
            return
        }
        // Plain service: the bubble is an overlay window, not a foreground service.
        startService(Intent(this, FloatingBubbleService::class.java))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
