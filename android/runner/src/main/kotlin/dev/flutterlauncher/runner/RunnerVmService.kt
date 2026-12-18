package dev.flutterlauncher.runner

import android.app.Service
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.DebugChannel
import dev.flutterlauncher.contract.IPreviewEnded
import dev.flutterlauncher.contract.IRunnerPreviewVm
import dev.flutterlauncher.contract.RunnerPeer
import dev.flutterlauncher.contract.WindowFrameMetrics
import dev.flutterlauncher.contract.PreviewServiceRpc
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException

/** Each JIT process publishes only its current engine. The VM authentication code stays in this UID. */
internal class RunnerVmSession(private val project: String, private val id: String, private val socket: File, private val service: String,
                               private val metrics: WindowFrameMetrics? = null,
                               private val jni: io.flutter.embedding.engine.FlutterJNI? = null) : Closeable {
    private val path: String
    private val clients = mutableSetOf<Relay>()
    private val observers = android.os.RemoteCallbackList<IPreviewEnded>()

    private class Relay(val vm: LocalSocket, val channel: DebugChannel) : Closeable {
        @Synchronized override fun close() {
            runCatching { vm.shutdownInput() }
            runCatching { vm.shutdownOutput() }
            runCatching { vm.close() }
            channel.close()
        }
    }

    init {
        val uri = Uri.parse(service)
        require(uri.scheme == "unix" && uri.path == socket.absolutePath)
        val token = requireNotNull(uri.getQueryParameter("token"))
        require(token.isNotEmpty())
        path = "/" + Uri.encode(token) + "/ws"
        synchronized(Companion) {
            check(current == null)
            current = this
        }
    }

    override fun close() = synchronized(Companion) {
        if (current === this) current = null
        clients.forEach { it.close() }
        val count = observers.beginBroadcast()
        try {
            for (i in 0 until count) runCatching { observers.getBroadcastItem(i).onEnded() }
        } finally {
            observers.finishBroadcast()
            observers.kill()
        }
    }

    companion object {
        private var current: RunnerVmSession? = null

        @Synchronized fun observe(project: String, session: String, observer: IPreviewEnded): Boolean {
            val vm = current ?: return false
            return vm.project == project && vm.id == session && vm.observers.register(observer)
        }

        @Synchronized fun forget(observer: IPreviewEnded) { current?.observers?.unregister(observer) }

        @Synchronized fun frameStats(project: String, session: String): String? {
            val vm = current ?: return null
            if (project != vm.project || session != vm.id) return null
            val sample = vm.metrics ?: return null
            if ("activityToFlutterFrameMicros" !in sample.startup()) return null
            return JSONObject(sample.frames()).toString()
        }

        fun reloadAssets(context: android.content.Context, project: String, id: String, path: String, revision: String): String? {
            val vm = synchronized(this) { current?.takeIf { it.project == project && it.id == id } } ?: return null
            val jni = requireNotNull(vm.jni)
            // Android caches Resources by APK path. Each generation needs a distinct path.
            val apk = File.createTempFile("reload-", ".apk", vm.socket.parentFile)
            try {
                RunnerDrafts(context).withLinkRoot(project, "") { root, _ ->
                    val file = dev.flutterlauncher.home.WorkspaceFiles(root).resolve(path, false)
                    if (!java.nio.file.Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                        dev.flutterlauncher.home.WorkspaceHistory.digestFile(file) != revision)
                        throw IOException("文件已改变，请重新选择")
                    FlutterAssetBundle.build(context, root, apk.toPath())
                }
                check(apk.setReadOnly())
                val assets = runnerAssets(context, apk)
                val update = java.util.concurrent.FutureTask {
                    check(synchronized(this) { current === vm })
                    jni.updateJavaAssetManager(assets, "flutter_assets")
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post(update)
                update.get()
                return reload(project, id, null)
            } finally { apk.delete() }
        }

        fun reload(project: String, id: String, delta: File?): String? {
            val vm = synchronized(this) { current?.takeIf { it.project == project && it.id == id } } ?: return null
            val isolate = PreviewServiceRpc.request(vm.service, vm.socket, "getVM", null, null)
                .getJSONArray("isolates").getJSONObject(0).getString("id")
            val start = android.os.SystemClock.elapsedRealtimeNanos()
            val loaded = if (delta == null) JSONObject().put("success", true)
                else PreviewServiceRpc.request(vm.service, vm.socket, "reloadSources", isolate, delta)
            val rebuilt = android.os.SystemClock.elapsedRealtimeNanos()
            val accepted = loaded.getBoolean("success")
            val result = JSONObject().put("accepted", accepted).put("loadMicros", (rebuilt - start) / 1000)
            if (accepted) {
                vm.metrics?.revisionChanged()
                try {
                    PreviewServiceRpc.request(vm.service, vm.socket, "ext.flutter.reassemble", isolate, null)
                    result.put("reassembled", true).put("reassembleMicros", (android.os.SystemClock.elapsedRealtimeNanos() - rebuilt) / 1000)
                } catch (failure: Exception) {
                    result.put("reassembled", false).put("warning", failure.message.orEmpty().take(1024))
                }
            } else result.put("warning", loaded.toString().take(1024))
            return result.toString()
        }

        @Synchronized
        fun open(id: String, headers: String, fd: ParcelFileDescriptor) {
            val session = current
            if (session == null || session.id != id || headers.length > 8192 || session.clients.size >= 4) {
                fd.close()
                return
            }
            val relay = Relay(LocalSocket(), DebugChannel(fd))
            try {
                relay.vm.connect(LocalSocketAddress(session.socket.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                relay.vm.soTimeout = 4000
                relay.vm.outputStream.write(("GET " + session.path + " HTTP/1.1\r\nHost: localhost\r\n" +
                    "Connection: Upgrade\r\nUpgrade: websocket\r\n" + headers + "\r\n").toByteArray(Charsets.US_ASCII))
                relay.vm.soTimeout = 0
                session.clients.add(relay)
                kotlin.concurrent.thread(name = "vm-to-devtools") {
                    try { relay.vm.inputStream.copyTo(relay.channel.output) }
                    catch (_: IOException) { /* Client revoked or engine stopped. */ }
                    finally { relay.close() }
                }
                kotlin.concurrent.thread(name = "devtools-to-vm") {
                    try { relay.channel.input.copyTo(relay.vm.outputStream) }
                    catch (_: IOException) { /* The opposite reader also wakes on shutdown. */ }
                    finally {
                        relay.close()
                        synchronized(this) { session.clients.remove(relay) }
                    }
                }
            } catch (error: IOException) { relay.close() }
        }
    }
}

open class RunnerVmService : Service() {
    private fun requireHome() {
        if (Binder.getCallingUid() != RunnerPeer.uid(this, RunnerPeer.HOME)) throw SecurityException("Unexpected caller")
    }
    private val endpoint = object : IRunnerPreviewVm.Stub() {
        override fun capture(protocol: Int, project: String, session: String, edge: Int, channel: ParcelFileDescriptor) {
            ParcelFileDescriptor.AutoCloseOutputStream(channel).use { output ->
                requireHome()
                require(protocol == IRunner.PROTOCOL_VERSION && edge in 128..1600)
                try {
                    dev.flutterlauncher.contract.writeFlutterFrame(output, edge) { RunnerPreviewWindow.capture(project, session) }
                } catch (failure: Exception) {
                    android.util.Log.w("RunnerVmService", "Flutter frame unavailable", failure)
                }
            }
        }
        override fun reloadAssets(protocol: Int, project: String, session: String, path: String, revision: String): String? {
            requireHome()
            require(protocol == IRunner.PROTOCOL_VERSION)
            return try { RunnerVmSession.reloadAssets(this@RunnerVmService, project, session, path, revision) }
            catch (e: Exception) {
                JSONObject().put("accepted", false).put("warning", e.message.orEmpty().take(1024)).toString()
            }
        }
        override fun reloadPrepared(protocol: Int, project: String, session: String): String? {
            requireHome()
            require(protocol == IRunner.PROTOCOL_VERSION) { "protocol_mismatch" }
            require(java.util.UUID.fromString(project).toString() == project)
            val slot = if (this@RunnerVmService is SecondRunnerVmService) 1 else 0
            return RunnerVmSession.reload(project, session, noBackupFilesDir.resolve("jit-sessions/$slot/$project/delta.dill"))
        }
        override fun frameStats(protocol: Int, project: String, session: String): String? {
            requireHome()
            require(protocol == IRunner.PROTOCOL_VERSION) { "protocol_mismatch" }
            return RunnerVmSession.frameStats(project, session)
        }
        override fun observe(protocol: Int, project: String, session: String, observer: IPreviewEnded): Boolean {
            requireHome()
            require(protocol == IRunner.PROTOCOL_VERSION) { "protocol_mismatch" }
            return RunnerVmSession.observe(project, session, observer)
        }
        override fun forget(observer: IPreviewEnded) {
            requireHome()
            RunnerVmSession.forget(observer)
        }
        override fun openWebSocket(protocol: Int, session: String, headers: String, channel: ParcelFileDescriptor) {
            try {
                requireHome()
                require(protocol == IRunner.PROTOCOL_VERSION) { "protocol_mismatch" }
                RunnerVmSession.open(session, headers, channel)
            } catch (error: Exception) {
                channel.close()
                throw error
            }
        }
    }
    override fun onBind(intent: Intent) = endpoint
}

class SecondRunnerVmService : RunnerVmService()
class RunnerAotFrameService : RunnerVmService()
class SecondRunnerAotFrameService : RunnerVmService()
