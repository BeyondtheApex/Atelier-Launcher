package dev.flutterlauncher.home

import android.content.Context
import android.net.Uri
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** The manifest and its event cutoff come from one database snapshot. Attachments are immutable. */
internal object AgentArchive {
    private const val MANIFEST_LIMIT = 48 * 1024 * 1024
    private const val ARCHIVE_LIMIT = 256L * 1024 * 1024
    private const val IMAGE_LIMIT = 4 * 1024 * 1024
    private data class Snapshot(val manifest: JSONObject, val images: Set<String>, val project: String)

    private fun invalid(context: Context, label: Int): Nothing = throw IOException(context.getString(label))
    private fun uri(context: Context, options: JSONObject): Uri = Uri.parse(options.getString("uri")).also {
        if (it.scheme != "content") throw HostError("invalid_scope", context.getString(R.string.archive_document))
    }

    private fun snapshot(context: Context, store: AgentStore, models: ModelStore, id: String, options: JSONObject): Snapshot {
        val backup = options.optBoolean("backup")
        val messages = backup || options.optBoolean("messages")
        val source = backup || options.optBoolean("source")
        val images = backup || options.optBoolean("images")
        val imageIds = linkedSetOf<String>()
        val db = store.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val session = store.session(null, id)
            val binding = JSONArray(session.binding)
            val profile = try { models.get(session.profile).publicInfo() } catch (_: HostError) { JSONObject().put("id", session.profile) }
            profile.remove("endpoint")
            profile.put("model", binding.getString(1)).put("protocol", binding.getString(2))
            val doc = JSONObject()
            if (backup) doc.put("binding", binding)
            db.rawQuery("SELECT title,updated FROM sessions WHERE id=?", arrayOf(id)).use { row ->
                row.moveToFirst()
                if (messages) doc.put("title", row.getString(0))
                doc.put("updatedMs", row.getLong(1))
            }
            val turns = JSONArray()
            db.rawQuery("SELECT nonce,state,task,answer,image FROM turns WHERE session=? ORDER BY rowid", arrayOf(id)).use { rows ->
                while (rows.moveToNext()) {
                    val turn = JSONObject().put("turn", rows.getString(0)).put("state", rows.getString(1))
                    if (messages) turn.put("task", rows.getString(2)).put("answer", rows.getString(3))
                    if (images && rows.getString(4).isNotEmpty()) {
                        val ids = AgentAttachments.ids(rows.getString(4))
                        imageIds.addAll(ids)
                        AgentAttachments.put(turn, ids.map { AgentAttachment(it) })
                    }
                    turns.put(turn)
                }
            }
            var cutoff = 0L
            var characters = turns.toString().length.toLong()
            val events = JSONArray()
            db.rawQuery("SELECT id,turn,timeMs,kind,data FROM events WHERE session=? ORDER BY id", arrayOf(id)).use { rows ->
                while (rows.moveToNext()) {
                    cutoff = rows.getLong(0)
                    val kind = rows.getString(3)
                    if (kind in setOf("chat_point", "point_removed", "directory_changed")) continue
                    val data = JSONObject(rows.getString(4))
                    data.remove("receipt")
                    if (!messages) {
                        data.remove("text")
                        if (kind == "reasoning_summary") data.remove("detail")
                    }
                    if (!source) data.remove("preview")
                    if (images) AgentAttachments.read(data).forEach { imageIds.add(it.id) }
                    else { data.remove("image"); data.remove("attachments"); data.remove("capture") }
                    characters += data.toString().length + 100
                    if (characters > MANIFEST_LIMIT) invalid(context, R.string.archive_size)
                    events.put(JSONObject().put("id", cutoff).put("turn", rows.getString(1)).put("timeMs", rows.getLong(2))
                        .put("kind", kind).put("data", data))
                }
            }
            doc.put("version", 1).put("appVersion", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
                .put("backup", backup).put("session", id).put("state", session.state).put("turn", session.turn)
                .put("model", profile).put("projects", session.projects).put("tools", JSONArray(session.tools))
                .put("turns", turns).put("events", events).put("cutoffEvent", cutoff)
            db.setTransactionSuccessful()
            return Snapshot(doc, imageIds, session.project)
        } finally { db.endTransaction() }
    }

    @JvmStatic fun export(context: Context, store: AgentStore, models: ModelStore, id: String, options: JSONObject): JSONObject {
        val destination = uri(context, options)
        val snapshot = snapshot(context, store, models, id, options)
        val temporary = File.createTempFile("agent-export-", ".zip", context.cacheDir)
        try {
            var size = 0L
            val hashes = JSONObject()
            ZipOutputStream(temporary.outputStream().buffered()).use { zip ->
                for (image in snapshot.images) {
                    val content = AgentImages.file(context, snapshot.project, image).inputStream().use { ModelInput.read(context, it, IMAGE_LIMIT) }
                    size += content.size
                    if (size > ARCHIVE_LIMIT) invalid(context, R.string.archive_images_size)
                    hashes.put(image, WorkspaceFiles.revision(content))
                    zip.putNextEntry(ZipEntry("images/" + image))
                    zip.write(content)
                    zip.closeEntry()
                }
                val manifest = snapshot.manifest.put("images", hashes).toString().toByteArray(Charsets.UTF_8)
                if (manifest.size > MANIFEST_LIMIT || size + manifest.size > ARCHIVE_LIMIT) invalid(context, R.string.archive_overflow)
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest)
                zip.closeEntry()
            }
            val output = context.contentResolver.openOutputStream(destination, "wt") ?: invalid(context, R.string.archive_write)
            output.use { Files.copy(temporary.toPath(), it) }
        } finally { temporary.delete() }
        return JSONObject().put("cutoffEvent", snapshot.manifest.getLong("cutoffEvent"))
    }

    @JvmStatic fun restore(context: Context, store: AgentStore, models: ModelStore, options: JSONObject): JSONObject {
        val id = UUID.randomUUID().toString()
        val saved = mutableMapOf<String, String>()
        var committed = false
        try {
            var manifest: JSONObject? = null
            val stream = context.contentResolver.openInputStream(uri(context, options)) ?: invalid(context, R.string.archive_document)
            val input = stream.buffered()
            ZipInputStream(input).use { zip ->
                var size = 0L
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    if (name == "manifest.json" && manifest == null) {
                        val bytes = ModelInput.read(context, zip, MANIFEST_LIMIT)
                        size += bytes.size
                        manifest = JSONObject(String(bytes, Charsets.UTF_8))
                    } else if (name.startsWith("images/")) {
                        val image = name.removePrefix("images/")
                        val file = AgentImages.file(context, id, image).toPath()
                        if (image in saved || saved.size >= 4096) invalid(context, R.string.archive_entries)
                        val bytes = ModelInput.read(context, zip, IMAGE_LIMIT)
                        size += bytes.size
                        Files.createDirectories(file.parent)
                        Files.write(file, bytes)
                        saved[image] = WorkspaceFiles.revision(bytes)
                    } else invalid(context, R.string.archive_entries)
                    if (size > ARCHIVE_LIMIT) invalid(context, R.string.archive_overflow)
                }
                // A reliable provider can report a transfer failure after the last ZIP entry.
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var trailing = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    trailing += count
                    if (trailing > ARCHIVE_LIMIT) invalid(context, R.string.archive_overflow)
                }
            }
            val doc = manifest ?: invalid(context, R.string.archive_version)
            if (doc.getInt("version") != 1 || !doc.getBoolean("backup")) invalid(context, R.string.archive_version)
            val hashes = doc.getJSONObject("images")
            if (saved.size != hashes.length()) invalid(context, R.string.archive_images)
            if (saved.any { (image, digest) -> hashes.optString(image) != digest }) invalid(context, R.string.archive_digest)
            val profile = doc.getJSONObject("model").getString("id")
            val binding = doc.optJSONArray("binding")?.toString() ?: models.get(profile).binding()
            val db = store.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                // Keep the transcript. Access to this device's projects and tools needs a local decision.
                store.create(id, id, profile, binding, emptyList(), doc.getString("title"))
                val turn = doc.getString("turn")
                val state = doc.getString("state")
                db.execSQL("UPDATE sessions SET managed=1,projects='{}',turn=?,state=?,updated=? WHERE id=?",
                    arrayOf(turn, restored(state), doc.getLong("updatedMs"), id))
                restoreTranscript(context, db, id, doc, saved.keys)
                if (state != restored(state)) store.event(id, turn, "interrupted", JSONObject().put("reason", "archive_cutoff"))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            committed = true
            return JSONObject().put("session", id)
        } finally {
            if (!committed) ShellProjects.removeTree(File(context.noBackupFilesDir, "agent-images/" + id).toPath())
        }
    }

    private fun restoreTranscript(context: Context, db: SQLiteDatabase, id: String, doc: JSONObject, images: Set<String>) {
        fun image(item: JSONObject): String {
            val photos = AgentAttachments.read(item)
            if (photos.any { it.id !in images }) invalid(context, R.string.archive_reference)
            return AgentAttachments.encode(photos)
        }
        val turns = doc.getJSONArray("turns")
        for (index in 0 until turns.length()) {
            val turn = turns.getJSONObject(index)
            db.execSQL("INSERT INTO turns(session,nonce,task,answer,state,image) VALUES(?,?,?,?,?,?)",
                arrayOf(id, turn.getString("turn"), turn.getString("task"), turn.getString("answer"), restored(turn.getString("state")), image(turn)))
        }
        val events = doc.getJSONArray("events")
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index)
            if (event.getString("kind") in setOf("chat_point", "point_removed", "directory_changed")) continue
            val data = event.getJSONObject("data")
            image(data)
            data.remove("receipt")
            // Device-local capture cache entries are not part of an archive. Its images are.
            data.remove("capture")
            db.execSQL("INSERT INTO events(session,turn,timeMs,kind,data) VALUES(?,?,?,?,?)",
                arrayOf(id, event.getString("turn"), event.getLong("timeMs"), event.getString("kind"), data.toString()))
        }
    }

    private fun restored(state: String) = if (state == "running" || state == "queued") "interrupted" else state
}
