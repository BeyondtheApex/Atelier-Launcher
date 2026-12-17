package dev.flutterlauncher.home

import android.app.Activity
import android.app.Dialog
import android.graphics.Rect
import android.view.Gravity
import android.view.ViewTreeObserver
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.ui.composed
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInteropFilter
import kotlin.math.roundToInt

internal class AgentPanelGeometry(activity: Activity, private val dialog: Dialog) {
    private val host = activity.window.decorView
    private val prefs = activity.getSharedPreferences("agent-panels", 0)
    private val density = activity.resources.displayMetrics.density
    private val frame = Rect()
    private var key = ""
    private var expanded = false
    fun fullscreen(value: Boolean) {
        if (expanded == value) return
        expanded = value
        frame.setEmpty()
        if (dialog.isShowing) fit()
    }
    private val listener = ViewTreeObserver.OnGlobalLayoutListener { fit() }
    private fun dp(n: Int) = (n * density).roundToInt()
    fun open() { frame.setEmpty(); host.viewTreeObserver.addOnGlobalLayoutListener(listener); fit() }
    fun close() { host.viewTreeObserver.removeOnGlobalLayoutListener(listener) }
    private fun fit() {
        val area = Rect()
        host.getWindowVisibleDisplayFrame(area)
        if (area.isEmpty || area == frame) return
        frame.set(area)
        val w = frame.width()
        val h = frame.height()
        key = if (w > h) "landscape." else "portrait."
        val compact = w <= dp(760) || w <= dp(960) && h <= dp(480)
        val dw = if (compact) minOf(dp(410).toFloat(), w*.91f) else dp(500).toFloat()
        val dh = if (compact) maxOf(dp(250).toFloat(), minOf(dp(420).toFloat(), h*.46f)) else dp(590).toFloat()
        val window = requireNotNull(dialog.window)
        window.attributes = window.attributes.apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (expanded) {
                width = w; height = h; x = 0; y = 0
                return@apply
            }
            width = (w * prefs.getFloat(key+"w",dw/w)).roundToInt().coerceIn(minOf(dp(270),w),w)
            height = (h * prefs.getFloat(key+"h",dh/h)).roundToInt().coerceIn(minOf(dp(220),h),h)
            fun position(extent: Int, field: String) = if (prefs.contains(key+field)) (extent * prefs.getFloat(key+field,.5f)).roundToInt().coerceIn(0,extent)
                else if (compact) extent/2 else maxOf(0,extent-dp(12))
            x = position(w-width,"x"); y = position(h-height,"y")
        }
    }
    private fun remember() {
        val p = dialog.window?.attributes ?: return
        if (frame.isEmpty) return
        prefs.edit().putFloat(key+"w",p.width.toFloat()/frame.width()).putFloat(key+"h",p.height.toFloat()/frame.height())
            .putFloat(key+"x",if (frame.width()>p.width) p.x.toFloat()/(frame.width()-p.width) else .5f)
            .putFloat(key+"y",if (frame.height()>p.height) p.y.toFloat()/(frame.height()-p.height) else 1f).apply()
    }
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    fun drag(resize: Boolean, tap: () -> Unit) = Modifier.composed {
        val gesture = androidx.compose.runtime.remember(resize) { Gesture() }
        val click by androidx.compose.runtime.rememberUpdatedState(tap)
        Modifier.pointerInteropFilter { event ->
            val window = requireNotNull(dialog.window)
            val p = window.attributes
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gesture.downX = event.rawX
                    gesture.downY = event.rawY
                    gesture.origin.copyFrom(p)
                    gesture.moved = false
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val dx = (event.rawX - gesture.downX).roundToInt()
                    val dy = (event.rawY - gesture.downY).roundToInt()
                    gesture.moved = gesture.moved || kotlin.math.hypot(dx.toDouble(),dy.toDouble()) > ViewConfiguration.get(host.context).scaledTouchSlop
                    if (gesture.moved) {
                        val original = gesture.origin
                        if (resize) {
                            val maxW = maxOf(1, frame.width()-p.x)
                            val maxH = maxOf(1, frame.height()-p.y)
                            p.width = (original.width + dx).coerceIn(minOf(dp(270), maxW), maxW)
                            p.height = (original.height + dy).coerceIn(minOf(dp(220), maxH), maxH)
                        } else {
                            p.x = (original.x + dx).coerceIn(0,maxOf(0,frame.width()-p.width))
                            p.y = (original.y + dy).coerceIn(0,maxOf(0,frame.height()-p.height))
                        }
                        window.attributes = p
                    }
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        if (gesture.moved) remember() else click()
                    }
                }
            }
            true
        }
    }
    private class Gesture {
        var downX = 0f
        var downY = 0f
        var moved = false
        val origin = android.view.WindowManager.LayoutParams()
    }
}
