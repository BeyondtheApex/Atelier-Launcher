package dev.flutterlauncher.home

import android.content.Context
import java.nio.file.Files
import java.util.UUID

/** A historical launch refers to an immutable artifact. Interactive JIT additionally needs matching live source URIs. */
internal data class BuildLaunch(val project: String, val artifact: String, val mode: String, val revision: String) {
    fun verify(context: Context) {
        val root = context.filesDir.toPath().resolve(if (mode == "jit") "jit-builds" else "builds")
            .resolve(UUID.fromString(project).toString()).resolve(UUID.fromString(artifact).toString())
        if (mode !in setOf("jit","aot") || !BuildManifest.candidate(root,mode) || !RunnerBuildFiles.available(context, project, artifact, mode == "aot") ||
            BuildManifest.hex(Files.readAllBytes(root.resolve("revision.sha256"))) != revision)
            throw HostError("build_missing",context.getString(R.string.rebuild_project))
        if (mode == "jit") checkRevision(context, DraftTransfer(context, project).buildInputs(false).revision)
    }

    fun checkRevision(context: Context, digest: ByteArray) {
        if (BuildManifest.hex(digest) != revision)
            throw HostError("revision_conflict",context.getString(R.string.studio_jit_source_changed))
    }

    companion object {
        fun read(context: Context, project: String, task: String): BuildLaunch {
            val row = BuildJobs.get(context).status(project,task)
            if (row["state"] != "done") throw HostError("build_missing",context.getString(R.string.rebuild_project))
            return BuildLaunch(project,row.getValue("artifact") as String,row.getValue("mode") as String,row.getValue("revision") as String)
                .also { it.verify(context) }
        }
    }
}
