package dev.flutterlauncher.runner

import android.content.Context
import java.io.IOException
import java.nio.file.Files

internal object DevelopmentCache {
    private val inUse = mutableMapOf<java.nio.file.Path, Int>()

    @Synchronized fun acquireBuiltin(context: Context): java.nio.file.Path {
        val root = BuiltinSources(context).workspace().root
        inUse[root] = (inUse[root] ?: 0) + 1
        return root
    }

    @Synchronized fun releaseBuiltin(root: java.nio.file.Path) {
        val remaining = inUse.getValue(root) - 1
        if (remaining == 0) inUse.remove(root) else inUse[root] = remaining
    }

    // The service worker serializes bundled-source reads and clears. Seed publication takes this same lock.
    @Synchronized
    fun bytes(context: Context, clear: Boolean): Long {
        val cache = context.cacheDir.toPath().toRealPath()
        var bytes = 0L
        Files.newDirectoryStream(cache).use { roots ->
            for (root in roots) {
                if (root in inUse) continue
                val name = root.fileName.toString()
                if (name != "jit-kernels" && !name.matches(Regex("builtin-source-[0-9]+|\\.builtin-[0-9]+"))) continue
                Files.walkFileTree(root, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    private fun account(path: java.nio.file.Path) {
                        val stat = android.system.Os.lstat(path.toString())
                        if (clear) Files.delete(path)
                        if (stat.st_nlink == 1L || android.system.OsConstants.S_ISDIR(stat.st_mode))
                            bytes += stat.st_blocks * 512L
                    }
                    override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes):
                            java.nio.file.FileVisitResult {
                        account(file)
                        return java.nio.file.FileVisitResult.CONTINUE
                    }
                    override fun postVisitDirectory(dir: java.nio.file.Path, exc: IOException?): java.nio.file.FileVisitResult {
                        if (exc != null) throw exc
                        account(dir)
                        return java.nio.file.FileVisitResult.CONTINUE
                    }
                })
            }
        }
        return bytes
    }
}
