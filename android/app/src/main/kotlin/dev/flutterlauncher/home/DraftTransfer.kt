package dev.flutterlauncher.home

import android.content.Context
import dev.flutterlauncher.contract.IRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import android.os.ParcelFileDescriptor
import java.io.IOException
import org.json.JSONObject

/** Called under the host project lock. A retry sends the same generation for the same archive. */
internal class DraftTransfer(private val context: Context, private val project: String) {
    init { require(project == ProfileStore.BUILTIN || UUID.fromString(project).toString() == project) }

    private val state = context.noBackupFilesDir.toPath().resolve("changes").resolve(project)
    private val pending = state.resolve("runner-edit")
    private val base = ProjectWorkspace.projects(context)

    fun commit(source: Path, token: String, expected: String? = null, copyFrom: String? = null) {
        val replace = expected != null
        val key = when {
            replace -> "$token/$expected"
            copyFrom != null -> "$token/$copyFrom"
            else -> token
        }
        val archive = Files.createTempFile(Files.createDirectories(base), ".import-draft-input-", ".zip")
        try {
            Files.newOutputStream(archive).use { ProjectArchive.writeImportedTree(source, it) }
            command(key, if (replace) IRunner.DRAFT_REPLACE else IRunner.DRAFT_CREATE, archive)
        } finally { Files.deleteIfExists(archive) }
    }

    private fun importHistory() {
        val areas = listOf("objects", "records").map(state::resolve).filter(Files::isDirectory)
        if (areas.isEmpty()) return
        val archive = Files.createTempFile(base, ".import-history-", ".zip")
        try {
            WorkspaceHistory.writeArchive(state, archive)
            command("", IRunner.DRAFT_IMPORT_HISTORY, archive)
            areas.forEach(ShellProjects::removeTree)
        } finally { Files.deleteIfExists(archive) }
    }

    fun generation(): String {
        val revision = runBlocking(Dispatchers.IO) {
            withRunner(context) { endpoint, _ -> endpoint.draftGeneration(IRunner.PROTOCOL_VERSION, project) }
        }
        if (revision.isNullOrEmpty()) throw HostError("workspace_missing", "运行器工作副本不存在")
        return revision
    }

    fun metadata(method: String, arguments: Map<String, Any> = emptyMap()) = request(ProjectOperation(method, arguments))

    fun capabilities(): ShellCapabilities = ShellCapabilities.parse(metadata("project.capabilities"))

    fun request(call: ProjectOperation): JSONObject {
        val args = Files.createTempFile(Files.createDirectories(base), ".import-edit-", ".json")
        try {
            Files.newBufferedWriter(args).use { it.write(JSONObject(call.arguments).toString()) }
            return ParcelFileDescriptor.open(args.toFile(), ParcelFileDescriptor.MODE_READ_ONLY).use { input ->
                RunnerSourceClient.response(context) { runner, output ->
                    runner.workspaceChange(IRunner.PROTOCOL_VERSION, project, call.method, input, output)
                }.getJSONObject("value")
            }
        } finally { Files.deleteIfExists(args) }
    }

    fun importFileLocked(name: String, expected: String, input: java.io.InputStream): String {
        importHistory()
        val stage = Files.createTempFile(Files.createDirectories(base), ".import-file-", ".bin")
        try {
            java.io.DataOutputStream(Files.newOutputStream(stage).buffered()).use { output ->
                output.writeUTF(name)
                output.writeUTF(expected)
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size().toLong() + count > IRunner.MAX_AOT_BYTES)
                        throw HostError("too_large", "文件超过项目大小限制")
                    output.write(buffer, 0, count)
                }
            }
            Files.write(pending, byteArrayOf(1))
            val value = ParcelFileDescriptor.open(stage.toFile(), ParcelFileDescriptor.MODE_READ_ONLY).use { file ->
                RunnerSourceClient.response(context) { runner, reply ->
                    runner.workspaceChange(IRunner.PROTOCOL_VERSION, project, "files.import", file, reply)
                }
            }
            refreshSummary()
            return value.getJSONObject("value").optJSONObject("revisions")?.getString(name) ?: expected
        } finally { Files.deleteIfExists(stage) }
    }

    fun invokeLocked(call: ProjectOperation): Map<*, *> {
        importHistory()
        val edits = call.method == "changes.agentUndo" && call.arguments.containsKey("token") ||
            call.method in setOf("files.applyPatch", "changes.restore", "packages.checkout", "packages.applyResolution")
        if (edits) Files.write(pending, byteArrayOf(1))
        val result = request(call)
        if (edits) refreshSummary()
        return HostOperations.value(result) as Map<*, *>
    }

    fun refreshSummary() {
        val value = request(ProjectOperation("project.summary", emptyMap<String, Any>()))
        if (value.has("name")) {
            ShellProjects(context).saveSummary(project, value)
            Files.deleteIfExists(pending)
        }
    }

    companion object {
        fun <T> locked(context: Context, project: String, task: (DraftTransfer) -> T): T =
            ProjectWorkspace.exclusive(context, project) {
                val transfer = DraftTransfer(context, project)
                if (Files.exists(transfer.pending)) transfer.refreshSummary()
                task(transfer)
            }

        @JvmStatic fun invoke(context: Context, project: String, call: ProjectOperation): Map<*, *> =
            locked(context, project) { it.invokeLocked(call) }
    }

    fun export(target: Path) {
        RunnerBuildClient.draftArchive(context, project, "", IRunner.DRAFT_SNAPSHOT, null, target)
    }

    fun freeze(template: Boolean = false, requested: String? = null): ParcelFileDescriptor = runBlocking(Dispatchers.IO) {
        withRunner(context) { runner, _ ->
            val generation = runner.draftGeneration(IRunner.PROTOCOL_VERSION, project)
            if (generation.isNullOrEmpty()) throw HostError("workspace_missing", "运行器工作副本不存在")
            runner.freezeDraft(IRunner.PROTOCOL_VERSION, project, if (requested == null) generation else "$generation/$requested", template)
        }
    }

    fun buildInputs(snapshot: Boolean): dev.flutterlauncher.contract.DraftBuildInputs = runBlocking(Dispatchers.IO) {
        withRunner(context) { runner, _ ->
            runner.captureBuildInputs(IRunner.PROTOCOL_VERSION, project, ProjectRevision.compilerPrefix(),
                BuildConfig.LOCALIZATION_COMPILER_ID, snapshot)
        }
    }

    inline fun <T> withFrozenBuild(task: (dev.flutterlauncher.contract.DraftBuildInputs, ShellCapabilities, ParcelFileDescriptor) -> T): T {
        val inputs = buildInputs(true)
        return requireNotNull(inputs.archive).use { archive ->
            val caps = ParcelFileDescriptor.AutoCloseInputStream(requireNotNull(inputs.declarations)).use { stream ->
                val size = inputs.declarations.statSize
                if (size !in 1L..WorkspaceFiles.MAX_BYTES.toLong()) throw IOException("运行器能力记录长度无效")
                val bytes = ByteArray(size.toInt())
                java.io.DataInputStream(stream).readFully(bytes)
                ShellCapabilities.parse(JSONObject(WorkspaceFiles.decode(bytes)))
            }
            require(inputs.revision.size == 32 && archive.statSize in 1L..IRunner.MAX_PROJECT_ZIP_BYTES.toLong())
            task(inputs, caps, archive)
        }
    }

    fun saveHistory(target: Path) {
        importHistory()
        RunnerBuildClient.draftArchive(context, project, "", IRunner.DRAFT_EXPORT_HISTORY, null, target)
    }

    fun restoreHistory(archive: Path) = command("", IRunner.DRAFT_IMPORT_HISTORY, archive)

    fun validateHistory(archive: Path) = command("", IRunner.DRAFT_VALIDATE_HISTORY, archive)

    fun remove() {
        command("", IRunner.DRAFT_REMOVE, null)
    }

    private fun command(revision: String, operation: Int, archive: Path?) {
        val reply = Files.createTempFile(Files.createDirectories(ProjectWorkspace.projects(context)), ".import-draft-result-", ".tmp")
        try { RunnerBuildClient.draftArchive(context, project, revision, operation, archive, reply) }
        finally { Files.deleteIfExists(reply) }
    }
}
