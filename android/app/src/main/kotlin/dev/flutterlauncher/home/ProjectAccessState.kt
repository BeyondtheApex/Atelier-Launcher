package dev.flutterlauncher.home

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.nio.file.Files
import java.util.concurrent.Executors

internal data class AccessPage(
    val name: String, val caps: ShellCapabilities, val history: List<Map<String, Any>>,
    val additions: Map<String, List<String>>, val source: String?, val target: String, val files: Long
)

internal class ProjectAccessState(private val app: Application) : AndroidViewModel(app) {
    private val projects = ShellProjects(app)
    private var document: Uri? = null
    var project: String? = null
        private set
    var review: String? = null
        private set
    var replace: String? = null
        private set
    var build: String? = null
        private set
    var running by mutableStateOf(false)
        private set
    var revision: String? = null
        private set
    private var replacement: ProjectReplacement? = null
    private var repository: ProjectGit? = null
    private var gitSource: String? = null
    var page by mutableStateOf<AccessPage?>(null)
        private set
    var failure by mutableStateOf<Exception?>(null)
        private set
    var saving by mutableStateOf(false)
        private set
    var complete by mutableStateOf(false)
        private set
    private var initialized = false

    fun start(intent: Intent, savedRevision: String?, showRunning: Boolean?) {
        if (initialized) return
        initialized = true
        project = intent.getStringExtra("project")
        review = intent.getStringExtra("review")
        replace = intent.getStringExtra("replace")
        document = intent.data
        build = intent.getStringExtra("build")
        running = showRunning ?: (build != null)
        revision = savedRevision ?: intent.getStringExtra("gitRevision")
        gitSource = intent.getStringExtra("gitSource")
        if (gitSource != null) repository = ProjectGit(app, replace ?: requireNotNull(review))
        replacement = replace?.let { ProjectReplacement(app, it, requireNotNull(review)) }
        load()
    }

    fun select(runningBuild: Boolean) {
        if (page == null || running == runningBuild || saving) return
        running = runningBuild
        load()
    }

    private fun load() {
        page = null
        viewModelScope.launch {
            try {
                val data = withContext(worker) { inspect() }
                if (data == null) complete = true else page = data
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                android.util.Log.w("ProjectAccess", "Cannot load project access history", error)
                failure = error
            }
        }
    }

    private fun inspect(): AccessPage? {
        val stage = review
        if (stage == null && running) {
            val id = requireNotNull(project)
            val version = requireNotNull(build)
            val directory = FormalBuilds.directory(app, id, version)
            val name = ProfileStore(app).use { store ->
                if (!FormalBuilds.reviewed(store.readableDatabase, directory))
                    throw HostError("review_required", app.getString(R.string.rebuild_project))
                val active = DesktopDeployment.get(store.readableDatabase, "active")
                store.forProject(id).firstOrNull { it.id() == active?.profile() }?.displayName(app) ?: id
            }
            val caps = ShellCapabilities.load(directory.resolve("declarations.json"))
            val history = AccessStore(app).use { it.history(id) }
            return AccessPage(name, caps, history, emptyMap(), null, name, 0)
        }
        if (stage != null) projects.cleanAbandonedReviews(stage)
        if (stage != null && (replacement?.published() ?: projects.installed(stage))) return null
        val builtIn = stage == null && project == ProfileStore.BUILTIN
        val input = when {
            builtIn -> null
            stage != null -> {
                projects.restoreDocument(stage)
                projects.stageDocument(stage, document)
            }
            else -> projects.get(requireNotNull(project))
        }
        val name = input?.name() ?: app.getString(R.string.ui_built_in_portrait_desktop)
        val caps = when {
            input == null -> ShellCapabilities.builtin(app)
            stage == null -> DraftTransfer(app, input.id()).capabilities()
            else -> input.capabilities(ProjectCompiler.packageConfig(input))
        }
        val changes = replacement?.let { operation ->
            if (revision == null) revision = operation.revision()
            ProfileStore(app).use { CapabilityReviews.additions(it.readableDatabase, requireNotNull(replace), null, caps) }
        }.orEmpty()
        val history = if (stage != null) emptyList() else AccessStore(app).use { it.history(requireNotNull(project)) }
        val fileCount = if (stage == null) 0L else Files.walk(input!!.directory().toPath()).use { files ->
            files.filter { Files.isRegularFile(it) }.count()
        }
        val source = gitSource ?: document?.let { uri ->
            runCatching { app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } }.getOrNull() ?: uri.lastPathSegment
        }
        val result = AccessPage(name, caps, history, changes, source, replace?.let { projects.get(it).name() } ?: name, fileCount)
        if (stage != null) projects.parkDocument(stage)
        return result
    }

    fun publish() {
        val data = page ?: return
        val stage = review ?: return
        if (saving || complete || failure != null) return
        saving = true
        viewModelScope.launch {
            try {
                withContext(worker) {
                    val operation = replacement
                    if (!(operation?.published() ?: projects.installed(stage))) {
                        if (!projects.restoreDocument(stage)) throw java.io.IOException("审查归档已过期，请重新导入")
                        if (operation == null) projects.commitReview(stage, data.caps)
                        else operation.publish(revision, data.caps, repository)
                    }
                    projects.discardDocument(stage)
                }
                complete = true
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { failure = error }
            finally { saving = false }
        }
    }

    override fun onCleared() {
        review?.let { stage -> executor.execute {
            try {
                repository?.discard(stage) ?: projects.discardDocument(stage)
            } catch (error: Exception) { android.util.Log.w("ProjectReview", app.getString(R.string.ui_could_not_clear_staged_project), error) }
        } }
    }

    companion object {
        private val executor = Executors.newSingleThreadExecutor()
        private val worker = executor.asCoroutineDispatcher()
    }
}
