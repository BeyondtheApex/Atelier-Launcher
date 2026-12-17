package dev.flutterlauncher.contract

import android.os.SystemClock
import io.flutter.plugin.common.MethodChannel

class EngineMetrics(session: String) : WindowFrameMetrics(session) {
    private class Calls(var started: Long = 0, var completed: Long = 0, var errors: Long = 0,
                        var total: Long = 0, var longest: Long = 0)
    private val methods = linkedMapOf<String, Calls>()

    fun time(operation: String, target: MethodChannel.Result): MethodChannel.Result {
        val calls = synchronized(methods) {
            val key = if (operation.length <= 128 && (operation in methods || methods.size < 256)) operation else "other"
            methods.getOrPut(key, ::Calls).also { it.started++ }
        }
        val started = SystemClock.elapsedRealtimeNanos()
        return object : MethodChannel.Result {
            fun finish(failed: Boolean) {
                val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1000
                synchronized(methods) {
                    calls.completed++
                    if (failed) calls.errors++
                    calls.total += elapsed
                    calls.longest = maxOf(elapsed, calls.longest)
                }
            }
            override fun success(value: Any?) { finish(false); target.success(value) }
            override fun error(code: String, message: String?, details: Any?) { finish(true); target.error(code, message, details) }
            override fun notImplemented() { finish(true); target.notImplemented() }
        }
    }
    fun apiCalls(): Map<String, Any> = synchronized(methods) {
        mapOf("session" to session, "operations" to methods.mapValues { (_, c) ->
            mapOf("started" to c.started, "completed" to c.completed, "errors" to c.errors,
                "totalMicros" to c.total, "maxMicros" to c.longest)
        })
    }
}
