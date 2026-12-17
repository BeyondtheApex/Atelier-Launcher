package dev.flutterlauncher.home

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import java.io.Closeable
import java.nio.file.Path
import java.util.Locale

/** Per-project cursors remain readable after the associated renderer stops. */
internal class PreviewDiagnostics(context: Context) : SQLiteOpenHelper(context,
    context.noBackupFilesDir.resolve("preview-diagnostics.sqlite").path, null, 1), Closeable {
    init { setWriteAheadLoggingEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, project TEXT NOT NULL, session TEXT NOT NULL," +
            "timeMs INTEGER NOT NULL, stage TEXT NOT NULL,severity TEXT NOT NULL,message TEXT NOT NULL," +
            "path TEXT,line INTEGER,columnNumber INTEGER,loadedRevision TEXT)")
        db.execSQL("CREATE INDEX project_events ON events(project,id)")
        db.execSQL("CREATE INDEX session_events ON events(project,session,id)")
    }
    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) { error("Unknown diagnostics database version") }

    fun record(project: String, session: String, stage: String, severity: String, text: String?, revision: String?, root: Path?) {
        try {
            val bounded = text?.take(65536) ?: stage
            val db = writableDatabase
            db.beginTransactionNonExclusive()
            try {
                val row = ContentValues().apply {
                    put("project", project)
                    put("session", session)
                    put("timeMs", System.currentTimeMillis())
                    put("stage", stage)
                    put("loadedRevision", revision)
                }
                var count = 0
                for (line in bounded.lineSequence()) {
                    val match = location.matchEntire(line) ?: continue
                    val (file, lineNo, column, level, message) = match.destructured
                    val source = file.trim()
                    val name = if (source.startsWith("file:")) Uri.parse(source).path else source
                    row.put("path", if (root == null) name else name?.removePrefix("$root/"))
                    row.put("line", lineNo.toLong())
                    row.put("columnNumber", column.toLong())
                    row.put("severity", level.lowercase(Locale.ROOT))
                    row.put("message", message)
                    db.insertOrThrow("events", null, row)
                    if (++count == 128) break
                }
                if (count == 0) {
                    row.put("message", bounded)
                    row.put("severity", severity)
                    db.insertOrThrow("events", null, row)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        } catch (error: SQLiteException) {
            android.util.Log.w("ShellPreview", "Could not persist preview diagnostics at $stage", error)
        }
    }

    fun latest(project: String): Long = DatabaseUtils.longForQuery(readableDatabase,
        "SELECT COALESCE(MAX(id),0) FROM events WHERE project=?", arrayOf(project))
    fun read(project: String, session: String?, after: Long, limit: Long) = page(project, session, after, limit, false)
    fun older(project: String, before: Long) = page(project, null, before, 20, true)

    private fun page(project: String, session: String?, boundary: Long, limit: Long, descending: Boolean): Map<String, Any> {
        if (boundary < 0 || limit !in 1..128) throw HostError("invalid_argument", "诊断游标须非负，每页可取 1 至 128 项")
        val filter = "project=? AND id" + (if (descending) "<?" else ">?") + (if (session == null) "" else " AND session=?")
        val args = listOfNotNull(project, boundary.toString(), session).toTypedArray()
        val events = mutableListOf<Map<String, Any>>()
        var cursor = boundary
        var more = false
        var characters = 0
        readableDatabase.query("events", columns, filter, args, null, null, if (descending) "id DESC" else "id",
            (limit + 1).toString()).use { rows ->
            while (rows.moveToNext()) {
                val length = rows.getString(5).length
                if (events.size.toLong() == limit || (events.isNotEmpty() && characters + length > 128 * 1024)) {
                    more = true
                    break
                }
                characters += length
                val row = mutableMapOf<String, Any>()
                for ((i, column) in columns.withIndex()) if (!rows.isNull(i)) {
                    row[column] = if (rows.getType(i) == Cursor.FIELD_TYPE_INTEGER) rows.getLong(i) else rows.getString(i)
                }
                val path = row["path"] as? String
                if (path != null && (path.startsWith("../") || path.startsWith("/"))) {
                    val relative = path.substringAfter("/files/projects/$project/", "")
                    if (relative.isNotEmpty() && !relative.startsWith("/") && "../" !in relative) row["path"] = relative
                }
                events.add(row)
                cursor = rows.getLong(0)
            }
        }
        return mapOf("items" to events, "cursor" to cursor, "more" to more)
    }

    private companion object {
        val columns = arrayOf("id", "session", "timeMs", "stage", "severity", "message", "path", "line", "columnNumber", "loadedRevision")
        val location = Regex("""^(.+?):(\d{1,9}):(\d{1,9}):\s*(Error|Warning|Context|Info):\s*(.*)$""", RegexOption.IGNORE_CASE)
    }
}
