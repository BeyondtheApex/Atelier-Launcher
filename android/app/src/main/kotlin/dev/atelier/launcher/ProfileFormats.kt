package dev.atelier.launcher

import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import java.io.IOException
import java.util.UUID

/** The visible profile ID stays stable across formats. Checkpoints have no engine or Android bindings. */
internal object ProfileFormats {
    @JvmStatic fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE profile_formats(profile TEXT PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE," +
                "format INTEGER NOT NULL,epoch INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE format_checkpoints(owner TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE," +
                "format INTEGER NOT NULL,snapshot TEXT NOT NULL UNIQUE REFERENCES profiles(id) ON DELETE CASCADE," +
                "PRIMARY KEY(owner,format)) WITHOUT ROWID")
        db.execSQL("CREATE TRIGGER remove_format_snapshot AFTER DELETE ON format_checkpoints BEGIN " +
                "DELETE FROM profiles WHERE id=OLD.snapshot; END")
        db.execSQL("CREATE TABLE format_trials(profile TEXT PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE," +
                "prior INTEGER NOT NULL)")
        db.execSQL("CREATE VIEW formal_profiles AS SELECT * FROM profiles WHERE project!='@common' AND id NOT IN (SELECT draft FROM previews) " +
                "AND id NOT IN (SELECT snapshot FROM format_checkpoints)")
        db.execSQL("ALTER TABLE previews ADD COLUMN format_epoch INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE previews ADD COLUMN data_format INTEGER NOT NULL DEFAULT 1")
    }

    @JvmStatic fun current(db: SQLiteDatabase, profile: String) = DatabaseUtils.longForQuery(db,
        "SELECT COALESCE((SELECT format FROM profile_formats WHERE profile=?),1)", arrayOf(profile)).toInt()

    @JvmStatic fun epoch(db: SQLiteDatabase, profile: String) = DatabaseUtils.longForQuery(db,
        "SELECT COALESCE((SELECT epoch FROM profile_formats WHERE profile=?),0)", arrayOf(profile))

    @JvmStatic fun set(db: SQLiteDatabase, profile: String, format: Int) {
        db.execSQL("INSERT OR REPLACE INTO profile_formats VALUES(?,?,?)", arrayOf<Any>(profile, format, epoch(db, profile) + 1))
    }

    @JvmStatic fun snapshot(db: SQLiteDatabase, profile: String, format: Int): String? =
        db.rawQuery("SELECT snapshot FROM format_checkpoints WHERE owner=? AND format=?", arrayOf(profile, format.toString())).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun copyData(store: ProfileStore, from: String, to: String, restore: Boolean) {
        val db = store.writableDatabase
        for (table in listOf("asset_refs", "db_refs")) db.delete(table, "profile=?", arrayOf(to))
        if (restore) {
            ScopedValues.restoreFormat(db, from, to)
            UserAssets.changed(db, to)
        } else {
            db.delete("scope_revisions", "profile=?", arrayOf(to))
            ScopedValues.copy(db, from, to)
        }
        UserAssets.copy(db, from, to)
        DatabaseCatalog.copyLocked(store, from, to, false)
        WidgetPlacements.restoreFormat(db, from, to)
    }

    private fun checkpoint(store: ProfileStore, profile: String, format: Int) {
        val db = store.writableDatabase
        val saved = snapshot(db, profile, format) ?: ("format-" + UUID.randomUUID()).also {
            db.execSQL("INSERT INTO profiles SELECT ?,project,name FROM profiles WHERE id=?", arrayOf(it, profile))
            db.execSQL("INSERT INTO format_checkpoints VALUES(?,?,?)", arrayOf<Any>(profile, format, it))
        }
        copyData(store, profile, saved, false)
    }

    private fun startEmpty(db: SQLiteDatabase, profile: String) {
        for (table in listOf("scope_values", "asset_refs", "db_refs", "widget_layout"))
            db.delete(table, "profile=?", arrayOf(profile))
        db.execSQL("UPDATE scope_revisions SET revision=revision+1 WHERE profile=?", arrayOf(profile))
        UserAssets.changed(db, profile)
    }

    // The caller holds the transaction marking the candidate as starting, before any Dart writes.
    @JvmStatic @Throws(IOException::class)
    fun begin(store: ProfileStore, profile: String, next: Int) {
        val db = store.writableDatabase
        val prior = current(db, profile)
        if (prior == next) return
        DatabaseCatalog.Lease(store.context(), profile).use {
            checkpoint(store, profile, prior)
            val saved = snapshot(db, profile, next)
            when {
                saved != null -> copyData(store, saved, profile, true)
                next < prior -> startEmpty(db, profile)
                else -> db.execSQL("UPDATE scope_revisions SET revision=revision+1 WHERE profile=?", arrayOf(profile))
            }
            set(db, profile, next)
            db.execSQL("INSERT INTO format_trials VALUES(?,?)", arrayOf<Any>(profile, prior))
        }
    }

    @JvmStatic @Throws(IOException::class)
    fun abandon(store: ProfileStore, profile: String) {
        val db = store.writableDatabase
        val prior = db.rawQuery("SELECT prior FROM format_trials WHERE profile=?", arrayOf(profile)).use {
            if (!it.moveToFirst()) return
            it.getInt(0)
        }
        DatabaseCatalog.Lease(store.context(), profile).use {
            val saved = snapshot(db, profile, prior) ?: throw IOException("数据恢复点缺失")
            copyData(store, saved, profile, true)
            set(db, profile, prior)
            db.delete("format_trials", "profile=?", arrayOf(profile))
        }
    }
}
