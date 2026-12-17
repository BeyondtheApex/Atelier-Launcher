package dev.flutterlauncher.home

import java.net.Inet4Address
import java.net.BindException
import java.net.NetworkInterface
import java.util.UUID

internal const val DEBUG_LOOPBACK = "127.0.0.1"

internal data class DebugAddress(val ip: String, val network: String)

internal fun debugAddresses(): List<DebugAddress> {
    val found = mutableListOf(DebugAddress(DEBUG_LOOPBACK, ""))
    for (adapter in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().sortedBy { it.name }) {
        if (!adapter.isUp) continue
        for (address in adapter.inetAddresses.toList().filterIsInstance<Inet4Address>()) {
            if (!address.isLoopbackAddress && !address.isAnyLocalAddress && !address.isMulticastAddress) {
                found += DebugAddress(address.hostAddress ?: continue, adapter.name)
            }
        }
    }
    return found.distinctBy { it.ip }
}

/** Access is serialized by the owning RunnerDebugSession, including provider calls and teardown. */
internal class PreviewDebugEndpoint(private val vm: () -> DebugVm) {
    private var connection: PreviewDebugConnection? = null
    private var host = DEBUG_LOOPBACK

    fun describe(session: String, selected: String?, localLink: Boolean): Map<String, Any> {
        val next = selected ?: host
        val local = next == DEBUG_LOOPBACK
        var endpoint = connection
        if (endpoint == null || local != (host == DEBUG_LOOPBACK)) {
            val port = endpoint?.port() ?: 0
            val path = endpoint?.publicPath ?: "/${UUID.randomUUID()}/ws"
            close()
            endpoint?.awaitClosed()
            endpoint = try {
                PreviewDebugConnection(local, port, path, vm())
            } catch (occupied: BindException) {
                if (port == 0) throw occupied
                PreviewDebugConnection(local, 0, path, vm())
            }
            connection = endpoint
        }
        host = next
        return endpoint.describe(session, if (localLink) DEBUG_LOOPBACK else next)
    }

    fun close() {
        connection?.close()
        connection = null
        host = DEBUG_LOOPBACK
    }
}
