package dev.atelier.launcher

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.flutter.plugin.common.MethodCall

/** Metadata can be listed. Binding another Profile always goes through manager confirmation. */
internal object ProfileCalls {
    @JvmStatic fun invoke(context: Context, project: String, call: MethodCall): Any? {
        if (call.method == "profiles.select") return RuntimeActions.submit(context, project,
            ProjectOperation(call.method, call.arguments as? Map<*, *> ?: emptyMap<String, Any>()))
        return ProfileStore(context).use { store ->
            if (call.method == "profiles.list") {
                val active = CommonProfiles.ensure(store, project)
                CommonProfiles.list(store.readableDatabase).sortedByDescending { it.id == active }.map { mapOf("id" to it.id, "name" to it.name) }
            }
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
            if (id != null) {
                CommonProfiles.checkOwner(db, id)
                val own = db.rawQuery("SELECT 1 FROM profile_requests WHERE project=? AND result=? AND operation IN ('profiles.create','profiles.clone')",
                    arrayOf(project, id)).use { it.moveToFirst() }
                if (!own && (call.method == "profiles.remove" || CommonProfiles.find(db,project) != id))
                    throw HostError("invalid_scope","只能复制当前绑定的 Profile 或管理本项目创建的 Profile")
            }
            val result = when (call.method) {
                "profiles.create" -> CommonProfiles.add(db, requireNotNull(name))
                "profiles.clone" -> CommonProfiles.add(db, requireNotNull(name), requireNotNull(id))
                "profiles.remove" -> {
                    if (db.delete("profiles","id=? AND project=? AND NOT EXISTS(SELECT 1 FROM profile_bindings WHERE owner=?)",
                        arrayOf(requireNotNull(id),CommonProfiles.OWNER,id)) != 1) throw HostError("in_use","Profile 仍在使用")
                    null
                }
                else -> throw HostError("unsupported", "未知的配置操作")
            }
            db.execSQL("INSERT INTO profile_requests VALUES(?,?,?,?,?,?)", arrayOf(project, request, call.method, id, name, result))
            db.setTransactionSuccessful()
            return result?.let { mapOf("id" to it) }
        } finally { db.endTransaction() }
    }
}
