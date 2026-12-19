package dev.flutterlauncher.home

import android.app.Activity
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*

internal data class WorkspaceConfirmation(
    val title: String, val message: String, val yes: Int, val no: Int,
    val accept: () -> Unit, val cancel: () -> Unit
)

/** Reviews the exact declarations and contributors that the engine will verify on load. */
internal object CapabilityReviewDialog {
    fun reviewDesktopSwitch(
        activity: ComponentActivity, version: DesktopDeployment.Version,
        proceed: (String?) -> Unit = { digest ->
            if (!DesktopDeployment.activateReviewed(activity, version, null, digest)) {
                Toast.makeText(activity, R.string.rebuild_project, Toast.LENGTH_LONG).show()
            }
        },
        reject: Runnable = Runnable {}
    ) {
        fun switch(digest: String?) {
            val window = activity.findViewById<WorkspaceWindow>(R.id.studio_workspace_window)
            window.desktopSetup.beforeLeaving(version.project() == ProfileStore.BUILTIN) { proceed(digest) }
        }
        if (version.project() == ProfileStore.BUILTIN) { format(activity, version, { switch(null) }, reject); return }
        activity.lifecycleScope.launch {
            try {
                val context = activity.applicationContext
                val (digest, caps) = withContext(Dispatchers.IO) {
                    val hash = FormalBuilds.prepare(context, version.project(), version.build())
                    require(OutputTargets.build(FormalBuilds.directory(context, version.project(), version.build())).has(OutputTargets.HOME)) { "Missing launcher entry point" }
                    hash to ShellCapabilities.load(FormalBuilds.directory(context, version.project(), version.build()).resolve("declarations.json"))
                }
                if (activity.isFinishing) return@launch
                val confirm = WorkspaceConfirmation(activity.getString(R.string.formal_confirm_title),
                    activity.getString(R.string.formal_confirm_message, version.project(), version.build(), digest),
                    R.string.formal_confirm_accept, R.string.ui_cancel, {
                        reviewCapabilities(activity, version.project(), version.build(), caps,
                            { format(activity, version, { switch(digest) }, reject) }, reject)
                    }, reject::run)
                activity.findViewById<WorkspaceWindow>(R.id.studio_workspace_window).confirm(confirm)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { toast(activity, error); reject.run() }
        }
    }

    fun before(activity: ComponentActivity, project: String, build: String?, proceed: Runnable, reject: Runnable = Runnable {}) {
        reviewCapabilities(activity, project, build, null, proceed, reject)
    }

    fun reviewCapabilities(activity: ComponentActivity, project: String, build: String?, frozen: ShellCapabilities?,
                                   proceed: Runnable, reject: Runnable) {
        if (project == ProfileStore.BUILTIN) { proceed.run(); return }
        val context = activity.applicationContext
        activity.lifecycleScope.launch {
            try {
                val (caps, additions) = withContext(Dispatchers.IO) {
                    val caps = frozen ?: if (build != null) CapabilityReviews.built(context, project, build) else DraftTransfer(context, project).capabilities()
                    val added = ProfileStore(context).use { CapabilityReviews.additions(it.readableDatabase, project, build, caps) }
                    if (added.isEmpty()) CapabilityReviews.remember(context, project, caps)
                    caps to added
                }
                if (activity.isFinishing) return@launch
                if (additions.isEmpty()) { proceed.run(); return@launch }
                val labels = HostOperations.displayDescriptions(activity)
                val message = buildString {
                    for ((operation, owners) in additions) {
                        appendLine(operation + " · " + owners.joinToString(activity.getString(R.string.studio_list_separator)))
                        appendLine(labels[operation] ?: activity.getString(R.string.ui_interface_unavailable_in_this_host_version))
                    }
                    appendLine()
                    append(activity.getString(R.string.access_explanation))
                }
                val prompt = WorkspaceConfirmation(activity.getString(R.string.review_added), message, R.string.allow_scope, R.string.ui_reject, {
                    activity.lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) { CapabilityReviews.accept(context, project, caps) }
                            if (!activity.isFinishing) proceed.run()
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (error: Exception) { toast(activity, error) }
                    }
                }, reject::run)
                val host = activity.findViewById<WorkspaceWindow>(R.id.studio_workspace_window)
                if (host != null) host.confirm(prompt) else android.app.AlertDialog.Builder(activity)
                    .setTitle(prompt.title).setMessage(prompt.message)
                    .setPositiveButton(prompt.yes) { _, _ -> prompt.accept() }
                    .setNegativeButton(prompt.no) { _, _ -> prompt.cancel() }
                    .setOnCancelListener { prompt.cancel() }.show()
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { toast(activity, error) }
        }
    }

    private fun format(activity: ComponentActivity, version: DesktopDeployment.Version, accepted: Runnable, rejected: Runnable) {
        activity.lifecycleScope.launch {
            try {
                val context = activity.applicationContext
                val (prior, target, saved) = withContext(Dispatchers.IO) {
                    ProfileStore(context).use { store ->
                        val db = store.readableDatabase
                        val prior = ProfileFormats.current(db, version.profile())
                        val target = DataFormat.formal(context, version.project(), version.build())
                        Triple(prior, target, prior != target && ProfileFormats.snapshot(db, version.profile(), target) != null)
                    }
                }
                if (activity.isFinishing) return@launch
                if (prior == target) { accepted.run(); return@launch }
                val detail = when { saved -> R.string.old_format; target < prior -> R.string.empty_format; else -> R.string.new_format }
                activity.findViewById<WorkspaceWindow>(R.id.studio_workspace_window).confirm(WorkspaceConfirmation(
                    activity.getString(R.string.switch_format) + prior + " → " + target, activity.getString(detail) + activity.getString(R.string.keep_widgets),
                    R.string.continue_switch, R.string.ui_cancel, accepted::run, rejected::run))
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { toast(activity, error); rejected.run() }
        }
    }

    private fun toast(activity: Activity, error: Exception) {
        if (!activity.isFinishing) Toast.makeText(activity, error.localizedMessage ?: activity.getString(R.string.ui_operation_failed), Toast.LENGTH_LONG).show()
    }
}
