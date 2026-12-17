package dev.flutterlauncher.runner

import android.content.Context
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.IRunner
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

internal class RunnerCandidates(context: Context, project: String) {
    private val root = context.noBackupFilesDir.resolve("candidates").resolve(id(project))

    private fun id(value: String) = UUID.fromString(value).toString().also { require(it == value) }

    fun directory(build: String, aot: Boolean) = root.resolve(if (aot) "aot" else "jit").resolve(id(build))

    fun log(build: String): File = root.resolve("logs").resolve(id(build) + ".log")

    fun publish(build: String, aot: Boolean, code: File, assets: File) {
        val target = directory(build, aot).toPath()
        Files.createDirectories(target.parent)
        check(!Files.exists(target, NOFOLLOW_LINKS))
        // The service serializes compiles. Only this temporary directory can survive an interrupted rename.
        val stage = target.resolveSibling(".incoming")
        check(stage.toFile().deleteRecursively())
        Files.createDirectory(stage)
        try {
            for (file in listOf(code, assets)) {
                require(file.length() in 1L..IRunner.MAX_AOT_BYTES.toLong())
                check(file.setReadOnly())
                Files.move(file.toPath(), stage.resolve(file.name), ATOMIC_MOVE)
            }
            Files.move(stage, target, ATOMIC_MOVE)
        } finally { stage.toFile().deleteRecursively() }
    }

    fun open(build: String, aot: Boolean, member: Int): ParcelFileDescriptor? {
        val file = when (member) {
            IRunner.CANDIDATE_CODE -> directory(build, aot).resolve(if (aot) "libapp.so" else "application.dill")
            IRunner.CANDIDATE_ASSETS -> directory(build, aot).resolve("assets.apk")
            IRunner.BUILD_LOG -> log(build)
            else -> throw IllegalArgumentException("Unknown build member")
        }
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return null
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    fun latestLog() = root.resolve("logs").listFiles().orEmpty()
        .filter { it.isFile && it.name.matches(Regex("[a-f0-9-]{36}\\.log")) }
        .maxByOrNull { it.lastModified() }?.nameWithoutExtension.orEmpty()

    fun remove() { check(root.deleteRecursively()) }
}
