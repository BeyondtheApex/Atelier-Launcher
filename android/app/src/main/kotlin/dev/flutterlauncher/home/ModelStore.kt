package dev.flutterlauncher.home

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.text.format.DateFormat
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.UUID

/** Management-owned model settings and resumable responses, excluded from Android backup. */
internal class ModelStore(private val context: Context) : SQLiteOpenHelper(context,
    File(context.noBackupFilesDir, "model-profiles.sqlite").path, null, 4), java.io.Closeable {
    init { setWriteAheadLoggingEnabled(true) }

    @JvmRecord
    data class Profile(val id: String, val name: String, val endpoint: String, val model: String,
        val streaming: Boolean, val tools: Boolean, val source: Boolean, val logs: Boolean, val images: Boolean,
        val secret: ByteArray, val protocol: String, val budget: ContextBudget, val effort: String = "") {
        fun binding(): String = JSONArray().put(endpoint).put(model).put(protocol)
            .put(tools).put(source).put(logs).put(images).toString()

        @Throws(JSONException::class)
        fun publicInfo(): JSONObject = JSONObject().put("id", id).put("name", name).put("endpoint", endpoint)
            .put("protocol", protocol).put("model", model).put("contextLength", budget.contextLength)
            .put("maxOutputTokens", budget.maxOutputTokens).put("streaming", streaming)
            .put("tools", tools).put("vision", images).put("allowSource", source).put("allowLogs", logs)
    }

    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) addBudget(db)
        if (oldVersion < 3) addDefaultModel(db)
        if (oldVersion < 4) addEffort(db)
    }

    private fun addEffort(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE profiles ADD COLUMN effort TEXT NOT NULL DEFAULT ''")
    }

    fun setEffort(id: String, effort: String) {
        require(effort in AgentReasoning.options)
        writableDatabase.execSQL("UPDATE profiles SET effort=? WHERE id=?", arrayOf(effort, id))
    }

    private fun addDefaultModel(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE agent_default(slot INTEGER PRIMARY KEY CHECK(slot=1), profile TEXT NOT NULL)")
    }

    fun defaultModel(): String? = readableDatabase.rawQuery("SELECT profile FROM agent_default", null).use {
        if (it.moveToFirst()) it.getString(0) else null
    }

    fun setDefaultModel(id: String) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO agent_default(slot,profile) VALUES(1,?)", arrayOf(id))
    }

    private fun addBudget(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE profiles ADD COLUMN contextLength INTEGER NOT NULL DEFAULT " + ContextBudget.DEFAULT_WINDOW)
        db.execSQL("ALTER TABLE profiles ADD COLUMN maxOutputTokens INTEGER NOT NULL DEFAULT " + ContextBudget.DEFAULT_OUTPUT)
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE profiles(id TEXT PRIMARY KEY,name TEXT NOT NULL,endpoint TEXT NOT NULL,model TEXT NOT NULL,
            streaming INTEGER NOT NULL,tools INTEGER NOT NULL,source INTEGER NOT NULL,logs INTEGER NOT NULL,
            images INTEGER NOT NULL,secret BLOB NOT NULL,protocol TEXT NOT NULL)""")
        addBudget(db)
        addDefaultModel(db)
        addEffort(db)
        db.execSQL("""CREATE TABLE jobs(id INTEGER PRIMARY KEY,project TEXT NOT NULL,request TEXT NOT NULL,digest TEXT NOT NULL,
            endpoint TEXT NOT NULL,model TEXT NOT NULL,summary TEXT NOT NULL,created INTEGER NOT NULL,state TEXT NOT NULL,
            error TEXT,usage TEXT,UNIQUE(project,request))""")
        db.execSQL("""CREATE TABLE parts(job INTEGER NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,
            seq INTEGER NOT NULL,delta TEXT NOT NULL,PRIMARY KEY(job,seq)) WITHOUT ROWID""")
    }

    private fun fail(code: String, reason: Int): Nothing = throw HostError(code, context.getString(reason))
    private fun endpoint(text: String): String {
        val uri = try { URI.create(text.trim()).normalize() } catch (_: IllegalArgumentException) { null }
        if (uri?.host != null && uri.userInfo == null && uri.fragment == null && uri.query == null) {
            val local = uri.host.equals("localhost", true) || uri.host == "127.0.0.1"
            if (uri.scheme.equals("https", true) || local && uri.scheme.equals("http", true)) return uri.toASCIIString()
        }
        fail("invalid_endpoint", R.string.studio_endpoint)
    }

    private fun Cursor.profile() = Profile(getString(0), getString(1), getString(2), getString(3),
        getInt(4) != 0, getInt(5) != 0, getInt(6) != 0, getInt(7) != 0, getInt(8) != 0,
        getBlob(9), getString(10), ContextBudget(getInt(11), getInt(12)), getString(13))

    fun profiles(): List<Profile> = readableDatabase.rawQuery("SELECT * FROM profiles ORDER BY name,id", null).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.profile()) }
    }
    operator fun get(id: String): Profile = readableDatabase.rawQuery("SELECT * FROM profiles WHERE id=?", arrayOf(id)).use {
        if (!it.moveToFirst()) fail("model_missing", R.string.studio_model_missing)
        it.profile()
    }
    fun requireCurrentRequest(submitted: Profile) {
        val current = get(submitted.id)
        if (current.binding() != submitted.binding() || !current.secret.contentEquals(submitted.secret)) {
            fail("profile_changed", R.string.studio_model_changed)
        }
    }

    fun save(previous: Profile?, name: String, url: String, model: String, key: String, clearKey: Boolean,
        streaming: Boolean, tools: Boolean, source: Boolean, logs: Boolean, images: Boolean, protocol: String, budget: ContextBudget, effort: String = "") {
        require(effort in AgentReasoning.options)
        if (name.isBlank() || model.isBlank()) fail("invalid_argument", R.string.studio_model_required)
        val endpoint = endpoint(url)
        val id = previous?.id ?: UUID.randomUUID().toString()
        val secret = when {
            clearKey -> byteArrayOf()
            key.isNotEmpty() || previous == null -> {
                if (key.any { it.code !in 33..126 }) fail("invalid_argument", R.string.studio_invalid_key)
                ModelVault.encrypt(context, id, endpoint, key)
            }
            previous.secret.isNotEmpty() && previous.endpoint != endpoint -> fail("credential_error", R.string.studio_endpoint_key)
            else -> previous.secret
        }
        writableDatabase.execSQL("INSERT OR REPLACE INTO profiles VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf(id, name.trim(), endpoint, model.trim(), streaming, tools, source, logs, images, secret, protocol,
                budget.contextLength, budget.maxOutputTokens, effort))
    }

    fun remove(id: String) { writableDatabase.delete("profiles", "id=?", arrayOf(id)) }

    fun recover() {
        val db = writableDatabase
        db.execSQL("UPDATE jobs SET state='error',error='interrupted' WHERE state='running'")
        val cutoff = System.currentTimeMillis() - 7L * 86400000
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("DELETE FROM parts WHERE job IN (SELECT id FROM jobs WHERE created<?)", arrayOf(cutoff))
            db.execSQL("UPDATE jobs SET state='expired',usage=NULL WHERE created<? AND state!='expired'", arrayOf(cutoff))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun begin(project: String, request: String, digest: String, profile: Profile, summary: String): Long {
        writableDatabase.execSQL("INSERT INTO jobs(project,request,digest,endpoint,model,summary,created,state) VALUES(?,?,?,?,?,?,?,'running')",
            arrayOf<Any?>(project, request, digest, profile.endpoint, profile.model, summary, System.currentTimeMillis()))
        return find(project, request, digest)
    }

    fun find(project: String, request: String, digest: String?): Long =
        readableDatabase.rawQuery("SELECT id,digest FROM jobs WHERE project=? AND request=?", arrayOf(project, request)).use {
            if (!it.moveToFirst()) return@use -1L
            if (digest != null && digest != it.getString(1)) fail("revision_conflict", R.string.studio_id_conflict)
            it.getLong(0)
        }
    fun setSummary(id: Long, summary: String) =
        writableDatabase.execSQL("UPDATE jobs SET summary=? WHERE id=?", arrayOf<Any>(summary, id))

    fun append(id: Long, seq: Int, delta: String) =
        writableDatabase.execSQL("INSERT INTO parts VALUES(?,?,?)", arrayOf<Any?>(id, seq, delta))
    fun finish(id: Long, state: String, error: String?, usage: JSONObject?) =
        writableDatabase.execSQL("UPDATE jobs SET state=?,error=?,usage=? WHERE id=? AND state='running'",
            arrayOf<Any?>(state, error, usage?.toString(), id))

    @Throws(JSONException::class)
    fun page(project: String, request: String, cursor: Int): JSONObject {
        if (cursor < 0) fail("invalid_argument", R.string.studio_invalid_cursor)
        val db = readableDatabase
        return db.rawQuery("SELECT id,state,error,usage FROM jobs WHERE project=? AND request=?", arrayOf(project, request)).use { row ->
            if (!row.moveToFirst()) fail("request_missing", R.string.studio_missing_request)
            var state = row.getString(1)
            val reply = JSONObject().put("requestId", request)
            if (!row.isNull(2)) reply.put("error", row.getString(2))
            if (!row.isNull(3)) reply.put("usage", JSONObject(row.getString(3)))
            val text = StringBuilder()
            var next = cursor
            db.rawQuery("SELECT seq,delta FROM parts WHERE job=? AND seq>? ORDER BY seq LIMIT 33",
                arrayOf(row.getLong(0).toString(), cursor.toString())).use { parts ->
                while (parts.moveToNext()) {
                    if (text.length >= 16000 || parts.position == 32) {
                        state = "running"
                        break
                    }
                    text.append(parts.getString(1))
                    next = parts.getInt(0)
                }
            }
            reply.put("state", state).put("delta", text.toString()).put("cursor", next)
        }
    }

    fun history(context: Context): List<String> {
        val names = ShellProjects(context).list().associate { it.id() to it.name() } +
            (ProfileStore.BUILTIN to context.getString(R.string.ui_built_in_portrait_desktop))
        return readableDatabase.rawQuery("SELECT created,project,endpoint,model,summary,state,error FROM jobs ORDER BY id DESC LIMIT 50", null).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val project = rows.getString(1)
                    val stamp = DateFormat.format("MM-dd HH:mm", rows.getLong(0))
                    val error = if (rows.isNull(6)) "" else " · " + rows.getString(6)
                    add(stamp.toString() + " · " + rows.getString(5) + error + "\n" + (names[project] ?: project) + " → " +
                        rows.getString(2) + "\n" + rows.getString(3) + " · " + rows.getString(4))
                }
            }
        }
    }
}
