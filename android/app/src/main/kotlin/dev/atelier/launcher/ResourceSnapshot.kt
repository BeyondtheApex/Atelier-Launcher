package dev.atelier.launcher

import android.app.ActivityManager
import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.flutterlauncher.contract.UidMemory
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Disk totals count each inode once. Per-process heap counters are independent of PSS. */
internal class ResourceSnapshot {
    data class Disk(val path: String) {
        var logical = 0L
        var allocated = 0L
        var entries = 0L
        var lastWrite = 0L
        var lastUsed = 0L
        var note = ""
    }
    data class Memory(val pid: Int, val parent: Int, val name: String, val pss: Long, val rss: Long,
                      val privateKb: Long, val heaps: Map<String, String>)
    data class IconUsage(val project: String, val profile: String, val name: String, val editable: Boolean,
                         val source: String, val count: Long, val bytes: Long)

    val disk = linkedMapOf<String, Disk>()
    val memory = mutableListOf<Memory>()
    val unavailable = mutableListOf<String>()
    val sessionPayload = mutableMapOf<String, Long>()
    val sessionTitles = mutableMapOf<String, String>()
    val owners = mutableMapOf<String, String>()
    val projectBytes = mutableMapOf<String, Long>()
    val configSizes = linkedMapOf<String, Long>()
    val configLabels = mutableMapOf<String,String>()
    val iconUsage = mutableListOf<IconUsage>()
    private val protectedBuilds = mutableMapOf<String, String>()
    private val attachments = mutableMapOf<String, String>()
    private val seen = mutableSetOf<Pair<Long, Long>>()
    val started = System.currentTimeMillis()
    var memoryTime = started
    var finished = started
    var logical = 0L
    var allocated = 0L
    var pss = 0L
    var referenceApkBytes = 0L
    var referenceQueries = 0L
    var referenceElapsedMs = 0L
    var fontAllocated = 0L
    var fontFiles = 0

    companion object {
        private val buildFolders = setOf("builds", "jit-builds", "formal-builds")
        private val scopedFolders = setOf("changes", "agent-images")

        fun sample(context: Context) = ResourceSnapshot().apply {
            memoryTime = System.currentTimeMillis()
            for ((process, heaps) in UidMemory.sample(context)) {
                pss += process.pssKb
                memory += Memory(process.pid, process.parent, process.name, process.pssKb, process.rssKb, process.privateKb, heaps)
            }
            for (project in ShellProjects(context).list()) owners[project.id()] = project.name()
            profiles(context)
            sessions(context)
            // Local exports are outside the runner workspace. Scan first for inode deduplication.
            for (base in listOfNotNull(context.getExternalFilesDir(null), context.filesDir)) {
                for (id in listOf(ProfileStore.BUILTIN, "scratch")) {
                    val dir = base.resolve("$id/renders")
                    if (dir.isDirectory) scan(dir, "local/projects/$id")
                }
            }
            val source = context.applicationInfo
            val apk = File(source.sourceDir)
            referenceApkBytes = java.util.zip.ZipFile(apk).use { it.getEntry("assets/project-reference.pack")?.compressedSize ?: 0L }
            referenceQueries = ReferenceQuery.queries.get()
            referenceElapsedMs = ReferenceQuery.elapsedMs.get()
            scan(apk, "APK/${apk.name}")
            source.splitSourceDirs.orEmpty().map(::File).forEach { scan(it, "APK/${it.name}") }
            File(source.nativeLibraryDir).takeIf { it.exists() }?.let { scan(it, "JNI") }
            if (apk.name == "base.apk") apk.parentFile?.let { scan(it, "install") }
            scan(context.dataDir, "data", context.dataDir.toPath())
            context.createDeviceProtectedStorageContext().dataDir.takeIf { it.exists() }?.let { scan(it, "device") }
            context.getExternalFilesDirs(null).filterNotNull().forEach { scan(it, "external/${it.absolutePath}") }
            context.externalCacheDirs.filterNotNull().forEach { scan(it, "external-cache/${it.absolutePath}") }
            context.obbDirs.filterNotNull().forEach { scan(it, "obb") }
            context.externalMediaDirs.filterNotNull().forEach { scan(it, "media") }
            for ((key, bucket) in disk) {
                val parts = key.split('/')
                val project = if (key.startsWith("files/logs/builds/")) parts.getOrNull(3) else parts.getOrNull(2)
                if (project != null && project in owners) projectBytes.merge(project, bucket.allocated, Long::plus)
                if (parts.size == 4 && parts[0] == "files" && parts[1] in buildFolders && !parts[3].startsWith(".")) {
                    bucket.note = protectedBuilds["${parts[2]}/${parts[3]}"] ?: context.getString(R.string.studio_build_history)
                    bucket.lastUsed = File(bucket.path, ".last-used").lastModified()
                }
            }
            finished = System.currentTimeMillis()
        }

        // Resolving the selected build is the only resource-page action that needs the workspace revision.
        fun buildStatus(context: Context, disk: Disk): Int {
            val directory = File(disk.path).toPath()
            val family = directory.parent.parent.fileName.toString()
            val mode = if (family == "jit-builds") "jit" else "aot"
            return try {
                val valid = if (family == "formal-builds") BuildManifest.compatible(directory) else BuildManifest.candidate(directory, mode)
                if (!valid) return R.string.studio_incompatible_artifact
                val project = directory.parent.fileName.toString()
                if (!ShellProjects(context).installed(project)) return R.string.resource_revision_unavailable
                val matches = ProjectRevision.matches(directory, DraftTransfer(context, project).buildInputs(false).revision)
                if (matches) R.string.studio_revision_match else R.string.studio_revision_changed
            } catch (_: Exception) { R.string.resource_revision_unavailable }
        }
    }

    fun includeWorkspace(sample: dev.flutterlauncher.contract.RunnerResources?): Boolean {
        val groups = sample?.workspaceUsage ?: return false
        if (sample.workspaceDiskBytes < 0 || groups.sumOf { it.allocated } != sample.workspaceDiskBytes) return false
        for (row in groups) {
            val id = row.project.ifEmpty { "shared" }
            val key = "runner/projects/$id"
            val bucket = disk.getOrPut(key) { Disk(key) }
            bucket.allocated += row.allocated
            bucket.logical += row.logical
            bucket.entries += row.entries
            bucket.lastWrite = maxOf(bucket.lastWrite, row.lastWrite)
            allocated += row.allocated
            logical += row.logical
            if (id in owners) projectBytes.merge(id, row.allocated, Long::plus)
        }
        finished = System.currentTimeMillis()
        return true
    }

    private fun profiles(context: Context) {
        ProfileStore(context).use { store ->
            val db = store.readableDatabase
            db.rawQuery("SELECT project,build,slot FROM deployment WHERE build<>''", null).use { rows ->
                while (rows.moveToNext()) {
                    val slot = rows.getString(2)
                    val label = when (slot) {
                        "active" -> context.getString(R.string.studio_active)
                        "previous" -> context.getString(R.string.studio_previous)
                        "pending", "starting" -> context.getString(R.string.studio_pending)
                        else -> slot
                    }
                    protectedBuilds.merge("${rows.getString(0)}/${rows.getString(1)}", label) { a, b -> "$a, $b" }
                }
            }
            db.rawQuery("SELECT p.project,p.id,p.name,NOT EXISTS(SELECT 1 FROM format_checkpoints WHERE snapshot=p.id)," +
                "v.instance,SUM(CASE WHEN v.instance<>? AND v.name NOT GLOB 'rev:*' THEN 1 ELSE 0 END)," +
                "SUM(length(CAST(v.value AS BLOB))) FROM scope_values v JOIN profiles p ON p.id=v.profile " +
                "WHERE v.instance=? OR v.instance GLOB ? GROUP BY v.profile,v.instance ORDER BY p.project,p.id,7 DESC",
                arrayOf(IconSets.SELECTION, IconSets.SELECTION, IconSets.PREFIX + "*")).use { rows ->
                while (rows.moveToNext()) iconUsage += IconUsage(rows.getString(0), rows.getString(1), rows.getString(2),
                    rows.getInt(3) != 0, rows.getString(4), rows.getLong(5), rows.getLong(6))
            }
            db.rawQuery("SELECT id,name,project FROM profiles WHERE id IN (SELECT id FROM formal_profiles) OR (project=? AND id!=?)",
                arrayOf(CommonProfiles.OWNER,CommonProfiles.ICONS)).use { rows ->
                while (rows.moveToNext()) {
                    val id = rows.getString(0)
                    val project = rows.getString(2)
                    val title = when (project) {
                        CommonProfiles.OWNER -> "Profile"
                        ProfileStore.BUILTIN -> context.getString(R.string.builtin_project_name)
                        else -> owners[project] ?: project
                    }
                    if (project == CommonProfiles.OWNER) PaperPolicy.saved(store, id)?.let { live ->
                        if (!live.builtin) protectedBuilds["${live.project}/${live.build}"] = "Profile · " + rows.getString(1)
                    }
                    configSizes[id] = ConfigSize.payload(db, id)
                    configLabels[id] = title + " · " + rows.getString(1)
                }
            }
            StudioSettings.addIconUsage(context, store, this)
            db.rawQuery("SELECT project,build FROM profiles JOIN profile_builds ON profiles.id=profile_builds.profile", null).use { rows ->
                while (rows.moveToNext()) protectedBuilds.putIfAbsent("${rows.getString(0)}/${rows.getString(1)}", context.getString(R.string.studio_bound_profile))
            }
        }
        for (task in context.getSystemService(ActivityManager::class.java).appTasks) {
            val intent = task.taskInfo?.baseIntent ?: continue
            val project = intent.getStringExtra(AotPreviewActivity.PROJECT) ?: continue
            val build = intent.getStringExtra(AotPreviewActivity.BUILD) ?: continue
            protectedBuilds.merge("$project/$build", context.getString(R.string.studio_previews)) { a, b -> "$a, $b" }
        }
    }

    private fun sessions(context: Context) {
        try {
            AgentStore(context).use { store ->
                val db = store.readableDatabase
                db.rawQuery("SELECT s.id,s.title,COALESCE(t.bytes,0)+COALESCE(e.bytes,0)+length(CAST(s.memory AS BLOB)) FROM sessions s " +
                    "LEFT JOIN (SELECT session,SUM(length(CAST(task AS BLOB))+length(CAST(answer AS BLOB))+COALESCE(length(snapshot),0)) bytes FROM turns GROUP BY session)t ON t.session=s.id " +
                    "LEFT JOIN (SELECT session,SUM(length(CAST(data AS BLOB))) bytes FROM events GROUP BY session)e ON e.session=s.id", null).use { rows ->
                    while (rows.moveToNext()) {
                        sessionTitles[rows.getString(0)] = rows.getString(1)
                        sessionPayload[rows.getString(0)] = rows.getLong(2)
                    }
                }
                db.rawQuery("SELECT project,session,data FROM events JOIN sessions ON sessions.id=events.session WHERE kind IN ('user','tool_result')", null).use { rows ->
                    while (rows.moveToNext()) {
                        for (photo in AgentAttachments.read(JSONObject(rows.getString(2)))) {
                            attachments.merge("${rows.getString(0)}/${photo.id}", rows.getString(1)) { a, b -> if (a == b) a else "shared" }
                        }
                    }
                }
            }
        } catch (_: Exception) { unavailable += "agent-images" }
    }

    private fun bucketName(rel: Path): String {
        val count = rel.nameCount
        if (count < 3) return rel.toString()
        val top = rel.getName(0).toString()
        val folder = rel.getName(1).toString()
        val depth = when {
            top == "files" && folder in buildFolders -> 4
            top == "files" && folder == "logs" && rel.getName(2).toString() == "builds" && count >= 4 -> 4
            top in setOf("no_backup", "cache") && folder == "code-reference" -> 3
            top == "no_backup" && folder == "jit-sessions" -> 4
            top == "files" && (folder == "projects" || folder == FontLibrary.DIRECTORY && count == 3) -> 3
            top == "no_backup" && folder in scopedFolders || top == "cache" && folder == "preview-captures" -> 3
            else -> 2
        }
        return rel.subpath(0, minOf(count, depth)).toString()
    }

    private fun scan(file: File, key: String, root: Path? = null) {
        try {
            val stat = Os.lstat(file.path)
            if (!seen.add(stat.st_dev to stat.st_ino)) return
            val regular = OsConstants.S_ISREG(stat.st_mode)
            val rel = root?.relativize(file.toPath())?.takeIf { it.toString().isNotEmpty() }
            val name = rel?.let(::bucketName) ?: key
            val path = if (rel != null) requireNotNull(root).resolve(name).toString() else file.path
            if (regular && rel?.nameCount == 4 && rel.startsWith("no_backup/agent-images")) {
                attachments[rel.subpath(2, 4).toString()]?.let { owner ->
                    sessionPayload.computeIfPresent(owner) { _, bytes -> bytes + stat.st_size }
                }
            }
            val bucket = disk.getOrPut(name) { Disk(path) }
            val bytes = if (regular) stat.st_size else 0L
            val blocks = stat.st_blocks * 512
            bucket.logical += bytes
            bucket.allocated += blocks
            bucket.entries++
            bucket.lastWrite = maxOf(bucket.lastWrite, file.lastModified())
            logical += bytes
            allocated += blocks
            if (rel?.startsWith("files/${FontLibrary.DIRECTORY}") == true) {
                fontAllocated += blocks
                if (regular && FontLibrary.published(file.name)) fontFiles++
            }
            if (OsConstants.S_ISDIR(stat.st_mode)) {
                val children = file.listFiles()
                if (children == null) unavailable += file.path else children.sortedBy { it.name }.forEach { scan(it, key, root) }
            }
        } catch (_: ErrnoException) { unavailable += file.path }
        catch (_: SecurityException) { unavailable += file.path }
    }
}
