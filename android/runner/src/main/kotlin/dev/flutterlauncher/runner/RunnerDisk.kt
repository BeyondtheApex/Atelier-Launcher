package dev.flutterlauncher.runner

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException

/** Physical blocks in this UID. A hard link is charged to the first measured category. */
internal class RunnerDisk {
    private val linked = HashSet<Pair<Long, Long>>()

    fun allocated(root: File): Long {
        val pending = ArrayDeque<File>()
        pending.add(root)
        var bytes = 0L
        while (pending.isNotEmpty()) {
            val file = pending.removeLast()
            val stat = try {
                Os.lstat(file.path)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.ENOENT) continue
                throw IOException(e)
            }
            val directory = OsConstants.S_ISDIR(stat.st_mode)
            if (!directory && stat.st_nlink > 1 && !linked.add(stat.st_dev to stat.st_ino)) continue
            bytes += stat.st_blocks * 512L
            if (directory) {
                val children = file.listFiles() ?: throw IOException("Cannot enumerate runner directory")
                pending.addAll(children)
            }
        }
        return bytes
    }
}
