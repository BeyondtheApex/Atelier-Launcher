package dev.flutterlauncher.home

import android.content.Context
import android.database.DatabaseUtils
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.home.BackupManifest.MANIFEST
import dev.flutterlauncher.home.BackupManifest.PROFILES
import dev.flutterlauncher.home.BackupManifest.PROJECT
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Local restore points and transferable archives share the same versioned files. */
internal class ProjectBackups(ctx: Context) {
    private val context = ctx.applicationContext
    private val points = context.noBackupFilesDir.toPath().resolve("backups")
    private val reviews = context.noBackupFilesDir.toPath().resolve("backup-reviews")
    private val projects = ShellProjects(context)

    data class Review(val title: String, val data: BackupProfiles.Summary, val capabilities: ShellCapabilities,
                      val missingPhotos: Int, val formalOnly: Boolean)

    companion object {
        private val restoreLock = Any()

        private fun uuid(value: String?): String {
            require(value != null && UUID.fromString(value).toString() == value) { "无效的备份 ID" }
            return value
        }

        @JvmStatic fun pending(context: Context, project: String) = File(context.noBackupFilesDir, "backup-reviews/$project/approved").isFile

        fun linkOrCopy(source: Path, dest: Path) {
            try {
                Files.createLink(dest, source)
            } catch (_: UnsupportedOperationException) {
                Files.copy(source, dest)
            } catch (_: IOException) {
                Files.copy(source, dest)
            }
        }

        private fun versions(archive: Path, scratch: Path): JSONObject {
            val result = JSONObject()
            ZipFile(archive.toFile()).use { zip ->
                val entry = zip.getEntry("pubspec.lock") ?: return result
                val lock = Files.createTempFile(scratch, "pubspec-", ".lock")
                try {
                    zip.getInputStream(entry).use { Files.copy(it, lock, StandardCopyOption.REPLACE_EXISTING) }
                    val packages = DartPackageSpec.mapping(DartPackageSpec.readYaml(lock)["packages"])
                    for ((key, data) in packages) result.put(key, DartPackageSpec.mapping(data)["version"])
                } finally {
                    Files.deleteIfExists(lock)
                }
            }
            return result
        }
    }

    private fun shelf(project: String?) = points.resolve(if (project == ProfileStore.BUILTIN) project else uuid(project))

    fun create(project: String, options: BackupProfiles.Options, workspaceFiles: Boolean) = create(project, options, workspaceFiles, false)

    fun createBuiltinFormal() = create(ProfileStore.BUILTIN, BackupProfiles.Options(true, true, true, true), false, true)

    private fun create(project: String, options: BackupProfiles.Options, workspaceFiles: Boolean, formalOnly: Boolean): Map<String, Any?> {
        val shelf = Files.createDirectories(shelf(project))
        val stage = Files.createTempDirectory(shelf, ".creating-")
        val id = UUID.randomUUID().toString()
        try {
            if (!formalOnly) Files.createDirectories(stage.resolve(PROJECT).parent)
            val title: String
            val summary: BackupProfiles.Summary
            if (project == ProfileStore.BUILTIN) {
                title = "内置竖屏桌面"
                summary = BackupProfiles.write(context, project, options, stage.resolve(PROFILES))
                if (!formalOnly) RunnerAssets.BUILTIN.open(context).use { Files.copy(it, stage.resolve(PROJECT)) }
            } else {
                val source = projects.get(project)
                title = source.name()
                summary = DraftTransfer.locked(context, project) { transfer ->
                    // Capture profiles and the workspace revision under the same editor lock.
                    val captured = BackupProfiles.write(context, project, options, stage.resolve(PROFILES))
                    if (!workspaceFiles) transfer.capabilities()
                    val archive = transfer.freeze(!workspaceFiles)
                    ParcelFileDescriptor.AutoCloseInputStream(archive).use { Files.copy(it, stage.resolve(PROJECT)) }
                    if (options.personal) transfer.saveHistory(stage.resolve(BackupManifest.HISTORY))
                    captured
                }
            }
            val hashes = JSONObject().put(PROFILES, BackupManifest.hash(stage.resolve(PROFILES)))
            if (!formalOnly) hashes.put(PROJECT, BackupManifest.hash(stage.resolve(PROJECT)))
            if (Files.isRegularFile(stage.resolve(BackupManifest.HISTORY)))
                hashes.put(BackupManifest.HISTORY, BackupManifest.hash(stage.resolve(BackupManifest.HISTORY)))
            val missing = JSONArray()
            val wallpapers = WallpaperAssets(context)
            for (digest in summary.photos.sorted()) {
                val photo = wallpapers.resolve(digest)
                if (photo == null) {
                    missing.put(digest)
                    continue
                }
                val dest = stage.resolve("wallpapers").resolve(digest)
                Files.createDirectories(dest.parent)
                linkOrCopy(photo.toPath(), dest)
                if (digest == BackupManifest.hash(dest)) hashes.put("wallpapers/$digest", digest)
                else {
                    Files.delete(dest)
                    missing.put(digest)
                }
            }
            for (digest in summary.assets) {
                val member = "assets/$digest"
                if (digest != BackupManifest.hash(stage.resolve(member))) throw IOException("用户资产内容校验失败：$digest")
                hashes.put(member, digest)
            }
            for (database in summary.databases) {
                val member = BackupDatabases.member(database)
                hashes.put(member, BackupManifest.hash(stage.resolve(member)))
            }
            val meta = JSONObject().put("format", BackupManifest.CURRENT)
                .put("contents", if (formalOnly) "builtin-formal" else "formal-and-development")
                .put("id", id).put("name", title).put("mode", if (options.personal) "personal" else "template")
                .put("createdMs", System.currentTimeMillis()).put("profiles", summary.profiles)
                .put("widgets", summary.widgets).put("values", summary.values).put("photos", summary.photos.size - missing.length())
                .put("assets", summary.assets.size).put("databases", summary.databases.size).put("missingPhotos", missing)
                .put("files", hashes).put("locked", if (formalOnly) JSONObject() else versions(stage.resolve(PROJECT), stage))
            OfflinePub.write(stage.resolve(MANIFEST), meta.toString())
            BackupManifest.checkLimits(stage, hashes)
            Files.move(stage, shelf.resolve(id), StandardCopyOption.ATOMIC_MOVE)
            return BackupManifest.describe(meta)
        } finally {
            ShellProjects.removeTree(stage)
        }
    }

    fun archivedProjects(installed: Set<String>): List<String> {
        if (!Files.isDirectory(points)) return emptyList()
        return Files.newDirectoryStream(points).use { paths ->
            paths.filter(Files::isDirectory).map { it.fileName.toString() }.filter { it !in installed && it.matches(Regex("[0-9a-f-]{36}")) }.sorted()
        }
    }

    fun list(project: String): List<Map<String, Any?>> {
        val dir = shelf(project)
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.newDirectoryStream(dir).use { files ->
            files.filterNot { it.fileName.toString().startsWith('.') }.map { BackupManifest.describe(OfflinePub.json(it.resolve(MANIFEST))) }
                .sortedByDescending { (it.getValue("createdMs") as Number).toLong() }
        }
    }

    fun export(project: String, id: String, uri: Uri) {
        val point = shelf(project).resolve(uuid(id))
        val meta = OfflinePub.json(point.resolve(MANIFEST))
        val output = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("无法创建备份文件")
        ZipOutputStream(BufferedOutputStream(output)).use { zip ->
            for (name in BackupManifest.members(meta)) {
                zip.setLevel(if (name == PROFILES || name == MANIFEST) 6 else 0)
                zip.putNextEntry(ZipEntry(name))
                Files.copy(point.resolve(name), zip)
                zip.closeEntry()
            }
        }
    }

    private fun <T> locked(work: () -> T): T = synchronized(restoreLock) {
        Files.createDirectories(reviews)
        FileChannel.open(reviews.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { file ->
            file.lock().use { work() }
        }
    }

    fun prepare(request: String, project: String?, point: String?, uri: Uri?): Review = locked {
        try {
            prepareLocked(request, project, point, uri)
        } catch (failure: Exception) {
            discardUnapproved(uuid(request))
            throw failure
        }
    }

    private fun prepareLocked(request: String, project: String?, point: String?, uri: Uri?): Review {
        val dir = reviews.resolve(uuid(request))
        if (!Files.isDirectory(dir)) {
            val temp = Files.createTempDirectory(reviews, ".reading-")
            try {
                if (uri == null) {
                    val source = shelf(project).resolve(uuid(point))
                    for (name in BackupManifest.members(OfflinePub.json(source.resolve(MANIFEST)))) {
                        val dest = temp.resolve(name)
                        Files.createDirectories(dest.parent)
                        linkOrCopy(source.resolve(name), dest)
                    }
                } else BackupDocument.unpack(context, uri, temp)
                BackupManifest.verify(temp)
                Files.move(temp, dir, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                ShellProjects.removeTree(temp)
            }
        }
        val manifest = OfflinePub.json(dir.resolve(MANIFEST))
        val history = dir.resolve(BackupManifest.HISTORY)
        if (Files.isRegularFile(history)) DraftTransfer(context, request).validateHistory(history)
        val shell = stagedProject(request, dir, manifest)
        val data = BackupProfiles.read(context, dir.resolve(PROFILES), request, null, emptyMap())
        val extras = BackupManifest.members(manifest).filter { it.startsWith("assets/") || it.startsWith("databases/") }.toSet()
        val referenced = data.assets.mapTo(mutableSetOf()) { "assets/$it" }
        data.databases.mapTo(referenced, BackupDatabases::member)
        if (extras != referenced) throw IOException("用户文件或业务库与引用清单不一致")
        for (database in data.databases) {
            val handle = ScopedSql.open(dir.resolve(BackupDatabases.member(database)).toRealPath().toString())
            try { ScopedSql.control(handle, ScopedSql.CHECK, 0) } finally { ScopedSql.close(handle) }
        }
        val missingPhotos = manifest.getJSONArray("missingPhotos")
        val absent = (0 until missingPhotos.length()).mapTo(mutableSetOf(), missingPhotos::getString)
        val missing = data.photos.count { photo ->
            val missing = !Files.exists(dir.resolve("wallpapers").resolve(photo))
            if (missing && photo !in absent) throw IOException("备份缺少所引用的壁纸原图：$photo")
            missing
        }
        BackupManifest.checkCounts(manifest, data, missing)
        return if (shell == null) Review(context.getString(R.string.ui_built_in_portrait_desktop), data, ShellCapabilities(), missing, true)
        else {
            val caps = if (projects.installed(request)) DraftTransfer(context, request).capabilities()
                else shell.capabilities(ProjectCompiler.packageConfig(shell))
            Review(shell.name(), data, caps, missing, false)
        }
    }

    private fun stagedProject(id: String, dir: Path, manifest: JSONObject): ShellProjects.Project? {
        val workspace = BackupManifest.projectMember(manifest) ?: return null
        return if (projects.installed(id)) projects.get(id) else projects.stageArchive(id, dir.resolve(workspace))
    }

    fun restorePoint(project: String, point: String?, nonce: String?): Map<String, Any?> {
        if (nonce != null && (nonce.isEmpty() || nonce.length > 128)) throw HostError("invalid_argument", "请求 ID 无效")
        val pointId = uuid(point)
        val id = if (nonce == null) UUID.randomUUID().toString()
        else UUID.nameUUIDFromBytes("restore/$project/$pointId/$nonce".toByteArray(Charsets.UTF_8)).toString()
        return locked {
            val meta = OfflinePub.json(shelf(project).resolve(pointId).resolve(MANIFEST))
            val result = if (projects.installed(id) && !pending(context, id)) {
                mapOf("project" to id, "name" to projects.get(id).name(), "profiles" to maxOf(1, meta.getInt("profiles")), "rebindWidgets" to meta.getInt("widgets"))
            } else {
                try {
                    prepareLocked(id, project, pointId, null)
                    finish(id)
                } finally {
                    discardUnapproved(id)
                }
            }
            result + mapOf("format" to meta.getInt("format"), "locked" to HostOperations.value(meta.getJSONObject("locked")))
        }
    }

    fun restoredBuiltinProfile(request: String) = ProfileStore(context).use {
        DatabaseUtils.longForQuery(it.readableDatabase, "SELECT EXISTS(SELECT 1 FROM profiles WHERE id=? AND project=?)",
            arrayOf("project-" + uuid(request), ProfileStore.BUILTIN)) != 0L
    }

    fun commit(request: String): Map<String, Any> = locked { finish(uuid(request)) }

    private fun finish(id: String): Map<String, Any> {
        val dir = reviews.resolve(id)
        val assets = WallpaperAssets(context)
        val data = BackupProfiles.read(context, dir.resolve(PROFILES), id, null, emptyMap())
        for (photo in data.photos) {
            val saved = dir.resolve("wallpapers").resolve(photo)
            if (Files.exists(saved)) Files.newInputStream(saved).use { assets.install(it, photo) }
        }
        val shell = stagedProject(id, dir, OfflinePub.json(dir.resolve(MANIFEST)))
        val owner = if (shell == null) ProfileStore.BUILTIN else id
        val name = shell?.name() ?: context.getString(R.string.ui_built_in_portrait_desktop)
        if (shell != null && !projects.installed(id)) LocalPackages(context).restoreProject(shell.directory().toPath())
        ProfileStore(context).use { profiles ->
            BackupDatabases.Restore(profiles).use { databases ->
                val db = profiles.writableDatabase
                fun profileExists() = DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM profiles WHERE id=?", arrayOf("project-$id")) != 0L
                if (!profileExists()) databases.prepare(data.databases, dir)
                // Keep published objects discoverable by the collector even if their references never commit.
                for (digest in data.assets) {
                    db.execSQL("INSERT OR IGNORE INTO asset_objects VALUES(?,?)", arrayOf<Any>(digest, Files.size(dir.resolve("assets").resolve(digest))))
                }
                PinMutationLock.acquire(context).use {
                    db.beginTransactionNonExclusive()
                    try {
                        if (!profileExists()) {
                            BackupProfiles.read(context, dir.resolve(PROFILES), id, owner, db, databases.files)
                            if (data.profiles == 0)
                                db.execSQL("INSERT INTO profiles VALUES(?,?,?)", arrayOf("project-$id", owner, name))
                        }
                        // Replay can finish a cross-package publish after the manager process dies.
                        if (!Files.exists(dir.resolve("approved"))) Files.createFile(dir.resolve("approved"))
                        if (shell != null) projects.publishReview(id, dir.resolve(BackupManifest.HISTORY))
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
            }
        }
        Files.deleteIfExists(dir.resolve("approved"))
        ShellProjects.removeTree(dir)
        return mapOf("project" to owner, "name" to name, "profiles" to maxOf(1, data.profiles), "rebindWidgets" to data.widgets)
    }

    fun recover() = locked {
        Files.newDirectoryStream(reviews).use { paths ->
            for (dir in paths) {
                val name = dir.fileName.toString()
                if (name.startsWith(".reading-")) ShellProjects.removeTree(dir)
                else if (Files.exists(dir.resolve("approved"))) finish(uuid(name))
            }
        }
    }

    private fun discardUnapproved(id: String) {
        if (!pending(context, id)) {
            projects.discardReview(id)
            ShellProjects.removeTree(reviews.resolve(id))
        }
    }

    fun discard(request: String) = locked { discardUnapproved(uuid(request)) }
}
