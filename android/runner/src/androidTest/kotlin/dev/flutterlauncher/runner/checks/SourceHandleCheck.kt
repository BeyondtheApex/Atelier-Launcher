package dev.flutterlauncher.runner.checks

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.util.UUID

/** Observe the real archive delivered to the runner service by Home's JIT preparation. */
internal fun checkSourceHandle(project: String, runnerUid: Int, report: Bundle) {
    require(UUID.fromString(project).toString() == project)
    val suffix = "/dev.flutterlauncher.runner/no_backup/changes/$project/compiler-input.zip (deleted)"
    val until = SystemClock.elapsedRealtime() + 150_000
    val descriptors = File("/proc/self/fd")
    while (SystemClock.elapsedRealtime() < until) {
        for (entry in descriptors.listFiles().orEmpty()) {
            val link = runCatching { Os.readlink(entry.path) }.getOrNull()
            if (link == null || !link.endsWith(suffix)) continue
            val handle = try { ParcelFileDescriptor.fromFd(entry.name.toInt()) } catch (_: IOException) { continue }
            handle.use {
                val confirmed = Os.readlink("/proc/self/fd/${handle.fd}")
                if (confirmed != link) return@use
                val fd = handle.fileDescriptor
                val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
                if (flags and OsConstants.O_ACCMODE != OsConstants.O_RDONLY) return@use
                check(Os.fstat(fd).st_uid == runnerUid)
                val header = ByteArray(4)
                if (Os.pread(fd, header, 0, 4, 0L) < 4) return@use
                check(header.contentEquals(byteArrayOf(80, 75, 3, 4)))
                val denied = try {
                    Os.pwrite(fd, header, 0, 1, 0L)
                    false
                } catch (e: ErrnoException) { e.errno == OsConstants.EBADF }
                check(denied) { "Archive was writable" }
                report.putString("archive", confirmed)
                report.putString("zipHeader", "504b0304")
                report.putString("write", "EBADF")
                return
            }
        }
        SystemClock.sleep(10)
    }
    error("No source handle observed for test project $project")
}
