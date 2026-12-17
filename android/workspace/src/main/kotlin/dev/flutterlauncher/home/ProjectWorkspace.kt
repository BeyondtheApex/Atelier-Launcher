package dev.flutterlauncher.home

import android.content.Context
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import org.json.JSONException

class ProjectWorkspace(root: Path, state: Path) {
    @JvmField val files = WorkspaceFiles(root)
    @JvmField val history = WorkspaceHistory(files, state)

    fun interface Task<T> {
        @Throws(IOException::class, JSONException::class)
        fun run(workspace: ProjectWorkspace): T
    }

    companion object {
        @JvmStatic fun projects(context: Context): Path = context.filesDir.toPath().resolve("projects")

        private val locks = Array(32) { Any() }

        @JvmStatic @Throws(IOException::class)
        fun <T> use(context: Context, project: String?, task: Task<T>): T =
            exclusive(context, project) { workspace ->
                if (!Files.isDirectory(workspace.files.root, NOFOLLOW_LINKS))
                    throw HostError("workspace_missing", "工作副本不存在")
                workspace.history.recover()
                task.run(workspace)
            }

        @JvmStatic @Throws(IOException::class)
        fun <T> exclusive(context: Context, project: String?, task: Task<T>): T {
            if (project == null || project == "builtin") throw HostError("workspace_missing", "请先复制内置桌面源码")
            val id = try {
                UUID.fromString(project).toString()
            } catch (_: IllegalArgumentException) {
                throw HostError("workspace_missing", "项目身份无效")
            }
            if (id != project) throw HostError("workspace_missing", "项目身份无效")
            val root = projects(context).resolve(id)
            val state = context.noBackupFilesDir.toPath().resolve("changes").resolve(id)
            return synchronized(locks[Math.floorMod(id.hashCode(), locks.size)]) {
                Files.createDirectories(state)
                FileChannel.open(state.resolve("lock"), CREATE, WRITE).use { channel ->
                    channel.lock().use {
                        try {
                            task.run(ProjectWorkspace(root, state))
                        } catch (error: JSONException) {
                            throw IOException("工作副本修改记录损坏", error)
                        }
                    }
                }
            }
        }
    }
}
