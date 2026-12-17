package dev.flutterlauncher.home

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.DescriptorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.IOException

internal object RunnerBuildFiles {
    private fun open(context: Context, project: String, build: String, aot: Boolean, member: Int): ParcelFileDescriptor? =
        runBlocking(Dispatchers.IO) {
            withRunner(context) { runner, uid ->
                val fd = runner.openBuildFile(IRunner.PROTOCOL_VERSION, project, build, aot, member)
                if (fd != null) try {
                    val stat = Os.fstat(fd.fileDescriptor)
                    val flags = DescriptorOptions.status(fd)
                    val limit = if (member == IRunner.BUILD_LOG) IRunner.MAX_LOG_BYTES + 4096 else IRunner.MAX_AOT_BYTES
                    if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_uid != uid || stat.st_size !in 0L..limit.toLong() ||
                        flags and OsConstants.O_ACCMODE != OsConstants.O_RDONLY) throw IOException("Invalid runner build file")
                } catch (failure: Throwable) {
                    fd.close()
                    throw failure
                }
                // withRunner requires a non-null result even when the requested candidate was removed.
                java.util.Optional.ofNullable(fd)
            }.orElse(null)
        }

    fun available(context: Context, project: String, build: String, aot: Boolean) =
        listOf(IRunner.CANDIDATE_CODE, IRunner.CANDIDATE_ASSETS).all { member ->
            open(context, project, build, aot, member)?.use { it.statSize > 0 } ?: false
        }

    fun input(context: Context, project: String, build: String, aot: Boolean, member: Int): ParcelFileDescriptor.AutoCloseInputStream {
        val fd = open(context, project, build, aot, member) ?: if (member == IRunner.BUILD_LOG)
            throw HostError("log_missing", "此项目没有该构建日志")
        else throw HostError("build_missing", context.getString(R.string.rebuild_project))
        return ParcelFileDescriptor.AutoCloseInputStream(fd)
    }

    fun latestLog(context: Context, project: String): String = runBlocking(Dispatchers.IO) {
        withRunner(context) { runner, _ -> runner.latestBuildLog(IRunner.PROTOCOL_VERSION, project) }
    }
}
