package dev.flutterlauncher.home

import android.content.Context
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.IRunnerPreviewVm
import dev.flutterlauncher.contract.RunnerPeer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

internal class RunnerPreviewControl(private val context: Context, private val second: Boolean) {
    fun reload(owner: IncrementalCompiler, request: JSONObject): JSONObject {
        val app = context
        val project = owner.project.id()
        val sources = request.getJSONObject("sources")
        if (sources.length() !in 1..128) throw HostError("invalid_argument", "每次重载需提供 1 至 128 个 Dart 文件及其修订")
        return ProjectWorkspace.exclusive(app, project) {
            status(owner, request.getString("loadedRevision"))
            val changes = sources.keys().asSequence().associateWith { name ->
                if (!name.endsWith(".dart") || sources.get(name) !is String) throw HostError("invalid_argument", "需要 Dart 文件及修订")
                val result = RunnerSourceClient.read(app, project, ProjectOperation("files.read", mapOf("path" to name))) as Map<*, *>
                val bytes = (result["text"] as String?)?.toByteArray()
                if (WorkspaceFiles.revision(bytes) != sources.getString(name))
                    throw HostError("revision_conflict", "工作副本已有后续编辑", mapOf("paths" to listOf(name)))
                bytes
            }
            applyChanges(owner, changes)
        }
    }

    private fun applyChanges(owner: IncrementalCompiler, changes: Map<String, ByteArray?>): JSONObject {
        val project = owner.project.id()
        val start = android.os.SystemClock.elapsedRealtimeNanos()
        try {
            owner.compileChanges(changes)
        } catch (failure: java.io.IOException) {
            throw HostError(if (owner.restartRequired) "restart_required" else "reload_failed", failure.message)
        }
        val elapsed = (android.os.SystemClock.elapsedRealtimeNanos() - start) / 1000
        val loaded = try {
            val reply = withVm { it.reloadPrepared(IRunner.PROTOCOL_VERSION, project, owner.sessionId) }
            require(reply.length <= 8192)
            JSONObject(reply).also { owner.decide(it.getBoolean("accepted")) }
        } catch (failure: Exception) {
            owner.restartRequired = true
            throw HostError("restart_required", failure.message)
        }
        if (!loaded.getBoolean("accepted")) throw HostError("reload_failed", loaded.optString("warning"))
        owner.loadedGeneration++
        loaded.remove("accepted")
        return loaded.put("compileMicros", elapsed).put("session", owner.sessionId)
            .put("loadedRevision", "${owner.sessionId}/${owner.loadedGeneration}")
    }

    fun reloadAssets(owner: IncrementalCompiler, request: JSONObject): JSONObject =
        ProjectWorkspace.exclusive(context, owner.project.id()) {
            status(owner, request.getString("loadedRevision"))
            applyAssets(owner, request.getString("path"), request.getString("revision"))
        }

    private fun applyAssets(owner: IncrementalCompiler, name: String, revision: String): JSONObject {
        val reply = withVm {
            it.reloadAssets(IRunner.PROTOCOL_VERSION, owner.project.id(), owner.sessionId, name, revision)
        }
        val result = JSONObject(reply)
        if (!result.getBoolean("accepted")) throw HostError("reload_failed", result.optString("warning"))
        owner.loadedGeneration++
        return result
    }

    internal fun replaceFile(owner: IncrementalCompiler, name: String, expected: String, loaded: String,
                             input: java.io.InputStream): JSONObject {
        val app = context
        val dart = SharedSources.editableDart(name)
        val project = owner.project.id()
        val group = owner.queries?.owner?.intent?.getStringExtra(PreviewLayers.GROUP)
        val siblings = PreviewLayers.list(app).filter {
            group != null && it.getString(PreviewLayers.GROUP) == group && it.getString("project") == project &&
                it.getString("slot")!!.startsWith("jit") && it.getString("session") != owner.sessionId
        }.map { it to (PreviewProvider.invoke(app, project, ProjectOperation("preview.current",
            mapOf("session" to it.getString("session")))) as Map<*, *>) }
        val (result, revision) = DraftTransfer.locked(app, project) { transfer ->
            status(owner, loaded)
            if (dart) {
                val bytes = ImportedFile.read(input, app.cacheDir.toPath(), WorkspaceFiles.MAX_BYTES.toLong()).use {
                    java.nio.file.Files.readAllBytes(it.stage)
                }
                val edit = mapOf("path" to name, "expectedRevision" to expected,
                    "operation" to "write", "text" to WorkspaceFiles.decode(bytes))
                transfer.invokeLocked(ProjectOperation("files.applyPatch", mapOf("edits" to listOf(edit))))
                applyChanges(owner, mapOf(name to bytes)) to WorkspaceFiles.revision(bytes)
            } else {
                val revision = transfer.importFileLocked(name, expected, input)
                applyAssets(owner, name, revision) to revision
            }
        }
        for ((sibling, status) in siblings) {
            try {
                val args = mapOf("session" to status["session"], "loadedRevision" to status["loadedRevision"])
                val reload = if (dart) ProjectOperation("preview.reload", args + ("sources" to mapOf(name to revision)))
                    else ProjectOperation("preview.reloadAssets", args + mapOf("path" to name, "revision" to revision))
                val reply = PreviewProvider.invoke(app, project, reload) as Map<*, *>
                if (reply["reassembled"] != true) throw HostError("reload_failed", reply["warning"]?.toString())
            } catch (failure: Exception) {
                throw HostError("reload_failed", sibling.getString(PreviewLayers.ROLE) + " · " + failure.localizedMessage)
            }
        }
        return result
    }

    fun <T : Any> withVm(operation: (IRunnerPreviewVm) -> T?): T = runBlocking {
        val service = RunnerPeer.RUNNER + if (second) ".SecondRunnerVmService" else ".RunnerVmService"
        withRunnerService(context, service) { binder, _ ->
            operation(IRunnerPreviewVm.Stub.asInterface(binder)) ?: throw HostError("preview_unavailable", "此预览已结束")
        }
    }

    fun status(owner: IncrementalCompiler, expected: String?): JSONObject {
        val id = owner.sessionId
        val revision = "$id/${owner.loadedGeneration}"
        val status = mapOf("session" to id, "loadedRevision" to revision)
        if (expected != null && revision != expected) throw HostError("revision_conflict", "预览已更新", status)
        val sample = withVm { it.frameStats(IRunner.PROTOCOL_VERSION, owner.project.id(), id) }
        if (JitPreparationActivity.session !== owner) throw HostError("preview_unavailable", "此预览已结束")
        require(sample.length <= 4096)
        val frames = JSONObject(sample)
        require(frames.getString("session") == id)
        return JSONObject(status).apply { if (expected != null) put("frames", frames) }
    }
}
