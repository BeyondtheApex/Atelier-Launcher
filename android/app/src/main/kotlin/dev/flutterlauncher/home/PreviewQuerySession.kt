package dev.flutterlauncher.home

import android.content.Context
import android.os.Binder
import dev.flutterlauncher.contract.packedPayload
import dev.flutterlauncher.contract.unpack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.RemoteException
import android.app.Activity
import android.content.pm.PackageManager
import dev.flutterlauncher.contract.CatalogPayload
import dev.flutterlauncher.contract.CatalogQuery
import dev.flutterlauncher.contract.CalendarFilter
import dev.flutterlauncher.contract.ICalendarNotice
import dev.flutterlauncher.contract.IPreviewQueries
import dev.flutterlauncher.contract.IRendererTool
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.RunnerPeer
import io.flutter.plugin.common.StandardMethodCodec
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.EventChannel
import org.json.JSONArray
import org.json.JSONObject

internal class PreviewQuerySession(
    val owner: Activity,
    private val project: String,
    val session: String,
    private val capabilities: ShellCapabilities,
    private val runnerUid: Int,
    private val active: () -> Boolean
) : IPreviewQueries.Stub() {
    private val context = owner.applicationContext
    val previewAgent = PreviewAgent(context, project, capabilities, session)
    private val automation = AutomationBinding(context, project, session,
        if (owner is AotPreviewActivity) "aot" else "jit", owner.intent.getStringExtra(PreviewLayers.ROLE) ?: "launcher")
    private val commandOwner = "preview:$session"
    private val storage = PreviewStorage(context, session, project, owner.intent.getStringExtra("draft"), owner.intent.getStringExtra("previewSlot"))
    private val apps = PreviewApps(context, session, project, owner.intent.getStringExtra("draft"), owner.intent.getStringExtra("previewSlot"))
    private val contacts = PreviewContacts(session)
    private val haptics = PreviewHaptics(owner, session)
    private val widgets = PreviewWidgets(owner, project, session, capabilities)
    private val main = Handler(Looper.getMainLooper())
    private val calendar = PreviewCalendar(session, Runnable { releaseWatch(true) })
    private val changes = CalendarChanges(context, calendar) {
        AccessJournal.record(context, project, calendar.scope, "calendar.watch", it, null)
    }
    private var watch: Watch? = null
    @Volatile private var closed = false

    private val sensors = PreviewSensors(context, session, project, capabilities, ::requireRunner) { !closed && active() }

    override fun connectSensors(protocol: Int, owner: IBinder): dev.flutterlauncher.contract.IPreviewSensors {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION)
        return sensors.connect(owner)
    }

    override fun subscriptionMetrics(protocol: Int): Bundle {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION)
        val task = java.util.concurrent.FutureTask {
            Bundle().apply {
                when {
                    closed || !active() -> putString("error", "preview_unavailable")
                    !capabilities.allows("metrics.subscriptions") -> putString("error", "undeclared")
                    else -> {
                        putInt("sensorHandles", sensors.handleCount())
                        putInt("hardwareSensors", sensors.hardwareCount())
                        putBoolean("calendarObserver", changes.observing())
                    }
                }
            }
        }
        main.post(task)
        return task.get()
    }

    private val gestures = PreviewSystemRequests(owner, project, capabilities, contacts, previewAgent, storage, apps, widgets, haptics, ::recordSystemResult)

    private fun recordSystemResult(scope: String, method: String, outcome: String) {
        AccessJournal.record(context, project, scope, method, outcome, null)
    }

    @Synchronized fun close() {
        closed = true
        storage.close()
        apps.close()
        sensors.close()
        haptics.close()
        RunnerDartClient.cancel(commandOwner)
        automation.close()
        previewAgent.close()
        gestures.cancel()
        if (Looper.myLooper() == Looper.getMainLooper()) widgets.invalidate() else main.post { widgets.invalidate() }
        releaseWatch(true)
    }

    private fun requireRunner() {
        if (Binder.getCallingUid() != runnerUid || RunnerPeer.uid(context, RunnerPeer.RUNNER) != runnerUid)
            throw SecurityException("Unexpected caller")
    }

    private inner class Watch(val remote: ICalendarNotice) : IBinder.DeathRecipient, EventChannel.EventSink {
        override fun binderDied() { main.post { if (watch === this) releaseWatch(false) } }
        override fun success(value: Any?) {
            try { remote.changed() } catch (_: RemoteException) { binderDied() }
        }
        override fun error(code: String, message: String?, details: Any?) {
            try { remote.failed(code) } catch (_: RemoteException) { binderDied() }
        }
        override fun endOfStream() { runCatching { remote.ended() } }
    }

    // The Activity, source selector and observer all release the subscription on the main thread.
    private fun releaseWatch(notify: Boolean) {
        val old = watch ?: return
        watch = null
        changes.onCancel(null)
        runCatching { old.remote.asBinder().unlinkToDeath(old, 0) }
        if (notify) old.endOfStream()
    }

    override fun watchCalendar(protocol: Int, notice: ICalendarNotice) {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION)
        main.post {
            if (closed || !active() || !capabilities.allows("calendar.watch")) {
                runCatching { notice.failed(if (closed || !active()) "preview_unavailable" else "undeclared"); notice.ended() }
                return@post
            }
            releaseWatch(true)
            val lease = Watch(notice)
            try { notice.asBinder().linkToDeath(lease, 0) } catch (_: RemoteException) { return@post }
            watch = lease
            changes.setResumed(true)
            changes.onListen(null, lease)
        }
    }

    override fun stopCalendar(protocol: Int, notice: ICalendarNotice) {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION)
        main.post { if (watch?.remote?.asBinder() == notice.asBinder()) releaseWatch(false) }
    }

    override fun searchContacts(protocol: Int, query: String?, fields: Array<out String>?, limit: Long) =
        rows(protocol, contacts, MethodCall("contacts.search", mapOf("query" to query, "fields" to fields?.toList(), "limit" to limit)))

    override fun bindTool(protocol: Int, register: Boolean, descriptor: String, peer: IRendererTool) = agentReply(protocol) {
        if (register && descriptor == "@automation") automation.attach(peer.asBinder(), runnerUid)
        else previewAgent.bindTool(register, descriptor, peer.asBinder(), runnerUid)
    }

    override fun dartCommand(protocol: Int, operation: String, arguments: String) = agentReply(protocol) {
        require(operation in setOf("dart.capture", "dart.media", "dart.reload", "dart.list", "dart.start", "dart.read", "dart.input", "dart.cancel") && arguments.length <= 160000)
        if (!capabilities.allows(operation)) throw HostError("undeclared", "项目未声明 $operation")
        val fields = jsonValue(JSONObject(arguments)) as Map<*, *>
        val spec = HostOperations.get(context).describe(operation)
        OperationSchema.arguments(spec, fields)
        val value = RunnerDartClient.invoke(context, project, commandOwner, ProjectOperation(operation, fields))
        OperationSchema.result(spec, value)
    }

    @Synchronized override fun catalog(protocol: Int, query: Int, arguments: String): CatalogPayload {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION && arguments.length <= 160000)
        val route = requireNotNull(CatalogQuery.byWire[query])
        val auditScope = if (route.workspace) commandOwner else apps.scope
        val identity = Binder.clearCallingIdentity()
        val codec = StandardMethodCodec.INSTANCE
        var frame: java.io.File? = null
        val buffer = try {
            if (closed || !active()) throw HostError("preview_unavailable", "预览会话已结束")
            val operations = HostOperations.get(context)
            val definition = operations.describe(route.method)
            if (definition["declaration"] == true && !capabilities.allows(route.method))
                throw HostError("undeclared", "项目未声明 " + route.method)
            val args = jsonValue(JSONObject(arguments)) as Map<*, *>
            OperationSchema.arguments(definition, args)
            val call = MethodCall(route.method, args)
            val value = when (route) {
                CatalogQuery.HOST_INFO -> mapOf("hostApi" to HostOperations.VERSION, "androidApi" to android.os.Build.VERSION.SDK_INT,
                    "abi" to android.os.Build.SUPPORTED_ABIS.first(), "target" to ProjectRevision.TARGET)
                CatalogQuery.CAPABILITIES -> operations.list(false)
                CatalogQuery.TOOLS -> if (args["delegatableOnly"] == true) operations.delegated(capabilities) else operations.list(true)
                CatalogQuery.TOOL_DESCRIBE, CatalogQuery.HOST_DESCRIBE -> operations.describe(args["operation"] as String)
                CatalogQuery.DECLARATIONS -> capabilities.declarations()
                CatalogQuery.ACCESS_HISTORY -> AccessStore(context).use { it.history(project, session) }
                CatalogQuery.PREVIEW_CURRENT, CatalogQuery.PREVIEW_FRAMES, CatalogQuery.PREVIEW_RELOAD,
                CatalogQuery.PREVIEW_CAPTURE, CatalogQuery.DEBUG_CONNECTION, CatalogQuery.DEBUG_CLOSE -> {
                    if (owner !is JitPreparationActivity) throw HostError("preview_unavailable", "此操作需要 JIT 预览")
                    if (args["session"] != null && args["session"] != session)
                        throw HostError("invalid_scope", "只能操作当前预览会话")
                    val request = ProjectOperation(route.method, args + ("session" to session))
                    val reply = PreviewProvider.invokeSlot(context, project, request, owner is SecondJitPreparationActivity)
                    if (route == CatalogQuery.PREVIEW_CAPTURE && reply is Map<*, *>) {
                        val name = reply["capture"] as String
                        val file = java.io.File(PreviewCapture.directory(context, project), name)
                        require(file.name == name && file.absolutePath == reply["file"])
                        frame = file
                        reply + ("file" to name)
                    } else reply
                }
                CatalogQuery.DIAGNOSTICS -> {
                    if (args["session"] != null && args["session"] != session)
                        throw HostError("invalid_scope", "诊断属于当前预览会话")
                    PreviewDiagnostics(context).use { diagnostics ->
                        diagnostics.read(project, session, (args["after"] as? Number)?.toLong() ?: 0,
                            (args["limit"] as? Number)?.toLong() ?: 40)
                    }
                }
                else -> when {
                    route.workspace -> ProjectTools.invoke(context, project, ProjectOperation(route.method, args), commandOwner)
                    apps.simulated -> apps.invoke(call, capabilities, operations)
                    else -> apps.fromDevice(call)
                }
            }
            val encoded = codec.encodeSuccessEnvelope(OperationSchema.result(definition, value))
            if (encoded.position() > CatalogQuery.MAX_BYTES) throw HostError("too_large", "应用目录响应过大")
            AccessJournal.record(context, project, auditScope, route.method, "ok", null)
            encoded.flip()
            return packedPayload(context.cacheDir, encoded).also { payload ->
                payload.capture = frame?.let {
                    android.os.ParcelFileDescriptor.open(it, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                }
            }
        } catch (error: Exception) {
            val failure = HostError.from(error)
            if (!closed) AccessJournal.record(context, project, auditScope, route.method, failure.code, null)
            codec.encodeErrorEnvelope(failure.code, failure.message, null)
        } finally { Binder.restoreCallingIdentity(identity) }
        buffer.flip()
        return packedPayload(context.cacheDir, buffer)
    }

    @Synchronized override fun storagePayload(protocol: Int, operation: String, arguments: CatalogPayload): CatalogPayload {
        val codec = StandardMethodCodec.INSTANCE
        val buffer = try {
            requireRunner()
            require(protocol == IRunner.PROTOCOL_VERSION && operation in PreviewStorage.binaryOperations && arguments.capture == null)
            val identity = Binder.clearCallingIdentity()
            try {
                if (closed || !active()) throw HostError("preview_unavailable", "预览会话已结束")
                var outcome = "ok"
                try {
                    if (!capabilities.allows(operation)) throw HostError("undeclared", "项目未声明 $operation")
                    val operations = HostOperations.get(context)
                    val spec = operations.describe(operation)
                    val fields = PreviewSqlCodec().decodeMessage(arguments.unpack()) as? Map<*, *> ?: throw IllegalArgumentException()
                    OperationSchema.arguments(spec, fields)
                    val call = MethodCall(operation, fields)
                    val value = if (storage.simulated) storage.invoke(call, capabilities, operations) else storage.fromDraft(call)
                    codec.encodeSuccessEnvelope(OperationSchema.result(spec, value))
                } catch (error: Exception) {
                    val failure = HostError.from(error)
                    outcome = failure.code
                    codec.encodeErrorEnvelope(failure.code, failure.message, null)
                } finally { AccessJournal.record(context, project, storage.scope, operation, outcome, null) }
            } finally { Binder.restoreCallingIdentity(identity) }
        } finally {
            arguments.file?.close()
            arguments.capture?.close()
        }
        buffer.flip()
        return packedPayload(context.cacheDir, buffer, dev.flutterlauncher.contract.storageReplyLimit(operation))
    }

    override fun observeApps(protocol: Int, operation: String, listen: Boolean, notice: ICalendarNotice) {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION && operation in setOf("apps.watch", "shortcuts.watch"))
        main.post {
            synchronized(this) {
                if (closed || !active() || !capabilities.allows(operation)) {
                    runCatching { notice.failed(if (closed || !active()) "preview_unavailable" else "undeclared"); notice.ended() }
                } else apps.observe(operation, notice, listen)
            }
        }
    }

    override fun storage(protocol: Int, operation: String, arguments: String) = agentReply(protocol) {
        require((operation in PreviewStorage.projectOperations || operation in PreviewStorage.profileOperations || operation in setOf("storage.usage", "storage.clearCache", "wallpaper.setLocal", "wallpaper.applyToSystem", "wallpaper.openSystemPicker", "storage.read", "storage.writeBatch", "storage.delete", "storage.watch",
            "config.set", "config.get", "config.watch", "assets.import", "wallpaper.get", "wallpaper.watch",
            "wallpaper.colors", "wallpaper.setMode", "projects.export", "workspace.export", "logs.export")) && arguments.length <= 160000)
        var outcome: String? = "ok"
        try {
            if (!capabilities.allows(operation)) throw HostError("undeclared", "项目未声明 $operation")
            val fields = jsonValue(JSONObject(arguments)) as Map<*, *>
            val definition = HostOperations.get(context).describe(operation)
            OperationSchema.arguments(definition, fields)
            val call = MethodCall(operation, fields)
            if (operation in PreviewStorage.profileOperations && !storage.simulated) {
                when (operation) {
                    "profiles.list", "profiles.select" -> return@agentReply ProfileCalls.invoke(context, project, call)
                    "backups.list" -> return@agentReply ProjectBackups(context).list(project)
                }
                val scope = storage.scope
                val ticket = gestures.begin(scope, call) { !closed && active() && storage.scope == scope }
                outcome = null
                return@agentReply ticket
            }
            if (operation in PreviewStorage.projectOperations && !storage.simulated) {
                if (call.argument<Boolean>("choose") != true) {
                    when (operation) {
                        "projects.list" -> return@agentReply listOf(ProjectMetadata.summary(context, project))
                        "projects.describe" -> return@agentReply ProjectMetadata.describe(context, project)
                    }
                }
                val scope = storage.scope
                val ticket = gestures.begin(scope, call) { !closed && active() && storage.scope == scope }
                outcome = null
                return@agentReply ticket
            }
            val wallpaperWindow = operation == "wallpaper.openSystemPicker" || operation == "wallpaper.applyToSystem" ||
                (operation == "wallpaper.setLocal" && fields.isEmpty())
            if (wallpaperWindow && !storage.simulated) {
                val scope = storage.scope
                val ticket = gestures.begin(scope, call) { !closed && active() && storage.scope == scope }
                outcome = null
                return@agentReply ticket
            }
            if (operation in PreviewStorage.exports) {
                val selectedSession = call.argument<String>("session")
                if (selectedSession != null && selectedSession != session)
                    throw HostError("invalid_scope", "只能导出本次预览的诊断")
                val build = call.argument<String>("build")
                if (build != null && java.util.UUID.fromString(build).toString() != build)
                    throw HostError("invalid_argument", "构建 ID 无效")
                val document = ProjectDocument(project, operation != "logs.export", build,
                    if (build == null && operation == "logs.export") session else selectedSession)
                document.destination() // Validate mutually exclusive selectors for both data sources.
                if (!storage.simulated) {
                    val ticket = gestures.begin(storage.scope, call, document) { !closed && active() && !storage.simulated }
                    outcome = null
                    return@agentReply ticket
                }
            }
            if (operation == "assets.import" && !storage.simulated) {
                StorageCalls.instance(call)
                AssetCalls.picker(call)
                val ticket = gestures.begin(storage.scope, call) { !closed && active() && !storage.simulated }
                outcome = null // The picker journals its eventual result.
                return@agentReply ticket
            }
            val value = if (storage.simulated) storage.invoke(call, capabilities, HostOperations.get(context)) else storage.fromDraft(call)
            if (definition["result"] == "stream") value else OperationSchema.result(definition, value)
        } catch (failure: Exception) {
            outcome = HostError.from(failure).code
            throw failure
        } finally { outcome?.let { AccessJournal.record(context, project, storage.scope, operation, it, null) } }
    }

    @Synchronized override fun observeStorage(protocol: Int, operation: String, listen: Boolean, notice: ICalendarNotice) {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION && (operation in PreviewStorage.watches || operation == "widgets.watch"))
        if (closed || !active() || !capabilities.allows(operation)) {
            notice.failed(if (closed || !active()) "preview_unavailable" else "undeclared")
            notice.ended()
            return
        }
        if (operation == "widgets.watch") main.post {
            if (!closed && active()) try { widgets.observe(listen, notice) }
            catch (failure: Exception) { runCatching { notice.failed(HostError.from(failure).code); notice.ended() } }
        } else storage.observe(operation, listen, notice)
    }

    private fun widgetReply(protocol: Int, work: () -> Any?): Bundle {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION)
        val task = java.util.concurrent.FutureTask {
            try {
                if (closed || !active()) throw HostError("preview_unavailable", "预览会话已结束")
                val value = work()
                if (value is Bundle) value else Bundle().apply {
                    val json = JSONArray().put(JSONObject.wrap(value)).toString()
                    if (json.length > 160000) throw HostError("too_large", "小组件响应过大")
                    putString("value", json)
                }
            } catch (failure: Exception) {
                val error = HostError.from(failure)
                Bundle().apply { putString("error", error.code); putString("message", error.message) }
            }
        }
        main.post(task)
        return task.get()
    }

    override fun widget(protocol: Int, operation: String, arguments: String) = widgetReply(protocol) {
        require(operation in setOf("widgets.list", "widgets.providers", "widgets.attachView", "widgets.bind",
            "widgets.configure", "widgets.move", "widgets.resize", "widgets.release") && arguments.length <= 8192)
        val scope = widgets.scope
        try {
            if (!capabilities.allows(operation)) throw HostError("undeclared", "项目未声明 $operation")
            val fields = jsonValue(JSONObject(arguments)) as Map<*, *>
            val definition = HostOperations.get(context).describe(operation)
            OperationSchema.arguments(definition, fields)
            val call = MethodCall(operation, fields)
            if (!widgets.simulated && (operation == "widgets.bind" || operation == "widgets.configure")) {
                gestures.begin(scope, call) { !closed && active() && widgets.scope == scope }
            } else OperationSchema.result(definition, widgets.local(call)).also { recordSystemResult(scope, operation, "ok") }
        } catch (failure: Exception) {
            recordSystemResult(scope, operation, HostError.from(failure).code)
            throw failure
        }
    }

    override fun mountWidget(protocol: Int, handle: String, width: Int, height: Int, surface: android.view.Surface): Bundle =
        try { widgetReply(protocol) { widgets.mount(handle, width, height, surface) } } finally { surface.release() }

    override fun releaseWidgetSurface(protocol: Int, mount: String) {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION)
        main.post { widgets.release(mount) }
    }

    override fun widgetTouch(protocol: Int, mount: String, action: Int, x: Float, y: Float) {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION)
        main.post { if (!closed && active()) widgets.touch(mount, action, x, y) }
    }

    override fun agent(protocol: Int, operation: Int, arguments: String) = agentReply(protocol) {
        if (operation == IPreviewQueries.AGENT_OPEN_PANEL) {
            require(arguments.length <= 64 && JSONObject(arguments).length() == 0)
            if (!capabilities.allows("agent.openPanel")) throw HostError("undeclared", "项目未声明 agent.openPanel")
            gestures.begin("preview.agent", MethodCall("agent.openPanel", null)) { !closed && active() }
        } else previewAgent.invoke(operation, arguments)
    }

    @Synchronized private fun agentReply(protocol: Int, action: () -> Any?): Bundle {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION)
        val reply = Bundle()
        val identity = Binder.clearCallingIdentity()
        try {
            if (closed || !active()) throw HostError("preview_unavailable", "预览会话已结束")
            val value = action()
            if (value is Bundle) return value
            val body = JSONArray().put(JSONObject.wrap(value)).toString()
            if (body.length > 160000) throw HostError("too_large", "Agent 响应过大")
            reply.putString("value", body)
        } catch (error: Exception) {
            val failure = HostError.from(error)
            reply.putString("error", failure.code)
            reply.putString("message", failure.message)
        } finally { Binder.restoreCallingIdentity(identity) }
        return reply
    }

    override fun pauseHaptics(protocol: Int) {
        requireRunner()
        require(protocol == IRunner.PROTOCOL_VERSION)
        val identity = Binder.clearCallingIdentity()
        try { haptics.pause() } finally { Binder.restoreCallingIdentity(identity) }
    }

    override fun hapticAction(protocol: Int, operation: String, arguments: String) = agentReply(protocol) {
        require(operation in setOf("haptics.capabilities", "haptics.feedback", "haptics.play", "haptics.playPredefined", "haptics.cancel"))
        require(arguments.length <= 16384)
        val scope = haptics.scope
        try {
            val api = HostOperations.get(context)
            val definition = api.describe(operation)
            if (definition["declaration"] == true && !capabilities.allows(operation)) throw HostError("undeclared", operation)
            val fields = jsonValue(JSONObject(arguments)) as Map<*, *>
            OperationSchema.arguments(definition, fields)
            val call = MethodCall(operation, fields)
            if (!haptics.simulated && operation !in setOf("haptics.capabilities", "haptics.cancel")) {
                gestures.begin(scope, call) { !closed && active() && haptics.scope == scope }
            } else {
                val value = if (haptics.simulated) haptics.invoke(call, capabilities, api) else haptics.device(call, owner)
                OperationSchema.result(definition, value).also { recordSystemResult(scope, operation, "ok") }
            }
        } catch (failure: Exception) {
            recordSystemResult(scope, operation, HostError.from(failure).code)
            throw failure
        }
    }

    override fun appAction(protocol: Int, operation: String, arguments: String) = agentReply(protocol) {
        require(operation in setOf("apps.launch", "apps.details", "apps.requestUninstall", "shortcuts.launch", "shortcuts.openPlacement",
            "home.status", "home.requestRole", "manager.open", "ai.openSettings") && arguments.length <= 8192)
        val scope = apps.scope
        try {
            if (!capabilities.allows(operation)) throw HostError("undeclared", "项目未声明 $operation")
            val operations = HostOperations.get(context)
            val definition = operations.describe(operation)
            val fields = jsonValue(JSONObject(arguments)) as Map<*, *>
            OperationSchema.arguments(definition, fields)
            val call = MethodCall(operation, fields)
            if (operation == "manager.open" || operation == "ai.openSettings") {
                gestures.begin(scope, call) { !closed && active() && apps.scope == scope }
            } else if (apps.simulated || operation == "home.status") {
                val reply = if (apps.simulated) apps.invoke(call, capabilities, operations) else apps.fromDevice(call)
                val value = OperationSchema.result(definition, reply)
                recordSystemResult(scope, operation, "ok")
                value
            } else gestures.begin(scope, call) { !closed && active() && apps.scope == scope }
        } catch (failure: Exception) {
            recordSystemResult(scope, operation, HostError.from(failure).code)
            throw failure
        }
    }

    override fun calendars(protocol: Int) = rows(protocol, calendar, MethodCall("calendar.listCalendars", null))

    override fun personalAction(protocol: Int, method: String, argument: String?): Bundle {
        requireRunner()
        val args = when (method) {
            "contacts.pick" -> { require(argument == null); null }
            "contacts.describeSelected", "contacts.openSelected" -> mapOf("reference" to argument)
            "access.status", "access.request", "access.openSettings" -> mapOf("operation" to argument)
            else -> throw IllegalArgumentException("Unsupported personal action")
        }
        require(argument == null || argument.length <= 128)
        val call = MethodCall(method, args)
        val source = if (calendar.applies(call)) calendar else contacts
        require(source.applies(call))
        return rows(protocol, source, call)
    }

    override fun calendarEvents(protocol: Int, filter: CalendarFilter): Bundle {
        val args = mutableMapOf<String, Any?>("calendarIds" to filter.calendars?.toList(),
            "startMs" to filter.start, "endMs" to filter.end, "fields" to filter.fields?.toList(), "limit" to filter.limit)
        if (filter.allDayRange) {
            args["allDayStartMs"] = filter.allDayStart
            args["allDayEndMs"] = filter.allDayEnd
        }
        return rows(protocol, calendar, MethodCall("calendar.readEvents", args))
    }

    val sources get() = listOf(contacts, calendar, storage, apps, widgets, sensors, haptics)

    @Synchronized fun selectSource(source: PreviewFixture, next: FixtureMode) {
        if (closed || !active() || source.mode == next) return
        gestures.cancel()
        source.select(next)
        if (source === apps) apps.attachObserver()
    }

    @Synchronized private fun rows(protocol: Int, source: PreviewFixture, call: MethodCall): Bundle {
        requireRunner()
        val reply = Bundle()
        try {
            if (closed || !active()) throw HostError("preview_unavailable", "预览会话已结束")
            if (protocol != IRunner.PROTOCOL_VERSION) throw HostError("protocol_mismatch", "预览协议版本不匹配")
            val operations = HostOperations.get(context)
            val definition = operations.describe(call.method)
            if (definition["declaration"] == true && !capabilities.allows(call.method))
                throw HostError("undeclared", "项目未声明 ${call.method}")
            OperationSchema.arguments(definition, call.arguments)
            val data = if (source.simulated) source.invoke(call, capabilities, operations) else {
                val permission = definition["permission"] as? String
                // Evaluate protected APIs under the host's own identity after authenticating the incoming call.
                val token = Binder.clearCallingIdentity()
                try {
                    if (permission != null && context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED)
                        throw HostError("permission_missing", "请在主应用授权")
                    if (call.method in setOf("contacts.pick", "contacts.openSelected", "access.request", "access.openSettings"))
                        return gestures.begin(source.scope, call) { !closed && active() && !source.simulated }
                    val personal = PersonalData(context.contentResolver)
                    when (call.method) {
                        "access.status" -> AccessStore(context).use { SystemAccess(owner, it).status(requireNotNull(call.argument("operation")), capabilities) }
                        "contacts.describeSelected" -> mapOf("name" to contacts.selected(call.argument("reference")).name())
                        "contacts.search" -> personal.contacts(call)
                        "calendar.listCalendars" -> AccessStore(context).use { personal.calendars(it.calendarNamespace(project)) }
                        "calendar.readEvents" -> personal.events(call)
                        else -> throw HostError("unsupported", "没有此预览查询")
                    }
                } finally { Binder.restoreCallingIdentity(token) }
            }
            OperationSchema.result(definition, data)
            reply.putString("value", JSONArray().put(JSONObject.wrap(data)).toString())
            AccessJournal.record(context, project, source.scope, call.method, "ok", null)
        } catch (failure: Exception) {
            val error = HostError.from(failure)
            reply.putString("error", error.code)
            reply.putString("message", error.message)
            if (!closed) AccessJournal.record(context, project, source.scope, call.method, error.code, null)
        }
        return reply
    }
}
