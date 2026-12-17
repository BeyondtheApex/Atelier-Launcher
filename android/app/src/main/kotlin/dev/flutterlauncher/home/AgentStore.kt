package dev.flutterlauncher.home

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class AgentStore(private val context: Context) : SQLiteOpenHelper(context, File(context.noBackupFilesDir, "agents.sqlite").path, null, 5), java.io.Closeable {
    @JvmRecord data class Session(val id: String, val project: String, val profile: String, val binding: String, val tools: List<String>,
        val state: String, val turn: String, val projects: JSONObject, val managed: Boolean)
    @JvmRecord data class RecoveryState(val files: Map<String, JSONObject>, val previews: Map<String, JSONObject>)
    @JvmRecord data class Memory(val cursor: Long, val prior: String, val older: String)
    init { setWriteAheadLoggingEnabled(true) }
    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE sessions(id TEXT PRIMARY KEY,project TEXT NOT NULL,profile TEXT NOT NULL,binding TEXT NOT NULL,
            tools TEXT NOT NULL,title TEXT NOT NULL,state TEXT NOT NULL,turn TEXT NOT NULL,updated INTEGER NOT NULL)""")
        db.execSQL("CREATE INDEX project_sessions ON sessions(project)")
        db.execSQL("""CREATE TABLE turns(session TEXT NOT NULL REFERENCES sessions(id),nonce TEXT NOT NULL,task TEXT NOT NULL,
            answer TEXT NOT NULL DEFAULT '',state TEXT NOT NULL,revisions TEXT NOT NULL DEFAULT '{}',PRIMARY KEY(session,nonce))""")
        db.execSQL("""CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT,session TEXT NOT NULL REFERENCES sessions(id),
            turn TEXT NOT NULL,timeMs INTEGER NOT NULL,kind TEXT NOT NULL,data TEXT NOT NULL)""")
        db.execSQL("CREATE INDEX session_events ON events(session,id)")
        onUpgrade(db, 2, 5)
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, next: Int) {
        if (old < 2) db.execSQL("ALTER TABLE turns ADD COLUMN revisions TEXT NOT NULL DEFAULT '{}'")
        if (old < 3) {
            db.execSQL("ALTER TABLE turns ADD COLUMN snapshot BLOB")
            db.execSQL("ALTER TABLE turns ADD COLUMN location TEXT")
            db.execSQL("ALTER TABLE sessions ADD COLUMN memory TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE sessions ADD COLUMN memoryCursor INTEGER NOT NULL DEFAULT 0")
        }
        if (old < 4) db.execSQL("ALTER TABLE turns ADD COLUMN image TEXT NOT NULL DEFAULT ''")
        if (old < 5) {
            db.execSQL("ALTER TABLE sessions ADD COLUMN projects TEXT")
            db.execSQL("ALTER TABLE sessions ADD COLUMN managed INTEGER NOT NULL DEFAULT 0")
        }
    }

    private fun grants(project: String, value: String?) = value?.let(::JSONObject)
        ?: JSONObject().put(project, if (project == ProfileStore.BUILTIN) "read" else "edit")

    private inline fun <T> transaction(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try { return block(db).also { db.setTransactionSuccessful() } }
        finally { db.endTransaction() }
    }

    fun configure(session: Session, projects: JSONObject, tools: List<String>) = transaction { db ->
        val selected = JSONArray(tools)
        db.execSQL("UPDATE sessions SET managed=1,projects=?,tools=? WHERE id=?", arrayOf(projects.toString(), selected.toString(), session.id))
        event(session.id, session.turn, "permissions", JSONObject().put("projects", projects).put("tools", selected))
    }

    fun image(session: String, nonce: String): String =
        readableDatabase.rawQuery("SELECT image FROM turns WHERE session=? AND nonce=?", arrayOf(session, nonce)).use {
            if (it.moveToFirst()) it.getString(0) else ""
        }

    fun snapshot(session: String, turn: String, bytes: ByteArray?) =
        writableDatabase.execSQL("UPDATE turns SET snapshot=? WHERE session=? AND nonce=?", arrayOf(bytes, session, turn))
    fun snapshot(session: String, turn: String): ByteArray? =
        readableDatabase.rawQuery("SELECT snapshot FROM turns WHERE session=? AND nonce=?", arrayOf(session, turn)).use {
            if (it.moveToFirst()) it.getBlob(0) else null
        }

    fun resume(session: Session, nonce: String, task: String, location: String) = transaction { db ->
        if (session.turn != nonce || session.state != "interrupted") fail("turn_changed", R.string.studio_agent_resume_changed)
        db.rawQuery("SELECT task,location FROM turns WHERE session=? AND nonce=?", arrayOf(session.id, nonce)).use {
            if (!it.moveToFirst() || it.getString(0) != task) fail("request_conflict", R.string.studio_agent_task_changed)
            if (!session.managed && it.getString(1) != location) snapshot(session.id, nonce, null)
        }
        db.execSQL("UPDATE turns SET state='queued' WHERE session=? AND nonce=?", arrayOf(session.id, nonce))
        db.execSQL("UPDATE sessions SET state='queued' WHERE id=?", arrayOf(session.id))
        event(session.id, nonce, "resumed", JSONObject())
        true
    }

    fun recovery(session: Session, turn: String): RecoveryState {
        val files = mutableMapOf<String, JSONObject>()
        val previews = mutableMapOf<String, JSONObject>()
        readableDatabase.rawQuery("SELECT revisions FROM turns WHERE session=? AND nonce=?", arrayOf(session.id, turn)).use {
            it.moveToFirst()
            files[session.project] = JSONObject(it.getString(0))
        }
        readableDatabase.rawQuery("SELECT data FROM events WHERE session=? AND turn=? AND kind='tool_result' ORDER BY id", arrayOf(session.id, turn)).use {
            while (it.moveToNext()) {
                val data = JSONObject(it.getString(0))
                val project = data.optString("project", session.project)
                if (data.has("previewSession")) previews[project + "/" + data.getString("previewSession")] = data.put("project", project)
                data.optJSONObject("revisions")?.let { revisions ->
                    val expected = files.getOrPut(project, ::JSONObject)
                    for (key in revisions.keys()) expected.put(key, revisions.getString(key))
                }
            }
        }
        return RecoveryState(files, previews)
    }

    fun priorOperations(session: String, nonce: String) = buildString {
        readableDatabase.rawQuery("""SELECT kind,data FROM events WHERE session=? AND turn=?
            AND kind IN ('tool_call','tool_result') ORDER BY id DESC LIMIT 24""", arrayOf(session, nonce)).use {
            while (it.moveToNext()) insert(0, it.getString(0) + " " + it.getString(1) + "\n")
        }
    }
    fun recover() = transaction { db ->
        db.execSQL("""INSERT INTO events(session,turn,timeMs,kind,data) SELECT id,turn,?,'interrupted','{"reason":"process_exit"}'
            FROM sessions WHERE state IN ('running','queued')""", arrayOf(System.currentTimeMillis()))
        db.execSQL("UPDATE sessions SET state='interrupted' WHERE state IN ('running','queued')")
        db.execSQL("UPDATE turns SET state='interrupted' WHERE state IN ('running','queued')")
    }

    @Throws(org.json.JSONException::class)
    fun session(project: String?, id: String): Session {
        val scope = if (project == null) "" else " AND project=? AND managed=0"
        return readableDatabase.rawQuery("SELECT id,project,profile,binding,tools,state,turn,projects,managed FROM sessions WHERE id=?" + scope,
            if (project == null) arrayOf(id) else arrayOf(id, project)).use { row ->
            if (!row.moveToFirst()) fail("session_missing", R.string.studio_agent_missing)
            Session(id, row.getString(1), row.getString(2), row.getString(3), strings(JSONArray(row.getString(4))),
                row.getString(5), row.getString(6), grants(row.getString(1), row.getString(7)), row.getInt(8) != 0)
        }
    }

    fun create(id: String, project: String, profile: String, binding: String, tools: List<String>, task: String) {
        writableDatabase.execSQL("INSERT INTO sessions(id,project,profile,binding,tools,title,state,turn,updated) VALUES(?,?,?,?,?,?,'ready','',?)",
            arrayOf<Any>(id, project, profile, binding, JSONArray(tools).toString(), task.take(120), System.currentTimeMillis()))
    }
    fun isFirstTurn(session: String, turn: String) =
        readableDatabase.rawQuery("SELECT nonce FROM turns WHERE session=? ORDER BY rowid LIMIT 1", arrayOf(session)).use {
            it.moveToFirst() && it.getString(0) == turn
        }

    fun begin(session: Session, nonce: String, task: String, revisions: String, location: String, image: String, background: String) = transaction { db ->
        db.rawQuery("SELECT task,revisions,image FROM turns WHERE session=? AND nonce=?", arrayOf(session.id, nonce)).use { row ->
            if (row.moveToFirst()) {
                if (row.getString(0) != task || row.getString(1) != revisions || row.getString(2) != image) fail("request_conflict", R.string.studio_agent_task_changed)
                return@transaction false
            }
        }
        if (session.state == "running" || session.state == "queued") fail("busy", R.string.studio_agent_busy)
        db.execSQL("INSERT INTO turns(session,nonce,task,revisions,location,image,state) VALUES(?,?,?,?,?,?,'queued')",
            arrayOf(session.id, nonce, task, revisions, location, image))
        db.execSQL("UPDATE sessions SET turn=?,state='queued',updated=? WHERE id=?", arrayOf<Any>(nonce, System.currentTimeMillis(), session.id))
        val message = JSONObject().put("text", task).put("image", image)
        if (image.isNotEmpty() && background in setOf("system", "sample")) message.put("background", background)
        event(session.id, nonce, "user", message)
        true
    }

    fun event(id: String, turn: String, kind: String, data: JSONObject) = writableDatabase.execSQL(
        "INSERT INTO events(session,turn,timeMs,kind,data) VALUES(?,?,?,?,?)", arrayOf<Any>(id, turn, System.currentTimeMillis(), kind, data.toString()))

    fun running(id: String, nonce: String) = transaction { db ->
        db.execSQL("UPDATE turns SET state='running' WHERE session=? AND nonce=?", arrayOf(id, nonce))
        db.execSQL("UPDATE sessions SET state='running' WHERE id=? AND turn=?", arrayOf(id, nonce))
    }

    fun turnUsage(session: String, turn: String): JSONObject {
        val totals = JSONObject()
        var detailed = false
        readableDatabase.rawQuery("""SELECT kind,data FROM events WHERE session=? AND turn=?
            AND kind IN ('context_budget','request_usage','interrupted') ORDER BY id""", arrayOf(session, turn)).use { rows ->
            while (rows.moveToNext()) {
                val kind = rows.getString(0)
                if (kind == "context_budget") { detailed = true; continue }
                var data = JSONObject(rows.getString(1))
                if (kind == "request_usage") detailed = true else {
                    if (detailed || data.optBoolean("cumulativeUsage")) continue
                    data = data.optJSONObject("usage") ?: continue
                }
                for (key in listOf("prompt_tokens", "completion_tokens", "total_tokens"))
                    if (data.has(key)) totals.put(key, totals.optLong(key) + data.getLong(key))
            }
        }
        return totals
    }

    fun requestCount(session: String, turn: String) = DatabaseUtils.longForQuery(readableDatabase,
        "SELECT COUNT(*) FROM events WHERE session=? AND turn=? AND kind IN ('model_start','retry')", arrayOf(session, turn))

    fun finish(id: String, nonce: String, state: String, answer: String, detail: JSONObject) = transaction { db ->
        event(id, nonce, state, detail)
        db.execSQL("UPDATE turns SET snapshot=CASE WHEN ?='interrupted' THEN snapshot END,state=?,answer=? WHERE session=? AND nonce=?",
            arrayOf(state, state, answer, id, nonce))
        db.execSQL("UPDATE sessions SET state=?,updated=? WHERE id=? AND turn=?", arrayOf<Any>(state, System.currentTimeMillis(), id, nonce))
    }

    fun delete(context: Context, session: Session) {
        val images = transaction { db ->
            val ids = mutableSetOf<String>()
            db.rawQuery("SELECT data FROM events WHERE session=? AND kind IN ('user','tool_result')", arrayOf(session.id)).use { rows ->
                while (rows.moveToNext()) JSONObject(rows.getString(0)).optString("image").takeIf(String::isNotEmpty)?.let(ids::add)
            }
            for (table in listOf("events", "turns")) db.delete(table, "session=?", arrayOf(session.id))
            db.delete("sessions", "id=?", arrayOf(session.id))
            db.rawQuery("""SELECT data FROM events JOIN sessions ON sessions.id=events.session
                WHERE project=? AND kind IN ('user','tool_result')""", arrayOf(session.project)).use { rows ->
                while (ids.isNotEmpty() && rows.moveToNext()) ids.remove(JSONObject(rows.getString(0)).optString("image"))
            }
            ids
        }
        images.forEach { AgentImages.file(context, session.project, it).delete() }
    }

    fun recentStart(session: String, turn: String, available: Long, tokens: ModelTokens): Long {
        var first = Long.MAX_VALUE
        var remaining = available
        var images = 0
        readableDatabase.rawQuery("""SELECT rowid,task,answer,image FROM turns WHERE session=? AND nonce<>?
            AND rowid>(SELECT memoryCursor FROM sessions WHERE id=?) ORDER BY rowid DESC""", arrayOf(session, turn, session)).use {
            while (it.moveToNext()) {
                if (it.getString(3).isNotEmpty()) {
                    if (++images > 3) break
                    remaining -= 1024
                }
                remaining -= 24L + tokens.countTokens(it.getString(1)) + tokens.countTokens(it.getString(2))
                if (remaining < 0) break
                first = it.getLong(0)
            }
        }
        return first
    }

    fun memory(session: String, turn: String, recentStart: Long, budget: ContextBudget, tokens: ModelTokens): Memory {
        val (start, prior) = readableDatabase.rawQuery("SELECT memoryCursor,memory FROM sessions WHERE id=?", arrayOf(session)).use {
            it.moveToFirst()
            it.getLong(0) to tokens.excerpt(it.getString(1), budget.summaryLimit().toLong())
        }
        var cursor = start
        var remaining = (budget.compressionThreshold() - tokens.countTokens(prior) - 128).coerceAtLeast(1)
        val older = buildString {
            readableDatabase.rawQuery("""SELECT rowid,task,answer,state FROM turns WHERE session=? AND nonce<>?
                AND rowid>? AND rowid<? ORDER BY rowid""", arrayOf(session, turn, start.toString(), recentStart.toString())).use { rows ->
                while (rows.moveToNext()) {
                    val item = "User: " + rows.getString(1) + "\nAssistant (" + rows.getString(3) + "): " + rows.getString(2) + "\n"
                    val size = tokens.countTokens(item)
                    if (isNotEmpty() && size > remaining) break
                    append(item)
                    cursor = rows.getLong(0)
                    remaining -= size
                    if (remaining <= 0) break
                }
            }
        }
        return Memory(cursor, prior, older)
    }

    fun remember(session: String, cursor: Long, summary: String) = writableDatabase.execSQL(
        "UPDATE sessions SET memoryCursor=?,memory=? WHERE id=? AND memoryCursor<?", arrayOf<Any>(cursor, summary, session, cursor))

    fun conversation(session: String, nonce: String, recentStart: Long, system: String): JSONArray {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        readableDatabase.rawQuery("""SELECT task,answer,state,image FROM turns WHERE session=? AND nonce<>? AND rowid>=?
            AND rowid>(SELECT memoryCursor FROM sessions WHERE id=?) ORDER BY rowid""", arrayOf(session, nonce, recentStart.toString(), session)).use {
            while (it.moveToNext()) {
                messages.put(JSONObject().put("role", "user").put("content", it.getString(0)).put("image", it.getString(3)))
                val answer = it.getString(1).ifEmpty { "Previous turn: " + it.getString(2) + ". Check the current workspace before continuing." }
                messages.put(JSONObject().put("role", "assistant").put("content", answer))
            }
        }
        return messages
    }

    fun events(session: Session, after: Long, limit: Int): JSONObject {
        if (after < 0 || limit !in 1..100) fail("invalid_argument", R.string.studio_agent_page)
        val items = JSONArray()
        var cursor = after
        var size = 0
        var more = false
        readableDatabase.rawQuery("SELECT id,turn,timeMs,kind,data FROM events WHERE session=? AND id>? ORDER BY id LIMIT ?",
            arrayOf(session.id, after.toString(), (limit + 1).toString())).use { rows ->
            while (rows.moveToNext()) {
                val data = rows.getString(4)
                if (items.length() == limit || (items.length() > 0 && size + data.length > 64000)) { more = true; break }
                cursor = rows.getLong(0)
                items.put(JSONObject().put("id", cursor).put("turn", rows.getString(1)).put("timeMs", rows.getLong(2))
                    .put("kind", rows.getString(3)).put("data", JSONObject(data)))
                size += data.length
            }
        }
        return JSONObject().put("session", session.id).put("turn", session.turn).put("state", session.state).put("profile", session.profile)
            .put("imageOwner", session.project).put("projects", session.projects).put("tools", JSONArray(session.tools))
            .put("items", items).put("cursor", cursor).put("more", more)
    }

    fun history(project: String?, allowed: List<String>, before: Long): JSONObject {
        val items = JSONArray()
        var next = 0L
        val scope = if (project == null) "" else " AND project=? AND managed=0"
        readableDatabase.rawQuery("SELECT rowid,id,title,state,updated,tools,profile,project,projects FROM sessions WHERE rowid<?" + scope + " ORDER BY rowid DESC",
            if (project == null) arrayOf(before.toString()) else arrayOf(before.toString(), project)).use { rows ->
            while (rows.moveToNext()) {
                if (project != null && strings(JSONArray(rows.getString(5))).any { name ->
                    name !in allowed && !(DartAgentTools.provided(name) && "agent.registerTool" in allowed)
                }) continue
                if (items.length() == 40) { next = items.getJSONObject(39).getLong("cursor"); break }
                items.put(JSONObject().put("cursor", rows.getLong(0)).put("session", rows.getString(1)).put("title", rows.getString(2))
                    .put("state", rows.getString(3)).put("updatedMs", rows.getLong(4)).put("profile", rows.getString(6))
                    .put("projects", grants(rows.getString(7), rows.getString(8))))
            }
        }
        return JSONObject().put("items", items).put("next", next)
    }

    private fun fail(code: String, label: Int): Nothing = throw HostError(code, context.getString(label))
    companion object {
        @JvmStatic fun strings(array: JSONArray): List<String> = List(array.length()) { array.getString(it) }
    }
}
