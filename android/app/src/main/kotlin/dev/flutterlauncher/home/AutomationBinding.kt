package dev.flutterlauncher.home

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import org.json.JSONObject

internal class AutomationBinding(private val context: Context, private val project: String, private val session: String,
                                private val mode: String, private val target: String,
                                private val display: Int = 0) {
    private var endpoint: IBinder? = null
    private var uid = -1

    private fun request(method: String, peer: IBinder, body: JSONObject) =
        context.contentResolver.call(ModelProvider.URI, method, project, Bundle().apply {
            putString("engine", session)
            putBinder("peer", peer)
            putInt("peerUid", uid)
            putString("json", body.toString())
        })

    fun update(enabled: Boolean, x: Int = 0, y: Int = 0) {
        val peer = endpoint ?: return
        attach(peer, uid, enabled, x, y)
    }

    fun attach(peer: IBinder, owner: Int, enabled: Boolean = true, x: Int = 0, y: Int = 0): Boolean {
        check(endpoint == null || endpoint == peer)
        uid = owner
        val schema = JSONObject().put("type", "object")
        val result = request("automation.attach", peer, JSONObject().put("name", "automation").put("version", "1")
            .put("mode", mode).put("target", target).put("display", display)
            .put("enabled", enabled).put("x", x).put("y", y).put("parameters", schema).put("returns", schema))
        if (result == null || result.containsKey("error")) return false
        endpoint = peer
        return true
    }

    fun close() {
        endpoint?.let { runCatching { request("disconnect", it, JSONObject()) } }
        endpoint = null
    }
}
