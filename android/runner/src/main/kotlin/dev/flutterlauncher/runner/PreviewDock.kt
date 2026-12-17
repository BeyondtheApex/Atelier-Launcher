package dev.flutterlauncher.runner

import android.app.PendingIntent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Only this wrap-content capsule intercepts input above the Flutter view. */
internal class PreviewDock(private val host: RunnerPreviewWindow, tools: PendingIntent, private val open: (PendingIntent) -> Unit) :
    LinearLayout(host) {
    private val parentView = host.findViewById<FrameLayout>(android.R.id.content)
    private val uri = requireNotNull(host.intent.data)
    private val prefs = host.getPreferences(0)
    private val agent = ImageButton(host)
    private var agentAction: PendingIntent? = null
    private val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val ink = if (dark) Color.WHITE else Color.rgb(37, 41, 48)
    private val slop = ViewConfiguration.get(host).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var startX = 0f
    private var startY = 0f
    private var dragging = false
    private var fractionX = prefs.getFloat("dockX", 1f)
    private var fractionY = prefs.getFloat("dockY", .54f)
    private var load: Job? = null
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (!dragging) place() }
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refresh()
    }

    init {
        val shape = GradientDrawable().apply {
            cornerRadius = dp(28).toFloat()
            setColor(if (dark) Color.rgb(42, 44, 48) else Color.WHITE)
        }
        background = shape
        clipToOutline = true
        button(ImageButton(host), R.string.preview_tools, R.drawable.studio_sliders) { open(tools) }
        button(agent, R.string.preview_agent, R.drawable.studio_spark) { agentAction?.let(open) }
        agent.visibility = GONE
        parentView.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT))
        parentView.addOnLayoutChangeListener(layout)
        addOnLayoutChangeListener(layout)
        host.contentResolver.registerContentObserver(uri, false, observer)
        refresh()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun button(view: ImageButton, label: Int, icon: Int, click: () -> Unit) {
        view.contentDescription = host.getString(label)
        view.stateListAnimator = null
        view.background = RippleDrawable(ColorStateList.valueOf(0x22777777), null, null)
        view.setImageResource(icon)
        view.imageTintList = ColorStateList.valueOf(ink)
        view.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        val inset = dp(13)
        view.setPadding(inset, inset, inset, inset)
        view.setOnClickListener { click() }
        addView(view, LayoutParams(dp(48), dp(48)))
    }

    fun refresh() {
        load?.cancel()
        load = host.lifecycleScope.launch {
            val entry = try {
                withContext(Dispatchers.IO) {
                    host.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                        @Suppress("DEPRECATION")
                        cursor.extras.getParcelable<android.os.Messenger>("register")?.let { registration ->
                            host.runOnUiThread { host.composition?.ready(registration) }
                        }
                        if (!cursor.moveToFirst()) return@use null
                        @Suppress("DEPRECATION")
                        val action = cursor.extras.getParcelable<PendingIntent>("agent") ?: return@use null
                        val icon = cursor.getBlob(0)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                        action to icon
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: RuntimeException) { android.util.Log.w("PreviewDock", "Cannot load Agent button", error); null }
            agentAction = entry?.first
            agent.visibility = if (entry == null) GONE else VISIBLE
            val icon = entry?.second
            agent.imageTintList = if (icon == null) ColorStateList.valueOf(ink) else null
            if (icon == null) agent.setImageResource(R.drawable.studio_spark) else agent.setImageBitmap(icon)
        }
    }

    private fun bounds(): Rect {
        val frame = Rect()
        parentView.getWindowVisibleDisplayFrame(frame)
        val origin = IntArray(2).also(parentView::getLocationOnScreen)
        frame.offset(-origin[0], -origin[1])
        if (!frame.intersect(0, 0, parentView.width, parentView.height)) frame.set(0, 0, parentView.width, parentView.height)
        frame.inset(dp(10), dp(10))
        frame.right = maxOf(frame.left, frame.right - width)
        frame.bottom = maxOf(frame.top, frame.bottom - height)
        return frame
    }

    private fun place() {
        if (width == 0) return
        val area = bounds()
        x = area.left + fractionX * area.width()
        y = area.top + fractionY * area.height()
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                startX = x
                startY = y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> if (hypot(event.rawX - downX, event.rawY - downY) > slop) {
                dragging = true
                return true
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dragging) return super.onTouchEvent(event)
        val area = bounds()
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                x = (startX + event.rawX - downX).coerceIn(area.left.toFloat(), area.right.toFloat())
                y = (startY + event.rawY - downY).coerceIn(area.top.toFloat(), area.bottom.toFloat())
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    dragging = false
                    fractionX = (x - area.left) / maxOf(1, area.width())
                    fractionY = (y - area.top) / maxOf(1, area.height())
                    prefs.edit().putFloat("dockX", fractionX).putFloat("dockY", fractionY).apply()
                }
            }
            MotionEvent.ACTION_CANCEL -> { dragging = false; place() }
        }
        return true
    }

    fun close() {
        load?.cancel()
        host.contentResolver.unregisterContentObserver(observer)
        parentView.removeOnLayoutChangeListener(layout)
        removeOnLayoutChangeListener(layout)
    }
}
