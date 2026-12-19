package dev.flutterlauncher.home

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.nio.file.Files

internal sealed interface PackagePrompt {
    data class Release(val item: LocalPackages.Release) : PackagePrompt
    data class Catalog(val rows: List<Map<String, Any>>) : PackagePrompt
    data class Details(val title: String, val body: String) : PackagePrompt
    data object CreateShared : PackagePrompt
    data class Shared(val name: String, val linked: Boolean, val used: Boolean) : PackagePrompt
    data class DeleteShared(val name: String) : PackagePrompt
    data class Directory(val release: LocalPackages.Release?) : PackagePrompt
    data class Plan(val operation: String, val name: String?, val constraint: String?, val digest: String, val body: String) : PackagePrompt
}

internal class PackagesState(private val app: Application) : AndroidViewModel(app) {
    private val library = LocalPackages(app)
    private var project: String? = null
    private var started = false
    var projectName by mutableStateOf("")
        private set
    var releases by mutableStateOf(emptyList<LocalPackages.Release>())
        private set
    var shared by mutableStateOf(emptyList<PackagePrompt.Shared>())
        private set
    var locked by mutableStateOf(emptyMap<String, String>())
        private set
    var message by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var prompt by mutableStateOf<PackagePrompt?>(null)

    fun start(target: String?) {
        if (started) return
        started = true
        project = target
        update(R.string.ui_loading_packages) { "" }
    }

    private fun <T> work(label: Int, task: () -> T, ready: (T) -> Unit) {
        if (busy) return
        busy = true
        prompt = null
        message = app.getString(label)
        viewModelScope.launch {
            try {
                val value = withContext(Dispatchers.IO) { task() }
                message = ""
                ready(value)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { message = app.getString(R.string.operation_error, error.localizedMessage) }
            finally { busy = false }
        }
    }

    private fun update(label: Int, action: () -> String) {
        work(label, {
            val notice = action()
            val catalog = library.list()
            val record = project?.takeUnless { it == ProfileStore.BUILTIN }?.let { ShellProjects(app).get(it) }
            val versions = record?.let(PackageCalls::lockedVersions).orEmpty()
            val links = project?.let { id ->
                val rows = DraftTransfer(app, id).metadata("packages.shared").getJSONArray("packages")
                List(rows.length()) { i ->
                    val item = rows.getJSONObject(i)
                    PackagePrompt.Shared(item.getString("name"), item.getBoolean("linked"), item.optBoolean("used"))
                }
            }.orEmpty()
            Triple(notice, catalog, Triple(record?.name().orEmpty(), versions, links))
        }) { (notice, catalog, details) ->
            shared = details.third
            releases = catalog
            projectName = details.first
            locked = details.second
            message = notice.ifEmpty { if (project == null && catalog.isEmpty()) app.getString(R.string.ui_no_packages_yet_import_a_zip_containing) else "" }
        }
    }

    fun create(name: String, version: String? = null) = update(R.string.ui_saving_dependencies) {
        val args = mutableMapOf("name" to name)
        if (version != null) args["version"] = version
        DraftTransfer(app, requireNotNull(project)).metadata("packages.createShared", args)
        name
    }

    fun grant(item: PackagePrompt.Shared, enabled: Boolean) = update(R.string.ui_saving_dependencies) {
        DraftTransfer(app, requireNotNull(project)).metadata("sources.grant", mapOf("name" to item.name, "enabled" to enabled))
        app.getString(if (enabled) R.string.shared_active else R.string.source_unlink) + " · " + item.name
    }

    fun deleteShared(name: String) = update(R.string.ui_saving_dependencies) {
        DraftTransfer(app, requireNotNull(project)).metadata("packages.removeShared", mapOf("name" to name))
        app.getString(R.string.shared_deleted, name)
    }

    fun import(uri: Uri) = update(R.string.ui_importing_package) {
        val item = library.importZip(uri)
        app.getString(R.string.ui_imported) + item.name() + " " + item.version()
    }
    fun saveDirectory(release: LocalPackages.Release?, path: String) {
        val target = requireNotNull(project)
        if (release == null) update(R.string.ui_checking_package_contents) {
            PackageCalls.invoke(app, target, ProjectOperation("packages.publishLocal", mapOf("path" to path)))
            app.getString(R.string.ui_version_published)
        } else update(R.string.ui_copying_source) {
            val saved = PackageCalls.invoke(app, target, ProjectOperation("packages.checkout", mapOf(
                "name" to release.name(), "version" to release.version(), "path" to path)))
            app.getString(R.string.ui_editable_source) + saved + app.getString(R.string.ui_after_editing_bump_the_pubspec_version_and)
        }
    }
    fun details(r: LocalPackages.Release) = work(R.string.ui_checking_references, {
        val usage = PackageCalls.usage(app, r.name(), r.version())
        buildString {
            append("SHA-256 ").append(r.digest())
            append(app.getString(R.string.ui_dependencies)).append(r.info().optJSONObject("dependencies") ?: "—")
            append(app.getString(R.string.ui_declarations)).append(r.info().optJSONArray("capabilities") ?: "—")
            if (NativeCatalog.linked(r)) append(app.getString(R.string.ui_bundled_in_this_apk_for_jit_and))
            else if (r.info().has("nativeRequirement")) append(app.getString(R.string.ui_host_integration_required)).append(r.info().optString("nativeRequirement"))
            append(app.getString(R.string.ui_projects_using_this_version))
            if (usage.isEmpty()) append(app.getString(R.string.ui_none))
            else usage.forEach { append('\n').append(it["title"]) }
        }
    }) { prompt = PackagePrompt.Details(r.name() + " " + r.version(), it) }

    fun catalog() = work(R.string.ui_loading_capabilities, { NativeCatalog.list(app) }) { prompt = PackagePrompt.Catalog(it) }

    fun compatibility() = work(R.string.ui_checking_locked_dependencies, { NativeCatalog.check(app, project ?: ProfileStore.BUILTIN) }) { report ->
        val text = if (report["compatible"] == true) app.getString(R.string.ui_project_is_compatible_with_this_apk_s)
        else (report["issues"] as List<*>).filterIsInstance<Map<*, *>>().joinToString("\n") {
            it["path"].toString() + " · " + it["version"] + "\n" + it["requirement"]
        }
        prompt = PackagePrompt.Details(app.getString(R.string.ui_check_native_dependencies), text)
    }

    fun plan(operation: String, name: String?, constraint: String?) = work(R.string.ui_resolving_offline_on_device, {
        PackageResolution.forProject(app, requireNotNull(project), operation, name, constraint, true, null)
    }) { result ->
        val packages = result["packages"] as Map<*, *>
        val text = buildString {
            append(app.getString(R.string.ui_locked_local_packages))
            if (packages.isEmpty()) append(app.getString(R.string.ui_none))
            packages.forEach { (n, item) -> append('\n').append(n).append(' ').append((item as Map<*, *>)["version"]) }
            append(app.getString(R.string.ui_added_capabilities)).append(result["addedCapabilities"])
            append(app.getString(R.string.ui_removed_capabilities)).append(result["removedCapabilities"])
            (result["addedSources"] as? Map<*, *>)?.forEach { (cap, owners) ->
                append('\n').append(cap).append(" · ").append((owners as List<*>).joinToString(app.getString(R.string.studio_list_separator)))
            }
        }
        prompt = PackagePrompt.Plan(operation, name, constraint, result["plan"] as String, text)
    }
    fun apply(plan: PackagePrompt.Plan) = update(R.string.ui_saving_dependencies) {
        PackageResolution.forProject(app, requireNotNull(project), plan.operation, plan.name, plan.constraint, false, plan.digest)
        app.getString(R.string.ui_dependencies_saved_the_next_build_will_use)
    }
}
