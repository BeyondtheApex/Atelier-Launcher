package dev.flutterlauncher.home

import android.app.Activity
import android.app.Presentation
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.widget.TextView
import dev.flutterlauncher.contract.ICalendarNotice
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.UUID

/** Mounts only views belonging to this preview profile. All state runs on the host UI thread. */
internal class PreviewWidgets(private val owner: Activity, private val project: String, session: String,
                             private val capabilities: ShellCapabilities) :
    PreviewFixture(session, "widgets", R.string.preview_widgets_source, mapOf(
        FixtureMode.SAMPLE to R.string.preview_widgets_sample, FixtureMode.DEVICE to R.string.preview_widgets_device)) {
    private val draft = owner.intent.getStringExtra("draft")
    private val slot = owner.intent.getStringExtra("previewSlot")
    private var store: ProfileStore? = null
    private var desktop: DesktopWidgets? = null
    private var notice: ICalendarNotice? = null
    private val placements = linkedMapOf<String, Map<String, Any>>()
    private val provider = mapOf("provider" to "dev.flutterlauncher.sample/.Clock", "user" to 0L,
        "label" to "Preview clock", "minWidth" to 80, "minHeight" to 48, "resizeVertical" to true,
        "minResizeHeight" to 24, "maxResizeHeight" to 480, "configurable" to true)

    private class Mount(val handle: String, val display: VirtualDisplay, val screen: Presentation,
                        val view: View, val dispose: () -> Unit) {
        var down: Long? = null
        fun close() {
            try { screen.dismiss() } finally { try { dispose() } finally { display.release() } }
        }
    }
    private val mounts = mutableMapOf<String, Mount>()

    private fun device(): DesktopWidgets {
        val db = store ?: ProfileStore(owner).also { store = it }
        if (slot == null || !PreviewProfiles.owns(db, draft, project, slot))
            throw HostError("preview_unavailable", "预览配置已结束")
        return desktop ?: DesktopWidgets(owner, db, requireNotNull(draft), when (owner) {
            is SecondAotPreviewActivity -> 305
            is AotPreviewActivity -> 304
            is SecondJitPreparationActivity -> 303
            else -> 302
        }, capabilities::allows).also { widgets ->
            desktop = widgets
            widgets.resumed(true)
            widgets.changes.onListen(null, object : EventChannel.EventSink {
                override fun success(value: Any?) = changed()
                override fun error(code: String, message: String?, details: Any?) {}
                override fun endOfStream() {}
            })
        }
    }

    fun observe(listen: Boolean, remote: ICalendarNotice) {
        if (listen) {
            requireAvailable()
            notice?.takeIf { it.asBinder() != remote.asBinder() }?.let { runCatching { it.ended() } }
            notice = remote
            changed()
        } else if (notice?.asBinder() == remote.asBinder()) notice = null
    }

    private fun changed() {
        notice?.let { if (runCatching { it.changed() }.isFailure) notice = null }
    }

    override fun fixture(call: MethodCall): Any? {
        val handle = call.argument<String>("handle")
        fun placement() = placements[handle] ?: throw HostError("invalid_scope", "小组件不属于此预览")
        return when (call.method) {
            "widgets.providers" -> listOf(provider)
            "widgets.list" -> placements.values.toList()
            "widgets.bind" -> {
                if (call.argument<String>("provider") != provider["provider"] || call.argument<Number>("user")?.toLong() != 0L)
                    throw HostError("unavailable", "模拟提供方不存在")
                if (handle != null) { placement(); throw HostError("already_bound", "小组件已绑定") }
                if (placements.size >= 64) throw HostError("busy", "预览小组件数量已达上限")
                val id = UUID.randomUUID().toString()
                (provider + mapOf("handle" to id, "height" to 60, "state" to "ready")).also { placements[id] = it; changed() }
            }
            "widgets.attachView", "widgets.configure" -> placement()
            "widgets.resize" -> {
                val height = requireNotNull(call.argument<Number>("height")).toLong()
                if (height !in 24..480) throw HostError("invalid_argument", "高度超出模拟组件范围")
                (placement() + ("height" to height)).also { placements[requireNotNull(handle)] = it; changed() }
            }
            "widgets.move" -> {
                val row = placement()
                val position = requireNotNull(call.argument<Number>("position")).toLong()
                if (position !in 0L until placements.size.toLong()) throw HostError("invalid_argument", "位置无效")
                val order = placements.values.filter { it !== row }.toMutableList()
                order.add(position.toInt(), row)
                placements.clear()
                order.forEach { placements[it.getValue("handle") as String] = it }
                changed()
                null
            }
            "widgets.release" -> { placement(); placements.remove(handle); detachHandle(requireNotNull(handle)); changed(); null }
            else -> throw HostError("unsupported", call.method)
        }
    }

    fun local(call: MethodCall): Any? {
        if (simulated) return invoke(call, capabilities, HostOperations.get(owner))
        val widgets = device()
        if (call.method == "widgets.providers") return widgets.providers()
        var value: Any? = null
        widgets.handle(call, object : MethodChannel.Result {
            override fun success(result: Any?) { value = result }
            override fun error(code: String, message: String?, details: Any?) { throw HostError(code, message.orEmpty()) }
            override fun notImplemented() { throw HostError("unsupported", call.method) }
        })
        if (call.method == "widgets.release") detachHandle(requireNotNull(call.argument("handle")))
        return value
    }

    fun interact(window: Activity, call: MethodCall, result: MethodChannel.Result) = device().interact(window, call, result)
    fun activityResult(code: Int, result: Int) { desktop?.result(code, result) }
    fun left(window: Activity) { desktop?.left(window) }

    fun mount(handle: String, width: Int, height: Int, surface: Surface): String {
        require(width in 1..4096 && height in 1..4096 && width.toLong() * height <= 4096L * 2048)
        if (!capabilities.allows("widgets.attachView")) throw HostError("undeclared", "项目未声明 widgets.attachView")
        if (mounts.size >= 8 || mounts.values.any { it.handle == handle }) throw HostError("busy", "小组件视图已挂接或数量已达上限")
        val placement = local(MethodCall("widgets.attachView", mapOf("handle" to handle))) as Map<*, *>
        if (placement["state"] != "ready") throw HostError("unavailable", "小组件尚未绑定")
        val manager = requireNotNull(owner.getSystemService(DisplayManager::class.java))
        val display = manager.createVirtualDisplay("Launcher widget", width, height, owner.resources.displayMetrics.densityDpi,
            surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
            ?: throw HostError("unavailable", "无法创建小组件显示区")
        val screen = Presentation(owner, display.display)
        var dispose: () -> Unit = {}
        try {
            val view = if (simulated) TextView(screen.context).apply {
                text = "Preview clock · 09:30"
                setOnClickListener { text = "Preview clock · 09:31" }
            } else device().create(screen.context, 0, handle).let { native -> dispose = native::dispose; requireNotNull(native.view) }
            screen.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            screen.setContentView(view)
            screen.show()
            val id = UUID.randomUUID().toString()
            mounts[id] = Mount(handle, display, screen, view, dispose)
            return id
        } catch (error: Exception) {
            try { screen.dismiss() } finally { try { dispose() } finally { display.release() } }
            throw error
        }
    }

    fun release(id: String) { mounts.remove(id)?.close() }
    private fun detachHandle(handle: String) = mounts.filterValues { it.handle == handle }.keys.forEach(::release)

    fun touch(id: String, action: Int, x: Float, y: Float) {
        val mount = mounts[id] ?: return
        if (action !in setOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)
            || !x.isFinite() || !y.isFinite()) return
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) mount.down = now
        val event = MotionEvent.obtain(mount.down ?: return, now, action, x, y, 0)
        try { mount.view.dispatchTouchEvent(event) } finally { event.recycle() }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mount.down = null
    }

    public override fun invalidate() {
        mounts.keys.toList().forEach(::release)
        notice?.let { runCatching { it.ended() } }
        notice = null
        desktop?.close()
        desktop = null
        store?.close()
        store = null
        placements.clear()
    }
}
