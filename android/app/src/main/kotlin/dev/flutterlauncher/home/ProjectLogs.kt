package dev.flutterlauncher.home

import android.content.Context
import android.os.SystemClock
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.RunnerPeer
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.UUID

internal class ProjectLogs(private val context: Context, projectId: String) {
    private val project = if (projectId == ProfileStore.BUILTIN) throw HostError("workspace_missing", "请先复制内置项目到工作副本")
        else checkedId(projectId)

    private fun checkedId(value: String) = try {
        UUID.fromString(value).toString().also { require(it == value) }
    } catch (_: IllegalArgumentException) { throw HostError("invalid_argument", "项目或构建 ID 无效") }

    fun locations(): Map<String, Any> {
        val runner = context.packageManager.getApplicationInfo(RunnerPeer.RUNNER, 0).dataDir
        val root = "$runner/no_backup/candidates/$project"
        val result = mutableMapOf<String, Any>("project" to project, "sources" to "$runner/files/projects/$project",
            "buildLogs" to "$root/logs", "artifacts" to root, "captures" to PreviewCapture.directory(context, project).toString())
        RunnerBuildFiles.latestLog(context, project).takeIf { it.isNotEmpty() }?.let { result["latestBuild"] = checkedId(it) }
        return result
    }

    fun input(build: String) = RunnerBuildFiles.input(context, project, checkedId(build), true, IRunner.BUILD_LOG)

    fun export(build: String, output: OutputStream) {
        input(build).use { source ->
            var remaining = source.channel.size()
            require(remaining in 0L..(IRunner.MAX_LOG_BYTES + 4096).toLong())
            val buffer = ByteArray(65536)
            while (remaining > 0) {
                val n = source.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (n <= 0) throw IOException("Incomplete build log")
                output.write(buffer, 0, n)
                remaining -= n
            }
        }
    }

    fun read(build: String, after: Long, limit: Long, waitMs: Long): Map<String, Any> {
        if (after < 0 || limit !in 4..65536 || waitMs !in 0..5000)
            throw HostError("invalid_argument", "日志游标须非负，每页 4 至 65536 字节，最长等待 5000 毫秒")
        return input(build).use { source ->
            val channel = source.channel
            val deadline = SystemClock.elapsedRealtime() + waitMs
            var size = channel.size()
            while (after == size && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(minOf(100L, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)))
                size = channel.size()
            }
            if (after > size) throw HostError("invalid_argument", "日志游标超过当前文件长度")
            val bytes = ByteBuffer.allocate(minOf(size - after, limit).toInt())
            channel.position(after)
            while (bytes.hasRemaining() && channel.read(bytes) > 0) { }
            (bytes as java.nio.Buffer).flip()
            // Decode with endOfInput=false so a split UTF-8 character remains for the next page.
            val chars = java.nio.CharBuffer.allocate(bytes.remaining())
            val status = Charsets.UTF_8.newDecoder().decode(bytes, chars, false)
            if (status.isError) throw HostError("invalid_argument", "游标必须位于 UTF-8 字符边界")
            // Android ICU can consume incomplete suffix bytes. Count only bytes represented by decoded characters.
            (chars as java.nio.Buffer).flip()
            val text = chars.toString()
            val cursor = after + text.toByteArray(Charsets.UTF_8).size
            mapOf("build" to build, "text" to text, "cursor" to cursor, "size" to size, "more" to (cursor in (after + 1) until size))
        }
    }
}
