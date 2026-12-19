package dev.flutterlauncher.home

import android.app.Activity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import android.app.Application
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.unit.dp
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.app.ActivityManager.TaskDescription
import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.util.IdentityHashMap

internal class AgentOverlay : Application.ActivityLifecycleCallbacks {
    enum class Mode(val label: Int) {
        PREPARATION(R.string.ui_preparing_jit_preview), WORKSPACE(R.string.ui_project_workspace),
        DESKTOP(R.string.ui_aot_desktop), JIT(R.string.ui_jit_preview), AOT(R.string.ui_aot_preview), ICONS(R.string.icons_manager)
    }
    @JvmRecord data class Scope(val project: String, val profile: String?, val mode: Mode, val tools: List<String>, val nativePanel: Boolean) {
        fun modeLabel(context: Context) = context.getString(mode.label)
        fun description(context: Context) = context.getString(R.string.studio_scope, modeLabel(context), project, profile ?: context.getString(R.string.studio_inactive))
    }

    data class Appearance(val origin: ShellOrigin, val visible: Boolean, val agent: Bitmap?, val icon: Bitmap?)
    private class Entry {
        var appearance by mutableStateOf<Appearance?>(null)
        var launchDescription: TaskDescription? = null
        var primaryColor = 0
        var loading: Job? = null
        var dock: FloatingDock? = null
        var panel: AgentPanel? = null
        var scope: Scope? = null
    }

    companion object {
        private val entries = IdentityHashMap<Activity, Entry>()
        @JvmStatic fun scope(context: Context, project: String, profile: String?, mode: Mode) = Scope(project, profile, mode,
            (if (project == ProfileStore.BUILTIN) ProjectTools.BUILTIN_READ + listOf("packages.shared", "packages.createShared", "files.applyPatch") + AutomationTools.builtinRuntime else HostOperations.get(context).agentTools + SourceTools.names + GitAgentTools.names + AutomationTools.names) + AgentHostTools.panelTools, true)

        @JvmStatic fun keyboardWindow(activity: Activity): View =
            entries[activity]?.panel?.takeIf { it.isOpen }?.decor() ?: activity.window.decorView

        @JvmStatic fun keyboardVisible(activity: Activity): Boolean {
            val root = keyboardWindow(activity)
            if (Build.VERSION.SDK_INT >= 30) root.rootWindowInsets?.let { return it.isVisible(WindowInsets.Type.ime()) }
            val frame = Rect().also(root::getWindowVisibleDisplayFrame)
            return activity.window.decorView.rootView.height - frame.bottom > 100 * activity.resources.displayMetrics.density
        }

        fun appearance(activity: Activity) = entries.getOrPut(activity, ::Entry).appearance

        @JvmStatic fun taskDescription(activity: Activity, original: TaskDescription): TaskDescription {
            val entry = entries[activity] ?: return original
            entry.primaryColor = original.primaryColor
            val state = entry.appearance ?: return entry.launchDescription ?: original
            return state.icon?.let { TaskDescription(state.origin.name, it, original.primaryColor) } ?: original
        }

        private fun current(activity: Activity): Scope {
            if (activity is HomeActivity) return activity.agentScope()
            if (activity is IconManagerActivity) return scope(activity, activity.project, activity.profile, Mode.ICONS)
            if (activity is JitPreparationActivity) return scope(activity, requireNotNull(activity.intent.getStringExtra(AotPreviewActivity.PROJECT)),
                activity.intent.getStringExtra("draft"), Mode.PREPARATION)
            val inspected = when (activity) {
                is BackupsActivity -> activity.agentProject()
                is ManagerActivity, is ProfilesActivity, is PackagesActivity, is ProjectAccessActivity, is ProjectOutputActivity,
                is BuildActivity, is WorkspaceHistoryActivity, is WallpaperActivity -> activity.intent.getStringExtra("project")
                else -> null
            }
            val origin = appearance(activity)?.origin
            if (origin != null && origin.preview && (inspected == null || inspected == origin.project))
                return scope(activity, origin.project, origin.profile, if (origin.mode == "JIT") Mode.JIT else Mode.AOT)
            return ProfileStore(activity).use {
                val desktop = DesktopDeployment.active(it.readableDatabase)
                if (inspected != null && inspected != desktop.project()) scope(activity, inspected, null, Mode.WORKSPACE)
                else scope(activity, desktop.project(), desktop.profile(), Mode.DESKTOP)
            }
        }

        @JvmStatic fun open(activity: Activity, declared: Set<String>?) {
            val entry = entries.getOrPut(activity, ::Entry)
            val current = current(activity)
            val scope = if (declared == null) current else current.copy(tools = current.tools.filter { it in declared }, nativePanel = false)
            if (entry.scope != scope) {
                entry.panel?.close()
                entry.scope = scope
                entry.panel = AgentPanel(activity, scope)
            }
            entry.panel?.open()
        }

        private fun refresh(activity: Activity) {
            if (activity.isFinishing || activity.isDestroyed || activity is PinRequestActivity) return
            val entry = entries.getOrPut(activity, ::Entry)
            val owner = activity as? LifecycleOwner ?: return
            entry.loading?.cancel()
            entry.loading = owner.lifecycleScope.launch {
                val state = try { withContext(Dispatchers.IO) {
                    ProfileStore(activity).use { store ->
                        val origin = ShellOrigin.read(activity, store)
                        Appearance(origin, StudioSettings.enabled(store, origin.project, origin.preview),
                            StudioSettings.art(store, StudioSettings.AGENT)?.bitmap(), StudioSettings.art(store, origin.project)?.bitmap())
                    }
                }
                } catch (cancel: CancellationException) { throw cancel }
                catch (failure: Exception) {
                    android.util.Log.w("AgentOverlay", "Unable to read project presentation", failure)
                    return@launch
                }
                if (activity.isDestroyed || activity.isFinishing) return@launch
                val resetIcon = entry.appearance?.icon != null || entry.launchDescription != null
                entry.appearance = state
                entry.launchDescription = null
                if (state.icon != null || resetIcon) activity.setTaskDescription(TaskDescription(state.origin.name, state.icon, entry.primaryColor))
                updateDock(activity, entry, state.visible)
            }
        }
        private fun updateDock(activity: Activity, entry: Entry, visible: Boolean) {
            if (activity is PreviewToolsHost || activity.findViewById<WorkspaceWindow>(R.id.studio_workspace_window) != null) return
            if (visible && entry.dock == null) entry.dock = FloatingDock(activity) { drag ->
                Surface(drag, shape = CircleShape, color = MaterialTheme.colorScheme.surface) {
                    DockAction(R.string.studio_agent, R.drawable.studio_spark, entry.appearance?.agent) { open(activity, null) }
                }
            }
            entry.dock?.let { it.view.visibility = if (visible) View.VISIBLE else View.GONE; it.restore() }
        }

        @JvmStatic fun configurationChanged(activity: Activity) {
            refresh(activity)
            entries[activity]?.panel?.configurationChanged()
        }
    }

    override fun onActivityResumed(activity: Activity) {
        activity.window.decorView.post {
            refresh(activity)
        }
    }
    override fun onActivityPaused(activity: Activity) { entries[activity]?.panel?.pause() }
    override fun onActivityDestroyed(activity: Activity) {
        AgentImagePicker.release(activity)
        entries.remove(activity)?.let { it.panel?.close(); it.dock?.remove() }
    }
    private var listening = false
    override fun onActivityCreated(activity: Activity, state: Bundle?) {
        if (activity is JitPreparationActivity || activity is AotPreviewActivity) {
            val bytes = activity.intent.getByteArrayExtra(StudioSettings.LAUNCH_ICON)
            val label = activity.intent.getStringExtra(StudioSettings.LAUNCH_LABEL)
            if (bytes != null && label != null) {
                val icon = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                val description = TaskDescription(label, icon)
                entries.getOrPut(activity, ::Entry).launchDescription = description
                activity.setTaskDescription(description)
            }
        }
        if (listening) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                PreviewWindowProvider.notifyDock(context)
                entries.keys.toList().forEach(::refresh)
            }
        }
        ContextCompat.registerReceiver(activity.applicationContext, receiver, IntentFilter(StudioSettings.CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        listening = true
    }
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
}

@Composable internal fun DockAction(label: Int, icon: Int, artwork: android.graphics.Bitmap? = null, click: () -> Unit) {
    Box(Modifier.size(48.dp).clickable(onClick = click, role = androidx.compose.ui.semantics.Role.Button),
        contentAlignment = Alignment.Center) { StudioGlyph(artwork, icon, stringResource(label)) }
}
