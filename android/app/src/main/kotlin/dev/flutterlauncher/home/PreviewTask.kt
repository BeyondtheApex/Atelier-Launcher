package dev.flutterlauncher.home

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import java.io.IOException

/** A slot owns one process-wide Flutter VM. Retire its previous task before starting a new one. */
internal object PreviewTask {
    private const val REMOTE_GRANT = "linkPreviewGrant"

    // Remote authorization applies only to this preview. Never persist a desktop capability review.
    fun requireAccess(context: Context, project: String, build: String?, capabilities: ShellCapabilities) {
        val grant = (context as? Activity)?.intent?.getStringExtra(REMOTE_GRANT)
        if (grant == null) CapabilityReviews.require(context, project, build, capabilities)
        else ProfileStore(context).use {
            if (StudioSettings.remoteGrant(it.readableDatabase, project) != grant)
                throw HostError("project_not_shared", context.getString(R.string.link_denied))
        }
    }

    fun slot(task: ActivityManager.AppTask) = ShellOrigin.slot(task.taskInfo)
    private fun tasks(context: Context) = requireNotNull(context.getSystemService(ActivityManager::class.java)).appTasks

    fun find(context: Context, jit: Boolean, project: String, draftId: String? = null) =
        matching(context, jit, project, draftId).firstOrNull()

    fun matching(context: Context, jit: Boolean, project: String, draftId: String? = null): List<ActivityManager.AppTask> {
        val mode = if (jit) "jit" else "aot"
        return tasks(context).filter { task ->
            val info = task.taskInfo ?: return@filter false
            val slot = ShellOrigin.slot(info)
            val intent = info.baseIntent
            if (!slot.startsWith(mode) || intent == null || (draftId != null && intent.getStringExtra("draft") != draftId)) false
            else if (intent.hasExtra(AotPreviewActivity.PROJECT)) intent.getStringExtra(AotPreviewActivity.PROJECT) == project
            else intent.getStringExtra("draft")?.let { draft ->
                ProfileStore(context).use { PreviewProfiles.owns(it, draft, project, slot) }
            } == true
        }
    }

    private fun available(context: Context, jit: Boolean): String {
        val first = if (jit) "jit" else "aot"
        val slots = listOf(first, first + "2")
        val records = tasks(context).groupBy(::slot)
        slots.firstOrNull { it !in records }?.let { return it }
        // A permission revocation kills the owner, but Android can keep the picker
        // and both preview tasks in Recents. A task record alone cannot own a VM.
        for (name in slots) {
            val previous = records.getValue(name)
            val starting = previous.any { task ->
                val launched = task.taskInfo?.baseIntent?.getLongExtra("previewLaunchElapsed", -1) ?: -1
                launched >= 0 && SystemClock.elapsedRealtime() - launched in 0L..15000L
            }
            if (!starting && pid(context, name) == 0) {
                previous.forEach { it.finishAndRemoveTask() }
                return name
            }
        }
        throw HostError("busy", "请先结束一个预览，再启动新实例")
    }

    private fun process(context: Context, slot: String) =
        context.getSystemService(ActivityManager::class.java)?.runningAppProcesses?.firstOrNull {
            it.uid == Process.myUid() && it.processName == "${context.packageName}:preview_$slot"
        }
    fun foreground(context: Context, slot: String) =
        process(context, slot)?.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    fun pid(context: Context, slot: String) = process(context, slot)?.pid ?: 0

    private fun prepare(context: Context, slot: String, existing: ActivityManager.AppTask?) {
        val old = pid(context, slot)
        existing?.finishAndRemoveTask()
        if (old == 0) return
        fun ended(timeout: Long): Boolean {
            val until = SystemClock.elapsedRealtime() + timeout
            while (pid(context, slot) == old && SystemClock.elapsedRealtime() < until) SystemClock.sleep(40)
            return pid(context, slot) != old
        }
        if (ended(if (existing == null) 0 else 3000)) return
        Process.killProcess(old)
        if (!ended(3000)) throw HostError("busy", "旧预览仍在关闭，请稍后重试")
    }

    @Synchronized fun replace(activity: Context, project: String, build: String?, source: String?,
                              expected: ActivityManager.AppTask?, jitArtifact: String? = null, expectedRevision: String? = null,
                              remoteGrant: String? = null, output: String? = null, previewId: String? = null) {
        val options = PreviewLayers.options(activity, project, build, output, previewId)
        if (previewId != null && expected == null && PreviewLayers.list(activity).any {
                it.getString(PreviewLayers.GROUP) == previewId && it.getString(PreviewLayers.ROLE) == output
            }) throw HostError("busy", "目标已经加载")
        val current = find(activity, build == null, project)
        if (previewId == null && current?.taskInfo?.persistentId != expected?.taskInfo?.persistentId)
            throw HostError("revision_conflict", activity.getString(R.string.ui_original_preview_ended_or_changed))
        val slot = expected?.let(::slot) ?: available(activity, build == null)
        if (slot.isEmpty()) throw HostError("revision_conflict", activity.getString(R.string.ui_original_preview_ended_or_changed))
        prepare(activity, slot, expected)
        if (activity is Activity && (activity.isFinishing || activity.isDestroyed)) throw HostError("unavailable", "管理窗口已关闭")
        val intent = launchIntent(activity, project, build, source, slot).putExtras(options)
        if (jitArtifact != null) intent.putExtra("jitArtifact", jitArtifact).putExtra("expectedRevision", expectedRevision)
        if (remoteGrant != null) intent.putExtra(REMOTE_GRANT, remoteGrant)
        try {
            activity.startActivity(intent)
            if (remoteGrant != null) {
                // Android may silently drop a background launch even when startActivity succeeds.
                val until = SystemClock.elapsedRealtime() + 5000
                do {
                    if (find(activity, build == null, project, intent.getStringExtra("draft"))?.taskInfo?.baseIntent?.getStringExtra("draft") ==
                        intent.getStringExtra("draft")) return
                    SystemClock.sleep(100)
                } while (SystemClock.elapsedRealtime() < until)
                throw HostError("preview_launch_blocked", activity.getString(R.string.link_launch_blocked))
            }
        } catch (error: RuntimeException) {
            ProfileStore(activity).use { PreviewProfiles.discard(it, intent.getStringExtra("draft")) }
            throw error
        }
    }

    @Synchronized fun stop(context: Context, jit: Boolean, expected: ActivityManager.AppTask?) {
        val info = expected?.taskInfo ?: throw HostError("preview_unavailable", "预览已结束")
        val slot = ShellOrigin.slot(info)
        if (!slot.startsWith(if (jit) "jit" else "aot") || tasks(context).none {
                val current = it.taskInfo ?: return@none false
                current.persistentId == info.persistentId && ShellOrigin.slot(current) == slot
            }) throw HostError("revision_conflict", "预览已改变")
        prepare(context, slot, expected)
    }

    private fun launchIntent(context: Context, project: String, build: String?, source: String?, slot: String): Intent {
        try {
            return ProfileStore(context).use { store ->
                val format = if (build == null) ShellProjects(context).get(project).catalog?.getInt(DataFormat.KEY) ?: DataFormat.project(ShellProjects(context).get(project).directory().toPath())
                    else DataFormat.built(context, project, build)
                val target = when (slot) {
                    "jit" -> JitPreparationActivity::class.java
                    "jit2" -> SecondJitPreparationActivity::class.java
                    "aot2" -> SecondAotPreviewActivity::class.java
                    else -> AotPreviewActivity::class.java
                }
                Intent(context, target).apply {
                    putExtra("previewSlot", slot)
                    putExtra("previewLaunchElapsed", SystemClock.elapsedRealtime())
                    putExtra(AotPreviewActivity.PROJECT, project)
                    putExtra(DataFormat.KEY, format)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                    StudioSettings.attachPreviewIdentity(this, store, project)
                    putExtra("draft", PreviewProfiles.open(store, project, source, slot, format))
                    if (build != null) putExtra(AotPreviewActivity.BUILD, build)
                }
            }
        } catch (error: IOException) { throw HostError("invalid_manifest", error.message) }
    }
}
