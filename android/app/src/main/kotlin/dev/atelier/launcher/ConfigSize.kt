package dev.atelier.launcher

import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase

/** UTF-8 payload, distinct from allocated SQLite pages (which also contain indices and free space). */
internal object ConfigSize {
    fun payload(db: SQLiteDatabase, profile: String, instance: String? = null): Long {
        fun bytes(table: String, fields: String, column: String = "instance", key: String? = instance): Long {
            val where = if (key == null) "" else " AND $column=?"
            val args = if (key == null) arrayOf(profile) else arrayOf(profile, key)
            return DatabaseUtils.longForQuery(db,
                "SELECT COALESCE(SUM(length(CAST(($fields) AS BLOB))),0) FROM $table WHERE profile=?$where",args)
        }
        return bytes("scope_values","instance || name || value || kind") +
            bytes("asset_refs","instance || asset || name || mime") +
            bytes("db_refs","scope || name || file","scope",instance?.let { ScopedDatabases.component(it) }) +
            if (instance == null) bytes("widget_layout","placement || provider || user || label || state || height || sort_index || ifnull(widget,'') || ifnull(host,'')") else 0L
    }
}
