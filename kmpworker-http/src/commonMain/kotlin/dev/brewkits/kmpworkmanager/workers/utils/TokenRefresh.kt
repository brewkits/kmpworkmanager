package dev.brewkits.kmpworkmanager.workers.utils

import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.workers.config.TokenRefreshConfig
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okio.Buffer
import okio.IOException
import kotlin.concurrent.Volatile

private const val TAG = "TokenRefresh"

/**
 * Sends the request from [prepare] and hands the response to [read] while the body still arrives, so
 * that nothing keeps a whole body in memory.
 *
 * If the answer is `401` and [config] is non-null, refreshes the token via [config] and sends the request
 * **exactly once** more with the new token. Never loops: a still-401 retry response, a failed/non-2xx
 * refresh call, or a refresh response body that doesn't contain [TokenRefreshConfig.tokenResponsePath] all
 * leave [read] with the last response.
 *
 * @param prepare Receives the new token (or `null` on the first call) so the caller can inject it into the
 *   appropriate header, and sign the request again.
 */
internal suspend fun <T> executeWithTokenRefresh(
    client: HttpClient,
    config: TokenRefreshConfig?,
    prepare: suspend (newToken: String?) -> HttpStatement,
    read: suspend (HttpResponse) -> T
): T = TokenRefresher(client, config).execute(prepare, read)

/**
 * The [executeWithTokenRefresh] flow for a worker that sends several requests, possibly
 * concurrently — chunks of one download, files of one batch.
 *
 * Those requests share one token. When it expires they all see `401` at about the same time,
 * and refreshing once per request would be N calls to the auth server; with rotating refresh
 * tokens it is worse than wasteful, because the second call presents a token the first one
 * already spent. So the first `401` refreshes while the rest wait, then all use its result.
 *
 * Scope it to one `doWork` call. A failed refresh is remembered for that long, and no longer.
 */
internal class TokenRefresher(
    private val client: HttpClient,
    private val config: TokenRefreshConfig?
) {
    private val mutex = Mutex()

    /** Latest refreshed token, `null` until a refresh succeeds. Written under [mutex]. */
    @Volatile
    private var token: String? = null

    /** Set once refreshing is known not to help, so later requests stop trying. */
    @Volatile
    private var gaveUp = false

    /** See [executeWithTokenRefresh]. */
    suspend fun <T> execute(
        prepare: suspend (newToken: String?) -> HttpStatement,
        read: suspend (HttpResponse) -> T
    ): T {
        val tokenUsed = token
        val first = prepare(tokenUsed).execute { response ->
            val newToken = if (response.status == HttpStatusCode.Unauthorized) refresh(tokenUsed) else null
            if (newToken != null) Outcome.SendAgain(newToken) else Outcome.Done(read(response))
        }
        return when (first) {
            is Outcome.Done -> first.value
            is Outcome.SendAgain -> prepare(first.token).execute { response ->
                if (response.status == HttpStatusCode.Unauthorized) gaveUp = true
                read(response)
            }
        }
    }

    private sealed interface Outcome<out T> {
        class Done<T>(val value: T) : Outcome<T>
        class SendAgain(val token: String) : Outcome<Nothing>
    }

    private suspend fun refresh(tokenUsed: String?): String? {
        if (config == null) return null
        val newToken = mutex.withLock {
            when {
                // Another request refreshed while this one was in flight or waiting.
                token != tokenUsed -> token
                gaveUp -> null
                else -> refreshToken(client, config).also { if (it == null) gaveUp = true else token = it }
            }
        }
        if (newToken == null) {
            Logger.w(TAG, "Token refresh failed or returned no usable token — keeping the original 401")
        } else {
            Logger.i(TAG, "Token refreshed — sending the original request once more")
        }
        return newToken
    }
}

private suspend fun refreshToken(client: HttpClient, config: TokenRefreshConfig): String? {
    // Belt-and-suspenders SSRF gate: every worker calls isRefreshUrlSafe() in doWork() before
    // this ever runs, but that gate lives in the caller. Checking again keeps this safe for a
    // future caller that forgets it.
    if (!SecurityValidator.validateURL(config.refreshUrl)) {
        Logger.e(TAG, "Refusing to call unsafe refresh URL: ${SecurityValidator.sanitizedURL(config.refreshUrl)}")
        return null
    }
    return try {
        val text = client.prepareRequest(config.refreshUrl) {
            method = HttpMethod.parse(config.refreshMethod)
            config.refreshHeaders?.forEach { (key, value) -> header(key, value) }
            if (config.refreshBody != null) {
                setBody(config.refreshBody)
                contentType(ContentType.Application.Json)
            }
        }.execute { response ->
            if (response.status.value in 200..299) {
                readBoundedBody(response, SecurityValidator.MAX_RESPONSE_BODY_SIZE.toLong())
            } else {
                Logger.w(TAG, "Refresh endpoint returned ${response.status.value} — not retrying original request")
                null
            }
        } ?: return null
        val json = Json.parseToJsonElement(text)
        // Blank counts as "no usable token" — an empty access_token would otherwise send
        // "Authorization: Bearer " on retry, a request the server will reject anyway but
        // that masks the real failure (a malformed/incomplete refresh response) behind a
        // second, misleading 401.
        extractByDotPath(json, config.tokenResponsePath)?.takeUnless { it.isBlank() }
    } catch (e: CancellationException) {
        // Not a failed refresh: the worker is being stopped.
        throw e
    } catch (e: Exception) {
        // A response that cannot be parsed would be quoted, with the token in it.
        val url = SecurityValidator.sanitizedURL(config.refreshUrl)
        Logger.e(TAG, "Token refresh call to $url failed: ${e.message?.substringBefore("JSON input:")?.trim()}")
        null
    }
}

/**
 * Reads [response]'s body through a bounded channel loop instead of [bodyAsText] — a
 * misbehaving or compromised refresh endpoint returning an unbounded body must not be
 * allowed to buffer arbitrarily large amounts of RAM. Mirrors the accumulate-and-throw
 * pattern in `HttpDownloadWorker`'s streaming loop (checking bytes actually read rather
 * than trusting `Content-Length`, which a malicious server can lie about or omit).
 */
private suspend fun readBoundedBody(response: HttpResponse, maxBytes: Long): String = response.readBody { channel ->
    val chunk = ByteArray(8192)
    val accumulated = Buffer()
    var total = 0L
    while (!channel.isClosedForRead) {
        val bytesRead = channel.readAvailable(chunk)
        if (bytesRead == -1) break
        if (bytesRead > 0) {
            total += bytesRead
            if (total > maxBytes) {
                throw IOException("Token refresh response too large: exceeds limit of $maxBytes bytes")
            }
            accumulated.write(chunk, 0, bytesRead)
        }
    }
    accumulated.readUtf8()
}

/**
 * Navigates [root] through [path]'s dot-separated keys (e.g. `"auth.access_token"` into
 * `{"auth":{"access_token":"..."}}`) and returns the string content of the value found
 * there, or `null` if any segment is missing, not an object, or the final value isn't a
 * JSON string/primitive.
 */
internal fun extractByDotPath(root: JsonElement, path: String): String? {
    var current: JsonElement = root
    for (key in path.split('.')) {
        val obj = current as? JsonObject ?: return null
        current = obj[key] ?: return null
    }
    val primitive = current as? JsonPrimitive ?: return null
    return primitive.takeUnless { it == kotlinx.serialization.json.JsonNull }?.let {
        runCatching { it.jsonPrimitive.content }.getOrNull()
    }
}
