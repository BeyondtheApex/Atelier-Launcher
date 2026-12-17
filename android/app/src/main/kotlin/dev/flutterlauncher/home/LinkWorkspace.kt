package dev.flutterlauncher.home

import android.content.Context
import dev.flutterlauncher.contract.IRunner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/** The lease identifies a Runner draft generation. File bytes never enter the host workspace. */
internal class LinkWorkspace(private val app: Context, private val project: String, val owner: String) {
    private val leases = LinkLeases()
    private val draft = DraftTransfer(app, project)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var closed = false

    @Synchronized fun prepare(requestId: String?): String {
        check(!closed)
        return leases.prepare(requestId, draft.generation())
    }

    @Synchronized fun valid(id: String): Boolean {
        val generation = try { draft.generation() } catch (error: HostError) {
            if (error.code != "workspace_missing") throw error
            null
        }
        return leases.valid(id, generation)
    }

    @Synchronized fun connection(id: String): Map<String, Any> {
        val lease = leases[id]
        lease.tunnel?.close()
        val tunnel = Tunnel(lease.generation)
        lease.tunnel = tunnel
        return try {
            runBlocking { withTimeout(15_000) { tunnel.ready.await() } }
        } catch (failure: Exception) {
            tunnel.close()
            throw failure
        }
    }

    @Synchronized fun replaceFile(id: String, from: String, to: String): org.json.JSONObject {
        val lease = leases[id]
        return draft.metadata("workspace.replaceFile",
            mapOf("generation" to lease.generation, "from" to from, "to" to to))
    }

    @Synchronized fun release(id: String): Map<String, Boolean> {
        leases.release(id)
        return mapOf("closed" to true)
    }

    @Synchronized fun close() {
        closed = true
        RunnerDartClient.cancel("agent:$owner")
        leases.close()
        scope.cancel()
    }

    private inner class Tunnel(generation: String) : LinkLeases.Tunnel {
        private val ticket = UUID.randomUUID().toString()
        private val listener = ServerSocket(0).apply { soTimeout = 12_000 }
        private val runnerSocket = Socket()
        private var client: Socket? = null
        private var stopped = false
        val ready = CompletableDeferred<Map<String, Any>>()
        override val finished get() = job.isCompleted
        private val job = scope.launch {
            try {
                withRunner(app) { runner, _ ->
                    val endpoint = runner.openLinkFiles(IRunner.PROTOCOL_VERSION, project, generation, ticket)
                    try {
                        val port = endpoint.getInt("port").also { require(it in 1..65535) }
                        val address = InetSocketAddress("127.0.0.1", port)
                        runnerSocket.connect(address, 3_000)
                        runnerSocket.soTimeout = 45_000
                        check(endpoint.getString("generation") == generation) { "workspace_expired" }
                        ready.complete(mapOf(
                            "port" to listener.localPort, "secret" to requireNotNull(endpoint.getString("secret")),
                            "fingerprint" to requireNotNull(endpoint.getString("fingerprint"))))
                        val peer = listener.accept().apply { soTimeout = 45_000 }
                        synchronized(this@Tunnel) {
                            if (stopped) { peer.close(); return@withRunner Unit }
                            client = peer
                        }
                        listener.close()
                        coroutineScope {
                            launch { forward(peer, runnerSocket) }
                            forward(runnerSocket, peer)
                        }
                    } finally {
                        closeSockets()
                        runCatching { runner.closeLinkFiles(IRunner.PROTOCOL_VERSION, ticket) }
                    }
                }
            } catch (failure: Exception) {
                ready.completeExceptionally(failure)
            } finally {
                closeSockets()
            }
        }

        private fun forward(from: Socket, to: Socket) {
            try {
                from.getInputStream().copyTo(to.getOutputStream())
                to.shutdownOutput()
            } catch (_: java.io.IOException) {
                closeSockets()
            }
        }

        @Synchronized private fun closeSockets() {
            stopped = true
            runCatching { listener.close() }
            runCatching { runnerSocket.close() }
            runCatching { client?.close() }
        }

        override fun close() {
            closeSockets()
            job.cancel()
        }
    }
}
