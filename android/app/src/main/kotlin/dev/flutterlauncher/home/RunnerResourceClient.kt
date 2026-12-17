package dev.flutterlauncher.home

import android.content.Context
import android.os.Binder
import dev.flutterlauncher.contract.IResourceResult
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.RunnerResources
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal data class RunnerSample(val status: Int, val uid: Int? = null, val resources: RunnerResources? = null)

internal suspend fun sampleRunner(context: Context, clear: Boolean = false): RunnerSample {
    return try {
        withRunner(context) { endpoint, uid ->
            val response = CompletableDeferred<RunnerSample>()
            val failure = RunnerSample(R.string.runner_unavailable, uid)
            val result = object : IResourceResult.Stub() {
                override fun onSample(sample: RunnerResources?) {
                    if (Binder.getCallingUid() != uid) throw SecurityException("Unexpected caller")
                    response.complete(if (sample != null && sample.processId > 0 && sample.apkBytes > 0 &&
                        sample.processPssKb >= 0 && sample.sampledAtMillis > 0 && sample.processes != null &&
                        sample.dartActive in 0..64 && sample.dartRuns?.size == sample.dartActive &&
                        sample.dartPssKb >= -1 && sample.dartDiskBytes >= -1 &&
                        sample.dartRuns.all { run -> run != null && run.run?.length == 36 &&
                            run.mode in setOf("console", "render") && run.entry != null && run.entry.length <= 1024 &&
                            run.pssKb >= -1 && run.diskBytes >= -1 && run.pids != null && run.pids.size <= 1024 &&
                            run.pids.all { it > 1 } } &&
                        sample.processes.size <= 1024 && sample.processes.all { it != null && it.pid > 0 &&
                            it.name != null && it.name.length <= 256 && it.pssKb in 0..Int.MAX_VALUE.toLong() } &&
                        sample.processes.map { it.pid }.distinct().size == sample.processes.size)
                        RunnerSample(R.string.runner_resource_sample, uid, sample) else failure)
                }
                override fun onProtocolMismatch(supportedVersion: Int) {
                    if (Binder.getCallingUid() != uid) throw SecurityException("Unexpected caller")
                    response.complete(RunnerSample(R.string.runner_protocol_mismatch, uid))
                }
            }
            if (clear) endpoint.clearSourceCache(IRunner.PROTOCOL_VERSION, result)
            else endpoint.sampleResources(IRunner.PROTOCOL_VERSION, result)
            withTimeoutOrNull(15000) { response.await() } ?: failure
        }
    } catch (e: HostError) {
        RunnerSample(when (e.code) {
            "runner_absent" -> R.string.runner_absent
            "runner_bind_rejected" -> R.string.runner_bind_rejected
            "identity_mismatch" -> R.string.runner_identity_mismatch
            else -> R.string.runner_unavailable
        })
    }
}
