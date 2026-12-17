package dev.flutterlauncher.home

import io.flutter.plugin.common.MethodCall
import java.util.UUID

/** Simulated SQL lives only in bounded in-memory databases owned by this preview source. */
internal class SampleDatabases : AutoCloseable {
    private val databases = mutableMapOf<Pair<String, String>, Long>()
    private val handles = mutableMapOf<String, Pair<String, String>>()

    fun handle(call: MethodCall): Any? {
        val instance = StorageCalls.instance(call)
        if (call.method == "storage.openDatabase") {
            val key = instance to ScopedDatabases.databaseName(call, handles.size)
            val db = databases.getOrPut(key) {
                if (databases.size >= 16) throw HostError("busy", "模拟数据库数量已达上限")
                ScopedSql.open(":memory:")
            }
            val handle = UUID.randomUUID().toString()
            handles[handle] = key
            return mapOf("handle" to handle, "version" to ScopedSql.control(db, ScopedSql.VERSION, 0))
        }
        val handle = call.argument<String>("handle")
        val key = handles[handle]?.takeIf { it.first == instance } ?: ScopedDatabases.invalidHandle()
        val db = databases.getValue(key)
        return when (call.method) {
            "storage.query" -> ScopedDatabases.query(db, call)
            "storage.transaction" -> ScopedDatabases.transaction(db, call)
            "storage.closeDatabase" -> { handles.remove(handle); null }
            else -> throw IllegalArgumentException(call.method)
        }
    }

    override fun close() {
        handles.clear()
        databases.values.forEach(ScopedSql::close)
        databases.clear()
    }
}
