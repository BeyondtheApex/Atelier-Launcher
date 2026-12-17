package dev.flutterlauncher.home

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import dev.flutterlauncher.contract.DescriptorOptions
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.ResidentWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The VM consumes only Kernels received for its own session; the resident compiler lives in the runner. */
internal class IncrementalCompiler(context: Context, @JvmField val project: ShellProjects.Project,
                                   @JvmField val sessionId: String, progress: JitStartupLog,
                                   inputs: dev.flutterlauncher.contract.DraftBuildInputs,
                                   @JvmField val capabilities: ShellCapabilities, archive: ParcelFileDescriptor) : Closeable {
    internal var queries: PreviewQuerySession? = null
    @Volatile @JvmField var loadedGeneration = 0L
    @Volatile @JvmField var restartRequired = false
    private val app = context.applicationContext
    private val dataFormat = inputs.dataFormat
    private val packageRevision = inputs.packageRevision
    private val work: Path
    private val socket: ParcelFileDescriptor
    private val input: DataInputStream
    private val output: DataOutputStream
    private var binding: Job? = null

    class RejectedSeed(message: String) : IOException(message)
    private class CompileFailure(message: String) : IOException(message)

    init {
        RunnerAssets.verify(context)
        progress.stage(R.string.checking_permissions)
        PreviewTask.requireAccess(context, project.id(), null, capabilities)
        val slot = if (context is SecondJitPreparationActivity) 1 else 0
        val revision = BuildManifest.hex(inputs.revision)
        val parent = context.noBackupFilesDir.toPath().resolve("jit-sessions").resolve(slot.toString())
        // A single preparation/preview process owns each slot. Clean abandoned Kernels on its first launch.
        synchronized(activeRoots) {
            if (parent !in activeRoots) {
                ShellProjects.removeTree(parent)
                Files.createDirectories(parent)
                activeRoots.add(parent)
            }
        }
        work = Files.createDirectory(parent.resolve(project.id()))
        val (client, peer) = ParcelFileDescriptor.createReliableSocketPair()
        socket = client
        input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(client.dup()).buffered(65536))
        output = DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(client.dup()).buffered(65536))
        try {
            DescriptorOptions.setTimeout(client, false, 600000)
            DescriptorOptions.setTimeout(client, true, 600000)
            progress.stage(R.string.prepare_session)
            try {
                val submitted = CompletableDeferred<Unit>()
                binding = CoroutineScope(Dispatchers.IO).launch {
                    try {
                        withRunner(app) { endpoint, _ ->
                            endpoint.startResident(IRunner.PROTOCOL_VERSION, slot, project.id(), sessionId, revision,
                                inputs.entry, Math.toIntExact(archive.statSize), archive, peer)
                            submitted.complete(Unit)
                            awaitCancellation()
                        }
                    } catch (error: Exception) {
                        submitted.completeExceptionally(error)
                        runCatching { Os.shutdown(client.fileDescriptor, OsConstants.SHUT_RDWR) }
                    }
                }
                runBlocking { submitted.await() }
            } finally {
                peer.close()
            }
            progress.stage(R.string.await_frontend)
            awaitReady(progress)
        } catch (error: Exception) {
            peer.close()
            close()
            throw error
        }
    }

    fun compileChanges(changes: Map<String, ByteArray?>) {
        val current = DraftTransfer(app, project.id()).buildInputs(false)
        if (dataFormat != current.dataFormat || packageRevision != current.packageRevision) {
            restartRequired = true
            throw HostError("restart_required", "项目数据格式或依赖图已改变，请重新打开预览")
        }
        require(changes.size in 1..128)
        exchange {
            output.writeByte(ResidentWire.WINDOW_DELTA)
            output.writeInt(changes.size)
            for ((name, bytes) in changes) {
                output.writeUTF(name)
                output.writeInt(bytes?.size ?: -1)
                if (bytes != null) output.write(bytes)
            }
            output.flush()
            when (input.read()) {
                ResidentWire.ACK -> Unit
                ResidentWire.RELOAD_ERROR -> throw CompileFailure(ResidentWire.readMessage(input))
                else -> throw IOException("Missing frontend acknowledgement")
            }
        }
    }

    @Throws(IOException::class)
    fun decide(accept: Boolean) {
        exchange {
            output.writeByte(if (accept) ResidentWire.ACCEPT else ResidentWire.REJECT)
            output.flush()
            if (input.readUnsignedByte() != ResidentWire.ACK) throw IOException("Missing frontend acknowledgement")
        }
    }

    private inline fun exchange(action: () -> Unit) {
        try { action() } catch (error: CompileFailure) { throw error } catch (error: Exception) {
            restartRequired = true
            throw IOException("运行器编译会话中断", error)
        }
    }

    private fun awaitReady(progress: JitStartupLog) {
        var logBytes = 0
        while (true) {
            when (input.read()) {
                ResidentWire.LOG -> {
                    val message = ResidentWire.readMessage(input)
                    logBytes += message.length + 1
                    if (logBytes > ResidentWire.MAX_DIAGNOSTIC) throw IOException("Resident log limit exceeded")
                    progress.output(message)
                }
                ResidentWire.ACK -> return
                ResidentWire.RELOAD_ERROR -> throw CompileFailure(ResidentWire.readMessage(input))
                ResidentWire.SESSION_ERROR -> throw IOException(ResidentWire.readMessage(input))
                ResidentWire.SEED_REJECTED -> throw RejectedSeed(ResidentWire.readMessage(input))
                -1 -> { socket.checkError(); throw IOException("运行器编译会话已结束") }
                else -> throw IOException("Invalid resident response")
            }
        }
    }

    override fun close() {
        runCatching { Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR) }
        binding?.cancel()
        runCatching { input.close() }
        runCatching { output.close() }
        socket.close()
        try { ShellProjects.removeTree(work) }
        catch (failure: IOException) { android.util.Log.w("ShellPreview", "清理 JIT 会话失败", failure) }
    }

    private companion object {
        val activeRoots = mutableSetOf<Path>()
    }
}
