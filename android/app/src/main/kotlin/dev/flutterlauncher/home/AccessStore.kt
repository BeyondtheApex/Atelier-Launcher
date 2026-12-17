package dev.flutterlauncher.home

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

/** Device-local audit shared across host processes. Entries omit provider data and arguments. */
internal class AccessStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "host-access.db", null, 4), java.io.Closeable {
    init { setWriteAheadLoggingEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE audit(id INTEGER PRIMARY KEY, project TEXT NOT NULL, time INTEGER NOT NULL,
            operation TEXT NOT NULL, outcome TEXT NOT NULL)""")
        db.execSQL("CREATE INDEX audit_project ON audit(project,id)")
        db.execSQL("""CREATE TABLE selections(project TEXT NOT NULL, reference TEXT NOT NULL, uri TEXT NOT NULL,
            PRIMARY KEY(project,reference), UNIQUE(project,uri))""")
        db.execSQL("CREATE TABLE permissions(name TEXT PRIMARY KEY, blocked INTEGER NOT NULL)")
        onUpgrade(db, 1, 4)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1..3 && newVersion == 4) { "Unknown access database upgrade $oldVersion -> $newVersion" }
        if (oldVersion == 1) {
            db.execSQL("ALTER TABLE selections ADD COLUMN display_name TEXT")
            db.execSQL("CREATE TABLE binding_identity(id INTEGER PRIMARY KEY CHECK(id=1), nonce TEXT NOT NULL)")
            db.execSQL("INSERT INTO binding_identity VALUES(1,lower(hex(randomblob(16))))")
        }
        if (oldVersion <= 2) {
            db.execSQL("ALTER TABLE audit ADD COLUMN receipt TEXT")
            db.execSQL("""CREATE TABLE effect_requests(project TEXT NOT NULL,profile TEXT NOT NULL,request TEXT NOT NULL,
                operation TEXT NOT NULL,fingerprint TEXT NOT NULL,time INTEGER NOT NULL,
                outcome TEXT NOT NULL DEFAULT 'unconfirmed',audit_state TEXT NOT NULL DEFAULT 'pending',
                empty_reply INTEGER NOT NULL DEFAULT 0,automatic INTEGER NOT NULL,
                PRIMARY KEY(project,profile,request)) WITHOUT ROWID""")
            db.execSQL("CREATE INDEX effects_recent ON effect_requests(project,time DESC)")
        }
        db.execSQL("ALTER TABLE audit ADD COLUMN profile TEXT")
    }

    fun calendarNamespace(project: String): String {
        val nonce = DatabaseUtils.stringForQuery(readableDatabase, "SELECT nonce FROM binding_identity WHERE id=1", null)
        return "$nonce/$project"
    }

    @JvmOverloads
    fun record(project: String, operation: String, outcome: String, receipt: String? = null, scope: String? = null) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("INSERT INTO audit(project,time,operation,outcome,receipt,profile) VALUES(?,?,?,?,?,?)",
                arrayOf<Any?>(project, System.currentTimeMillis(), operation, outcome, receipt, scope))
            db.execSQL("""DELETE FROM audit WHERE project=? AND id<=(
                SELECT id FROM audit WHERE project=? ORDER BY id DESC LIMIT 1 OFFSET 512)""", arrayOf(project, project))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun history(project: String, previewSession: String? = null): List<Map<String, Any>> {
        val filter = if (previewSession == null) "" else " AND (profile=? OR profile GLOB ?)"
        val params = if (previewSession == null) listOf(project)
            else listOf(project, "preview:$previewSession", "preview.*/$previewSession/*")
        val query = """SELECT time,operation,outcome,receipt,'written',profile FROM audit WHERE project=?$filter AND receipt IS NULL
            UNION ALL SELECT time,operation,outcome,request,audit_state,profile FROM effect_requests WHERE project=?$filter
            ORDER BY time DESC LIMIT 100"""
        return readableDatabase.rawQuery(query, (params + params).toTypedArray()).use { rows ->
            buildList {
                while (rows.moveToNext()) add(buildMap {
                    put("timeMs", rows.getLong(0))
                    put("operation", rows.getString(1))
                    put("outcome", rows.getString(2))
                    put("auditState", rows.getString(4))
                    if (!rows.isNull(3)) put("requestId", rows.getString(3))
                    if (!rows.isNull(5)) put("profile", rows.getString(5))
                })
            }
        }
    }

    fun wasBlocked(permission: String): Boolean =
        readableDatabase.rawQuery("SELECT blocked FROM permissions WHERE name=?", arrayOf(permission)).use {
            it.moveToFirst() && it.getInt(0) != 0
        }

    fun setBlocked(permission: String, blocked: Boolean) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO permissions(name,blocked) VALUES(?,?)",
            arrayOf<Any>(permission, if (blocked) 1 else 0))
    }

    fun remember(project: String, uri: String, name: String?): String {
        val row = ContentValues().apply {
            put("project", project)
            put("uri", uri)
            put("reference", UUID.randomUUID().toString())
        }
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.insertWithOnConflict("selections", null, row, SQLiteDatabase.CONFLICT_IGNORE)
            if (name != null) db.execSQL("UPDATE selections SET display_name=? WHERE project=? AND uri=?",
                arrayOf(name, project, uri))
            val reference = DatabaseUtils.stringForQuery(db, "SELECT reference FROM selections WHERE project=? AND uri=?",
                arrayOf(project, uri))
            db.setTransactionSuccessful()
            return reference
        } finally { db.endTransaction() }
    }

    fun selected(project: String, reference: String): String =
        readableDatabase.rawQuery("SELECT uri FROM selections WHERE project=? AND reference=?", arrayOf(project, reference)).use {
            if (!it.moveToFirst()) throw HostError("unavailable", "联系人引用已失效，请重新选择")
            it.getString(0)
        }

    fun selectedInfo(project: String, reference: String): Map<String, String> =
        readableDatabase.rawQuery("SELECT display_name FROM selections WHERE project=? AND reference=?", arrayOf(project, reference)).use {
            if (!it.moveToFirst()) throw HostError("unavailable", "此联系人需要在当前设备上重新选择")
            if (it.isNull(0)) emptyMap() else mapOf("name" to it.getString(0))
        }
}
