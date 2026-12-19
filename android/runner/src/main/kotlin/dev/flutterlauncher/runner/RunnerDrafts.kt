package dev.flutterlauncher.runner

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.AtomicFile
import dev.flutterlauncher.contract.DraftBuildInputs
import dev.flutterlauncher.home.ShellCapabilities
import dev.flutterlauncher.home.WorkspaceRevision
import java.nio.file.Path
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.home.HostError
import dev.flutterlauncher.home.ProjectArchive
import dev.flutterlauncher.home.ProjectWorkspace
import dev.flutterlauncher.home.WorkspaceManifest
import dev.flutterlauncher.home.WorkspaceFiles
import dev.flutterlauncher.home.WorkspaceCalls
import dev.flutterlauncher.home.WorkspaceHistory
import dev.flutterlauncher.home.ProjectOperation
import dev.flutterlauncher.home.jsonValue
import dev.flutterlauncher.home.DraftSummary
import dev.flutterlauncher.home.SharedSources
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

/** A durable generation pointer commits the entire tree, including an interrupted replacement. */
internal class RunnerDrafts(private val context: Context) {
    private fun generation(value: String) = UUID.fromString(value).toString().also { require(it == value) }

    private fun pointer(id: String) = AtomicFile(context.noBackupFilesDir.resolve("changes/$id/source-generation"))

    private fun current(pointer: AtomicFile): String? = try {
        generation(pointer.readFully().toString(Charsets.US_ASCII))
    } catch (_: java.io.FileNotFoundException) { null }

    fun existing(id: String): String = ProjectWorkspace.exclusive(context, id) { current(pointer(id)).orEmpty() }

    fun <T> withLinkRoot(id: String, generation: String, open: (Path, String) -> T): T =
        ProjectWorkspace.exclusive(context, id) { locked ->
            val active = current(pointer(id)) ?: throw HostError("workspace_missing", "工作副本不存在")
            check(generation.isEmpty() || generation == active) { "workspace_expired" }
            open(workspace(id, locked.files.root).files.root.toRealPath(), active)
        }

    fun freeze(id: String, generation: String, template: Boolean): ParcelFileDescriptor = ProjectWorkspace.exclusive(context, id) { locked ->
        check(current(pointer(id)) == generation.substringBefore("/")) { "revision_conflict" }
        val source = workspace(id, locked.files.root).files.root.toRealPath()
        val requested = generation.substringAfter("/", "").ifEmpty { null }
        if (!template) return@exclusive snapshotFile(id) { ProjectArchive.write(source, it, { true }, false, requested) }
        // Asset discovery uses real files, including dependencies with no edit mount.
        val staged = Files.createTempDirectory(context.cacheDir.toPath(), "source-template-")
        try {
            ParcelFileDescriptor.AutoCloseInputStream(archive(source, id, { true }, true)).use { ProjectArchive.extract(it, staged) }
            val filter = dev.flutterlauncher.home.WorkspaceAssets(staged, staged.resolve(".dart_tool/package_config.json")).templateFiles()
            archive(staged, id, filter)
        } finally { SharedSources.deleteTree(staged) }
    }

    fun script(id: String, entry: String?): ParcelFileDescriptor = ProjectWorkspace.exclusive(context, id) { locked ->
        val source = workspace(id, locked.files.root).files.root.toRealPath()
        val relative = entry?.let { source.relativize(WorkspaceFiles(source).resolve(it, false)) }
        val requested = if (relative != null && relative.nameCount >= 3 &&
            SharedSources.managed(source, source.resolve(relative.subpath(0, 2)))) relative.getName(1).toString() else null
        snapshotFile(id) { ProjectArchive.write(source, it, { true }, true, requested) }
    }

    private fun archive(source: Path, id: String, include: java.util.function.Predicate<Path>, fast: Boolean = false) =
        snapshotFile(id) { ProjectArchive.write(source, it, include, fast) }

    private fun snapshotFile(id: String, write: (java.io.OutputStream) -> Unit): ParcelFileDescriptor {
        // Unlink before filling the file. Only open descriptors keep the snapshot alive.
        val path = context.noBackupFilesDir.toPath().resolve("changes/$id/compiler-input.zip")
        return Files.newOutputStream(path).use { output ->
            val reader = ParcelFileDescriptor.open(path.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                Files.delete(path)
                write(output)
                check(reader.statSize in 1L..IRunner.MAX_PROJECT_ZIP_BYTES.toLong()) { "snapshot_too_large" }
                reader
            } catch (failure: Throwable) {
                reader.close()
                throw failure
            }
        }
    }

    fun buildInputs(id: String, prefix: ByteArray, localizations: String, snapshot: Boolean): DraftBuildInputs =
        ProjectWorkspace.exclusive(context, id) { locked ->
            val source = workspace(id, locked.files.root).files.root.toRealPath()
            if (!snapshot) return@exclusive describe(source, prefix, localizations, false)
            val last = FrozenInputs.last
            if (last?.project == id && WorkspaceRevision.read(source, prefix, localizations).contentEquals(last.revision)) {
                last.restore(context) { write -> snapshotFile(id, write) }?.let { return@exclusive it }
            }
            val archive = archive(source, id, { true }, fast = true)
            try {
                // Preview Dart can also write files directly. Derive the receipt from the exact bytes sent to the compiler.
                val copy = Files.createTempDirectory(context.cacheDir.toPath(), "build-inputs-")
                try {
                    java.io.FileInputStream("/proc/self/fd/${archive.fd}").use { ProjectArchive.extract(it, copy) }
                    describe(copy, prefix, localizations, true).also {
                        it.archive = archive
                        FrozenInputs.remember(context, id, it)
                    }
                } finally { copy.toFile().deleteRecursively() }
            } catch (failure: Throwable) {
                archive.close()
                throw failure
            }
        }

    private fun describe(root: Path, prefix: ByteArray, localizations: String, frozen: Boolean): DraftBuildInputs {
        val manifest = if (frozen) RunnerProjectInputs.inspect(context, root) else WorkspaceManifest.read(root)
        val graph = root.resolve(".dart_tool/package_config.json")
        return DraftBuildInputs().apply {
            entry = manifest.entry
            dataFormat = manifest.dataFormat
            revision = WorkspaceRevision.read(root, prefix, localizations)
            packageRevision = WorkspaceFiles.revision(WorkspaceFiles.bytes(graph))
            if (frozen) {
                val file = Files.createTempFile(context.cacheDir.toPath(), "declarations-", ".json")
                try {
                    ShellCapabilities.fromProject(root, manifest.name, graph).save(file)
                    declarations = ParcelFileDescriptor.open(file.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
                } finally { Files.deleteIfExists(file) }
            }
        }
    }

    private fun workspace(id: String, root: java.nio.file.Path): ProjectWorkspace {
        val active = current(pointer(id)) ?: throw HostError("workspace_missing", "工作副本不存在")
        return ProjectWorkspace(root.resolve(active).toRealPath(), context.noBackupFilesDir.toPath().resolve("changes/$id")).also {
            SharedDartPackages(context, it.files).sync()
            it.history.recover()
        }
    }

    fun change(id: String, method: String, arguments: ParcelFileDescriptor): JSONObject {
        if (method == "files.import") {
            require(arguments.statSize in 1L..(IRunner.MAX_AOT_BYTES.toLong() + 4096))
            return java.io.DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(arguments.dup()).buffered()).use { input ->
                val name = input.readUTF()
                val expected = input.readUTF()
                ProjectWorkspace.exclusive(context, id) { locked ->
                    val history = workspace(id, locked.files.root).history
                    JSONObject().put("value", JSONObject(history.replaceFile(name, expected, input)))
                }
            }
        }
        require(method in setOf("changes.agentUndo", "files.applyPatch", "files.diff", "changes.list", "changes.checkpoint", "changes.restore", "packages.checkout",
            "packages.shared", "packages.createShared", "packages.removeShared", "sources.grant", "sources.snapshot", "sources.patch", "sources.copy", "workspace.replaceFile",
            "packages.publishLocal", "packages.applyResolution", "project.summary", "project.capabilities",
            "project.nativeIssues", "project.fileRevision", "project.sourceFiles", "project.attachment", "project.revision",
            "project.renders", "project.deleteRender"))
        require(arguments.statSize in 2L..(96L * 1024 * 1024 + 65536))
        val bytes = ByteArray(arguments.statSize.toInt())
        java.io.DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(arguments.dup())).use { it.readFully(bytes) }
        val args = jsonValue(JSONObject(WorkspaceFiles.decode(bytes))) as Map<*, *>
        if (id == "builtin") {
            return synchronized(DevelopmentCache) {
                val files = BuiltinSources(context).workspace()
                val shared = SharedDartPackages(context, files)
                if (method != "files.applyPatch") return@synchronized JSONObject().put("value", shared.manage(method, args))
                SharedSources.requireLinkedEdits(files, args["edits"] as List<*>)
                val work = ProjectWorkspace(files.root, context.noBackupFilesDir.toPath().resolve("builtin-edits"))
                JSONObject().put("value", JSONObject(WorkspaceCalls.invoke(work, ProjectOperation(method, args))))
            }
        }
        return ProjectWorkspace.exclusive(context, id) { locked ->
            val project = workspace(id, locked.files.root)
            val root = project.files.root.toRealPath()
            fun value(data: JSONObject) = JSONObject().put("value", data)
            val shared by lazy { SharedDartPackages(context, project.files) }
            when (method) {
                "workspace.replaceFile" -> {
                    if (root.fileName.toString() != args["generation"])
                        throw HostError("workspace_expired", "Reopen this workspace")
                    val source = project.files.resolve(args["from"] as String, false)
                    val target = project.files.resolve(args["to"] as String, false)
                    val noFollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
                    if (!Files.isRegularFile(source, noFollow) ||
                        (Files.exists(target, noFollow) && !Files.isRegularFile(target, noFollow)))
                        throw HostError("invalid_scope", "Only regular files can be replaced")
                    Files.move(source, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    return@exclusive value(JSONObject().put("replaced", true))
                }
                "packages.shared", "packages.createShared", "packages.removeShared", "sources.grant" ->
                    return@exclusive value(shared.manage(method, args))
                "project.summary" -> {
                    // An incomplete edit is still valid working state; retain the last usable catalog entry.
                    val summary = try { DraftSummary.describe(root) }
                        catch (_: IOException) { JSONObject() }
                        catch (_: org.json.JSONException) { JSONObject() }
                        catch (_: HostError) { JSONObject() }
                    return@exclusive value(summary)
                }
                "project.revision" -> return@exclusive value(JSONObject().put("digest",
                    WorkspaceRevision.read(root, byteArrayOf(), "").toHexString()))
                "project.capabilities" -> {
                    val manifest = RunnerProjectInputs.inspect(context, root)
                    return@exclusive value(ShellCapabilities.fromProject(root, manifest.name, root.resolve(".dart_tool/package_config.json")).document())
                }
                "project.nativeIssues" -> return@exclusive value(JSONObject().put("issues",
                    org.json.JSONArray(RunnerProjectInputs.issues(context, root, WorkspaceManifest.read(root).name))))
                "project.fileRevision" -> return@exclusive value(JSONObject().put("revision",
                    project.history.fileRevision(args["path"] as String)))
                "project.sourceFiles" -> {
                    val names = org.json.JSONArray()
                    SharedSources.walk(root).use { paths ->
                        paths.filter { it != root }.forEach { path ->
                            val name = root.relativize(path).toString()
                            if (SharedSources.directory(root, path)) names.put("$name/")
                            else if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) names.put(name)
                        }
                    }
                    return@exclusive value(JSONObject().put("paths", names))
                }
                "project.renders" -> return@exclusive value(dev.flutterlauncher.home.RenderFiles.list(root, args["covers"] == true)
                    .put("generation", root.fileName.toString()))
                "project.deleteRender" -> {
                    if (root.fileName.toString() != args["generation"])
                        throw HostError("workspace_expired", "Reopen this workspace")
                    dev.flutterlauncher.home.RenderFiles.delete(root, args["name"] as String,
                        (args["modified"] as Number).toLong(), (args["bytes"] as Number).toLong())
                    return@exclusive value(JSONObject().put("deleted", true))
                }
                "project.attachment" -> {
                    val path = project.files.resolve(args["path"] as String, false)
                    val bytes = WorkspaceFiles.bytes(path) ?: throw HostError("attachment_missing", "项目文件不存在")
                    return@exclusive value(JSONObject().put("content", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)))
                }
            }
            if (method == "packages.publishLocal") {
                val info = PackageLibrary(context).publish(project.files, args["path"] as String)
                return@exclusive JSONObject().put("value", info)
            }
            if (method == "packages.applyResolution") {
                val revision = WorkspaceRevision.read(root, byteArrayOf(), "", (args["requested"] as? String)?.ifEmpty { null }).toHexString()
                if (revision != args["revision"]) throw HostError("revision_conflict", "依赖或工作副本已改变，请重新查看解析结果")
                val library = PackageLibrary(context)
                for ((key, value) in args["packages"] as Map<*, *>) {
                    val pin = value as Map<*, *>
                    library.installPin(root, key as String, pin["version"] as String, pin["digest"] as String)
                }
                BuiltinSources(context).installSdkSources(project.files, args["bundled"] as Map<*, *>)
                val change = project.history.apply(null, args["edits"] as List<*>)
                return@exclusive JSONObject().put("value", JSONObject(change))
            }
            if (method == "packages.checkout") {
                val call = ProjectOperation(method, args)
                val path = PackageLibrary(context).checkout(project.files, requireNotNull(call.argument<String>("name")),
                    requireNotNull(call.argument<String>("version")), requireNotNull(call.argument<String>("path")))
                return@exclusive JSONObject().put("value", JSONObject().put("path", path))
            }
            val result = WorkspaceCalls.invoke(project, ProjectOperation(method, args))
            value(JSONObject(result))
        }
    }

    fun read(id: String, operation: Int, path: String, after: String, query: String,
             limit: Int, revisions: Boolean): Map<String, Any?> = ProjectWorkspace.exclusive(context, id) { workspace ->
        val files = workspace(id, workspace.files.root).files
        require(limit in 1..200 && after.length <= 1024)
        when (operation) {
            IRunner.READ -> files.read(path)
            IRunner.LIST -> files.list(path, after, limit, revisions)
            IRunner.SEARCH -> files.search(path, query, after, limit)
            else -> throw HostError("unsupported", "未知的源码请求")
        }
    }

    fun transfer(id: String, revision: String, operation: Int, input: ParcelFileDescriptor?, reply: BuildOutput) {
        ProjectWorkspace.exclusive(context, id) { workspace ->
            val root = workspace.files.root
            val state = context.noBackupFilesDir.toPath().resolve("changes").resolve(id)
            val pointer = pointer(id)
            val current = current(pointer)
            fun collect(keep: String?) {
                if (Files.isDirectory(root)) Files.newDirectoryStream(root).use { children ->
                    for (child in children) if (child.fileName.toString() != keep) SharedSources.deleteTree(child)
                }
            }
            when (operation) {
                IRunner.DRAFT_CREATE, IRunner.DRAFT_REPLACE -> {
                    val token = generation(revision.substringBefore('/'))
                    if (current != token) {
                        if (operation == IRunner.DRAFT_CREATE && current != null) throw HostError("project_exists", "项目已存在")
                        if (operation == IRunner.DRAFT_REPLACE) {
                            val source = workspace(id, root).files.root.toRealPath()
                            val expected = revision.substringAfter('/', "")
                            if (WorkspaceRevision.read(source, byteArrayOf(), "").toHexString() != expected)
                                throw HostError("revision_conflict", "原项目在审查期间已修改，请重新选择归档")
                        }
                        RunnerLinkFiles.closeProject(id)
                        collect(current)
                        val source = requireNotNull(input)
                        require(source.statSize in 1L..IRunner.MAX_PROJECT_ZIP_BYTES.toLong())
                        val staged = Files.createDirectories(root.resolve(token))
                        try {
                            ParcelFileDescriptor.AutoCloseInputStream(source.dup()).use { ProjectArchive.extract(it, staged) }
                            if (operation == IRunner.DRAFT_CREATE) {
                                WorkspaceManifest.read(staged)
                                // A copy carries dependency snapshots, never edit grants.
                            }
                            val stream = pointer.startWrite()
                            try {
                                stream.write(token.toByteArray(Charsets.US_ASCII))
                                pointer.finishWrite(stream)
                            } catch (error: IOException) {
                                pointer.failWrite(stream)
                                throw error
                            }
                        } finally {
                            if (runCatching { pointer.readFully().toString(Charsets.US_ASCII) }.getOrNull() != token)
                                SharedSources.deleteTree(staged)
                        }
                    }
                    collect(token)
                    reply.acknowledge()
                }
                IRunner.DRAFT_IMPORT_HISTORY, IRunner.DRAFT_VALIDATE_HISTORY -> {
                    val archive = requireNotNull(input)
                    require(archive.statSize in 1L..IRunner.MAX_PROJECT_ZIP_BYTES.toLong())
                    val stage = state.resolve("history-import")
                    if (!stage.toFile().deleteRecursively()) throw IOException("无法清理历史暂存")
                    Files.createDirectory(stage)
                    try {
                        try {
                            ParcelFileDescriptor.AutoCloseInputStream(archive.dup()).use { ProjectArchive.extract(it, stage) }
                            WorkspaceHistory.validateArchive(stage)
                        } catch (failure: Exception) {
                            reply.historyFailure(HostError.storageFull(failure))
                            return@exclusive
                        }
                        if (operation == IRunner.DRAFT_VALIDATE_HISTORY) {
                            reply.acknowledge()
                            return@exclusive
                        }
                        for (kind in listOf("objects", "records")) {
                            val source = stage.resolve(kind)
                            if (!Files.isDirectory(source)) continue
                            val dest = Files.createDirectories(state.resolve(kind))
                            Files.newDirectoryStream(source).use { files ->
                                for (file in files) {
                                    val name = file.fileName.toString()
                                    if (!Files.exists(dest.resolve(name))) Files.move(file, dest.resolve(name))
                                }
                            }
                        }
                    } finally { stage.toFile().deleteRecursively() }
                    reply.acknowledge()
                }
                IRunner.DRAFT_EXPORT_HISTORY -> {
                    workspace(id, root)
                    val archive = state.resolve("history.zip")
                    try {
                        WorkspaceHistory.writeArchive(state, archive)
                        reply.artifact(archive, limit = IRunner.MAX_PROJECT_ZIP_BYTES)
                    } finally { Files.deleteIfExists(archive) }
                }
                IRunner.DRAFT_SNAPSHOT -> {
                    val source = workspace(id, root).files.root
                    val archive = state.resolve("snapshot.zip")
                    try {
                        Files.newOutputStream(archive).use { output ->
                            ProjectArchive.write(source, output) { true }
                        }
                        reply.artifact(archive, limit = IRunner.MAX_PROJECT_ZIP_BYTES)
                    } finally { Files.deleteIfExists(archive) }
                }
                IRunner.DRAFT_REMOVE -> {
                    RunnerLinkFiles.closeProject(id)
                    FrozenInputs.forget(context, id)
                    RunnerCandidates(context, id).remove()
                    context.getSharedPreferences("source-links", Context.MODE_PRIVATE).edit().remove(id).commit()
                    pointer.delete()
                    collect(null)
                    Files.deleteIfExists(root)
                    Files.newDirectoryStream(state).use { children ->
                        for (child in children) if (child.fileName.toString() != "lock" && !child.toFile().deleteRecursively())
                            throw IOException("无法清理草稿历史")
                    }
                    reply.acknowledge()
                }
                else -> throw IOException("未知工作副本操作")
            }
        }
    }
}
