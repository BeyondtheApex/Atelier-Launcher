package dev.flutterlauncher.home

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class ModelBroker(private val context: Context) {
    private val store = ModelStore(context).also { it.recover() }
    private val network = Executors.newFixedThreadPool(4)
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val active = mutableMapOf<Long, Request>()

    fun call(project: String?, operation: String, args: JSONObject): JSONObject {
        if (project.isNullOrEmpty()) fail("invalid_scope", R.string.model_missing_scope)
        return when (operation) {
            "ai.profiles" -> JSONObject().put("profiles", JSONArray(store.profiles().map { it.publicInfo() }))
            "ai.capabilities" -> store[args.getString("profile")].publicInfo()
            "ai.generate", "ai.stream" -> start(project, operation, args)
            "ai.events" -> store.page(project, args.getString("requestId"), args.optInt("cursor", 0))
            "ai.cancel" -> cancel(project, args.getString("requestId"))
            else -> fail("unsupported", R.string.model_unknown_operation)
        }
    }

    private fun fail(code: String, reason: Int): Nothing = throw HostError(code, context.getString(reason))

    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + canonical(value.get(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    @Synchronized private fun start(project: String, operation: String, args: JSONObject): JSONObject {
        val request = args.getString("requestId")
        if (!request.matches(Regex("[a-zA-Z0-9_-]{1,100}"))) fail("invalid_argument", R.string.model_invalid_id)
        val digest = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest((operation + canonical(args)).toByteArray()), Base64.NO_WRAP)
        if (store.find(project, request, digest) < 0) {
            if (active.size >= 8) fail("busy", R.string.model_queue_full)
            val profile = store[args.getString("profile")]
            val id = store.begin(project, request, digest, profile, context.getString(R.string.model_preparing))
            val job = Request(id)
            active[id] = job
            network.execute { execute(project, profile, args, operation == "ai.stream", job) }
        }
        return JSONObject().put("requestId", request)
    }

    @Synchronized private fun cancel(project: String, request: String): JSONObject {
        val id = store.find(project, request, null)
        if (id < 0) fail("request_missing", R.string.studio_missing_request)
        active[id]?.cancel()
        return store.page(project, request, 0)
    }

    private fun execute(project: String, profile: ModelStore.Profile, args: JSONObject, stream: Boolean, job: Request) {
        var error: String? = null
        try {
            job.request(profile)
            val payload = ModelInput.prepare(context, project, profile, args, stream)
            store.setSummary(job.id, payload.summary)
            job.check()
            job.runtime.generate(profile, payload.messages, stream, job)
        } catch (failure: Exception) {
            error = when (failure) {
                is HostError -> failure.code
                is JSONException -> "protocol_error"
                is SocketTimeoutException -> "timeout"
                is IOException -> "io_error"
                else -> "model_error"
            }
        } finally {
            try { job.finish(error) }
            finally { synchronized(this) { active.remove(job.id) } }
        }
    }

    private inner class Request(val id: Long) : KoogRuntime.Sink {
        val runtime = KoogRuntime(context)
        private val pending = StringBuilder()
        private var reported: JSONObject? = null
        private var cancelled = false
        private var finished = false
        private var sequence = 0
        private var total = 0
        private var delayed: ScheduledFuture<*>? = null

        @Synchronized fun check() {
            if (cancelled) fail("cancelled", R.string.model_cancelled)
        }

        override fun request(profile: ModelStore.Profile) {
            check()
            store.requireCurrentRequest(profile)
        }

        @Synchronized override fun usage(counts: JSONObject) {
            reported = JSONObject().apply {
                for (key in listOf("prompt_tokens", "completion_tokens", "total_tokens")) {
                    (counts.opt(key) as? Number)?.let { put(key, it.toLong()) }
                }
            }
        }

        @Synchronized override fun text(delta: String) {
            check()
            total += delta.length
            if (total > 1024 * 1024) fail("too_large", R.string.model_output_large)
            pending.append(delta)
            if (sequence == 0 || pending.length >= 4096) flush()
            else if (delayed == null) delayed = timer.schedule(::flush, 60, TimeUnit.MILLISECONDS)
        }

        @Synchronized private fun flush() {
            delayed?.cancel(false)
            delayed = null
            var offset = 0
            while (offset < pending.length) {
                var end = minOf(offset + 4096, pending.length)
                if (end < pending.length && pending[end - 1].isHighSurrogate()) end--
                store.append(id, ++sequence, pending.substring(offset, end))
                offset = end
            }
            pending.clear()
        }

        @Synchronized fun cancel() {
            if (finished || cancelled) return
            cancelled = true
            flush()
            store.finish(id, "cancelled", "cancelled", reported)
            runtime.cancel()
        }
        @Synchronized fun finish(error: String?) {
            if (!cancelled) {
                flush()
                store.finish(id, if (error == null) "done" else "error", error, reported)
            }
            finished = true
        }
    }
}
