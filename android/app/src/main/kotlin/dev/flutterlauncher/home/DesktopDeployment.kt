package dev.flutterlauncher.home

import android.app.Activity
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.widget.Toast

/** The manager queues a reviewed version. Home confirms it after the first rendered frame. */
internal object DesktopDeployment {
    data class Version(private val profile: String, private val project: String, private val build: String) {
        fun profile() = profile
        fun project() = project
        fun build() = build
        fun sameCode(other: Version) = project == other.project && build == other.build
        companion object { @JvmStatic fun builtin() = Version("default", ProfileStore.BUILTIN, "") }
    }

    @JvmStatic fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE deployment (slot TEXT PRIMARY KEY, profile TEXT NOT NULL REFERENCES profiles(id), " +
            "project TEXT NOT NULL, build TEXT NOT NULL)")
        db.execSQL("CREATE TABLE profile_builds (profile TEXT PRIMARY KEY REFERENCES profiles(id), build TEXT NOT NULL)")
        db.execSQL("INSERT INTO deployment SELECT 'active',active,'builtin','' FROM desktop")
    }

    @JvmStatic fun get(db: SQLiteDatabase, slot: String): Version? =
        db.rawQuery("SELECT profile,project,build FROM deployment WHERE slot=?", arrayOf(slot)).use { rows ->
            if (rows.moveToFirst()) Version(rows.getString(0), rows.getString(1), rows.getString(2)) else null
        }

    fun active(db: SQLiteDatabase): Version = get(db, "active") ?: throw HostError("unavailable", "缺少当前桌面配置")

    @JvmStatic fun current(context: Context, project: String): Map<String, Any> {
        val slots = ProfileStore(context).use { store ->
            store.readableDatabase.rawQuery("SELECT slot,profile,build FROM deployment WHERE project=?", arrayOf(project)).use { rows ->
                buildMap { while (rows.moveToNext()) put(rows.getString(0), mapOf("profile" to rows.getString(1), "build" to rows.getString(2))) }
            }
        }
        return mapOf("project" to project, "slots" to slots)
    }

    fun put(db: SQLiteDatabase, slot: String, version: Version) {
        db.replaceOrThrow("deployment", null, ContentValues().apply {
            put("slot", slot)
            put("profile", version.profile())
            put("project", version.project())
            put("build", version.build())
        })
    }

    private fun usable(context: Context, db: SQLiteDatabase, version: Version?): Boolean {
        if (version == null) return false
        return try {
            if (version.project() != ProfileStore.requireLive(db, version.profile())) return false
            if (version.project() == ProfileStore.BUILTIN) return version.build().isEmpty()
            val directory = FormalBuilds.directory(context, version.project(), version.build())
            BuildManifest.compatible(directory) && OutputTargets.build(directory).has(OutputTargets.HOME) && FormalBuilds.reviewed(db, directory) &&
                CapabilityReviews.additions(db, version.project(), version.build(), ShellCapabilities.load(directory.resolve("declarations.json"))).isEmpty()
        } catch (_: Exception) { false }
    }

    @JvmStatic fun begin(store: ProfileStore, cold: Boolean): Version {
        val context = store.context()
        return try { choose(store, cold) } catch (error: Exception) {
            Log.e("DesktopDeployment", "无法准备桌面数据，恢复内置桌面", error)
            val db = store.writableDatabase
            val builtin = Version.builtin()
            db.beginTransactionNonExclusive()
            try {
                db.delete("deployment", "slot='pending'", null)
                put(db, "starting", builtin)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            Toast.makeText(context, context.getString(R.string.prepare_data_failed) + error.message, Toast.LENGTH_LONG).show()
            builtin
        }
    }

    private fun choose(store: ProfileStore, cold: Boolean): Version {
        val db = store.writableDatabase
        val context = store.context()
        db.beginTransaction()
        try {
            val active = get(db, "active")
            val starting = get(db, "starting")
            val candidate = get(db, "pending")?.takeIf { usable(context, db, it) } ?: run {
                val fallback = if (starting != null && starting == active) get(db, "previous") else active
                fallback?.takeIf { usable(context, db, it) } ?: Version.builtin()
            }
            db.delete("deployment", "slot='pending'", null)
            if (cold || candidate != starting) {
                val trial = db.rawQuery("SELECT profile FROM format_trials LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else null }
                trial?.let { ProfileFormats.abandon(store, it) }
                ProfileFormats.begin(store, candidate.profile(), DataFormat.formal(context, candidate.project(), candidate.build()))
            }
            put(db, "starting", candidate)
            db.setTransactionSuccessful()
            return candidate
        } finally { db.endTransaction() }
    }

    @JvmStatic fun confirm(db: SQLiteDatabase, candidate: Version) {
        db.beginTransaction()
        try {
            if (candidate == get(db, "starting")) {
                val active = get(db, "active")
                if (active != null && active != candidate) put(db, "previous", active)
                put(db, "active", candidate)
                db.execSQL("UPDATE desktop SET active=? WHERE singleton=1", arrayOf(candidate.profile()))
                db.execSQL("INSERT OR REPLACE INTO profile_builds VALUES (?,?)", arrayOf(candidate.profile(), candidate.build()))
                db.delete("deployment", "slot='starting'", null)
                db.delete("format_trials", "profile=?", arrayOf(candidate.profile()))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @JvmStatic fun forProfile(db: SQLiteDatabase, id: String): Version =
        db.rawQuery("SELECT p.project,COALESCE(b.build,'') FROM formal_profiles p " +
            "LEFT JOIN profile_builds b ON p.id=b.profile WHERE p.id=?", arrayOf(id)).use { rows ->
            require(rows.moveToFirst()) { "桌面配置已移除" }
            Version(id, rows.getString(0), rows.getString(1))
        }

    @JvmStatic fun projectProfile(db: SQLiteDatabase, project: ShellProjects.Project): String {
        val profile = "project-" + project.id()
        db.execSQL("INSERT OR IGNORE INTO profiles VALUES (?,?,?)", arrayOf(profile, project.id(), project.name()))
        return profile
    }

    private fun desktopPid(context: Context) = context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
        .firstOrNull { it.uid == Process.myUid() && it.processName == context.packageName + ":desktop" }?.pid ?: 0

    @JvmStatic fun activateReviewed(manager: Activity, version: Version) = activateReviewed(manager, version, null, null)

    @JvmStatic fun activateReviewed(manager: Activity, version: Version, request: RuntimeActions.Action?, reviewedDigest: String?): Boolean {
        val restart = ProfileStore(manager).use { profiles ->
            val db = profiles.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                if (request?.operation == "runtime.rollback" &&
                    (request.baseline != RuntimeActions.rollbackBaseline(db, request.project) || version != get(db, "previous")))
                    throw HostError("revision_conflict", "待恢复的桌面已经改变")
                if (reviewedDigest != null && !FormalBuilds.recordReview(db, version.project(), version.build(), reviewedDigest)) return false
                if (!usable(manager, db, version)) return false
                val current = get(db, "active")
                val needsRestart = current == null || !version.sameCode(current) || get(db, "starting") != null
                put(db, "pending", version)
                db.setTransactionSuccessful()
                needsRestart
            } finally { db.endTransaction() }
        }
        val home = HomeActivity.homeIntent(manager)
        val oldPid = if (restart) desktopPid(manager) else 0
        if (oldPid == 0) manager.startActivity(home) else {
            Process.killProcess(oldPid)
            kotlin.concurrent.thread(name = "switch-desktop") {
                val deadline = SystemClock.elapsedRealtime() + 2000
                while (desktopPid(manager) == oldPid && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
                manager.runOnUiThread { if (!manager.isDestroyed) manager.startActivity(home) }
            }
        }
        return true
    }
}
