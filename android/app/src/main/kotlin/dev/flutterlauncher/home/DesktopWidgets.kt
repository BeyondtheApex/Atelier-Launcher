package dev.flutterlauncher.home

import android.app.Activity
import android.app.Dialog
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.LauncherApps.PinItemRequest
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.util.SizeF
import android.view.View
import android.widget.TextView
import android.widget.Toast
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel.Result
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import java.text.Collator
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Each engine uses a distinct system widget host, and resolves handles against its own profile. */
internal class DesktopWidgets(private val activity: Activity, store: ProfileStore, private val profile: String, private val hostId: Int,
                              private val allows: (String) -> Boolean) :
    PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    companion object {
        const val VIEW = "dev.flutterlauncher/widget"
        private const val BIND = 7520
        private const val CONFIGURE = 7521
        // RemoteViews can decode several bitmaps per update. Keep that work off the UI thread.
        private val widgetWorker = Executors.newSingleThreadExecutor { Thread(it, "widget-inflate") }
    }

    @JvmField val changes = StorageEvents.Subscription()
    private val db = store.writableDatabase
    private val placements = WidgetPlacements(store, profile)
    private val manager = AppWidgetManager.getInstance(activity)
    private val users = requireNotNull(activity.getSystemService(UserManager::class.java))
    private val launcher = requireNotNull(activity.getSystemService(LauncherApps::class.java))
    private var host: Host? = null
    private var resumed = false
    private val listening = WidgetListening { active ->
        if (active) host?.startListening() else host?.stopListening()
    }
    private var closed = false
    private val mounted = mutableSetOf<String>()
    private var pending: WidgetRequest? = null
    private var requestActivity: Activity = activity
    private var pinDialog: Dialog? = null

    private inner class Host : AppWidgetHost(activity, hostId) {
        fun forgetViews() = clearViews()
        override fun onCreateView(context: Context, widgetId: Int, info: AppWidgetProviderInfo): AppWidgetHostView =
            // Some vendor-provided layouts construct a Handler in the view
            // constructor. Keep those views on the main looper.
            object : AppWidgetHostView(context), dev.flutterlauncher.contract.WidgetFrameSource,
                dev.flutterlauncher.contract.WidgetActivity {
                override fun setWidgetActive(active: Boolean) = listening.setActive(widgetId, active)

                override var onWidgetFrame: (() -> Unit)? = null
                override fun dispatchDraw(canvas: android.graphics.Canvas) {
                    super.dispatchDraw(canvas)
                    onWidgetFrame?.invoke()
                }

                init {
                    if (info.provider.packageName != "com.android.notes") setExecutor(widgetWorker)
                }

                override fun getErrorView(): View = TextView(context).apply {
                    val label = info.loadLabel(context.packageManager)
                    text = context.getString(R.string.desktop_widget_unavailable, label)
                    gravity = android.view.Gravity.CENTER
                    setTextColor(0xff45606a.toInt())
                    setBackgroundColor(0xfff1f5f4.toInt())
                    setPadding(12, 8, 12, 8)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14f)
                }
            }
        override fun onProvidersChanged() = changes.changed(null)
        override fun onAppWidgetRemoved(id: Int) = changes.changed(null)
    }

    private fun host(): Host {
        host?.let { return it }
        val created = Host()
        host = created
        // Release IDs allocated before an interrupted placement transaction.
        val allocated = created.appWidgetIds.toMutableSet()
        db.rawQuery("SELECT widget FROM widget_layout WHERE host=?", arrayOf(hostId.toString())).use { rows ->
            while (rows.moveToNext()) allocated.remove(rows.getInt(0))
        }
        allocated.forEach(created::deleteAppWidgetId)
        for (item in placements.list()) {
            if (item.state.startsWith("binding") && pending?.widgetId != item.widgetId) placements.cancelBinding(item)
        }
        WidgetPlacements.drain(activity, db)
        return created
    }

    fun providers(): List<Map<String, Any>> {
        val result = mutableListOf<Map<String, Any>>()
        for (user in launcher.profiles) {
            if (users.isQuietModeEnabled(user) || !users.isUserUnlocked(user)) continue
            val available = try { manager.getInstalledProvidersForProfile(user) } catch (_: SecurityException) { continue }
            for (info in available) {
                if (info.widgetCategory and AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN == 0) continue
                if (Build.VERSION.SDK_INT >= 28 && info.widgetFeatures and AppWidgetProviderInfo.WIDGET_FEATURE_HIDE_FROM_PICKER != 0) continue
                result.add(describe(info).apply {
                    put("provider", info.provider.flattenToString())
                    put("user", users.getSerialNumberForUser(user))
                })
            }
        }
        val order = Collator.getInstance()
        return result.sortedWith { a, b -> order.compare(a["label"], b["label"]) }
    }

    private fun dp(pixels: Int) = maxOf(1, (pixels / activity.resources.displayMetrics.density).roundToInt())

    private fun describe(info: AppWidgetProviderInfo): MutableMap<String, Any> {
        val horizontal = info.resizeMode and AppWidgetProviderInfo.RESIZE_HORIZONTAL != 0
        val minimum = if (horizontal && info.minResizeWidth > 0) minOf(info.minWidth, info.minResizeWidth) else info.minWidth
        return linkedMapOf("label" to info.loadLabel(activity.packageManager).toString(), "minWidth" to dp(info.minWidth),
            "resizeHorizontal" to horizontal,
            "targetCellWidth" to if (Build.VERSION.SDK_INT >= 31) info.targetCellWidth else 0,
            "targetCellHeight" to if (Build.VERSION.SDK_INT >= 31) info.targetCellHeight else 0,
            "maxResizeWidth" to if (Build.VERSION.SDK_INT >= 31 && info.maxResizeWidth > 0) dp(info.maxResizeWidth) else 0,
            "minimumDisplayWidth" to dp(minimum), "minHeight" to dp(info.minHeight),
            "resizeVertical" to (info.resizeMode and AppWidgetProviderInfo.RESIZE_VERTICAL != 0), "minResizeHeight" to dp(info.minResizeHeight),
            "maxResizeHeight" to if (Build.VERSION.SDK_INT >= 31 && info.maxResizeHeight > 0) dp(info.maxResizeHeight) else 0,
            "configurable" to (info.configure != null))
    }

    private fun find(component: String, serial: Long): AppWidgetProviderInfo {
        val name = ComponentName.unflattenFromString(component)
        val user = users.getUserForSerialNumber(serial)
        if (name == null || user == null || user !in launcher.profiles || users.isQuietModeEnabled(user))
            throw HostError("unavailable", "小组件或对应的用户资料不可用")
        return manager.getInstalledProvidersForProfile(user).find {
            it.provider == name && it.widgetCategory and AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN != 0
        } ?: throw HostError("unavailable", "提供方已移除或暂不可用")
    }

    private fun bound(item: WidgetPlacements.Item): AppWidgetProviderInfo? {
        if (item.widgetId == 0) return null
        return manager.getAppWidgetInfo(item.widgetId)?.takeIf { it.provider.flattenToString() == item.provider && users.getSerialNumberForUser(it.profile) == item.user }
    }

    private fun describe(item: WidgetPlacements.Item): Map<String, Any> {
        val info = bound(item)
        val row = info?.let(::describe) ?: mutableMapOf()
        row.putAll(mapOf("handle" to item.key, "provider" to item.provider, "user" to item.user, "label" to item.label,
            "height" to item.height, "state" to if (info == null) "unbound" else item.state))
        return row
    }

    fun handle(call: MethodCall, result: Result) {
        fun handle() = requireNotNull(call.argument<String>("handle"))
        when (call.method) {
            "widgets.list" -> {
                var items = placements.list()
                // An empty layout needs no Binder call to draw its first frame.
                if (items.isNotEmpty() && host == null) {
                    host()
                    items = placements.list()
                }
                result.success(items.filterNot { it.state.startsWith("binding") }.map(::describe))
            }
            "widgets.bind" -> bind(call, result)
            "widgets.attachView" -> result.success(describe(placements.get(handle())))
            "widgets.configure" -> {
                available()
                val item = placements.get(handle())
                if (bound(item)?.configure == null) throw HostError("unavailable", "提供方没有可用的配置界面")
                pending = WidgetRequest(item.key, item.widgetId, false, CONFIGURE, result, null)
                launchConfiguration(item)
            }
            "widgets.release" -> {
                val item = placements.get(handle())
                if (pending?.key == item.key) throw HostError("busy", "正在配置此小组件")
                placements.remove(item.key)
                WidgetPlacements.drain(activity, db, hostId, host)
                changes.changed(null)
                result.success(null)
            }
            "widgets.move" -> {
                placements.move(handle(), requireNotNull(call.argument<Number>("position")).toLong())
                changes.changed(null)
                result.success(null)
            }
            "widgets.resize" -> {
                val item = placements.get(handle())
                val info = bound(item)
                if (info == null || info.resizeMode and AppWidgetProviderInfo.RESIZE_VERTICAL == 0)
                    throw HostError("unavailable", "提供方不支持调整高度")
                val height = requireNotNull(call.argument<Number>("height")).toLong()
                if (height < dp(info.minResizeHeight) || height > 2000 ||
                    (Build.VERSION.SDK_INT >= 31 && info.maxResizeHeight > 0 && height > dp(info.maxResizeHeight)))
                    throw HostError("invalid_argument", "高度超出小组件支持范围")
                placements.resize(item.key, height.toInt())
                changes.changed(null)
                result.success(describe(placements.get(item.key)))
            }
            else -> result.notImplemented()
        }
    }

    private fun available() {
        if (pending != null) throw HostError("busy", "系统小组件窗口已打开")
        if (!resumed) throw HostError("not_visible", "请返回桌面后重试")
    }

    private fun bind(call: MethodCall, result: Result) {
        available()
        val component = requireNotNull(call.argument<String>("provider"))
        val serial = requireNotNull(call.argument<Number>("user")).toLong()
        val info = find(component, serial)
        val key = call.argument<String>("handle")
        if (key != null) {
            val item = placements.get(key)
            if (component != item.provider || (item.user != -1L && serial != item.user)) throw HostError("invalid_argument", "绑定必须使用原提供方")
            if (bound(item) != null) throw HostError("already_bound", "小组件已经绑定")
            if (item.widgetId != 0) placements.cancelBinding(item)
        }
        startBinding(info, serial, key, result, null)
    }

    fun confirmPin(pin: PinItemRequest) {
        try {
            available()
            if (!allows("widgets.bind") || !allows("widgets.list") || !allows("widgets.attachView"))
                throw HostError("undeclared", "当前桌面壳未声明绑定和显示系统小组件的能力")
            requireValidPin(pin)
            val requested = pin.getAppWidgetProviderInfo(activity) ?: throw HostError("unavailable", "提供方已移除")
            val serial = users.getSerialNumberForUser(requested.profile)
            val info = find(requested.provider.flattenToString(), serial)
            pinDialog?.dismiss()
            val label = info.loadLabel(activity.packageManager).toString()
            val dialog = HostDialogs.message(activity, R.string.pin_widget, activity.getString(R.string.pin_prompt, label, placements.profileName()),
                R.string.ui_add_shortcut, {
                    try {
                        available()
                        requireValidPin(pin)
                        startBinding(info, serial, null, null, pin)
                    } catch (error: RuntimeException) { notifyUser(error.message) }
                }, R.string.ui_cancel, null)
            pinDialog = dialog
            dialog.setOnDismissListener { if (pinDialog === it) pinDialog = null }
        } catch (error: RuntimeException) { notifyUser(error.message) }
    }

    private fun requireValidPin(pin: PinItemRequest) {
        if (!HomeRole.held(activity) || !pin.isValid) throw HostError("unavailable", "小组件固定请求已失效")
    }

    private fun notifyUser(message: String?) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    private fun startBinding(info: AppWidgetProviderInfo, serial: Long, key: String?, result: Result?, pin: PinItemRequest?) {
        val host = host()
        val id = host.allocateAppWidgetId()
        val placement = try {
            placements.begin(key, info.provider.flattenToString(), serial, info.loadLabel(activity.packageManager).toString(), maxOf(60, dp(info.minHeight)), hostId, id)
        } catch (error: RuntimeException) {
            host.deleteAppWidgetId(id)
            throw error
        }
        pending = WidgetRequest(placement, id, true, BIND, result, pin)
        val options = Bundle().apply { putInt(AppWidgetManager.OPTION_APPWIDGET_HOST_CATEGORY, AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) }
        try {
            if (manager.bindAppWidgetIdIfAllowed(id, info.profile, info.provider, options)) afterBind()
            else requestActivity.startActivityForResult(Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, info.profile).putExtra(AppWidgetManager.EXTRA_APPWIDGET_OPTIONS, options), BIND)
        } catch (error: RuntimeException) { fail("unavailable", "无法绑定小组件：" + error.message) }
    }

    private fun afterBind() {
        val action = requireNotNull(pending)
        val item = placements.get(action.key)
        val info = bound(item)
        if (info == null) {
            fail("unavailable", "系统未绑定所选提供方")
            return
        }
        val optional = Build.VERSION.SDK_INT >= 31 &&
            info.widgetFeatures and AppWidgetProviderInfo.WIDGET_FEATURE_CONFIGURATION_OPTIONAL != 0 &&
            info.widgetFeatures and AppWidgetProviderInfo.WIDGET_FEATURE_RECONFIGURABLE != 0
        // A pin publisher configures its widget via the success callback.
        if (action.pin != null || info.configure == null || optional) complete() else launchConfiguration(item)
    }

    private fun launchConfiguration(item: WidgetPlacements.Item) {
        pending = requireNotNull(pending).configure(CONFIGURE)
        try { host().startAppWidgetConfigureActivityForResult(requestActivity, item.widgetId, 0, CONFIGURE, null) }
        catch (error: RuntimeException) { fail("unavailable", "无法打开提供方配置：" + error.message) }
    }

    fun interact(window: Activity, call: MethodCall, result: Result) {
        check(requestActivity === activity || requestActivity === window)
        requestActivity = window
        handle(call, result)
    }

    fun left(window: Activity) {
        if (requestActivity !== window) return
        requestActivity = activity
        window.finishActivity(BIND)
        window.finishActivity(CONFIGURE)
        if (pending != null) fail("cancelled", "小组件请求已结束")
    }

    fun result(request: Int, code: Int) {
        if (request != pending?.stage) return
        if (code != Activity.RESULT_OK) {
            fail("cancelled", "已取消系统小组件操作")
            return
        }
        try {
            if (request == BIND) afterBind() else complete()
        } catch (error: HostError) { fail(error.code, error.message) }
        catch (_: RuntimeException) { fail("unavailable", "小组件状态已变化") }
    }

    private fun complete() {
        val action = requireNotNull(pending)
        val item = placements.get(action.key)
        if (item.widgetId != action.widgetId || bound(item) == null) {
            fail("unavailable", "组件提供方或绑定已改变")
            return
        }
        action.pin?.let(::requireValidPin)
        if (action.initial) placements.finishBinding(action.key)
        val value = action.result?.let { describe(placements.get(action.key)) }
        if (action.pin != null) {
            val options = Bundle().apply { putInt(AppWidgetManager.EXTRA_APPWIDGET_ID, item.widgetId) }
            if (!action.pin.accept(options)) {
                fail("unavailable", "发布方已撤回固定请求")
                return
            }
        }
        pending = null
        changes.changed(null)
        action.result?.success(value)
    }

    private fun fail(code: String, message: String?) {
        val action = pending ?: return
        pending = null
        if (action.initial) {
            placements.cancelRequest(action.key, action.widgetId, action.pin != null)
            WidgetPlacements.drain(activity, db)
        }
        if (action.result != null) action.result.error(code, message, null) else notifyUser(message)
    }

    override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
        val key = args as? String ?: ""
        try {
            if (closed || !allows("widgets.attachView")) throw HostError("undeclared", "项目未声明 widgets.attachView")
            if (key in mounted) throw HostError("busy", "同一个小组件只能挂接一次")
            val item = placements.get(key)
            val info = bound(item)
            if (item.state != "ready" || info == null) throw HostError("unavailable", "请重新绑定此组件")
            val view = host().createView(context, item.widgetId, info)
            view.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
                if (r <= l || b <= t || r - l == oldR - oldL && b - t == oldB - oldT) return@addOnLayoutChangeListener
                val width = dp(r - l)
                val height = dp(b - t)
                if (Build.VERSION.SDK_INT >= 31) view.updateAppWidgetSize(Bundle(), listOf(SizeF(width.toFloat(), height.toFloat())))
                else view.updateAppWidgetSize(Bundle(), width, height, width, height)
            }
            mounted.add(key)
            listening.setActive(item.widgetId, true)
            return platform(view) {
                mounted.remove(key)
                listening.setActive(item.widgetId, false)
                if (mounted.isEmpty()) host?.forgetViews()
            }
        } catch (error: RuntimeException) {
            return platform(TextView(context).apply { text = error.message }) {}
        }
    }

    private fun platform(view: View, release: () -> Unit) = object : PlatformView {
        override fun getView() = view
        override fun dispose() = release()
    }

    fun resumed(value: Boolean) {
        resumed = value
        listening.setForeground(value && !closed)
    }

    fun saveRequest() = pending?.save(profile)

    fun restoreRequest(state: Bundle?, gateway: ShellGateway) {
        pending = WidgetRequest.restore(state, profile, placements, gateway)
    }

    fun close() {
        closed = true
        pinDialog?.dismiss()
        listening.setForeground(false)
        if (activity.isChangingConfigurations) pending = null
        val action = pending
        if (action != null) {
            if (action.initial) fail("cancelled", "小组件绑定已撤销")
            else {
                SystemEffects.windowClosed(action.result)
                pending = null
            }
        }
        host?.forgetViews()
    }
}
