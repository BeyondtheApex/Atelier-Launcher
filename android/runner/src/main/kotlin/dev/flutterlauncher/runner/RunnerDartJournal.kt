package dev.flutterlauncher.runner

import android.content.Context
import android.os.Process
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** A bounded per-handle journal survives service process recreation. */
internal class RunnerDartJournal(context: Context) {
    private val directory = context.noBackupFilesDir.resolve("dart-history")
    private val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun write(row: JSONObject, group: Int, compiler: Int, renderer: Int) {
        directory.mkdirs()
        val children = JSONArray()
        for ((pid, isGroup) in listOf(group to true, compiler to false, renderer to false)) {
            if (pid <= 1) continue
            val start = identity(pid, isGroup) ?: continue
            children.put(JSONObject().put("pid", pid).put("group", isGroup).put("start", start))
        }
        row.put("boot", boot).put("children", children)
        val target = AtomicFile(directory.resolve(row.getString("run")))
        val out = target.startWrite()
        try {
            out.write(row.toString().toByteArray())
            target.finishWrite(out)
        } catch (e: Exception) {
            target.failWrite(out)
            throw e
        }
    }

    fun remove(id: String) = AtomicFile(directory.resolve(id)).delete()

    fun records(): List<JSONObject> = directory.listFiles().orEmpty().mapNotNull { file ->
        runCatching {
            require(UUID.fromString(file.name).toString() == file.name && file.length() < 2_000_000)
            JSONObject(String(AtomicFile(file).readFully())).also { require(it.getString("run") == file.name) }
        }.getOrNull()
    }.sortedBy { it.getLong("started") }

    fun reap(row: JSONObject) {
        if (boot < 0 || row.optInt("boot", -1) != boot) return
        val children = row.optJSONArray("children") ?: return
        for (i in 0 until children.length()) {
            val child = children.getJSONObject(i)
            val pid = child.getInt("pid")
            val group = child.getBoolean("group")
            if (pid > 1 && identity(pid, group) == child.getString("start"))
                runCatching { Os.kill(if (group) -pid else pid, OsConstants.SIGKILL) }
        }
    }

    private fun identity(pid: Int, group: Boolean): String? = runCatching {
        val proc = File("/proc/$pid")
        check(Os.stat(proc.path).st_uid == Process.myUid())
        val fields = proc.resolve("stat").readText().substringAfterLast(") ").split(' ')
        check(!group || fields[2].toInt() == pid)
        fields[19]
    }.getOrNull()
}
