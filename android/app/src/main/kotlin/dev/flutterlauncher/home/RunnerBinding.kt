package dev.flutterlauncher.home

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.RunnerPeer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

internal suspend fun <T : Any> withRunner(context: Context, block: suspend (IRunner, Int) -> T): T {
    return withRunnerService(context, RunnerPeer.SERVICE) { binder, uid -> block(IRunner.Stub.asInterface(binder), uid) }
}

internal suspend fun <T : Any> withRunnerService(context: Context, service: String, block: suspend (IBinder, Int) -> T): T {
    val app = context.applicationContext
    val uid = try { RunnerPeer.uid(app, RunnerPeer.RUNNER) } catch (_: PackageManager.NameNotFoundException) {
        throw HostError("runner_absent", app.getString(R.string.runner_absent))
    } catch (_: SecurityException) {
        throw HostError("identity_mismatch", app.getString(R.string.runner_identity_mismatch))
    }
    val connected = CompletableDeferred<IBinder>()
    val disconnected = CompletableDeferred<Unit>()
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            connected.complete(service)
        }
        override fun onServiceDisconnected(name: ComponentName) { disconnected.complete(Unit) }
        override fun onBindingDied(name: ComponentName) { disconnected.complete(Unit) }
        override fun onNullBinding(name: ComponentName) { disconnected.complete(Unit) }
    }
    fun unavailable(reason: String): HostError {
        android.util.Log.w("RunnerBinding", "$service: $reason")
        return HostError("runner_unavailable", app.getString(R.string.runner_unavailable))
    }
    try {
        val intent = Intent().setClassName(RunnerPeer.RUNNER, service)
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        var bound = app.bindService(intent, connection, flags)
        // Retry only a rejected association. Never replay a Binder operation.
        for (wait in listOf(250L, 750L, 1500L)) {
            if (bound) break
            try { app.unbindService(connection) } catch (_: IllegalArgumentException) {}
            delay(wait)
            bound = app.bindService(intent, connection, flags)
        }
        if (!bound) {
            val message = app.getString(R.string.runner_bind_rejected)
            android.util.Log.w("RunnerBinding", "$service: bindService returned false")
            throw HostError("runner_bind_rejected", message)
        }
        return coroutineScope {
            val invocation = async {
                val endpoint = withTimeoutOrNull(6000) { connected.await() } ?: throw unavailable("connection timed out")
                block(endpoint, uid)
            }
            try {
                select {
                    invocation.onAwait { it }
                    disconnected.onAwait { throw unavailable("service disconnected") }
                }
            } finally {
                invocation.cancel()
            }
        }
    } catch (_: android.os.RemoteException) {
        throw unavailable("Binder transport failed")
    } finally {
        try { app.unbindService(connection) } catch (_: IllegalArgumentException) {
            // The package disappeared before the binding was registered.
        }
    }
}
