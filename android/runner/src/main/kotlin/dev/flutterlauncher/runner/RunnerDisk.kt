package dev.flutterlauncher.runner

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.flutterlauncher.contract.WorkspaceUsage
import java.io.File
import java.io.IOException

/** Physical blocks in this UID. A hard link is charged to the first measured category. */
internal class RunnerDisk {
    private val linked = HashSet<Pair<Long, Long>>()

    fun workspace(root: File): Array<WorkspaceUsage> {
        val groups = linkedMapOf<String, WorkspaceUsage>()
        val uuid = Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")
        walk(root) { file, stat ->
            val relative = file.path.removePrefix(root.path).removePrefix("/")
            val id = relative.substringBefore('/').takeIf { uuid.matches(it) } ?: ""
            // Bound the Binder reply while including all bytes in the total.
            val owner = if (id in groups || groups.size < 768) id else ""
            val group = groups.getOrPut(owner) {
                WorkspaceUsage().apply { project = owner; folder = "" }
            }
            group.allocated += stat.st_blocks * 512L
            if (OsConstants.S_ISREG(stat.st_mode)) group.logical += stat.st_size
            group.entries++
            group.lastWrite = maxOf(group.lastWrite, stat.st_mtime * 1000L)
        }
        return groups.values.toTypedArray()
    }

    fun allocated(root: File): Long {
        var bytes = 0L
        walk(root) { _, stat -> bytes += stat.st_blocks * 512L }
        return bytes
    }

    private inline fun walk(root: File, visit: (File, android.system.StructStat) -> Unit) {
        val pending = ArrayDeque<File>()
        pending.add(root)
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
            visit(file, stat)
            if (directory) {
                val children = file.listFiles() ?: throw IOException("Cannot enumerate runner directory")
                pending.addAll(children)
            }
        }
    }
}
