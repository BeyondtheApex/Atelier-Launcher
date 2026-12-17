package dev.flutterlauncher.home

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.IOException
import java.util.UUID

internal object ProjectCreations {
    data class Request(val callerValue: String?, val requestValue: String?, val nameValue: String?, val cloneSourceValue: Boolean) {
        init {
            if (callerValue == null || requestValue == null || !requestValue.matches(Regex("[A-Za-z0-9_-]{1,128}")) || nameValue == null || nameValue.trim().isEmpty() || nameValue.trim().length > 128)
                throw HostError("invalid_argument", "项目名称或请求 ID 无效")
        }
        fun caller() = callerValue!!
        fun request() = requestValue!!
        fun name() = nameValue!!.trim()
        fun cloneSource() = cloneSourceValue
    }
    private data class Entry(val id: String, val complete: Boolean)
    @JvmStatic fun createTable(db: SQLiteDatabase) { db.execSQL("CREATE TABLE project_creations(caller TEXT NOT NULL,request TEXT NOT NULL,name TEXT NOT NULL,clone INTEGER NOT NULL,target TEXT NOT NULL UNIQUE,complete INTEGER NOT NULL,PRIMARY KEY(caller,request))") }
    private fun read(db: SQLiteDatabase, key: Request): Entry? = db.rawQuery("SELECT name,clone,target,complete FROM project_creations WHERE caller=? AND request=?", arrayOf(key.caller(), key.request())).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        if (cursor.getString(0) != key.name() || (cursor.getInt(1) != 0) != key.cloneSource()) throw HostError("request_conflict", "此请求 ID 已用于其他项目操作")
        Entry(cursor.getString(2), cursor.getInt(3) != 0)
    }
    @JvmStatic fun completed(context: Context, key: Request): String? = ProfileStore(context).use { store -> read(store.readableDatabase, key)?.takeIf { it.complete }?.id }
    @JvmStatic @Throws(IOException::class) fun publish(context: Context, key: Request): String =
        publish(context, key, if (key.cloneSource()) key.caller() else null)

    private val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val remoteChanges: kotlinx.coroutines.flow.SharedFlow<Unit> get() = changes

    @Synchronized fun remote(context: Context, device: String, request: String, name: String,
                             source: String?, authorize: (String) -> String): String {
        val grant = source?.let(authorize)
        val key = Request("link:$device:${source.orEmpty()}", request, name, source != null)
        return publish(context, key, source, device, grant)
    }

    private fun publish(context: Context, key: Request, source: String?, device: String? = null,
                        sourceGrant: String? = null): String = ProfileStore(context).use { store ->
        val db = store.writableDatabase
        if (device != null && db.rawQuery(
            "SELECT 1 FROM project_creations WHERE request=? AND caller LIKE ? AND caller<>? LIMIT 1",
            arrayOf(key.request(), "link:$device:%", key.caller())).use { it.moveToFirst() })
            throw HostError("request_conflict", "Request ID already used with a different project")
        val saved = read(db, key)
        if (saved?.complete == true) return@use saved.id
        val id = saved?.id ?: UUID.randomUUID().toString()
        if (saved == null) db.execSQL("INSERT INTO project_creations VALUES(?,?,?,?,?,0)", arrayOf<Any?>(key.caller(), key.request(), key.name(), if (key.cloneSource()) 1 else 0, id))
        val projects = ShellProjects(context)
        if (!projects.installed(id)) projects.createWorkspace(key.name(), source, id)
        db.beginTransactionNonExclusive()
        try {
            if (device != null) {
                if (source != null && StudioSettings.remoteGrant(db, source) != sourceGrant)
                    throw HostError("project_not_shared", context.getString(R.string.link_denied))
                StudioSettings.grantRemote(db, id)
            }
            db.execSQL("UPDATE project_creations SET complete=1 WHERE target=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (device != null) changes.tryEmit(Unit)
        id
    }
}
