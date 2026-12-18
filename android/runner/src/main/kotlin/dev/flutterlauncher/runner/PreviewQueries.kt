package dev.flutterlauncher.runner

import dev.flutterlauncher.contract.packedPayload
import dev.flutterlauncher.contract.unpack
import io.flutter.plugin.common.StandardMessageCodec
import android.os.IBinder
import android.os.RemoteException
import android.os.Handler
import android.os.Looper
import com.ajinasokan.flutterdisplaymode.DisplayModePlugin
import dev.flutterlauncher.home.OperationSchema
import dev.flutterlauncher.home.HostError
import dev.flutterlauncher.contract.EngineMetrics
import dev.flutterlauncher.contract.IPreviewQueries
import dev.flutterlauncher.contract.CatalogQuery
import dev.flutterlauncher.contract.CalendarFilter
import dev.flutterlauncher.contract.IRunner
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.JSONUtil
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec
import org.json.JSONArray

private fun calendarFilter(args: Map<*, *>): CalendarFilter {
    require(args.keys.all { it in setOf("calendarIds", "startMs", "endMs", "allDayStartMs", "allDayEndMs", "fields", "limit") })
    fun integer(value: Any?): Long {
        require(value is Long || value is Int)
        return (value as Number).toLong()
    }
    val ids = args["calendarIds"] as? List<*> ?: throw IllegalArgumentException()
    require(ids.size in 1..64)
    val columns = if ("fields" in args) args["fields"] as? List<*> ?: throw IllegalArgumentException() else listOf("title")
    require(columns.size <= 3 && columns.all { it is String && it.length <= 16 })
    return CalendarFilter().apply {
        calendars = ids.map(::integer).toLongArray()
        start = integer(args["startMs"])
        end = integer(args["endMs"])
        allDayRange = "allDayStartMs" in args || "allDayEndMs" in args
        if (allDayRange) {
            allDayStart = integer(args["allDayStartMs"])
            allDayEnd = integer(args["allDayEndMs"])
        }
        fields = columns.map { it as String }.toTypedArray()
        limit = integer(if ("limit" in args) args["limit"] else 50)
    }
}

internal fun installPreviewQueries(cache: java.io.File, messenger: BinaryMessenger, binder: IBinder, interaction: PreviewInteraction,
                                   hostUid: Int, sensors: RunnerSensors, display: DisplayModePlugin?, metrics: EngineMetrics,
                                   subscribed: () -> List<String>) {
    val peer = IPreviewQueries.Stub.asInterface(binder)
    val main = Handler(Looper.getMainLooper())
    fun catalog(query: CatalogQuery, arguments: String): Any? {
        val data = peer.catalog(IRunner.PROTOCOL_VERSION, query.wire, arguments)
        val descriptor = data.capture
        if (descriptor == null) return StandardMethodCodec.INSTANCE.decodeEnvelope(data.unpack())
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            require(query == CatalogQuery.PREVIEW_CAPTURE && descriptor.statSize in 1L..(12L * 1024 * 1024))
            val metadata = StandardMethodCodec.INSTANCE.decodeEnvelope(data.unpack()) as Map<*, *>
            val name = metadata["capture"] as String
            require("${java.util.UUID.fromString(name.removeSuffix(".png"))}.png" == name && metadata["file"] == name)
            val directory = java.nio.file.Files.createDirectories(cache.resolve("preview-captures").toPath())
            val target = directory.resolve(name)
            val temp = java.nio.file.Files.createTempFile(directory, ".capture-", ".tmp")
            try {
                val expected = descriptor.statSize
                val copied = java.nio.file.Files.newOutputStream(temp).use { output -> input.copyTo(output) }
                check(copied == expected)
                java.nio.file.Files.move(temp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                dev.flutterlauncher.contract.trimPreviewCaptures(directory, target)
                metadata + ("file" to target.toString())
            } finally {
                java.nio.file.Files.deleteIfExists(temp)
            }
        }
    }
    dev.flutterlauncher.contract.AutomationEndpoint(messenger, hostUid) { endpoint ->
        kotlin.concurrent.thread(name = "preview-automation", isDaemon = true) {
            runCatching { peer.bindTool(IRunner.PROTOCOL_VERSION, true, "@automation", endpoint) }
                .onFailure { android.util.Log.w("PreviewAutomation", "Registration failed", it) }
        }
    }
    val tool = RendererTool(messenger, hostUid)
    val channel = MethodChannel(messenger, "dev.flutterlauncher/host", StandardMethodCodec.INSTANCE,
        messenger.makeBackgroundTaskQueue())
    channel.setMethodCallHandler { original, response ->
        var result = response
        try {
            val call = if (original.method == "tools.invoke") {
                val args = original.arguments as? Map<*, *> ?: throw IllegalArgumentException()
                require(args.keys.all { it in setOf("operation", "arguments", "requestId") })
                MethodCall(args["operation"] as? String ?: throw IllegalArgumentException(), args["arguments"])
            } else original
            result = metrics.time(call.method, response)
            val args = if (call.arguments == null) emptyMap<Any?, Any?>()
                else call.arguments as? Map<*, *> ?: throw IllegalArgumentException()
            CatalogQuery.byMethod[call.method]?.let { query ->
                val arguments = org.json.JSONObject(args).toString()
                require(arguments.length <= 160000)
                result.success(catalog(query, arguments))
                return@setMethodCallHandler
            }
            val displayMethod = displayMethods[call.method]
            if (displayMethod != null || call.method in setOf("metrics.frames", "metrics.startup", "metrics.apiCalls", "metrics.subscriptions")) {
                val declarations = catalog(CatalogQuery.DECLARATIONS, "{}") as Map<*, *>
                if (call.method !in declarations) throw HostError("undeclared", "项目未声明 ${call.method}")
                val definition = catalog(CatalogQuery.HOST_DESCRIBE,
                    org.json.JSONObject().put("operation", call.method).toString()) as Map<*, *>
                OperationSchema.arguments(definition, args)
                if (displayMethod != null) {
                    val plugin = display ?: throw HostError("unavailable", "显示模式插件未加载")
                    val upstream = if (displayMethod == "setPreferredMode") {
                        val id = (args["mode"] as Number).toLong()
                        require(id in 0..Int.MAX_VALUE.toLong())
                        mapOf("mode" to id.toInt())
                    } else null
                    main.post {
                        try { plugin.onMethodCall(MethodCall(displayMethod, upstream), result) }
                        catch (failure: RuntimeException) { result.error("host_failure", failure.message, null) }
                    }
                } else {
                    if (args["session"] != null && args["session"] != metrics.session)
                        throw HostError("invalid_scope", "指标属于当前引擎会话")
                    val value = when (call.method) {
                        "metrics.frames" -> metrics.frames()
                        "metrics.apiCalls" -> metrics.apiCalls()
                        "metrics.subscriptions" -> {
                            val snapshot = peer.subscriptionMetrics(IRunner.PROTOCOL_VERSION)
                            snapshot.getString("error")?.let { throw HostError(it, call.method) }
                            mapOf("session" to metrics.session, "channels" to subscribed(),
                                "hardwareSensors" to snapshot.getInt("hardwareSensors"),
                                "sensorHandles" to snapshot.getInt("sensorHandles"),
                                "calendarObserver" to snapshot.getBoolean("calendarObserver"))
                        }
                        else -> metrics.startup()
                    }
                    result.success(OperationSchema.result(definition, value))
                }
                return@setMethodCallHandler
            }
            val reply = when (call.method) {
                "widgets.providers", "widgets.list", "widgets.bind", "widgets.configure", "widgets.attachView",
                "widgets.release", "widgets.move", "widgets.resize" -> peer.widget(IRunner.PROTOCOL_VERSION, call.method, org.json.JSONObject(args).toString())
                "assets.list", "assets.open", "assets.remove", "fonts.list", "fonts.read", "storage.openDatabase", "storage.query", "storage.transaction", "storage.closeDatabase" -> {
                    val buffer = requireNotNull(StandardMessageCodec.INSTANCE.encodeMessage(args))
                    buffer.flip()
                    val request = packedPayload(cache, buffer)
                    val data = try { peer.storagePayload(IRunner.PROTOCOL_VERSION, call.method, request) } finally { request.file?.close() }
                    result.success(StandardMethodCodec.INSTANCE.decodeEnvelope(data.unpack(dev.flutterlauncher.contract.storageReplyLimit(call.method))))
                    return@setMethodCallHandler
                }
                "sensors.list", "sensors.subscribe", "sensors.events", "sensors.configure", "sensors.status", "sensors.unsubscribe" -> {
                    result.success(sensors.request(call.method, args))
                    return@setMethodCallHandler
                }
                "profiles.list", "profiles.create", "profiles.clone", "profiles.remove", "profiles.select",
                "backups.list", "backups.create", "backups.restore",
                "projects.list", "projects.describe", "projects.inspectArchive", "projects.import", "projects.replace",
                "projects.create", "projects.clone", "projects.remove", "packages.import",
                "wallpaper.setLocal", "wallpaper.applyToSystem", "wallpaper.openSystemPicker", "storage.usage", "storage.clearCache",
                "assets.import", "config.get", "config.set", "config.watch", "storage.read", "storage.writeBatch", "storage.delete", "storage.watch",
                "wallpaper.get", "wallpaper.watch", "wallpaper.colors", "wallpaper.setMode", "projects.export", "workspace.export", "logs.export" -> {
                    val arguments = org.json.JSONObject(args).toString()
                    require(arguments.length <= 160000)
                    peer.storage(IRunner.PROTOCOL_VERSION, call.method, arguments)
                }
                "dart.capture", "dart.media", "dart.reload", "dart.list", "dart.start", "dart.read", "dart.input", "dart.cancel" -> {
                    val arguments = org.json.JSONObject(args).toString()
                    require(arguments.length <= 160000)
                    peer.dartCommand(IRunner.PROTOCOL_VERSION, call.method, arguments)
                }
                "agent.registerTool", "agent.unregisterTool" -> {
                    val descriptor = org.json.JSONObject(args).toString()
                    require(descriptor.length <= 16000)
                    peer.bindTool(IRunner.PROTOCOL_VERSION, call.method == "agent.registerTool", descriptor, tool)
                }
                "ai.capabilities", "ai.generate", "ai.stream", "ai.events", "ai.cancel",
                "ai.profiles", "agent.openPanel", "agent.start", "agent.send", "agent.events", "agent.cancel", "agent.history" -> {
                    val operation = when (call.method) {
                        "ai.capabilities" -> IPreviewQueries.MODEL_CAPABILITIES
                        "ai.generate" -> IPreviewQueries.MODEL_GENERATE
                        "ai.stream" -> IPreviewQueries.MODEL_STREAM
                        "ai.events" -> IPreviewQueries.MODEL_EVENTS
                        "ai.cancel" -> IPreviewQueries.MODEL_CANCEL
                        "ai.profiles" -> IPreviewQueries.MODEL_LIST
                        "agent.openPanel" -> IPreviewQueries.AGENT_OPEN_PANEL
                        "agent.start" -> IPreviewQueries.AGENT_START
                        "agent.send" -> IPreviewQueries.AGENT_SEND
                        "agent.events" -> IPreviewQueries.AGENT_EVENTS
                        "agent.cancel" -> IPreviewQueries.AGENT_CANCEL
                        else -> IPreviewQueries.AGENT_HISTORY
                    }
                    val arguments = org.json.JSONObject(args).toString()
                    require(arguments.length <= 65536)
                    peer.agent(IRunner.PROTOCOL_VERSION, operation, arguments)
                }
                "haptics.capabilities", "haptics.feedback", "haptics.play", "haptics.playPredefined", "haptics.cancel" ->
                    peer.hapticAction(IRunner.PROTOCOL_VERSION, call.method, org.json.JSONObject(args).toString())
                "apps.launch", "apps.details", "apps.requestUninstall", "shortcuts.launch", "shortcuts.openPlacement",
                "home.status", "home.requestRole", "manager.open", "ai.openSettings" -> {
                    peer.appAction(IRunner.PROTOCOL_VERSION, call.method, org.json.JSONObject(args).toString())
                }
                "contacts.pick" -> {
                    require(args.isEmpty())
                    peer.personalAction(IRunner.PROTOCOL_VERSION, call.method, null)
                }
                "contacts.describeSelected", "contacts.openSelected", "access.status", "access.request", "access.openSettings" -> {
                    val key = if (call.method.startsWith("access.")) "operation" else "reference"
                    require(args.keys == setOf(key))
                    val value = args[key] as? String ?: throw IllegalArgumentException()
                    require(value.length <= 128)
                    peer.personalAction(IRunner.PROTOCOL_VERSION, call.method, value)
                }
                "contacts.search" -> {
                    require(args.keys.all { it in setOf("query", "fields", "limit") })
                    val query = args["query"] as? String ?: throw IllegalArgumentException()
                    require(query.length <= 1024)
                    val fields = if ("fields" in args) args["fields"] as? List<*> ?: throw IllegalArgumentException()
                        else listOf("name")
                    require(fields.size <= 2 && fields.all { it is String && it.length <= 16 })
                    val limit = if ("limit" in args) args["limit"] else 50
                    require(limit is Int || limit is Long)
                    peer.searchContacts(IRunner.PROTOCOL_VERSION, query, fields.map { it as String }.toTypedArray(), (limit as Number).toLong())
                }
                "calendar.listCalendars" -> {
                    require(args.isEmpty())
                    peer.calendars(IRunner.PROTOCOL_VERSION)
                }
                "calendar.readEvents" -> {
                    peer.calendarEvents(IRunner.PROTOCOL_VERSION, calendarFilter(args))
                }
                else -> {
                    result.notImplemented()
                    return@setMethodCallHandler
                }
            }
            @Suppress("DEPRECATION")
            val ticket = reply.getParcelable<android.app.PendingIntent>("interaction")
            if (ticket != null) {
                interaction.launch(ticket, result)
                return@setMethodCallHandler
            }
            val error = reply.getString("error")
            if (error != null) result.error(error, reply.getString("message"), null)
            else result.success(JSONUtil.unwrap(JSONArray(reply.getString("value")).get(0)))
        } catch (error: HostError) {
            result.error(error.code, error.message, null)
        } catch (error: RunnerSensors.Failure) {
            result.error(error.code, error.message, null)
        } catch (error: io.flutter.plugin.common.FlutterException) {
            result.error(error.code, error.message, error.details)
        } catch (lost: java.io.IOException) {
            result.error("preview_unavailable", "应用目录传输已中断", null)
        } catch (invalid: IllegalArgumentException) {
            result.error("invalid_argument", "预览查询参数无效", null)
        } catch (lost: RemoteException) {
            result.error("preview_unavailable", "主包预览会话已结束", null)
        } catch (denied: SecurityException) {
            result.error("identity_mismatch", "预览调用身份不匹配", null)
        }
    }
}
