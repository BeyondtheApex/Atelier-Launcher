package dev.flutterlauncher.home

import android.app.Application
import android.content.Intent
import android.database.DatabaseUtils
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

internal enum class ProfileEdit(val title: Int) {
    Create(R.string.ui_new_profile), Rename(R.string.ui_rename), Copy(R.string.ui_copy_profile), Delete(R.string.ui_delete_profile)
}

internal data class ProfileItem(val id: String, val name: String, val wallpaper: Int, val active: Boolean)
internal data class ProfilePage(val projectName: String, val rows: List<ProfileItem>, val icons: Long)

internal class ProfilesState(private val app: Application) : AndroidViewModel(app) {
    var page by mutableStateOf<ProfilePage?>(null)
        private set
    var error by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var returnToList by mutableStateOf(false)
        private set

    fun load(project: String, profile: String?, edit: ProfileEdit? = null, name: String = "") {
        if (busy) return
        busy = true
        error = ""
        viewModelScope.launch {
            try {
                page = withContext(Dispatchers.IO) {
                    val builtin = project == ProfileStore.BUILTIN
                    if (!builtin && ProjectBackups.pending(app, project)) throw HostError("project_busy", app.getString(R.string.ui_project_recovery_in_progress))
                    val projectName = if (builtin) app.getString(R.string.ui_built_in_desktop) else ShellProjects(app).get(project).name()
                    ProfileStore(app).use { store ->
                        if (edit != null) {
                            val db = store.writableDatabase
                            db.beginTransactionNonExclusive()
                            try {
                                if (edit != ProfileEdit.Create && ProfileStore.requireLive(db, requireNotNull(profile)) != project)
                                    throw HostError("invalid_scope", app.getString(R.string.ui_profile_belongs_to_a_different_project))
                                when (edit) {
                                    ProfileEdit.Create -> store.create(project, name)
                                    ProfileEdit.Rename -> store.rename(requireNotNull(profile), name)
                                    ProfileEdit.Copy -> store.copy(requireNotNull(profile), name)
                                    ProfileEdit.Delete -> store.remove(project, requireNotNull(profile))
                                }
                                db.setTransactionSuccessful()
                            } finally { db.endTransaction() }
                        }
                        val active = store.active()
                        val rows = store.forProject(project).map { entry ->
                            val wall = when (ProfileWallpaper(app, store, entry.id()).read().mode()) {
                                "photo" -> R.string.ui_local_image
                                "gradient" -> R.string.ui_custom_gradient
                                else -> R.string.ui_system_wallpaper
                            }
                            ProfileItem(entry.id(), entry.displayName(app), wall, entry.id() == active)
                        }
                        val icons = if (profile == null) 0L else DatabaseUtils.longForQuery(store.readableDatabase,
                            "SELECT COUNT(*) FROM scope_values WHERE profile=? AND instance GLOB 'launcher-icon-set/*' AND name GLOB 'rev:*'", arrayOf(profile))
                        ProfilePage(projectName, rows, icons)
                    }
                }
                returnToList = edit == ProfileEdit.Copy || (profile != null && page?.rows?.none { it.id == profile } == true)
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { error = failure.localizedMessage ?: app.getString(R.string.ui_operation_failed) }
            finally { busy = false }
        }
    }
}

class ProfilesActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[ProfilesState::class.java] }
    private val project get() = requireNotNull(intent.getStringExtra("project"))
    private val profile get() = intent.getStringExtra("profile")
    private lateinit var shell: WorkspaceWindow
    private var edit by mutableStateOf<ProfileEdit?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        edit = savedInstanceState?.getString("edit")?.let(ProfileEdit::valueOf)
        shell = WorkspaceWindow(this) { Screen() }
        shell.title(getString(R.string.ui_desktop_profiles))
        if (profile == null) shell.action(R.drawable.studio_plus, R.string.ui_new_profile, true) { if (!model.busy) edit = ProfileEdit.Create }
        ManagerWindow.installShell(this, shell)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("edit", edit?.name)
    }

    override fun onResume() {
        super.onResume()
        model.load(project, profile)
    }

    @Composable private fun Screen() {
        val data = model.page
        val current = data?.rows?.find { it.id == profile }
        LaunchedEffect(data, model.returnToList) {
            if (model.returnToList) finish()
            if (data != null) {
                shell.subtitle(data.projectName)
                shell.title(current?.name ?: getString(R.string.ui_desktop_profiles))
            }
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            if (model.error.isNotEmpty()) {
                Text(model.error, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { model.load(project, profile) }) { Text(stringResource(R.string.ui_retry)) }
            }
            if (profile == null && data != null) WorkspaceSection(R.string.workspace_profiles) {
                data.rows.forEach { item ->
                    WorkspaceRow(R.drawable.studio_sliders, item.name, stringResource(item.wallpaper), {
                        startActivity(Intent(this@ProfilesActivity, ProfilesActivity::class.java).putExtra("project", project).putExtra("profile", item.id))
                    }, if (item.active) stringResource(R.string.studio_active_profile) else "")
                }
            }
            if (current != null) {
                WorkspaceSection(R.string.workspace_vis_storage) {
                    WorkspaceRow(R.drawable.studio_brush, stringResource(R.string.ui_wallpaper), stringResource(current.wallpaper), {
                        startActivity(WallpaperActivity.intent(this@ProfilesActivity, project, current.id, "settings"))
                    })
                    WorkspaceRow(R.drawable.studio_grid, stringResource(R.string.icons_manager), stringResource(R.string.studio_icon_total, data.icons), {
                        startActivity(IconManagerActivity.intent(this@ProfilesActivity, project, current.id))
                    })
                    WorkspaceRow(R.drawable.studio_archive, stringResource(R.string.ui_storage_and_backups), stringResource(R.string.studio_backup_summary), {
                        startActivity(Intent(this@ProfilesActivity, BackupsActivity::class.java).putExtra("project", project).putExtra("profile", current.id))
                    })
                }
                WorkspaceSection(R.string.workspace_actions) {
                    for ((action, icon, summary) in listOf(
                        Triple(ProfileEdit.Rename, R.drawable.studio_file, R.string.studio_rename_summary),
                        Triple(ProfileEdit.Copy, R.drawable.studio_copy, R.string.studio_copy_summary),
                        Triple(ProfileEdit.Delete, R.drawable.studio_trash, R.string.studio_remove_summary)
                    )) WorkspaceRow(icon, stringResource(action.title), stringResource(summary), { if (!model.busy) edit = action })
                }
            }
        }
        edit?.let { action ->
            if (action != ProfileEdit.Create && current == null) return@let
            val initial = when (action) {
                ProfileEdit.Create -> ""
                ProfileEdit.Copy -> stringResource(R.string.studio_copy_name, current?.name.orEmpty())
                else -> current?.name.orEmpty()
            }
            var name by rememberSaveable(action, profile) { mutableStateOf(initial) }
            WorkspaceDialog(onDismissRequest = { edit = null }, title = { Text(stringResource(action.title)) }, text = {
                if (action == ProfileEdit.Delete) Text(current!!.name + " · " + current.id + stringResource(R.string.ui_settings_and_widget_layouts_in_this_profile))
                else OutlinedTextField(name, { if (it.length <= 128) name = it }, singleLine = true, label = { Text(stringResource(R.string.ui_profile_name)) })
            }, confirmButton = {
                TextButton(enabled = !model.busy && (action == ProfileEdit.Delete || name.isNotBlank()), onClick = {
                    edit = null
                    model.load(project, profile, action, name)
                }) { Text(stringResource(if (action == ProfileEdit.Delete) R.string.ui_delete else R.string.ui_save)) }
            }, dismissButton = { TextButton(onClick = { edit = null }) { Text(stringResource(R.string.ui_cancel)) } })
        }
    }
}
