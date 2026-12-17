package dev.flutterlauncher.home

import android.content.Context
import android.util.AtomicFile
import dev.flutterlauncher.contract.IRunner
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

/** The review screen retains the digest while the runner holds the reviewed bytes. */
internal class ReviewArchive(private val app: Context, review: String) {
    private val id = UUID.fromString(review).toString()
    private val receipt = AtomicFile(app.noBackupFilesDir.resolve("project-reviews/$id"))

    fun park(tree: Path) {
        if (!receipt.baseFile.isFile) {
            temporary { archive ->
                Files.newOutputStream(archive).use { ProjectArchive.writeImportedTree(tree, it) }
                val digest = BuildManifest.digest(archive)
                temporary { reply -> RunnerBuildClient.reviewArchive(app, id, IRunner.REVIEW_SAVE, archive, reply) }
                val stream = receipt.startWrite()
                try {
                    stream.write(digest.toByteArray(Charsets.US_ASCII))
                    receipt.finishWrite(stream)
                } catch (error: IOException) {
                    receipt.failWrite(stream)
                    throw error
                }
            }
        }
        ShellProjects.removeTree(tree)
    }

    fun restore(tree: Path): Boolean {
        if (!receipt.baseFile.isFile) return false
        val expected = receipt.readFully().toString(Charsets.US_ASCII)
        temporary { archive ->
            RunnerBuildClient.reviewArchive(app, id, IRunner.REVIEW_LOAD, null, archive)
            if (BuildManifest.digest(archive) != expected) throw IOException("审查归档的内容已变化，请重新导入")
            Files.createDirectories(tree.parent)
            val stage = Files.createTempDirectory(tree.parent, ".import-")
            try {
                Files.newInputStream(archive).use { ProjectArchive.extract(it, stage) }
                ShellProjects.removeTree(tree)
                Files.move(stage, tree, ATOMIC_MOVE)
            } finally { ShellProjects.removeTree(stage) }
        }
        return true
    }

    fun drop() {
        if (!receipt.baseFile.isFile) return
        temporary { reply -> RunnerBuildClient.reviewArchive(app, id, IRunner.REVIEW_DROP, null, reply) }
        receipt.delete()
    }

    private fun temporary(action: (Path) -> Unit) {
        val temp = Files.createTempFile(Files.createDirectories(ProjectWorkspace.projects(app)), ".import-review-", ".tmp")
        try { action(temp) } finally { Files.deleteIfExists(temp) }
    }
}
