package com.feilong.app.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

class RemoteInputService : AccessibilityService() {
    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun inject(msg: JSONObject) {
        val t = msg.optString("t")
        if (t != "mouse" && t != "touch") return
        val x = (msg.optDouble("x") * resources.displayMetrics.widthPixels).toFloat()
        val y = (msg.optDouble("y") * resources.displayMetrics.heightPixels).toFloat()
        val a = msg.optString("a")
        if (a == "move") return
        val path = Path().apply { moveTo(x.coerceAtLeast(1f), y.coerceAtLeast(1f)) }
        val dur = if (a == "down" || a == "up") 1L else 80L
        val stroke = GestureDescription.StrokeDescription(path, 0, dur)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun performBack() { performGlobalAction(GLOBAL_ACTION_BACK) }
    fun performHome() { performGlobalAction(GLOBAL_ACTION_HOME) }

    companion object {
        @Volatile var instance: RemoteInputService? = null
    }
}
