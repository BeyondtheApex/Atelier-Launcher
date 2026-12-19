package dev.flutterlauncher.home

import android.content.Context
import android.os.Binder
import android.os.RemoteException
import dev.flutterlauncher.contract.IDartRun
import dev.flutterlauncher.contract.IRunner
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID

/** Keep the authenticated binding while the user or Agent can interact with a child. */
internal object RunnerDartClient {
    val toolNames = setOf("dart.start", "dart.list", "dart.input", "dart.read", "dart.cancel", "dart.capture", "dart.reload", "dart.media")
    fun frames(context: Context) = context.cacheDir.resolve("dart-captures")

    suspend fun frame(context: Context, id: String, project: String? = null, caller: String? = null): Map<String, Any> {
        val fd = handle(context, id, project, caller).frame("{}")
        val bytes = android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { ModelInput.read(context, it, 4 * 1024 * 1024) }
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outMimeType == "image/png" && bounds.outWidth in 1..1600 && bounds.outHeight in 1..1600)
        val bitmap = checkNotNull(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        val dir = java.nio.file.Files.createDirectories(frames(context).toPath())
        val target = java.nio.file.Files.createTempFile(dir, "frame-", ".png")
        try {
            java.nio.file.Files.newOutputStream(target).use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            dev.flutterlauncher.contract.trimPreviewCaptures(dir, target)
        } catch (e: Exception) { java.nio.file.Files.deleteIfExists(target); throw e }
        finally { bitmap.recycle() }
        return mapOf("capture" to target.fileName.toString(), "width" to bounds.outWidth, "height" to bounds.outHeight)
    }

    private class Session(val caller: String, val signature: UUID) {
        val ready = CompletableDeferred<IDartRun>()
        val release = CompletableDeferred<Unit>()
    }
    private val sessions = mutableMapOf<String, Session>()
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @JvmStatic fun invoke(context: Context, project: String, caller: String, call: ProjectOperation): Any? {
        if (project == ProfileStore.BUILTIN && !caller.startsWith("agent:"))
            throw HostError("undeclared", "内置桌面的脚本需要管理会话授权")
        if (call.method == "dart.list") return runBlocking {
            jsonValue(directory(context, project, caller))
        }
        if (call.method == "dart.start") {
            val path = call.argument<String>("path")
            val source = call.argument<String>("source")
            val args = call.argument<List<String>>("arguments").orEmpty()
            if ((path == null) == (source == null) || (path?.length ?: 0) > 1024 || (source?.length ?: 0) > 65536 ||
                args.size > 64 || args.any { it.length > 2048 || '\u0000' in it })
                throw HostError("invalid_argument", "请选择一个 Dart 文件或输入一段 Dart 程序")
            if (project == ProfileStore.BUILTIN && path != null && !path.startsWith("packages/"))
                throw HostError("invalid_argument", "只能执行已授权源码包中的脚本")
            if (project == "scratch" && path != null) throw HostError("invalid_argument", "无项目运行需要提供 source")
            val mode = call.argument<String>("mode") ?: "console"
            val requestId = call.argument<String>("requestId")
            if (mode !in setOf("console", "render") || requestId != null && requestId.length !in 1..128)
                throw HostError("invalid_argument", "执行模式或请求标识无效")
            val id = (requestId?.let {
                UUID.nameUUIDFromBytes(org.json.JSONArray(listOf(project, caller, it)).toString().toByteArray())
            } ?: UUID.randomUUID()).toString()
            val signature = UUID.nameUUIDFromBytes(org.json.JSONArray(listOf(mode, path, source, args)).toString().toByteArray())
            val session = Session(caller, signature)
            val existing = synchronized(sessions) { sessions.getOrPut(id) { session } }
            if (existing !== session) {
                if (existing.signature != signature) throw HostError("invalid_argument", "重试时需使用相同参数")
                runBlocking { existing.ready.await() }
                return mapOf("run" to id)
            }
            val app = context.applicationContext
            workers.launch {
                try {
                    withRunner(app) { endpoint, _ ->
                        val remote = endpoint.startDart(IRunner.PROTOCOL_VERSION, project, path, source, args.toTypedArray(), id, caller, mode, Binder())
                        session.ready.complete(remote)
                        try {
                            while (withTimeoutOrNull(3000) { session.release.await(); true } != true && !remote.finished()) {
                                // Keep the service bound until completion or explicit cancellation.
                            }
                        }
                        finally { runCatching { remote.cancel() } }
                        Unit
                    }
                } catch (error: Exception) {
                    session.ready.completeExceptionally(when (error) {
                        is HostError -> error
                        is IllegalArgumentException -> HostError("invalid_argument", "执行参数与原请求不符")
                        is IllegalStateException -> if (error.message == "busy") HostError("busy", "从包执行器已满")
                            else HostError("runner_unavailable", error.message.orEmpty())
                        else -> HostError("runner_unavailable", "无法连接从包执行器")
                    })
                } finally { synchronized(sessions) { sessions.remove(id) } }
            }
            runBlocking { session.ready.await() }
            return mapOf("run" to id)
        }
        val id = requireNotNull(call.argument<String>("run"))
        val remote = runBlocking { handle(context, id, project, caller) }
        return try {
            when (call.method) {
                "dart.media" -> RenderMedia.invoke(context, project, caller, id, requireNotNull(call.argument<String>("op")),
                    JSONObject(call.arguments), true, { error("Unsupported event") }) { remote.frame(it.toString()) }
                "dart.capture" -> runBlocking { frame(context, id, project, caller) }
                "dart.reload" -> mapOf("state" to remote.reload(call.argument<String>("source")))
                "dart.read" -> {
                    val cursor = call.argument<Number>("cursor")?.toLong() ?: 0
                    if (cursor !in 0..Int.MAX_VALUE.toLong()) throw HostError("invalid_argument", "输出游标无效")
                    val json = remote.read(cursor.toInt(), caller.startsWith("agent:"))
                    if (json.length > 65536) throw HostError("too_large", "执行输出过大")
                    jsonValue(JSONObject(json))
                }
                "dart.input" -> {
                    val text = call.argument<String>("text").orEmpty()
                    if (text.length > 16384) throw HostError("too_large", "输入过大")
                    remote.input(text, call.argument<Boolean>("eof") == true)
                    null
                }
                "dart.cancel" -> { remote.cancel(); synchronized(sessions) { sessions[id]?.release?.complete(Unit) }; null }
                else -> throw HostError("unsupported", "未知的执行操作")
            }
        } catch (_: RemoteException) {
            throw HostError("runner_unavailable", "从包执行器已退出")
        } catch (failure: IllegalStateException) {
            if (call.method == "dart.reload" && failure.message != "not_running")
                throw HostError("reload_failed", failure.message.orEmpty().take(2048))
            throw HostError(if (failure.message == "busy") "busy" else "not_running", "执行器当前无法接受输入")
        }
    }

    /** Only ui.script starts a pump. Ordinary dart.start output is never treated as a command. */
    fun automate(context: Context, project: String, caller: String, source: String,
                 dispatch: (JSONObject) -> JSONObject): Map<String, String> {
        val result = invoke(context, project, caller, ProjectOperation("dart.start",
            mapOf("source" to source, "mode" to "console"))) as Map<*, *>
        val id = result["run"] as String
        val session = synchronized(sessions) { sessions[id] } ?: return mapOf("run" to id)
        workers.launch {
            val run = session.ready.await()
            val line = StringBuilder()
            var cursor = 0
            try {
                while (!session.release.isCompleted) {
                    val page = JSONObject(run.read(cursor, true))
                    check(!page.getBoolean("lost"))
                    cursor = page.getInt("cursor")
                    val events = page.getJSONArray("events")
                    for (i in 0 until events.length()) {
                        val item = events.getJSONObject(i)
                        if (item.getString("stream") != "stdout") continue
                        for (ch in item.getString("text")) {
                            if (ch != '\n') {
                                if (line.length < 17000) line.append(ch)
                                continue
                            }
                            val data = line.toString()
                            line.clear()
                            if (!data.startsWith("@launcher-ui:")) continue
                            check(!session.release.isCompleted && !run.finished())
                            val response = try { dispatch(JSONObject(data.substringAfter(':'))) }
                                catch (error: Exception) { JSONObject().put("error", HostError.from(error).code) }
                            (response.toString() + "\n").chunked(12000).forEach { run.input(it, false) }
                        }
                    }
                    if (!page.getBoolean("more") && page.getString("state") !in setOf("running", "compiling")) break
                }
            } catch (_: Exception) {
                session.release.complete(Unit)
            }
        }
        return mapOf("run" to id)
    }

    suspend fun directory(context: Context, project: String? = null, caller: String? = null) =
        withRunner(context) { endpoint, _ ->
            val raw = endpoint.listDart(IRunner.PROTOCOL_VERSION, project, caller)
            require(raw.length <= 256 * 1024)
            JSONObject(raw).also { directory ->
                val rows = directory.getJSONArray("runs")
                require(rows.length() <= 96 && directory.getInt("limit") in 1..64 && directory.getInt("active") in 0..64)
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONObject(i)
                    require(UUID.fromString(row.getString("run")).toString() == row.getString("run") &&
                        row.getString("mode") in setOf("console", "render") && row.getString("entry").length <= 1024 &&
                        row.getString("caller").length <= 256 && row.getString("project").length <= 36 &&
                        row.getString("state") in setOf("compiling", "running", "done", "failed", "cancelled", "timeout", "interrupted") &&
                        row.getInt("pid") >= 0 && row.getLong("started") > 0 && row.has("exitCode") && row.has("eof"))
                }
            }
        }

    suspend fun handle(context: Context, id: String, project: String? = null, caller: String? = null) =
        withRunner(context) { endpoint, _ ->
            endpoint.findDart(IRunner.PROTOCOL_VERSION, id, project, caller)
                ?: throw HostError("session_missing", "执行会话已结束或不属于此调用方")
        }

    suspend fun configure(context: Context, value: Int) = withRunner(context) { endpoint, _ ->
        endpoint.setDartLimit(IRunner.PROTOCOL_VERSION, value)
    }

    fun cancel(caller: String) {
        RenderMedia.cancel(caller)
        val owned = synchronized(sessions) { sessions.values.filter { it.caller == caller } }
        owned.forEach { it.release.complete(Unit) }
    }
}
