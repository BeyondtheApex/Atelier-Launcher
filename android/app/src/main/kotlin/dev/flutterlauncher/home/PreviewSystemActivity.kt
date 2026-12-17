package dev.flutterlauncher.home

import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.ContactsContract
import io.flutter.plugin.common.MethodCall
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Each host preview slot has its own process. Its renderer receives one immutable user-interaction intent. */
internal class PreviewSystemRequests(private val owner: Activity, private val project: String, private val capabilities: ShellCapabilities,
                                    private val contacts: PreviewContacts,
                                    private val agent: PreviewAgent,
                                    private val storage: PreviewStorage,
                                    private val apps: PreviewApps,
                                    private val widgets: PreviewWidgets,
                                    private val haptics: PreviewHaptics,
                                    private val audit: (String, String, String) -> Unit) {
    private class Request(val id: String, val call: MethodCall, val scope: String, val valid: () -> Boolean,
                          val ticket: PendingIntent, val expires: Long, val export: ProjectDocument?) {
        var activity: PreviewSystemActivity? = null
        val cancel = android.os.CancellationSignal()
    }
    private var current: Request? = null

    @Synchronized fun begin(scope: String, call: MethodCall, export: ProjectDocument? = null, valid: () -> Boolean): Bundle {
        val old = current
        if (old != null && (old.activity != null || old.expires > SystemClock.elapsedRealtime()))
            throw HostError("busy", "已有系统请求待处理")
        cancel()
        val target = when (owner) {
            is SecondAotPreviewActivity -> SecondAotSystemActivity::class.java
            is AotPreviewActivity -> AotSystemActivity::class.java
            is SecondJitPreparationActivity -> SecondJitSystemActivity::class.java
            is JitPreparationActivity -> JitSystemActivity::class.java
            else -> error("Invalid preview owner")
        }
        val id = UUID.randomUUID().toString()
        val ticket = PendingIntent.getActivity(owner, 0, Intent(owner, target).setData(Uri.fromParts("preview-request", id, null)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        current = Request(id, call, scope, valid, ticket, SystemClock.elapsedRealtime() + 300000, export)
        issued = this
        return Bundle().apply { putParcelable("interaction", ticket) }
    }

    @Synchronized fun cancel() {
        val old = current ?: return
        current = null
        old.ticket.cancel()
        old.cancel.cancel()
        if (issued === this) issued = null
        old.activity?.let { activity -> Handler(Looper.getMainLooper()).post { activity.dismissRequest() } }
        audit(old.scope, old.call.method, "cancelled")
    }

    private fun request(activity: PreviewSystemActivity): Request {
        val req = current ?: throw HostError("preview_unavailable", "预览请求已结束")
        if (req.id != activity.intent.data?.schemeSpecificPart || !req.valid() ||
            (req.activity == null && SystemClock.elapsedRealtime() >= req.expires))
            throw HostError("preview_unavailable", "预览请求已失效")
        return req
    }

    @Synchronized fun execute(activity: PreviewSystemActivity) {
        val request = request(activity)
        check(request.activity == null || request.activity === activity)
        request.activity = activity
        val call = request.call
        request.export?.let { activity.selectDocument(it.destination()); return }
        if (call.method in PreviewStorage.profileOperations) {
            activity.reviewProfileOperation(project, call, { request(activity) === request }) { value -> complete(activity, value) }
            return
        }
        if (call.method in PreviewStorage.projectOperations) {
            activity.projectOperation(project, call, object : io.flutter.plugin.common.MethodChannel.Result {
                override fun success(result: Any?) { activity.deliver { complete(activity, result) } }
                override fun error(code: String, message: String?, details: Any?) = fail(activity, HostError(code, message.orEmpty()))
                override fun notImplemented() = fail(activity, HostError("unsupported", call.method))
            })
            return
        }
        when (call.method) {
            "widgets.bind", "widgets.configure" -> widgets.interact(activity, call, object : io.flutter.plugin.common.MethodChannel.Result {
                override fun success(result: Any?) { activity.deliver { complete(activity, result) } }
                override fun error(code: String, message: String?, details: Any?) = fail(activity, HostError(code, message.orEmpty()))
                override fun notImplemented() = fail(activity, HostError("unsupported", call.method))
            })
            "wallpaper.setLocal", "wallpaper.applyToSystem" ->
                activity.editWallpaper(storage.wallpaperIntent(activity, call.method == "wallpaper.setLocal"))
            "wallpaper.openSystemPicker" -> {
                try { activity.startActivity(Intent(Intent.ACTION_SET_WALLPAPER)) }
                catch (_: ActivityNotFoundException) { throw HostError("unsupported", activity.getString(R.string.ui_no_wallpaper_picker_available)) }
                complete(activity, null)
            }
            "haptics.feedback", "haptics.play", "haptics.playPredefined" -> activity.whenFocused {
                check(request(activity) === request)
                complete(activity, haptics.device(call, activity))
            }
            "home.requestRole" -> {
                val state = HomeRole.status(activity)
                if (state["held"] == true) complete(activity, state)
                else if (state["available"] == true) activity.chooseHome()
                else throw HostError("unavailable", "系统没有默认桌面选择入口")
            }
            "manager.open", "ai.openSettings" -> {
                val screen = if (call.method == "manager.open") ManagerActivity::class.java else ModelSettingsActivity::class.java
                activity.startActivity(Intent(activity, screen).putExtra(WallpaperFrame.ORIGIN, storage.wallpaperOrigin()))
                complete(activity, null)
            }
            "apps.launch", "apps.details", "shortcuts.launch", "shortcuts.openPlacement" -> complete(activity, apps.fromDevice(call))
            "apps.requestUninstall" -> activity.requestRemoval(apps.uninstallIntent(call))
            "agent.openPanel" -> activity.showAgent(agent.panelScope(activity, owner is AotPreviewActivity)) {
                synchronized(this) { complete(activity, null) }
            }
            "contacts.pick" -> activity.pick()
            "assets.import" -> activity.pickAsset(call)
            "contacts.openSelected" -> {
                val contact = contacts.selected(call.argument("reference"))
                activity.startActivity(Intent(Intent.ACTION_VIEW, SelectedContacts.viewUri(contact.lookup())))
                complete(activity, null)
            }
            "access.request" -> activity.access.request(requireNotNull(call.argument("operation")), capabilities,
                { state -> activity.deliver { complete(activity, state) } }, { activity.dismissRequest() })
            "access.openSettings" -> {
                activity.access.settings(requireNotNull(call.argument("operation")), capabilities)
                complete(activity, null)
            }
            else -> error("Unknown preview interaction")
        }
    }

    @Synchronized fun picked(activity: PreviewSystemActivity, uri: Uri) {
        val req = request(activity)
        req.export?.let { document ->
            kotlin.concurrent.thread(name = "preview-document-export") {
                try {
                    document.write(activity, uri, req.cancel)
                    activity.runOnUiThread {
                        activity.deliver { complete(activity, mapOf("uri" to "preview-export://receipt/${req.id}")) }
                    }
                } catch (failure: Exception) {
                    activity.runOnUiThread { if (!activity.isDestroyed) fail(activity, HostError.from(failure)) }
                }
            }
            return
        }
        if (req.call.method == "assets.import") {
            val scope = StorageCalls.instance(req.call)
            val assets = storage.assets()
            kotlin.concurrent.thread(name = "preview-asset-import") {
                try {
                    val metadata = assets.readSelection(uri, req.cancel).use { selected ->
                        synchronized(this) {
                            check(request(activity) === req)
                            storage.assets().attach(scope, selected)
                        }
                    }
                    activity.runOnUiThread { activity.deliver { complete(activity, metadata) } }
                } catch (failure: Exception) {
                    activity.runOnUiThread { if (!activity.isDestroyed) fail(activity, HostError.from(failure)) }
                }
            }
            return
        }
        check(req.call.method == "contacts.pick")
        val selected = SelectedContacts.consume(activity.contentResolver, uri, capabilities.allows("contacts.describeSelected"))
        complete(activity, contacts.remember(selected))
    }

    @Synchronized fun wallpaperResult(activity: PreviewSystemActivity, code: Int, data: Intent?) {
        check(request(activity).call.method in setOf("wallpaper.setLocal", "wallpaper.applyToSystem"))
        val extras = data?.extras
        if (code == Activity.RESULT_OK && extras != null) complete(activity, WallpaperActivity.resultValues(extras))
        else fail(activity, HostError(data?.getStringExtra("error") ?: "cancelled",
            data?.getStringExtra("message") ?: activity.getString(R.string.ui_wallpaper_operation_cancelled)))
    }

    @Synchronized fun roleResult(activity: PreviewSystemActivity) {
        check(request(activity).call.method == "home.requestRole")
        complete(activity, HomeRole.status(activity))
    }

    @Synchronized fun removed(activity: PreviewSystemActivity, result: Int, data: Intent?) {
        check(request(activity).call.method == "apps.requestUninstall")
        val failure = uninstallFailure(activity, result, data)
        if (failure == null) complete(activity, null) else fail(activity, failure)
    }

    @Synchronized fun permission(activity: PreviewSystemActivity, code: Int, names: Array<out String>, grants: IntArray) {
        check(request(activity).call.method == "access.request")
        activity.access.result(code, names, grants, capabilities)
    }

    private fun complete(activity: PreviewSystemActivity, value: Any?) {
        val req = request(activity)
        OperationSchema.result(HostOperations.get(owner).describe(req.call.method), value)
        activity.setResult(Activity.RESULT_OK, Intent().putExtra("value", JSONArray().put(JSONObject.wrap(value)).toString()))
        finish(req, "ok")
        activity.finish()
    }

    @Synchronized fun fail(activity: PreviewSystemActivity, error: HostError) {
        val req = current
        if (req?.activity === activity) finish(req, error.code)
        activity.setResult(Activity.RESULT_OK, Intent().putExtra("error", error.code).putExtra("message", error.message))
        activity.finish()
    }

    private fun finish(req: Request, outcome: String) {
        current = null
        req.cancel.cancel()
        if (issued === this) issued = null
        audit(req.scope, req.call.method, outcome)
    }

    @Synchronized fun left(activity: PreviewSystemActivity) {
        current?.takeIf { it.activity === activity }?.let { finish(it, "cancelled") }
        widgets.left(activity)
    }

    @Synchronized fun widgetResult(activity: PreviewSystemActivity, code: Int, result: Int) {
        val req = request(activity)
        if (req.call.method in setOf("widgets.bind", "widgets.configure")) widgets.activityResult(code, result)
    }

    companion object {
        @Volatile var issued: PreviewSystemRequests? = null
            private set
    }
}

open class PreviewSystemActivity : Activity() {
    private var projects: ProjectManagementCalls? = null
    private var onFocus: (() -> Unit)? = null
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var panel: AgentPanel? = null
    private var requests: PreviewSystemRequests? = null
    private lateinit var store: AccessStore
    internal lateinit var access: SystemAccess
        private set

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        store = AccessStore(this)
        access = SystemAccess(this, store)
        requests = PreviewSystemRequests.issued
        val request = requests
        if (request == null || state != null) { dismissRequest(); return }
        deliver { request.execute(this) }
    }

    internal fun deliver(action: () -> Unit) {
        try { action() } catch (failure: Exception) {
            requests?.fail(this, HostError.from(failure)) ?: finish()
        }
    }

    internal fun reviewProfileOperation(project: String, call: MethodCall, valid: () -> Boolean, done: (Any?) -> Unit) {
        val args = call.arguments as? Map<*, *> ?: emptyMap<String, Any>()
        val description = HostOperations.get(this).describe(call.method)["description"]
        val text = listOfNotNull(description?.toString(), project, args["name"], args["profile"], args["mode"], args["id"])
            .joinToString("\n")
        whenFocused {
            HostDialogs.message(this, R.string.preview_project_change, text, android.R.string.ok, {
                deliver {
                    check(valid())
                    worker.execute {
                        try {
                            val value = if (call.method.startsWith("profiles.")) ProfileCalls.invoke(this, project, call)
                            else ProjectTools.invoke(this, project, ProjectOperation(call.method, args), null)
                            runOnUiThread { if (!isDestroyed && !isFinishing) deliver { done(value) } }
                        } catch (error: Exception) {
                            runOnUiThread { if (!isDestroyed && !isFinishing) requests?.fail(this, HostError.from(error)) }
                        }
                    }
                }
            }, android.R.string.cancel, ::dismissRequest).setOnCancelListener { dismissRequest() }
        }
    }

    internal fun projectOperation(project: String, call: MethodCall, result: io.flutter.plugin.common.MethodChannel.Result) {
        val calls = ProjectManagementCalls(this, project, worker) { executor, reply, job ->
            executor.execute {
                try {
                    val value = job.call()
                    runOnUiThread { if (!isFinishing && !isDestroyed) reply.success(value) }
                } catch (error: Exception) {
                    runOnUiThread { if (!isFinishing && !isDestroyed) ShellGateway.fail(reply, error) }
                }
            }
        }
        projects = calls
        val launch = { deliver { check(calls.handle(call, result)) } }
        whenFocused(launch)
    }

    internal fun whenFocused(action: () -> Unit) {
        val run = { deliver(action) }
        if (hasWindowFocus()) run() else onFocus = run
    }

    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (focused) onFocus?.let { onFocus = null; it() }
    }

    internal fun showAgent(scope: AgentOverlay.Scope, done: () -> Unit) {
        val chat = AgentPanel(this, scope)
        panel = chat
        val actions = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        actions.addView(android.widget.Button(this).apply {
            setText(R.string.studio_agent)
            setOnClickListener { chat.open() }
        })
        actions.addView(android.widget.Button(this).apply {
            setText(android.R.string.ok)
            setOnClickListener { deliver(done) }
        })
        setContentView(actions)
        chat.open()
    }

    internal fun pick() {
        try { startActivityForResult(SelectedContacts.picker(), PICK) }
        catch (_: ActivityNotFoundException) {
            startActivityForResult(Intent(Intent.ACTION_PICK, ContactsContract.Contacts.CONTENT_URI), PICK)
        }
    }

    internal fun pickAsset(call: MethodCall) = startActivityForResult(AssetCalls.picker(call), PICK)
    internal fun editWallpaper(intent: Intent) = startActivityForResult(intent, WALLPAPER)
    internal fun selectDocument(intent: Intent) = startActivityForResult(intent, PICK)
    internal fun requestRemoval(intent: Intent) = startActivityForResult(intent, REMOVE)
    internal fun chooseHome() = HomeRole.choose(this, HOME_ROLE)

    internal fun dismissRequest() {
        onFocus = null
        projects?.cancelWindows()
        finishActivity(PICK)
        finishActivity(REMOVE)
        finishActivity(HOME_ROLE)
        finishActivity(WALLPAPER)
        requests?.fail(this, HostError("cancelled", "系统请求已取消")) ?: finish()
    }

    @Deprecated("Android picker result")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (AgentImagePicker.result(this, code, result, data)) return
        if (projects?.activityResult(code, result, data) == true) return
        if (code == REMOVE) { deliver { requests?.removed(this, result, data) }; return }
        if (code == WALLPAPER) { deliver { requests?.wallpaperResult(this, result, data) }; return }
        if (code == HOME_ROLE) { deliver { requests?.roleResult(this) }; return }
        if (code != PICK) { deliver { requests?.widgetResult(this, code, result) }; return }
        val uri = data?.data
        if (result != RESULT_OK || uri == null) dismissRequest()
        else deliver { requests?.picked(this, uri) }
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        deliver { requests?.permission(this, code, names, grants) }
    }

    override fun onDestroy() {
        onFocus = null
        projects?.close()
        worker.shutdownNow()
        requests?.left(this)
        panel?.close()
        panel = null
        AgentImagePicker.release(this)
        access.close()
        store.close()
        super.onDestroy()
    }

    private companion object {
        const val PICK = 1
        const val REMOVE = 2
        const val HOME_ROLE = 3
        const val WALLPAPER = 4
    }
}
class JitSystemActivity : PreviewSystemActivity()
class SecondJitSystemActivity : PreviewSystemActivity()
class AotSystemActivity : PreviewSystemActivity()
class SecondAotSystemActivity : PreviewSystemActivity()
