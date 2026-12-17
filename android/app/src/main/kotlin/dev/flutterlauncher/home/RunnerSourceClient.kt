package dev.flutterlauncher.home

import android.content.Context
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import dev.flutterlauncher.contract.IRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.ByteArrayOutputStream

internal object RunnerSourceClient {
    @JvmStatic fun read(context: Context, project: String, call: ProjectOperation): Any {
        check(Looper.myLooper() != Looper.getMainLooper())
        val operation = when (call.method) {
            "files.list" -> IRunner.LIST
            "files.read" -> IRunner.READ
            "files.search" -> IRunner.SEARCH
            else -> throw HostError("unsupported", "Unsupported source operation")
        }
        val limit = call.argument<Number>("limit")?.toLong() ?: 40L
        if (limit !in 1L..200L) throw HostError("invalid_argument", "每页需要 1 至 200 项")
        val path = call.argument<String>("path").orEmpty()
        val after = call.argument<String>("after").orEmpty()
        val query = call.argument<String>("query").orEmpty()
        val revisions = call.argument<Boolean>("includeRevision") == true
        if (path.length > 1024 || after.length > 1024 || query.length > 1024)
            throw HostError("invalid_argument", "源码请求超出长度限制")
        if (project == ProfileStore.BUILTIN) return request(context) { endpoint, reply ->
            endpoint.readBuiltin(IRunner.PROTOCOL_VERSION, operation, path, after, query, limit.toInt(), revisions, reply)
        }
        return request(context) { endpoint, reply ->
            endpoint.readDraft(IRunner.PROTOCOL_VERSION, project, operation, path, after, query, limit.toInt(), revisions, reply)
        }
    }

    fun fileRevision(context: Context, project: String, path: String): String {
        val row = read(context, project, ProjectOperation("files.read", mapOf("path" to path))) as Map<*, *>
        return row["revision"] as String
    }

    private fun request(context: Context, send: (IRunner, ParcelFileDescriptor) -> Unit): Any =
        HostOperations.value(response(context, send).getJSONObject("value")) ?: throw HostError("host_failure", "无效的运行器结果")

    fun response(context: Context, send: (IRunner, ParcelFileDescriptor) -> Unit): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        return runBlocking(Dispatchers.IO) {
            withRunner(context) { endpoint, _ ->
                val (reader, writer) = ParcelFileDescriptor.createReliablePipe()
                reader.use {
                    writer.use { send(endpoint, it) }
                    val body = JSONObject(readResponse(reader))
                    if (body.has("error")) throw HostError(body.getString("error"), body.optString("message", "运行器源码请求失败"),
                        HostOperations.value(body.opt("details")))
                    body
                }
            }
        }
    }

    private suspend fun readResponse(pipe: ParcelFileDescriptor): String {
        val deadline = SystemClock.elapsedRealtime() + 60000
        val poll = StructPollfd().apply { fd = pipe.fileDescriptor; events = OsConstants.POLLIN.toShort() }
        val buffer = ByteArray(65536)
        val bytes = ByteArrayOutputStream()
        while (true) {
            currentCoroutineContext().ensureActive()
            if (SystemClock.elapsedRealtime() >= deadline) throw HostError("timeout", "运行器源码请求超时")
            if (Os.poll(arrayOf(poll), 250) == 0) continue
            val count = Os.read(pipe.fileDescriptor, buffer, 0, buffer.size)
            if (count == 0) break
            // A diff can contain two 4 MiB text files with sixfold JSON escaping.
            if (bytes.size() + count > 49 * 1024 * 1024) throw HostError("too_large", "运行器源码响应过大")
            bytes.write(buffer, 0, count)
        }
        pipe.checkError()
        return bytes.toString("UTF-8")
    }
}
