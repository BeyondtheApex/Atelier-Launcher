package dev.flutterlauncher.home

import java.util.UUID
import java.util.concurrent.TimeUnit

/** Serialized by LinkWorkspace. An idle SFTP connection can be reopened against the same draft. */
internal class LinkLeases(private val now: () -> Long = System::nanoTime) {
    interface Tunnel : AutoCloseable {
        val finished: Boolean
    }

    class Lease(val generation: String, val reserved: Long, var tunnel: Tunnel? = null)
    private val leases = linkedMapOf<String, Lease>()

    fun prepare(requestId: String?, generation: String): String {
        val id = if (requestId == null) UUID.randomUUID().toString() else {
            require(requestId.length in 1..64)
            UUID.nameUUIDFromBytes("$generation/$requestId".toByteArray()).toString()
        }
        leases.filterValues { it.generation != generation }.keys.forEach(::release)
        if (id in leases) return id
        val time = now()
        if (leases.size >= 4) {
            // A crashed tray cannot send workspace.close. Never displace a live transfer
            // or a fresh reservation between workspace.prepare and workspace.sftp.
            val idle = leases.entries.firstOrNull { (_, lease) ->
                lease.tunnel?.finished ?: (time - lease.reserved >= TimeUnit.SECONDS.toNanos(30))
            } ?: throw HostError("busy", "Close an existing desktop mount first")
            release(idle.key)
        }
        leases[id] = Lease(generation, time)
        return id
    }

    fun valid(id: String, generation: String?): Boolean {
        val lease = leases[id] ?: return false
        if (lease.generation == generation) return true
        release(id)
        return false
    }

    operator fun get(id: String) = leases[id] ?: throw HostError("workspace_expired", "Open a new workspace")
    fun release(id: String) { leases.remove(id)?.tunnel?.close() }
    fun close() = leases.keys.toList().forEach(::release)
}
