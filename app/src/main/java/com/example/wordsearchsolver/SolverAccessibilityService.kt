package com.example.wordsearchsolver

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

class SolverAccessibilityService : AccessibilityService() {

Companion object {
@Volatile
var instance: SolverAccessibilityService? = null
}

override fun onServiceConnected() {
super.onServiceConnected()
instance = this
}

override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

override fun onInterrupt() {}

override fun onDestroy() {
instance = null
super.onDestroy()
}

/** Always calls [onDone] exactly once, even if the gesture could not be dispatched. */
fun swipeBetween(
startX: Float,
startY: Float,
endX: Float,
endY: Float,
durationMs: Long = 220L,
onDone: (() -> Unit)? = null
): Boolean {
val path = Path().apply {
moveTo(startX, startY)
lineTo(endX, endY)
}
val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(50L))
val gesture = GestureDescription.Builder().addStroke(stroke).build()

val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
override fun onCompleted(gestureDescription: GestureDescription?) {
onDone?.invoke()
}

override fun onCancelled(gestureDescription: GestureDescription?) {
onDone?.invoke()
}
}, null)

if (!dispatched) onDone?.invoke()
return dispatched
}
}
