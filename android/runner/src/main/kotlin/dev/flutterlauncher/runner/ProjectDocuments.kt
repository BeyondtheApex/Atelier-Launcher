package dev.flutterlauncher.runner

import android.content.Context
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.DocumentPipe
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.home.ProjectArchive
import dev.flutterlauncher.home.WorkspaceManifest
import java.io.IOException
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

internal object ProjectDocuments {
    // Calls are serialized by RunnerService. Only the main app selects a review id.
    fun review(context: Context, id: String, operation: Int, archive: ParcelFileDescriptor?, output: BuildOutput) {
        require(UUID.fromString(id).toString() == id)
        val root = Files.createDirectories(context.noBackupFilesDir.toPath().resolve("project-reviews"))
        val target = root.resolve(id)
        val cutoff = System.currentTimeMillis() - 7L * 86400000
        Files.newDirectoryStream(root).use { entries ->
            for (entry in entries) if (entry != target && Files.getLastModifiedTime(entry).toMillis() < cutoff)
                Files.deleteIfExists(entry)
        }
        when (operation) {
            IRunner.REVIEW_SAVE -> {
                val source = requireNotNull(archive)
                val size = source.statSize
                require(size in 1L..IRunner.MAX_PROJECT_ZIP_BYTES.toLong())
                val stage = root.resolve(".incoming")
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(source.dup()).use { input ->
                        FileOutputStream(stage.toFile()).use { sink ->
                            val buffer = ByteArray(65536)
                            var remaining = size
                            while (remaining > 0) {
                                val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                                if (n <= 0) throw IOException("Incomplete review")
                                sink.write(buffer, 0, n)
                                remaining -= n
                            }
                            if (input.read() != -1) throw IOException("Review changed during transfer")
                            sink.fd.sync()
                        }
                    }
                    Files.move(stage, target, ATOMIC_MOVE)
                } finally { Files.deleteIfExists(stage) }
                output.acknowledge()
            }
            IRunner.REVIEW_LOAD -> output.artifact(target, limit = IRunner.MAX_PROJECT_ZIP_BYTES)
            IRunner.REVIEW_DROP -> {
                Files.deleteIfExists(target)
                output.acknowledge()
            }
            else -> throw IOException("Unknown review operation")
        }
    }

    fun receive(context: Context, document: ParcelFileDescriptor, reply: ParcelFileDescriptor) {
        // Serialized by the service's compiler executor. A killed import can be retried.
        val stage = context.cacheDir.toPath().resolve("project-document")
        if (!stage.toFile().deleteRecursively()) throw IOException("无法清理项目导入暂存")
        Files.createDirectory(stage)
        try {
            val inputs = Files.createDirectory(stage.resolve("inputs"))
            DocumentPipe.receive(document, IRunner.MAX_PROJECT_ZIP_BYTES) { ProjectArchive.extract(it, inputs) }
            val root = ProjectArchive.projectRoot(inputs)
            WorkspaceManifest.read(root)
            val normalized = stage.resolve("project.zip")
            Files.newOutputStream(normalized).use { ProjectArchive.writeImportedTree(root, it) }
            BuildOutput(reply).artifact(normalized, limit = IRunner.MAX_PROJECT_ZIP_BYTES)
        } finally {
            stage.toFile().deleteRecursively()
        }
    }
}
