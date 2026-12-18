package dev.flutterlauncher.home

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ModelRetryTest {
    @Test fun separatesProviderTruncationFromSocketLossAndPreResponseFailures() {
        val lost = java.net.SocketException()
        assertEquals("stream", modelFailureStage(listOf(lost), 200, "text_delta"))
        assertEquals("before_first_frame", modelFailureStage(listOf(lost), 200, null))
        assertEquals("provider_incomplete", modelFailureStage(
            listOf(lost, IncompleteResponse("max_output_tokens")), 200, "text_delta"))
        assertEquals("dns", modelFailureStage(listOf(java.net.UnknownHostException()), null, null))
        assertEquals("http", modelFailureStage(listOf(lost), 503, null))
    }

    @Test fun recoversAfterADroppedStreamAndTransientServerFailure() = runBlocking {
        val waits = mutableListOf<Long>()
        var calls = 0
        val result = retryModelRequest({ waits.add(it) }) {
            when (++calls) {
                1 -> throw HostError("stream_interrupted", "")
                2 -> throw HostError("http_503", "")
                else -> "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals(listOf(1000L, 2000L), waits)
    }

    @Test fun stopsOnPersistentFailureAndDoesNotReplayCompletedRequests() {
        for ((code, complete, limit) in listOf(
            Triple("timeout", false, 4), Triple("output_limit", false, 2),
            Triple("http_401", false, 1), Triple("profile_changed", false, 1),
            Triple("network_error", true, 1)
        )) {
            var calls = 0
            val failure = assertThrows(HostError::class.java) {
                runBlocking {
                    retryModelRequest<Unit>({}) {
                        calls++
                        throw HostError(code, "", mapOf("streamCompleted" to complete))
                    }
                }
            }
            assertEquals(code, failure.code)
            assertEquals(limit, calls)
        }
    }

    @Test fun cancellationDuringBackoffPreventsAnotherRequest() {
        var calls = 0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                retryModelRequest<Unit>({ cancel() }) {
                    calls++
                    throw HostError("network_error", "")
                }
            }
        }
        assertEquals(1, calls)
    }
}
