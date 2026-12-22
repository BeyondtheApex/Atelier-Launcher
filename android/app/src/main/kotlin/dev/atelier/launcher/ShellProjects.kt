package dev.atelier.launcher

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

/** Validated and fully resolved projects become visible in a single directory rename. */
internal class ShellProjects(context: Context) {
    private val app = context.applicationContext
    private val root = ProjectWorkspace.projects(app)

    data class Project(private val id: String, private val name: String, private val directory: File, private val entry: String, val catalog: JSONObject? = null,
        val themeName: String? = catalog?.let(WorkspaceManifest::themeName)) {
        fun id() = id
        fun name() = name
        fun directory() = directory
        fun entry() = entry
        @Throws(IOException::class)
        fun capabilities(config: Path) = ShellCapabilities.fromProject(directory.toPath(), name, config)
    }

    private fun stored(id: String) = root.resolve(UUID.fromString(id).toString())
    private fun review(id: String) = root.resolve(".review-" + UUID.fromString(id))

    fun list(): List<Project> = root.toFile().listFiles().orEmpty().mapNotNull { entry ->
        if (entry.name.startsWith('.') || !entry.isDirectory) return@mapNotNull null
        try {
            storedRecord(entry)
        } catch (error: Exception) {
            Log.w("ShellProjects", "Invalid stored project " + entry.name, error)
            null
        }
    }.sortedWith(compareBy({ it.name() }, { it.id() }))

    fun damagedProjects(readable: List<Project>): List<String> {
        val known = readable.map { it.id() }.toSet()
        return root.toFile().listFiles().orEmpty().filter { entry ->
            entry.isDirectory && entry.name !in known &&
                runCatching { UUID.fromString(entry.name).toString() }.getOrNull() == entry.name
        }.map { it.name }
    }

    @Throws(IOException::class)
    fun get(id: String) = storedRecord(stored(id).toFile())

    private fun storedRecord(directory: File): Project {
        val file = directory.resolve("launcher.json")
        val doc = try { JSONObject(android.util.AtomicFile(file).readFully().toString(Charsets.UTF_8)) }
            catch (error: JSONException) { throw IOException("项目目录记录损坏", error) }
        // Previously imported projects can still be displayed while the runner is uninstalled.
        if (!doc.has("packages") || !doc.has("bytes")) return inspect(directory)
        return Project(directory.name, doc.getString("name"), directory, doc.getString("entry"), doc)
    }

    fun saveSummary(id: String, summary: JSONObject) {
        val directory = Files.createDirectories(stored(id))
        val file = android.util.AtomicFile(directory.resolve("launcher.json").toFile())
        val output = file.startWrite()
        try {
            output.write(summary.toString().toByteArray())
            file.finishWrite(output)
        } catch (failure: IOException) {
            file.failWrite(output)
            throw failure
        }
    }

    fun installed(id: String) = Files.isRegularFile(stored(id).resolve("launcher.json"))

    @JvmOverloads
    @Throws(IOException::class)
    fun createWorkspace(name: String?, sourceId: String?, id: String = UUID.randomUUID().toString()): Project {
        val label = name.orEmpty().trim()
        if (label.isEmpty() || label.length > 128) throw HostError("invalid_argument", "项目名称需要 1 至 128 个字符")
        val stage = review(id)
        try {
            discardReview(id)
            val manifest = when (sourceId) {
                null -> {
                    Files.createDirectories(stage)
                    RunnerAssets.STARTER.open(app).use { ProjectArchive.extract(it, stage) }
                    JSONObject().put("formatVersion", 1).put("entry", "lib/main.dart")
                }
                ProfileStore.BUILTIN -> {
                    RunnerAssets.BUILTIN.open(app).use { extract(it, stage) }
                    OfflinePub.json(stage.resolve("launcher.json"))
                }
                else -> {
                    Files.createDirectories(stage)
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(DraftTransfer(app, sourceId).freeze()).use { ProjectArchive.extract(it, stage) }
                    OfflinePub.json(stage.resolve("launcher.json"))
                }
            }
            manifest.put("name", label)
            Files.write(stage.resolve("launcher.json"), manifest.toString(2).toByteArray())
            if (!Files.isRegularFile(stage.resolve(PackageResolution.GRAPH))) SourceProjectImport.resolve(app, stage)
            return commitReview(id, copyFrom = sourceId?.takeUnless { it == ProfileStore.BUILTIN })
        } catch (invalid: JSONException) {
            throw IOException("项目清单无效", invalid)
        } finally {
            discardReview(id)
        }
    }

    @Throws(IOException::class)
    fun stageDocument(id: String, uri: Uri?): Project = stageDevelopment(id) {
        uri?.let { app.contentResolver.openInputStream(it) } ?: throw IOException("无法读取项目文件")
    }

    fun parkDocument(id: String) = ReviewArchive(app, id).park(review(id))

    fun restoreDocument(id: String): Boolean = ReviewArchive(app, id).restore(review(id))

    fun discardDocument(id: String) {
        discardReview(id)
        ReviewArchive(app, id).drop()
    }

    @Throws(IOException::class)
    fun stageArchive(id: String, archive: Path): Project = stageDevelopment(id) { Files.newInputStream(archive) }

    private fun stageDevelopment(id: String, open: () -> InputStream): Project {
        val stage = review(id)
        if (!Files.isDirectory(stage)) {
            val normalized = Files.createTempFile(app.cacheDir.toPath(), "project-document-", ".zip")
            try {
                open().use { RunnerBuildClient.importProjectDocument(app, it, normalized) }
                Files.newInputStream(normalized).use { extract(it, stage) }
            } finally {
                Files.deleteIfExists(normalized)
            }
        }
        return inspect(stage.toFile())
    }

    @Throws(IOException::class)
    fun commitReview(id: String, approved: ShellCapabilities? = null, copyFrom: String? = null): Project {
        if (installed(id)) return get(id)
        val staged = review(id)
        val manifestPath = staged.resolve("launcher.json")
        val manifest = OfflinePub.json(manifestPath)
        if (manifest.optString("dataSchemaId").isBlank()) {
            manifest.put("dataSchemaId", UUID.randomUUID().toString())
            Files.write(manifestPath, manifest.toString(2).toByteArray())
        }
        val project = inspect(staged.toFile())
        if (approved != null && project.capabilities(ProjectCompiler.packageConfig(project)).scope() != approved.scope())
            throw IOException("暂存项目的能力已变化，请重新检查")
        LocalPackages(app).restoreProject(staged)
        if (approved != null) CapabilityReviews.accept(app, id, approved)
        return publishReview(id, copyFrom = copyFrom)
    }

    @Throws(IOException::class)
    @JvmOverloads fun publishReview(id: String, history: Path? = null, copyFrom: String? = null): Project {
        val target = stored(id)
        return ProjectWorkspace.exclusive(app, id) {
            if (!installed(id)) {
                val transfer = DraftTransfer(app, id)
                transfer.commit(review(id), id, copyFrom = copyFrom)
                if (history != null && Files.isRegularFile(history)) transfer.restoreHistory(history)
                saveSummary(id, DraftSummary.describe(review(id)))
                discardReview(id)
            }
            storedRecord(target.toFile())
        }
    }

    @Throws(IOException::class)
    fun discardReview(id: String) = removeTree(review(id))

    @Throws(IOException::class)
    fun cleanAbandonedReviews(current: String?) {
        val cutoff = System.currentTimeMillis() - 7L * 86400000
        for (marker in app.noBackupFilesDir.resolve("project-reviews").listFiles().orEmpty()) {
            if (marker.name != current && marker.lastModified() < cutoff &&
                runCatching { UUID.fromString(marker.name).toString() }.getOrNull() == marker.name)
                discardDocument(marker.name)
        }
        for (entry in root.toFile().listFiles().orEmpty()) {
            if ((entry.name.startsWith(".review-") || entry.name.startsWith(".import-")) &&
                entry.name != ".review-$current" && entry.lastModified() < cutoff) removeTree(entry.toPath())
        }
    }

    private fun extract(input: InputStream, destination: Path) {
        Files.createDirectories(root)
        val staging = Files.createTempDirectory(root, ".import-")
        try {
            ProjectArchive.extract(input, staging)
            val source = ProjectArchive.projectRoot(staging)
            WorkspaceManifest.read(source)
            if (!Files.exists(source.resolve(PackageResolution.GRAPH))) SourceProjectImport.resolve(app, source)
            Files.move(source, destination, ATOMIC_MOVE)
        } finally {
            removeTree(staging)
        }
    }

    companion object {
        @JvmStatic @Throws(IOException::class)
        fun inspect(directory: File): Project {
            val manifest = WorkspaceManifest.read(directory.toPath())
            return Project(directory.name, manifest.name, directory, manifest.entry, themeName = manifest.themeName)
        }

        @JvmStatic @Throws(IOException::class)
        fun removeTree(directory: Path) {
            if (!Files.exists(directory)) return
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
