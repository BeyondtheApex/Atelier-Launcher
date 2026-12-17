package dev.flutterlauncher.home

import java.nio.charset.StandardCharsets

internal object ScopedSql {
    init { System.loadLibrary("launcher_database") }
    const val BEGIN = 0; const val COMMIT = 1; const val ROLLBACK = 2; const val VERSION = 3; const val SET_VERSION = 4; const val CHECK = 5
    @JvmStatic external fun open(file: String): Long
    @JvmStatic external fun close(db: Long)
    @JvmStatic external fun snapshot(source: Long, target: Long)
    @JvmStatic external fun control(db: Long, operation: Int, version: Int): Int
    @JvmStatic private external fun prepare(db: Long, sql: ByteArray, count: Int, query: Boolean): Long
    @JvmStatic external fun finish(stmt: Long)
    @JvmStatic private external fun bind(stmt: Long, index: Int, type: Int, integer: Long, real: Double, data: ByteArray?)
    @JvmStatic external fun next(stmt: Long): Boolean
    @JvmStatic external fun columns(stmt: Long): Int
    @JvmStatic external fun type(stmt: Long, index: Int): Int
    @JvmStatic external fun integer(stmt: Long, index: Int): Long
    @JvmStatic external fun real(stmt: Long, index: Int): Double
    @JvmStatic external fun bytes(stmt: Long, index: Int, name: Boolean): ByteArray
    @JvmStatic fun statement(db: Long, sql: String?, arguments: List<*>, query: Boolean): Long {
        if (sql.isNullOrBlank() || sql.length > 128 * 1024 || arguments.size > 512) throw HostError("invalid_argument", "SQL 或绑定参数超出范围")
        val stmt = prepare(db, sql.toByteArray(StandardCharsets.UTF_8), arguments.size, query)
        try {
            arguments.forEachIndexed { index, value -> when (value) {
                null -> bind(stmt, index + 1, 5, 0, 0.0, null)
                is Boolean -> bind(stmt, index + 1, 1, if (value) 1 else 0, 0.0, null)
                is Int, is Long -> bind(stmt, index + 1, 1, (value as Number).toLong(), 0.0, null)
                is Double -> if (value.isFinite()) bind(stmt, index + 1, 2, 0, value, null) else throw HostError("invalid_argument", "SQL 参数必须是文本、数字、布尔值、字节或 null")
                is String -> bind(stmt, index + 1, 3, 0, 0.0, value.toByteArray(StandardCharsets.UTF_8))
                is ByteArray -> bind(stmt, index + 1, 4, 0, 0.0, value)
                else -> throw HostError("invalid_argument", "SQL 参数必须是文本、数字、布尔值、字节或 null")
            } }
            return stmt
        } catch (failure: Throwable) {
            finish(stmt)
            throw failure
        }
    }
}
