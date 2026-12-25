package dev.brewkits.kmpworkmanager.workers.utils

import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.currentTimeMillis
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.fromHttpToGmtDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.discard
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** An answer that says "not now". Any other 4xx will be the same next time. */
internal val HttpStatusCode.isTransient: Boolean
    get() = value in 500..599 || value == 408 || value == 425 || value == 429

/** What the server asks for with `Retry-After`, in seconds or as a date, but at most a day. */
internal fun HttpResponse.retryAfterMs(): Long? {
    val value = headers[HttpHeaders.RetryAfter]?.trim() ?: return null
    val delayMs = value.toLongOrNull()?.coerceAtMost(MAX_RETRY_AFTER_MS)?.times(1_000)
        ?: runCatching { value.fromHttpToGmtDate().timestamp - currentTimeMillis() }.getOrNull()
        ?: return null
    return delayMs.takeIf { it > 0 }?.coerceAtMost(MAX_RETRY_AFTER_MS)
}

private const val MAX_RETRY_AFTER_MS = 24 * 60 * 60 * 1_000L

/**
 * Hands the body to [read] while it arrives.
 *
 * Use this, not `bodyAsChannel()` alone: that starts a coroutine which copies the body to the channel. If
 * [read] stops before the end, it waits for room in the channel, and `HttpStatement.execute` waits for it,
 * forever.
 */
internal suspend fun <T> HttpResponse.readBody(read: suspend (ByteReadChannel) -> T): T {
    val channel = bodyAsChannel()
    try {
        return read(channel)
    } finally {
        channel.cancel(null)
    }
}

/**
 * Reads what is left of a short body, so that the connection can be used again. The body itself is of no
 * interest, and neither is an error while reading it: the server has answered already.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun HttpResponse.discardBody() {
    try {
        readBody { it.discard(MAX_DISCARDED_BYTES) }
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
    }
}

private const val MAX_DISCARDED_BYTES = 64 * 1024L

/** A request that threw. The network is likely to be better next time, a forbidden redirect is not. */
internal fun failureOf(message: String, cause: Exception): WorkerResult.Failure =
    WorkerResult.Failure("$message: ${cause.message}", shouldRetry = cause !is UnsafeRedirectException)
