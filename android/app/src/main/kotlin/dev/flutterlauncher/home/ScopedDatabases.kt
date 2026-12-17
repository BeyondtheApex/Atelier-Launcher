package dev.flutterlauncher.home

import android.content.Context
import android.database.DatabaseUtils
import android.os.SystemClock
import io.flutter.plugin.common.MethodCall
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

/** A handle is local to an engine, profile and component instance. */
internal class ScopedDatabases(context: Context, private val profile: String) : AutoCloseable {
    private val context = context.applicationContext
    private val catalog = lazy { ProfileStore(this.context) }
    private val handles = mutableMapOf<String, Handle>()

    private class Handle(val scope: String, val name: String) {
        var file: String? = null
        var db = 0L
        fun attach(context: Context, selected: String, create: Boolean) {
            if (selected == file) return
            val path = DatabaseCatalog.path(context, selected)
            if (!create && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                throw HostError("database_corrupt", "已登记的业务库文件丢失")
            val opened = ScopedSql.open(path.toString())
            replace(selected, opened)
        }
        fun replace(selected: String, opened: Long) {
            if (db != 0L) ScopedSql.close(db)
            db = opened
            file = selected
        }
    }

    @Throws(IOException::class) fun handle(call: MethodCall): Any? {
        val scope = component(StorageCalls.instance(call))
        val opening = call.method == "storage.openDatabase"
        val key = if (opening) UUID.randomUUID().toString() else call.argument<String>("handle")
        val handle = if (opening) Handle(scope, databaseName(call, handles.size))
            else handles[key]?.takeIf { it.scope == scope } ?: invalidHandle()
        if (call.method == "storage.closeDatabase") {
            handles.remove(key)
            ScopedSql.close(handle.db)
            return null
        }
        try {
            DatabaseCatalog.Lease(context, profile).use {
                val db = catalog.value.writableDatabase
                val writing = call.method == "storage.transaction"
                db.beginTransactionNonExclusive()
                var create = false
                val selected: String
                val shared: Boolean
                try {
                    if (DatabaseUtils.longForQuery(db, "SELECT EXISTS(SELECT 1 FROM profiles WHERE id=?)", arrayOf(profile)) == 0L)
                        throw HostError("invalid_scope", "此引擎的配置已经关闭")
                    DatabaseCatalog.migrate(context, db, profile)
                    selected = DatabaseCatalog.lookup(db, profile, scope, handle.name) ?: run {
                        if (!opening) throw HostError("invalid_scope", "业务库已随配置替换，请重新打开")
                        create = true
                        DatabaseCatalog.stage(db, profile)
                    }
                    shared = writing && DatabaseCatalog.shared(db, selected)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }

                handle.attach(context, selected, create)
                if (create) DatabaseCatalog.set(db, profile, scope, handle.name, selected)
                if (opening) {
                    val version = ScopedSql.control(handle.db, ScopedSql.VERSION, 0)
                    handles[requireNotNull(key)] = handle
                    return mapOf("handle" to key, "version" to version)
                }
                if (!writing) return query(handle.db, call)
                if (!shared) return transaction(handle.db, call)

                val copy = DatabaseCatalog.stage(db, profile)
                var next = ScopedSql.open(DatabaseCatalog.path(context, copy).toString())
                try {
                    ScopedSql.snapshot(handle.db, next)
                    val result = transaction(next, call)
                    DatabaseCatalog.set(db, profile, scope, handle.name, copy)
                    handle.replace(copy, next)
                    next = 0
                    return result
                } finally {
                    if (next != 0L) {
                        ScopedSql.close(next)
                        DatabaseCatalog.discardFile(context, copy)
                        db.delete("db_staging", "file=?", arrayOf(copy))
                    }
                }
            }
        } catch (error: Exception) {
            if (opening && handle.db != 0L) ScopedSql.close(handle.db)
            throw error
        }
    }

    override fun close() {
        handles.values.forEach { ScopedSql.close(it.db) }
        handles.clear()
        if (catalog.isInitialized()) catalog.value.close()
    }

    companion object {
        @JvmStatic fun component(identity: String) = WorkspaceFiles.revision(identity.toByteArray())
        fun invalidHandle(): Nothing = throw HostError("invalid_scope", "数据库句柄不属于当前实例")
        fun databaseName(call: MethodCall, open: Int): String {
            val name = call.argument<String>("name")
            if (name == null || !name.matches(Regex("[A-Za-z0-9_-]{1,80}")))
                throw HostError("invalid_argument", "逻辑库名需要 1 至 80 个字母、数字、横线或下划线")
            if (open >= 16) throw HostError("busy", "请先关闭不用的数据库句柄")
            return name
        }
        private fun number(value: Number?, fallback: Int, min: Int, max: Int = Int.MAX_VALUE): Int {
            if (value == null) return fallback
            if (value.toLong() !in min.toLong()..max.toLong()) throw HostError("invalid_argument", "参数超出范围")
            return value.toInt()
        }

        fun query(db: Long, call: MethodCall): Map<String, Any> {
            val offset = number(call.argument("offset"), 0, 0)
            val limit = number(call.argument("limit"), 64, 1, 256)
            val stmt = ScopedSql.statement(db, call.argument("sql"), call.argument<List<*>>("args").orEmpty(), true)
            try {
                val columns = List(ScopedSql.columns(stmt)) { ScopedSql.bytes(stmt, it, true).toString(Charsets.UTF_8) }
                val rows = mutableListOf<List<Any?>>()
                fun page(more: Boolean) = mapOf("columns" to columns, "rows" to rows, "more" to more)
                repeat(offset) { if (!ScopedSql.next(stmt)) return page(false) }
                var used = 0
                while (rows.size < limit && ScopedSql.next(stmt)) {
                    val row = ArrayList<Any?>(columns.size)
                    for (i in columns.indices) {
                        val value: Any? = when (val type = ScopedSql.type(stmt, i)) {
                            1 -> ScopedSql.integer(stmt, i)
                            2 -> ScopedSql.real(stmt, i)
                            3, 4 -> {
                                val bytes = ScopedSql.bytes(stmt, i, false)
                                used += bytes.size
                                if (type == 3) bytes.toString(Charsets.UTF_8) else bytes
                            }
                            else -> null
                        }
                        used += 8
                        if (used > 2 * 1024 * 1024) {
                            if (rows.isEmpty()) throw HostError("too_large", "单行结果超过 2 MiB")
                            return page(true)
                        }
                        row.add(value)
                    }
                    rows.add(row)
                }
                return page(rows.size == limit && ScopedSql.next(stmt))
            } finally { ScopedSql.finish(stmt) }
        }

        fun transaction(db: Long, call: MethodCall): Map<String, Int> {
            val steps = call.argument<List<Map<*, *>>>("statements")
            if (steps == null || steps.size > 128) throw HostError("invalid_argument", "每批至多 128 条 SQL")
            val expected = number(call.argument("expectedVersion"), -1, 0)
            val next = number(call.argument("newVersion"), -1, 0)
            if (next >= 0 && (expected < 0 || next <= expected))
                throw HostError("invalid_argument", "迁移需要指定原版本及更高的新版本")
            ScopedSql.control(db, ScopedSql.BEGIN, 0)
            try {
                val version = ScopedSql.control(db, ScopedSql.VERSION, 0)
                if (expected >= 0 && version != expected) throw HostError("revision_conflict", "数据库版本已变化")
                val started = SystemClock.elapsedRealtime()
                for (step in steps) {
                    if (SystemClock.elapsedRealtime() - started > 5000) throw HostError("query_timeout", "数据库事务执行超时")
                    val stmt = ScopedSql.statement(db, step["sql"] as String?, (step["args"] as List<*>?).orEmpty(), false)
                    try { ScopedSql.next(stmt) } finally { ScopedSql.finish(stmt) }
                }
                if (next >= 0) ScopedSql.control(db, ScopedSql.SET_VERSION, next)
                ScopedSql.control(db, ScopedSql.COMMIT, 0)
                return mapOf("version" to if (next < 0) version else next, "statements" to steps.size)
            } catch (error: Throwable) {
                ScopedSql.control(db, ScopedSql.ROLLBACK, 0)
                throw error
            }
        }
    }
}
