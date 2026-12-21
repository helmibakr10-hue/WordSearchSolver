package com.example.wordsearchsolver

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

class FloatingBubbleService : Service() {

    companion object {
        @Volatile
        var instance: FloatingBubbleService? = null
    }

    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (bubbleView == null) createBubble()
        return START_STICKY
    }

    /** Hide the bubble while capturing/swiping so it never covers the puzzle. */
    fun setBubbleVisible(visible: Boolean) {
        bubbleView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    fun setBubbleLabel(label: String) {
        (bubbleView as? TextView)?.text = label
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBubble() {
        val wm = windowManager ?: return
        val density = resources.displayMetrics.density
        val sizePx = (56 * density).toInt()

        val bubble = TextView(this).apply {
            text = "SOLVE"
            setTextColor(Color.WHITE)
            textSize = 11f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#0D9488"))
                setStroke((2 * density).toInt(), Color.WHITE)
            }
            elevation = 8f
        }

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            sizePx, sizePx, layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 400
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isMoved = false

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isMoved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) isMoved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    wm.updateViewLayout(bubble, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isMoved) triggerSolve()
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(bubble, params)
            bubbleView = bubble
        } catch (e: Exception) {
            Toast.makeText(this, "Could not show bubble: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun triggerSolve() {
        val capture = ScreenCaptureService.instance
        if (capture == null || !capture.hasProjection()) {
            Toast.makeText(this, "Start Screen Capture from the app first", Toast.LENGTH_LONG).show()
            return
        }
        capture.onBubbleTap()
    }

    override fun onDestroy() {
        bubbleView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        bubbleView = null
        instance = null
        super.onDestroy()
    }
}
