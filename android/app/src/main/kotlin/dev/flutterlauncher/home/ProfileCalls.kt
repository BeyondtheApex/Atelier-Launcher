package dev.flutterlauncher.home

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.flutter.plugin.common.MethodCall

/** Explicit IDs select only live profiles of the authenticated project. */
internal object ProfileCalls {
    @JvmStatic fun invoke(context: Context, project: String, call: MethodCall): Any? {
        if (call.method == "profiles.select") return RuntimeActions.submit(context, project,
            ProjectOperation(call.method, call.arguments as? Map<*, *> ?: emptyMap<String, Any>()))
        return ProfileStore(context).use { store ->
            if (call.method == "profiles.list") store.forProject(project).map { mapOf("id" to it.id(), "name" to it.name()) }
            else change(store, project, call)
        }
    }

    @JvmStatic fun createReceipts(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE profile_requests(project TEXT NOT NULL,request TEXT NOT NULL,operation TEXT NOT NULL," +
            "source TEXT,name TEXT,result TEXT,PRIMARY KEY(project,request))")
    }

    private fun change(store: ProfileStore, project: String, call: MethodCall): Any? {
        val request = call.argument<String>("requestId")
        val id = call.argument<String>("profile")
        val name = call.argument<String>("name")
        if (request == null || !request.matches(Regex("[A-Za-z0-9_-]{1,128}"))) throw HostError("invalid_argument", "需要有效的请求 ID")
        val db = store.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.rawQuery("SELECT operation,source,name,result FROM profile_requests WHERE project=? AND request=?", arrayOf(project, request)).use {
                if (it.moveToFirst()) {
                    if (call.method != it.getString(0) || id != it.getString(1) || name != it.getString(2))
                        throw HostError("request_conflict", "此请求 ID 已用于其他配置操作")
                    return it.getString(3)?.let { result -> mapOf("id" to result) }
                }
            }
            if (id != null && ProfileStore.requireLive(db, id) != project) throw HostError("invalid_scope", "配置不属于本项目")
            val result = when (call.method) {
                "profiles.create" -> store.create(project, name)
                "profiles.clone" -> store.copy(id ?: throw HostError("invalid_argument", "缺少配置 ID"), name)
                "profiles.remove" -> { store.remove(project, id ?: throw HostError("invalid_argument", "缺少配置 ID")); null }
                else -> throw HostError("unsupported", "未知的配置操作")
            }
            db.execSQL("INSERT INTO profile_requests VALUES(?,?,?,?,?,?)", arrayOf(project, request, call.method, id, name, result))
            db.setTransactionSuccessful()
            return result?.let { mapOf("id" to it) }
        } finally { db.endTransaction() }
    }
}
