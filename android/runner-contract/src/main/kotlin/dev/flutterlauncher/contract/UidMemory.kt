package dev.flutterlauncher.contract

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.system.Os
import java.io.File

/** Android registers Activity and Service processes. Native child processes also appear under /proc. */
object UidMemory {
    data class Sample(val process: RunnerProcess, val heaps: Map<String, String>)

    @JvmStatic fun sample(context: Context): List<Sample> {
        val manager = context.getSystemService(ActivityManager::class.java)
        val uid = Process.myUid()
        val names = sortedMapOf<Int, String>()
        manager.runningAppProcesses.orEmpty().filter { it.uid == uid }.forEach { names[it.pid] = it.processName }
        for (proc in File("/proc").listFiles().orEmpty()) {
            val pid = proc.name.toIntOrNull() ?: continue
            if (pid in names) continue
            try {
                if (Os.stat(proc.path).st_uid != uid) continue
                proc.resolve("cmdline").inputStream().use { stream ->
                    val bytes = ByteArray(256)
                    val n = stream.read(bytes)
                    if (n > 0) names[pid] = String(bytes, 0, (0 until n).firstOrNull { bytes[it] == 0.toByte() } ?: n, Charsets.UTF_8)
                }
            } catch (_: Exception) { /* Process may have exited. */ }
        }
        val pids = names.keys.toIntArray()
        val info = manager.getProcessMemoryInfo(pids)
        return names.keys.mapIndexedNotNull { index, pid ->
            val proc = File("/proc/$pid")
            if (runCatching { Os.stat(proc.path).st_uid }.getOrNull() != uid) return@mapIndexedNotNull null
            val system = info.getOrNull(index)
            val row = RunnerProcess().apply {
                this.pid = pid
                name = names.getValue(pid)
                pssKb = system?.totalPss?.toLong() ?: 0L
                rssKb = -1
                privateKb = if (pssKb > 0) (system!!.totalPrivateDirty + system.totalPrivateClean).toLong() else -1
                runCatching {
                    proc.resolve("status").useLines { rows ->
                        for (line in rows) when {
                            line.startsWith("VmRSS:") -> rssKb = kiB(line)
                            line.startsWith("PPid:") -> parent = line.substringAfter(':').trim().toInt()
                        }
                    }
                }
                // ActivityManager may omit native compiler subprocesses. New kernels expose their rollup.
                if (pssKb <= 0) runCatching {
                    var privateTotal = 0L
                    proc.resolve("smaps_rollup").useLines { rows ->
                        for (line in rows) when {
                            line.startsWith("Pss:") -> pssKb = kiB(line)
                            line.startsWith("Private_Clean:") || line.startsWith("Private_Dirty:") -> privateTotal += kiB(line)
                        }
                    }
                    if (pssKb > 0) privateKb = privateTotal
                }
            }
            Sample(row, system?.takeIf { it.totalPss > 0 }?.memoryStats.orEmpty())
        }.sortedByDescending { it.process.pssKb }
    }

    private fun kiB(line: String) = line.substringAfter(':').trim().substringBefore(' ').toLong()
}
