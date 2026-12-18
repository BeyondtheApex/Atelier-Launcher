package dev.flutterlauncher.home

import android.content.Context
import java.io.IOException
import java.util.UUID

/** A review ID is also the runner generation, so interrupted acceptance can be replayed. */
internal class ProjectReplacement(private val context: Context, project: String, review: String) {
    private val id = UUID.fromString(project).toString()
    private val key = UUID.fromString(review).toString()
    private val stage = ProjectWorkspace.projects(context).resolve(".review-$key")

    fun published(): Boolean = DraftTransfer.locked(context, id) { transfer ->
        if (transfer.generation() != key) return@locked false
        transfer.refreshSummary()
        true
    }

    fun revision(): String = DraftTransfer(context, id).metadata("project.revision").getString("digest")

    fun publish(expectedRevision: String?, approved: ShellCapabilities, repository: ProjectGit? = null) {
        val staged = ShellProjects.inspect(stage.toFile())
        if (staged.capabilities(ProjectCompiler.packageConfig(staged)).scope() != approved.scope())
            throw IOException("暂存项目的能力已变化，请重新检查")
        LocalPackages(context).restoreProject(stage)
        DraftTransfer.locked(context, id) { transfer ->
            repository?.prepare(key, requireNotNull(expectedRevision), transfer)
            transfer.commit(stage, key, requireNotNull(expectedRevision))
            repository?.finish(transfer)
            transfer.refreshSummary()
            CapabilityReviews.accept(context, id, approved)
        }
    }
}
