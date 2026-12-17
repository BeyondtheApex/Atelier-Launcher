package dev.flutterlauncher.home

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.DocumentPipe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path

internal object RunnerBuildClient {
    @JvmStatic @Throws(IOException::class)
    fun compile(context: Context, project: String, input: ParcelFileDescriptor, entry: String, target: Path, control: BuildControl): JSONObject {
        request(context, null, target, null, control, 1024) { endpoint, _, reply ->
            endpoint.compileProject(IRunner.PROTOCOL_VERSION, project, control.task, control.mode == "aot",
                Math.toIntExact(input.statSize), entry, input, reply)
        }
        return JSONObject(Files.readAllBytes(target).toString(Charsets.UTF_8))
    }

    @JvmStatic @Throws(IOException::class)
    fun solve(context: Context, root: Path, operation: String, name: String?, constraint: String?): JSONObject {
        // Only the projected Pub metadata lives here, never a user's complete workspace or external document.
        val temp = Files.createTempDirectory(context.cacheDir.toPath(), "pub-transfer-")
        try {
            val archive = temp.resolve("metadata.zip")
            ZipOutputStream(Files.newOutputStream(archive).buffered()).use { zip ->
                for (part in listOf("project", "flutter", "cache")) {
                    val input = root.resolve(part)
                    if (!Files.isDirectory(input)) continue
                    Files.walk(input).use { entries ->
                        entries.filter { Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }.forEach { file ->
                            val relative = root.relativize(file).toString()
                            if (!relative.startsWith("project/.dart_tool/")) {
                                zip.putNextEntry(ZipEntry(relative))
                                Files.copy(file, zip)
                                zip.closeEntry()
                            }
                        }
                    }
                }
            }
            val result = temp.resolve("result.json")
            val log = temp.resolve("pub.log")
            try {
                request(context, archive, result, log, null, 32 * 1024 * 1024) { endpoint, input, reply ->
                    endpoint.solvePackages(IRunner.PROTOCOL_VERSION, operation, name, constraint, input, reply)
                }
            } catch (e: IOException) {
                val detail = if (Files.isRegularFile(log)) java.io.RandomAccessFile(log.toFile(), "r").use { reader ->
                    val size = minOf(reader.length(), 32768L).toInt()
                    reader.seek(reader.length() - size)
                    ByteArray(size).also(reader::readFully).toString(Charsets.UTF_8)
                } else ""
                throw HostError("resolution_failed", detail.ifBlank { e.message.orEmpty() })
            }
            val data = JSONObject(Files.readAllBytes(result).toString(Charsets.UTF_8))
            val graph = data.getJSONObject("graph")
            val manifest = data.getString("manifest")
            val lock = data.getString("lock")
            if (manifest.toByteArray().size > WorkspaceFiles.MAX_BYTES || lock.toByteArray().size > WorkspaceFiles.MAX_BYTES ||
                graph.toString().toByteArray().size > WorkspaceFiles.MAX_BYTES) throw IOException("Pub metadata too large")
            OfflinePub.write(root.resolve("project/pubspec.yaml"), manifest)
            OfflinePub.write(root.resolve("project/pubspec.lock"), lock)
            return graph
        } finally {
            ShellProjects.removeTree(temp)
        }
    }

    fun packageRequest(context: Context, operation: Int, name: String, version: String, archive: Path?, target: Path) {
        val log = Files.createTempFile(context.cacheDir.toPath(), "package-transfer-", ".log")
        try {
            request(context, archive, target, log, null,
                if (operation == IRunner.PACKAGE_EXPORT) IRunner.MAX_AOT_BYTES else 16 * 1024 * 1024) { runner, input, reply ->
                runner.packageOperation(IRunner.PROTOCOL_VERSION, operation, name, version, input, reply)
            }
        } finally { Files.deleteIfExists(log) }
    }

    fun importPackage(context: Context, document: InputStream, target: Path) =
        transferDocument(context, document, target, IRunner.MAX_AOT_BYTES, 16 * 1024 * 1024) { runner, input, reply ->
            runner.packageOperation(IRunner.PROTOCOL_VERSION, IRunner.PACKAGE_IMPORT_STREAM, "", "", input, reply)
        }

    @JvmStatic @Throws(IOException::class)
    fun importProjectDocument(context: Context, document: InputStream, target: Path) =
        transferDocument(context, document, target, IRunner.MAX_PROJECT_ZIP_BYTES, IRunner.MAX_PROJECT_ZIP_BYTES) { runner, input, reply ->
            runner.importProjectDocument(IRunner.PROTOCOL_VERSION, input, reply)
        }

    fun reviewArchive(context: Context, id: String, operation: Int, archive: Path?, output: Path) {
        val log = Files.createTempFile(context.cacheDir.toPath(), "review-", ".log")
        val limit = if (operation == IRunner.REVIEW_LOAD) IRunner.MAX_PROJECT_ZIP_BYTES else 1
        try {
            request(context, archive, output, log, null, limit) { runner, input, reply ->
                runner.reviewArchive(IRunner.PROTOCOL_VERSION, id, operation, input, reply)
            }
            if (operation != IRunner.REVIEW_LOAD && !Files.readAllBytes(output).contentEquals(byteArrayOf(1)))
                throw IOException("运行器未确认审查请求")
        } finally { Files.deleteIfExists(log) }
    }

    fun draftArchive(context: Context, project: String, generation: String, operation: Int, archive: Path?, output: Path) {
        val log = Files.createTempFile(context.cacheDir.toPath(), "draft-transfer-", ".log")
        val snapshot = operation == IRunner.DRAFT_SNAPSHOT || operation == IRunner.DRAFT_EXPORT_HISTORY
        try {
            request(context, archive, output, log, null, if (snapshot) IRunner.MAX_PROJECT_ZIP_BYTES else 1) { runner, input, reply ->
                runner.draftArchive(IRunner.PROTOCOL_VERSION, project, generation, operation, input, reply)
            }
            if (!snapshot && !Files.readAllBytes(output).contentEquals(byteArrayOf(1)))
                throw IOException("运行器未确认工作副本操作")
        } finally { Files.deleteIfExists(log) }
    }

    private fun transferDocument(context: Context, document: InputStream, target: Path, inputLimit: Int, outputLimit: Int,
                                 submit: (IRunner, ParcelFileDescriptor, ParcelFileDescriptor) -> Unit) {
        val log = Files.createTempFile(context.cacheDir.toPath(), "package-transfer-", ".log")
        try {
            request(context, null, target, log, null, outputLimit) { runner, _, reply ->
                val (reader, writer) = ParcelFileDescriptor.createSocketPair()
                try {
                    reader.use { submit(runner, it, reply) }
                    val job = currentCoroutineContext()
                    DocumentPipe.send(document, writer, inputLimit) { job.ensureActive() }
                } finally {
                    writer.close()
                }
            }
        } finally { Files.deleteIfExists(log) }
    }

    @JvmStatic @Throws(IOException::class)
    fun exportSdkPackages(context: Context, names: Set<String>, target: Path) {
        val log = Files.createTempFile(target.parent, "sdk-transfer-", ".log")
        try {
            request(context, null, target, log, null, IRunner.MAX_AOT_BYTES) { runner, _, reply ->
                runner.exportSdkPackages(IRunner.PROTOCOL_VERSION, names.sorted().toTypedArray(), reply)
            }
        } finally { Files.deleteIfExists(log) }
    }

    private fun request(context: Context, archive: Path?, target: Path, log: Path?, control: BuildControl?, limit: Int,
                        submit: suspend (IRunner, ParcelFileDescriptor?, ParcelFileDescriptor) -> Unit) {
        runBlocking(Dispatchers.IO) {
            withRunner(context) { endpoint, _ ->
                val (read, write) = ParcelFileDescriptor.createReliablePipe()
                read.use {
                    write.use {
                        archive?.let { ParcelFileDescriptor.open(it.toFile(), ParcelFileDescriptor.MODE_READ_ONLY) }.use { input ->
                            submit(endpoint, input, write)
                        }
                    }
                    val job = currentCoroutineContext()
                    val deadline = SystemClock.elapsedRealtime() + 600000
                    val poll = StructPollfd().apply { fd = read.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                    val input = object : InputStream() {
                        override fun read(): Int {
                            val one = ByteArray(1)
                            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
                        }
                        override fun read(buf: ByteArray, off: Int, len: Int): Int {
                            if (len == 0) return 0
                            do {
                                job.ensureActive()
                                control?.check()
                                if (SystemClock.elapsedRealtime() >= deadline) throw HostError("timeout", "从包编译超时")
                            } while (Os.poll(arrayOf(poll), 250) == 0)
                            val n = Os.read(poll.fd, buf, off, len)
                            if (n > 0) return n
                            read.checkError()
                            return -1
                        }
                    }
                    DataInputStream(input.buffered(65536)).use { stream ->
                        log?.let { Files.newOutputStream(it) }.use { diagnostics -> receive(context, stream, target, diagnostics, control, limit) }
                    }
                }
            }
        }
    }

    private fun receive(context: Context, input: DataInputStream, target: Path, log: OutputStream?, control: BuildControl?, limit: Int) {
        var logged = 0
        val buffer = ByteArray(65536)
        while (true) {
            when (val kind = input.readUnsignedByte()) {
                IRunner.INVALID_HISTORY -> throw HostError("invalid_history", context.getString(R.string.backup_invalid_history))
                IRunner.STORAGE_FULL -> throw HostError("storage_full", context.getString(R.string.ui_storage_is_full_free_some_space_and))
                IRunner.LOCALIZATIONS, IRunner.FRONTEND, IRunner.SNAPSHOT, IRunner.PUB -> {
                    val stage = when (kind) {
                        IRunner.LOCALIZATIONS -> "gen_l10n"
                        IRunner.FRONTEND -> "frontend"
                        IRunner.PUB -> "pub"
                        else -> "gen_snapshot"
                    }
                    control?.stage(stage)
                    log?.write("$stage (runner)\n".toByteArray())
                }
                IRunner.LOG_BYTES -> {
                    val count = input.readInt()
                    if (count !in 1..buffer.size || logged > IRunner.MAX_LOG_BYTES - count) throw IOException("Invalid build log")
                    input.readFully(buffer, 0, count)
                    log?.write(buffer, 0, count)
                    logged += count
                }
                IRunner.ARTIFACT -> {
                    var remaining = input.readInt()
                    if (remaining !in 1..limit) throw IOException("Invalid build length")
                    Files.newOutputStream(target).use { output ->
                        while (remaining > 0) {
                            val count = minOf(remaining, buffer.size)
                            input.readFully(buffer, 0, count)
                            output.write(buffer, 0, count)
                            remaining -= count
                        }
                    }
                    if (input.read() != -1) throw IOException("Trailing build data")
                    log?.write("exit=0\n".toByteArray())
                    return
                }
                else -> throw IOException("Invalid compiler response")
            }
        }
    }
}
