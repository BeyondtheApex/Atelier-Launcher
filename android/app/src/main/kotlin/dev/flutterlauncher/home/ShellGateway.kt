package dev.flutterlauncher.home

import dev.flutterlauncher.contract.EngineMetrics

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract.Contacts
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel.Result
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** The engine supplies the identity. Project arguments cannot override it. */
internal class ShellGateway(
    private val activity: Activity, private val worker: Executor, private val project: String,
    private val profile: String, private val capabilities: ShellCapabilities, private val metrics: EngineMetrics,
    private val desktop: DesktopCalls
) {
    fun interface DesktopCalls { fun handle(call: MethodCall, result: Result) }

    companion object {
        private const val PICK = 7442
        private const val EXPORT = 7443

        @JvmStatic fun fail(result: Result, error: Exception) {
            val failure = HostError.from(error)
            result.error(failure.code, failure.message, failure.details)
        }
    }

    private var closed = false
    // Build work must not block the app catalog worker.
    private val workspaceWorker = Executors.newSingleThreadExecutor { Thread(it, "shell-workspace") }
    private val effects = SystemEffects(activity, project, profile) { !closed }
    private val projectCalls = ProjectManagementCalls(activity, project, workspaceWorker, ::run)
    private val operations = HostOperations.get(activity)
    private val store = AccessStore(activity)
    private val access = SystemAccess(activity, store)
    private val personal = PersonalData(activity.contentResolver)
    private val dartOwner = "desktop:" + UUID.randomUUID()
    private var picker: Result? = null
    private var exportResult: Result? = null
    private var exportDocument: ProjectDocument? = null

    fun handle(original: MethodCall, response: Result) {
        var result = response
        try {
            var name = if (original.method == "config.snapshot") "config.get" else original.method
            var request: String? = null
            var arguments = original.arguments
            if (original.method == "tools.invoke") {
                OperationSchema.arguments(operations.describe(name), arguments)
                request = original.argument("requestId")
                name = original.argument<String>("operation") ?: throw HostError("invalid_argument", "缺少操作名")
                if (name == "tools.invoke") throw HostError("invalid_argument", "工具不能递归分发")
                arguments = original.argument<Any?>("arguments")
            }
            val definition = operations.describe(name)
            val timed = metrics.time(name, response)
            result = timed
            if (definition["result"] == "stream") throw HostError("stream_required", "请使用对应的事件订阅")
            val effective = MethodCall(name, arguments)
            if (definition["audit"] == true) result = audited(name, result)
            if (definition["declaration"] == true && !capabilities.allows(name)) throw HostError("undeclared", "项目及其依赖未声明 $name")
            OperationSchema.arguments(definition, arguments)
            val permission = definition["permission"] as? String
            if (permission != null && !access.granted(permission)) throw HostError("permission_missing", "请在管理页授权，或调用 access.request")
            if (definition["systemEffect"] == true && (request != null || definition["audit"] == true)) {
                effects.submit(request, effective, checkedResult(definition, timed)) { next, receiver ->
                    if (permission != null && !access.granted(permission)) throw HostError("permission_missing", "系统授权已改变")
                    dispatch(next, receiver)
                }
            } else {
                if (request != null) throw HostError("invalid_argument", "此操作未声明系统操作请求身份")
                dispatch(effective, checkedResult(definition, result))
            }
        } catch (error: RuntimeException) {
            fail(result, error)
        }
    }

    private fun dispatch(call: MethodCall, result: Result) {
        val fields = call.arguments as? Map<*, *> ?: emptyMap<String, Any>()
        if (call.method.startsWith("iconSets.")) {
            run(workspaceWorker, result) { IconSets.invoke(activity, project, profile, call.method, fields) }
            return
        }
        if (call.method in ProjectTools.NAMES) {
            run(workspaceWorker, result) { ProjectTools.invoke(activity, project, ProjectOperation(call.method, fields), dartOwner) }
            return
        }
        if (projectCalls.handle(call, result)) return
        when (call.method) {
            "fonts.list" -> run(workspaceWorker, result) { FontLibrary(activity).list() }
            "fonts.read" -> run(workspaceWorker, result) { FontLibrary(activity).read(call.argument("id")) }
            "debug.connection", "debug.close" -> run(workspaceWorker, result) { PreviewProvider.invoke(activity, project, ProjectOperation(call.method, fields)) }
            "projects.export" -> {
                if (!activity.hasWindowFocus()) throw HostError("foreground_required", "请在前台导出项目")
                if (project == ProfileStore.BUILTIN) throw HostError("workspace_missing", "请先复制内置桌面源码")
                chooseExport(call, result)
            }
            "profiles.list", "profiles.create", "profiles.clone", "profiles.remove", "profiles.select" -> run(workspaceWorker, result) { ProfileCalls.invoke(activity, project, call) }
            "host.info" -> result.success(mapOf("hostApi" to HostOperations.VERSION, "androidApi" to Build.VERSION.SDK_INT,
                "abi" to Build.SUPPORTED_ABIS[0], "target" to ProjectRevision.TARGET))
            "tools.list" -> result.success(if (call.argument<Boolean>("delegatableOnly") == true) operations.delegated(capabilities) else operations.list(true))
            "host.capabilities" -> result.success(operations.list(false))
            "tools.describe", "host.describe" -> result.success(operations.describe(call.required("operation")))
            "access.declarations" -> result.success(capabilities.declarations())
            "access.status" -> result.success(access.status(call.required("operation"), capabilities))
            "access.request" -> access.request(call.required("operation"), capabilities, result::success) { SystemEffects.windowClosed(result) }
            "access.openSettings" -> {
                access.settings(call.required("operation"), capabilities)
                result.success(null)
            }
            "agent.openPanel" -> {
                AgentOverlay.open(activity, capabilities.declarations().keys)
                result.success(null)
            }
            "ai.openSettings" -> {
                activity.startActivity(Intent(activity, ModelSettingsActivity::class.java))
                result.success(null)
            }
            "agent.registerTool", "agent.unregisterTool" -> throw HostError("tool_offline", activity.getString(R.string.preview_runner_tools_only))
            "agent.start", "agent.send", "agent.events", "agent.cancel", "agent.history",
            "ai.profiles", "ai.capabilities", "ai.generate", "ai.stream", "ai.cancel", "ai.events" -> run(worker, result) { modelCall(call, fields) }
            "workspace.export", "logs.export" -> chooseExport(call, result)
            "access.history" -> run(worker, result) { store.history(project) }
            "calendar.listCalendars" -> run(worker, result) { personal.calendars(store.calendarNamespace(project)) }
            "calendar.readEvents" -> run(worker, result) { personal.events(call) }
            "contacts.search" -> run(worker, result) { personal.contacts(call) }
            "contacts.describeSelected" -> run(worker, result) { store.selectedInfo(project, call.required("reference")) }
            "contacts.pick" -> {
                if (picker != null) throw HostError("busy", "已有联系人选择窗口")
                try { activity.startActivityForResult(SelectedContacts.picker(), PICK) }
                catch (_: ActivityNotFoundException) { activity.startActivityForResult(Intent(Intent.ACTION_PICK, Contacts.CONTENT_URI), PICK) }
                picker = result
            }
            "contacts.openSelected" -> {
                val uri = Uri.parse(store.selected(project, call.required("reference")))
                activity.startActivity(Intent(Intent.ACTION_VIEW, SelectedContacts.viewUri(uri)))
                result.success(null)
            }
            else -> desktop.handle(call, result)
        }
    }

    private fun MethodCall.required(key: String) = argument<String>(key) ?: throw HostError("invalid_argument", "缺少字段 $key")

    private fun modelCall(call: MethodCall, fields: Map<*, *>): Any? {
        val json = JSONObject(fields).toString()
        if (json.length > 160000) throw HostError("too_large", "请求文本超过限制，请使用项目附件")
        val extras = Bundle().apply {
            putString("json", json)
            if (call.method.startsWith("agent.")) {
                putString("runtime", (activity as HomeActivity).agentScope().description(activity))
                putString("desktopProfile", profile)
                putStringArrayList("declarations", ArrayList(capabilities.declarations().keys))
            }
        }
        val reply = activity.contentResolver.call(ModelProvider.URI, call.method, project, extras) ?: throw HostError("unavailable", "模型服务不可用")
        if (reply.containsKey("error")) throw HostError(reply.getString("error") ?: "host_failure", reply.getString("message"))
        val value = JSONObject(reply.getString("json"))
        return HostOperations.value(if (call.method == "ai.profiles") value.getJSONArray("profiles") else value)
    }

    private fun chooseExport(call: MethodCall, result: Result) {
        if (exportResult != null) throw HostError("busy", "已有文件导出窗口")
        val build = call.argument<String>("build")
        if (build != null && UUID.fromString(build).toString() != build) throw HostError("invalid_argument", "构建 ID 无效")
        val document = ProjectDocument(project, call.method == "workspace.export" || call.method == "projects.export", build, call.argument("session"))
        activity.startActivityForResult(document.destination(), EXPORT)
        exportResult = result
        exportDocument = document
    }

    fun activityResult(request: Int, code: Int, data: Intent?) {
        if (projectCalls.activityResult(request, code, data)) return
        val uri = data?.data
        when (request) {
            EXPORT -> {
                val result = exportResult ?: return
                val document = requireNotNull(exportDocument)
                exportResult = null
                exportDocument = null
                if (code != Activity.RESULT_OK || uri == null) result.error("cancelled", "已取消导出", null)
                else run(workspaceWorker, result) {
                    document.write(activity, uri)
                    mapOf("uri" to uri.toString())
                }
            }
            PICK -> {
                val result = picker ?: return
                picker = null
                if (code != Activity.RESULT_OK || uri == null) result.error("cancelled", "已取消选择", null)
                else run(worker, result) {
                    val selection = SelectedContacts.consume(activity.contentResolver, uri, capabilities.allows("contacts.describeSelected"))
                    store.remember(project, selection.lookup().toString(), selection.name())
                }
            }
        }
    }

    fun permissionResult(request: Int, names: Array<out String>, grants: IntArray) {
        access.result(request, names, grants, capabilities)
    }

    private fun run(executor: Executor, result: Result, work: Callable<*>) {
        executor.execute {
            try {
                val value = work.call()
                activity.runOnUiThread { if (!closed || result is SystemEffects.Receipt) result.success(value) }
            } catch (error: Exception) {
                activity.runOnUiThread { if (!closed || result is SystemEffects.Receipt) fail(result, error) }
            }
        }
    }

    private fun checkedResult(definition: Map<String, Any?>, target: Result): Result {
        open class Checked : Result by target {
            override fun success(value: Any?) {
                try { OperationSchema.result(definition, value) } catch (error: HostError) { fail(target, error); return }
                target.success(value)
            }
        }
        return if (target is SystemEffects.Receipt) object : Checked(), SystemEffects.Receipt {
            override fun requestId() = target.requestId()
        } else Checked()
    }

    private fun audited(operation: String, target: Result): Result = object : SystemEffects.Receipt {
        override fun success(value: Any?) = effects.audit(operation, "ok") { target.success(value) }
        override fun error(code: String, message: String?, details: Any?) = effects.audit(operation, code) { target.error(code, message, details) }
        override fun notImplemented() = effects.audit(operation, "unsupported", target::notImplemented)
    }

    fun allowsStream(operation: String): Boolean {
        val allowed = capabilities.allows(operation)
        if (!allowed && operations.describe(operation)["audit"] == true) recordStreamAccess(operation, "undeclared")
        return allowed
    }

    fun restoreWindowResult(request: String?, operation: String) = effects.restore(request, operation)

    fun recordStreamAccess(operation: String, outcome: String) = effects.audit(operation, outcome, null)

    fun close() {
        closed = true
        access.close()
        SystemEffects.windowClosed(picker)
        SystemEffects.windowClosed(exportResult)
        picker = null
        exportResult = null
        exportDocument = null
        projectCalls.close()
        workspaceWorker.execute { RunnerDartClient.cancel(dartOwner) }
        workspaceWorker.shutdown()
        worker.execute(store::close)
    }
}
