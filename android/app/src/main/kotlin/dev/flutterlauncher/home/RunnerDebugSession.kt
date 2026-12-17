package dev.flutterlauncher.home

import android.content.Context
import android.os.Binder
import android.os.IBinder
import dev.flutterlauncher.contract.IPreviewEnded
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.IRunnerPreviewVm
import dev.flutterlauncher.contract.RunnerPeer
import kotlinx.coroutines.runBlocking

/** Owned by the private Home provider for one slot. Only this side can open the public listener. */
internal class RunnerDebugSession {
    private inner class Lease(val project: String, val id: String, val remote: IRunnerPreviewVm, val uid: Int) :
        IPreviewEnded.Stub(), IBinder.DeathRecipient {
        val endpoint = PreviewDebugEndpoint { DebugVm.runner(remote, id) }
        override fun onEnded() {
            if (Binder.getCallingUid() != uid) throw SecurityException("Unexpected caller")
            release(this)
        }
        override fun binderDied() = release(this)
    }

    private var active: Lease? = null

    @Synchronized private fun release(lease: Lease) {
        if (active !== lease) return
        active = null
        lease.endpoint.close()
        runCatching { lease.remote.asBinder().unlinkToDeath(lease, 0) }
        runCatching { lease.remote.forget(lease) }
    }

    @Synchronized fun call(context: Context, second: Boolean, project: String, id: String, close: Boolean,
                           selected: String? = null, localLink: Boolean = true): Map<String, Any> {
        val previous = active
        if (previous != null && previous.project == project && previous.id == id) {
            if (!close) return previous.endpoint.describe(id, selected, localLink)
            release(previous)
            return mapOf("session" to id, "closed" to true)
        }
        val unavailable = HostError("preview_unavailable", "此项目的 JIT 预览尚未就绪或已结束")
        val service = RunnerPeer.RUNNER + if (second) ".SecondRunnerVmService" else ".RunnerVmService"
        return runBlocking {
            withRunnerService(context, service) { binder, uid ->
                val remote = IRunnerPreviewVm.Stub.asInterface(binder)
                val lease = Lease(project, id, remote, uid)
                binder.linkToDeath(lease, 0)
                try {
                    if (!remote.observe(IRunner.PROTOCOL_VERSION, project, id, lease)) throw unavailable
                    if (close) return@withRunnerService mapOf("session" to id, "closed" to true)
                    val info = lease.endpoint.describe(id, selected, localLink)
                    previous?.let(::release)
                    active = lease
                    info
                } finally {
                    if (active !== lease) {
                        lease.endpoint.close()
                        runCatching { binder.unlinkToDeath(lease, 0) }
                        runCatching { remote.forget(lease) }
                    }
                }
            }
        }
    }
}
