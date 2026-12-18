package dev.flutterlauncher.home

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal val recoverableModelErrors = setOf(
    "output_limit", "stream_interrupted", "network_error", "decode_error", "timeout",
    "http_408", "http_429", "http_500", "http_502", "http_503", "http_504"
)

/** Retry only the pending model request. The graph has already recorded any preceding tool results. */
internal suspend fun <T> retryModelRequest(
    pause: suspend (Long) -> Unit = { delay(it) },
    request: suspend () -> T
): T {
    var retries = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            return request()
        } catch (failure: HostError) {
            val details = failure.details as? Map<*, *>
            if (failure.code !in recoverableModelErrors || retries >= 3 ||
                failure.code == "output_limit" && retries > 0 || details?.get("streamCompleted") == true)
                throw failure
            val initial = if (failure.code == "http_429") 4000L else 1000L
            pause(initial shl retries)
            retries++
        }
    }
}

// Use stable names even when exception classes are obfuscated by R8.
internal fun modelFailureStage(causes: List<Throwable>, status: Int?, lastFrame: String?): String = when {
    status != null && status !in 200..299 -> "http"
    causes.any { it is IncompleteResponse } -> "provider_incomplete"
    causes.any { it is java.net.UnknownHostException } -> "dns"
    causes.any { it is javax.net.ssl.SSLException } -> "tls"
    causes.any { it is java.net.ConnectException } -> "connect"
    causes.any { it is kotlinx.serialization.SerializationException } -> "decode"
    lastFrame == "end" -> "after_stream"
    lastFrame != null -> "stream"
    status != null -> "before_first_frame"
    else -> "before_headers"
}
