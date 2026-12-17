package dev.flutterlauncher.runner

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest

/** A cache entry becomes visible only after both files and their checksums have been written. */
internal class PreviewKernelCache(context: Context, project: String, slot: Int, revision: String) {
    private val stamp = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    private val root = context.cacheDir.resolve("jit-kernels")
    private val parent = root.toPath().resolve("$project/$stamp-$slot")
    private val directory = parent.resolve(revision)
    private val files = listOf("initial.dill", "assets.apk")

    private fun copy(source: Path, target: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        java.security.DigestInputStream(Files.newInputStream(source), digest).use { input ->
            Files.newOutputStream(target).buffered(65536).use { output -> input.copyTo(output, 65536) }
        }
        return digest.digest().toHexString()
    }

    fun restore(work: Path): Boolean = synchronized(DevelopmentCache) {
        if (!Files.isDirectory(directory)) return false
        try {
            val sums = Files.readAllLines(directory.resolve("sha256"))
            if (sums.size != files.size) throw IOException("Incomplete JIT cache")
            files.forEachIndexed { index, name ->
                if (copy(directory.resolve(name), work.resolve(name)) != sums[index])
                    throw IOException("Invalid cached $name")
            }
            directory.toFile().setLastModified(System.currentTimeMillis())
            true
        } catch (bad: IOException) {
            directory.toFile().deleteRecursively()
            files.forEach { Files.deleteIfExists(work.resolve(it)) }
            false
        }
    }

    /** The frontend rechecks individual sources when the build revision differs. */
    fun previous(seedKey: String, destination: Path): Boolean = synchronized(DevelopmentCache) {
        val candidates = parent.toFile().listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith('.') }
        for (candidate in candidates.sortedByDescending { it.lastModified() }) {
            try {
                if (candidate.resolve("seed-key").readText() != seedKey) continue
                val expected = candidate.resolve("sha256").readLines().firstOrNull() ?: continue
                if (copy(candidate.resolve("initial.dill").toPath(), destination) == expected) return true
            } catch (_: IOException) { /* Android can trim cache entries between sessions. */ }
        }
        Files.deleteIfExists(destination)
        false
    }

    fun save(work: Path, seedKey: String) = synchronized(DevelopmentCache) {
        Files.createDirectories(parent)
        val stage = Files.createTempDirectory(parent, ".pending-")
        try {
            val sums = files.map { copy(work.resolve(it), stage.resolve(it)) }
            Files.write(stage.resolve("sha256"), sums)
            Files.write(stage.resolve("seed-key"), seedKey.toByteArray())
            Files.move(stage, directory, ATOMIC_MOVE)
            trim()
        } finally { stage.toFile().deleteRecursively() }
    }

    // Sessions run from private copies. Keep the current and previous revision per slot,
    // then evict least recently used copies across all projects, including older installs.
    private fun trim() {
        val candidates = mutableListOf<File>()
        for (project in root.listFiles().orEmpty()) {
            if (!PROJECT.matches(project.name) || !Files.isDirectory(project.toPath(), NOFOLLOW_LINKS)) continue
            for (slot in project.listFiles().orEmpty()) {
                if (!SLOT.matches(slot.name) || !Files.isDirectory(slot.toPath(), NOFOLLOW_LINKS)) continue
                if (!slot.name.startsWith("$stamp-")) {
                    slot.deleteRecursively()
                    continue
                }
                for (entry in slot.listFiles().orEmpty()) {
                    if (!Files.isDirectory(entry.toPath(), NOFOLLOW_LINKS)) continue
                    if (entry.name.startsWith(".pending-")) entry.deleteRecursively()
                    else if (REVISION.matches(entry.name)) candidates.add(entry)
                }
            }
        }
        val newest = directory.toFile()
        val counts = mutableMapOf<File, Int>()
        var remaining = MAX_BYTES
        for (entry in candidates.sortedWith(compareByDescending<File> { it == newest }.thenByDescending { it.lastModified() })) {
            val slot = entry.parentFile!!
            val count = counts[slot] ?: 0
            val size = entry.listFiles().orEmpty().sumOf { it.length() }
            if (count >= 2 || size > remaining) entry.deleteRecursively()
            else {
                counts[slot] = count + 1
                remaining -= size
            }
        }
    }

    companion object {
        private const val MAX_BYTES = 512L * 1024 * 1024
        private val PROJECT = Regex("[0-9a-f-]{36}")
        private val SLOT = Regex("[0-9]+-[01]")
        private val REVISION = Regex("[0-9a-f]{64}")
    }
}
