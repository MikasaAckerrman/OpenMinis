@file:Suppress("SwallowedException")

package com.openminis.app.provider

import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.data.model.LLMError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Response

/**
 * [P-28] Per-chunk idle timeout for provider streams.
 *
 * The old 600s socket read timeout let a stalled SSE body hold a turn for ten
 * minutes. This wrapper races every next chunk against a bounded idle timer:
 * a stream that stays silent for [DEFAULT_IDLE_MS] fails with a retryable
 * [LLMFailureCode.STREAM_IDLE_TIMEOUT] and cancels its upstream collection,
 * which tears down the OkHttp call instead of waiting for the socket timeout.
 */
object StreamIdleTimeout {
    /**
     * Maximum silence between two streamed chunks before the stream is aborted.
     * Five minutes: OpenAI's Codex Responses path legitimately sits silent for
     * ~3:10 while a reasoning step completes (see OpenAIProvider readTimeout
     * note), so a shorter bound would false-fire; halving the old 600s socket
     * timeout still catches a dead stream twice as fast.
     */
    const val DEFAULT_IDLE_MS: Long = 300_000L

    const val ERROR_PREFIX = "stream idle timeout"

    private const val MILLIS_PER_SECOND = 1_000L

    fun error(idleMs: Long = DEFAULT_IDLE_MS): LLMError = LLMError.TransientError(
        "$ERROR_PREFIX after ${idleMs / MILLIS_PER_SECOND}s without a chunk",
        LLMFailureCode.STREAM_IDLE_TIMEOUT,
    )
}

/** [P-28] Best-effort socket teardown used by provider awaitClose blocks. */
internal fun Call.cancelQuietly() {
    try {
        cancel()
    } catch (_: Exception) {
        /* best effort on teardown */
    }
}

/** [P-28] Best-effort response close used by provider awaitClose blocks. */
internal fun Response.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
        /* already closed by the reader loop */
    }
}

/**
 * Emit upstream chunks unchanged while cancelling the upstream flow when no
 * chunk arrives within [idleMs]. Cancellation propagates through the
 * provider's callbackFlow to its `call.cancel()` cleanup.
 */
@Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
fun <T> Flow<T>.withChunkIdleTimeout(
    idleMs: Long = StreamIdleTimeout.DEFAULT_IDLE_MS,
): Flow<T> = flow {
    require(idleMs > 0) { "idle timeout must be positive" }
    coroutineScope {
        val chunks = Channel<T>(Channel.RENDEZVOUS)
        val producer = launch {
            try {
                this@withChunkIdleTimeout.collect { chunks.send(it) }
                chunks.close()
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                chunks.close(e)
            }
        }
        try {
            while (true) {
                val received = withTimeoutOrNull(idleMs) { chunks.receiveCatching() }
                    ?: throw StreamIdleTimeout.error(idleMs)
                if (received.isClosed) {
                    received.exceptionOrNull()?.let { throw it }
                    break
                }
                emit(received.getOrThrow())
            }
        } finally {
            chunks.cancel()
            producer.cancel()
        }
    }
}
