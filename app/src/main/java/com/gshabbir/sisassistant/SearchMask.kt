package com.gshabbir.sisassistant

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * While a job runs, covers only the B-Form and Enrollment boxes of the SIS search screen with a
 * copy of their empty look. It never takes touches, so typing and clicking underneath still work.
 */
class SearchMask(private val svc: AccessibilityService, private val busy: () -> Boolean) {
    private val handler = Handler(Looper.getMainLooper())
    private val wm get() = svc.getSystemService(AccessibilityService.WINDOW_SERVICE) as WindowManager
    private val boxes = HashMap<String, TextView>()
    private val hints = mapOf("et_form_b" to "13 digits without dashes", "et_enrollment_no" to "Enter enrollment #")

    private val tick = object : Runnable {
        override fun run() {
            val active = busy()
            try { if (active) update() else hide() } catch (_: Exception) { hide() }
            handler.postDelayed(this, if (active) 100L else 500L)
        }
    }

    fun start() { handler.removeCallbacks(tick); handler.post(tick) }
    fun stop() { handler.removeCallbacks(tick); hide() }

    private fun update() {
        val root = svc.rootInActiveWindow
        fun find(id: String) = root?.findAccessibilityNodeInfosByViewId("pk.gov.sed.sis:id/$id")?.firstOrNull { it.isVisibleToUser }
        // Profile screens also have a B-Form box, so require the Search button.
        if (find("btn_search") == null) { hide(); return }
        for ((id, hint) in hints) {
            val r = Rect()
            find(id)?.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) { boxes.remove(id)?.let { remove(it) }; continue }
            val p = WindowManager.LayoutParams(r.width(), r.height(), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT)
            p.gravity = Gravity.TOP or Gravity.START
            p.x = r.left
            p.y = r.top
            val old = boxes[id]
            if (old != null) { wm.updateViewLayout(old, p); continue }
            val v = TextView(svc)
            v.text = hint
            v.setTextColor(0xFFB0B0B0.toInt())
            v.setTextSize(TypedValue.COMPLEX_UNIT_PX, r.height() * 0.36f)
            v.gravity = Gravity.CENTER_VERTICAL
            v.setPadding((r.height() * 0.28f).toInt(), 0, 0, 0)
            v.maxLines = 1
            v.background = GradientDrawable().apply { setColor(0xFFFFFFFF.toInt()); setStroke(3, 0xFFBDBDBD.toInt()) }
            wm.addView(v, p)
            boxes[id] = v
        }
    }

    private fun remove(v: TextView) { try { wm.removeView(v) } catch (_: Exception) { } }
    private fun hide() { boxes.values.forEach { remove(it) }; boxes.clear() }
}
