package dev.atelier.launcher

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.*

internal object WallpaperDeployment {
    const val ACTIVE = "paper_active"
    const val PREVIOUS = "paper_previous"
    const val NEXT = "paper_next"
    private const val STARTING = "paper_starting"
    const val CHANGED = "dev.atelier.launcher.WALLPAPER_CHANGED"
    private fun clear(db: SQLiteDatabase, slot: String) {
        db.delete("deployment", "slot=?", arrayOf(slot))
    }

    fun valid(c: Context, db: SQLiteDatabase, v: DesktopDeployment.Version): Boolean {
        val dir = FormalBuilds.directory(c, v.project(), v.build())
        return ProfileStore.requireLive(db, v.profile()) == v.project() && BuildManifest.compatible(dir) && FormalBuilds.reviewed(db, dir) &&
            OutputTargets.build(dir).has(OutputTargets.PAPER) &&
            CapabilityReviews.additions(db, v.project(), v.build(), ShellCapabilities.load(dir.resolve("declarations.json"))).isEmpty()
    }

    fun choose(c: Context): DesktopDeployment.Version? = transaction(c) { db ->
        val failed = DesktopDeployment.get(db, STARTING)
        clear(db, STARTING)
        val next = DesktopDeployment.get(db, NEXT)
        clear(db, NEXT)
        val choice = listOfNotNull(next, DesktopDeployment.get(db, ACTIVE), DesktopDeployment.get(db, PREVIOUS))
            .firstOrNull { (it != failed || it == next) && runCatching { valid(c, db, it) }.getOrDefault(false) }
        if (choice != null) DesktopDeployment.put(db, STARTING, choice)
        choice
    }

    fun displayed(c: Context, v: DesktopDeployment.Version) = transaction(c) { db ->
        if (DesktopDeployment.get(db, STARTING) == v) {
            val current = DesktopDeployment.get(db, ACTIVE)
            if (current != null && current != v) DesktopDeployment.put(db, PREVIOUS, current)
            DesktopDeployment.put(db, ACTIVE, v)
            clear(db, STARTING)
        }
    }

    private fun <T> transaction(c: Context, body: (SQLiteDatabase) -> T): T = ProfileStore(c).use { store ->
        val db = store.writableDatabase
        db.beginTransaction()
        try { body(db).also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }

    fun review(activity: ComponentActivity, project: String, build: String, owner: String? = null, saved: () -> Unit = {}) {
        activity.lifecycleScope.launch {
            try {
                val dir = FormalBuilds.directory(activity, project, build)
                val digest = withContext(Dispatchers.IO) {
                    FormalBuilds.prepare(activity, project, build).also {
                        require(OutputTargets.build(dir).has(OutputTargets.PAPER))
                    }
                }
                val caps = ShellCapabilities.load(dir.resolve("declarations.json"))
                val window = activity.findViewById<WorkspaceWindow>(R.id.studio_workspace_window)
                window.confirm(WorkspaceConfirmation(activity.getString(R.string.publish_wallpaper),
                    listOf(activity.getString(R.string.paper_confirm), project, build, digest).joinToString("\n"),
                    R.string.formal_confirm_accept, R.string.ui_cancel, {
                        CapabilityReviewDialog.reviewCapabilities(activity, project, build, caps, {
                            transaction(activity) { db ->
                                check(FormalBuilds.recordReview(db, project, build, digest))
                            }
                            PaperPolicy.select(activity, owner, project, build)
                            saved()
                        }, Runnable {})
                    }, {}))
            } catch (e: Exception) {
                android.widget.Toast.makeText(activity, e.localizedMessage, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun open(c: ComponentActivity, builtin: Boolean = false, onReturn: (() -> Unit)? = null): Boolean {
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
            .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, ComponentName(c, if (builtin) FolioWallpaperService::class.java else FlutterWallpaperService::class.java))
        val opened = runCatching { c.startActivity(intent) }.isSuccess ||
            runCatching { c.startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)) }.isSuccess
        if (opened && onReturn != null) {
            var left = false
            c.lifecycle.addObserver(object : LifecycleEventObserver {
                override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                    if (event == Lifecycle.Event.ON_PAUSE) left = true
                    if (left && event == Lifecycle.Event.ON_RESUME) {
                        source.lifecycle.removeObserver(this)
                        onReturn()
                    }
                }
            })
        }
        return opened
    }
}
