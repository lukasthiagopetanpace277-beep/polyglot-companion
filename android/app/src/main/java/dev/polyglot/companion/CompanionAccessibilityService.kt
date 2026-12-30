package dev.polyglot.companion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Performs only bounded user-armed gestures and text entry; it never records screen content. */
class CompanionAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* Intentionally no event/content collection. */ }
    override fun onInterrupt() { /* OS/user interruption. */ }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    fun tap(x: Int, y: Int): Boolean {
        if (!RemoteActionGate.isArmed(this) || x < 0 || y < 0 || x >= resources.displayMetrics.widthPixels || y >= resources.displayMetrics.heightPixels) return false
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatch(path, 80)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        if (!RemoteActionGate.isArmed(this) || durationMs !in 100L..1_200L) return false
        val w = resources.displayMetrics.widthPixels; val h = resources.displayMetrics.heightPixels
        if (listOf(x1, y1, x2, y2).any { it < 0 } || x1 >= w || x2 >= w || y1 >= h || y2 >= h) return false
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        return dispatch(path, durationMs)
    }

    private fun dispatch(path: Path, duration: Long): Boolean {
        val latch = CountDownLatch(1)
        var completed = false
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { completed = true; latch.countDown() }
            override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
        }, null)
        return accepted && runCatching { latch.await(duration + 1_000, TimeUnit.MILLISECONDS) }.getOrDefault(false) && completed
    }

    fun inputText(value: String): Boolean {
        if (!RemoteActionGate.isArmed(this) || value.isEmpty() || value.length > 500 || value.any { it == '\u0000' }) return false
        val root = rootInActiveWindow ?: return false
        return try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            if (!focused.isEditable || focused.isPassword) return false
            val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
            focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally { root.recycle() }
    }

    companion object { @Volatile private var instance: CompanionAccessibilityService? = null
        fun tapNow(context: android.content.Context, x: Int, y: Int) = instance?.tap(x, y) == true
        fun swipeNow(context: android.content.Context, x1: Int, y1: Int, x2: Int, y2: Int, duration: Long) = instance?.swipe(x1, y1, x2, y2, duration) == true
        fun inputNow(context: android.content.Context, value: String) = instance?.inputText(value) == true
        fun isConnected() = instance != null
    }
}

object RemoteActionGate {
    private const val PREFS = "companion_local_controls"
    fun isArmed(context: android.content.Context) = context.getSharedPreferences(PREFS, 0).getBoolean("remote_actions_armed", false)
    fun setArmed(context: android.content.Context, armed: Boolean) { context.getSharedPreferences(PREFS, 0).edit().putBoolean("remote_actions_armed", armed).apply() }
}
