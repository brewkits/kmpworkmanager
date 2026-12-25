package dev.brewkits.kmpworkmanager.workers.utils

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.takeFrom
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.utils.EmptyContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.takeFrom as takeFromUrlString

/**
 * Installs security-aware manual redirect following on an [HttpClient] whose engine has
 * native redirect-following disabled (`followRedirects(false)` on OkHttp,
 * `followRedirects = false` on the Ktor config — both platform providers set this before
 * calling this function).
 *
 * **Why manual, not Ktor's built-in `HttpRedirect` plugin:** the built-in plugin follows a
 * `Location` header unconditionally. `SecurityValidator.validateURL()` only runs once,
 * against the caller-supplied initial URL — a redirect response could point at a
 * private/loopback/CGNAT address (e.g. `302 → http://169.254.169.254/latest/meta-data/`)
 * that the initial check never sees, defeating the SSRF blocklist entirely. This
 * interceptor re-validates every hop before following it, up to 10 hops, and on a hop to
 * another origin, `http` instead of `https` included, sends only headers that say nothing about
 * the user. An API key or a signature may have any name, so there is no list of what to remove.
 *
 * The method changes as in browsers: `303`, and `301`/`302` after a `POST`, go on with `GET` and
 * without the body. An upload answered with "303, see the result there" was sent twice before.
 *
 * **Why this lives in commonMain:** until this fix, both `HttpClientProvider.android.kt`
 * and `HttpClientProvider.ios.kt` carried an identical, independently-copied ~25-line
 * version of this exact interceptor. Being security-critical logic, two copies risked
 * silently drifting apart on a future change (e.g. adjusting the hop limit, or adding a
 * header to strip, in only one file). One shared implementation removes that risk instead
 * of merely documenting it.
 */
internal fun HttpClient.installSecureRedirectFollowing(): HttpClient {
    plugin(HttpSend).intercept { request ->
        // Tracks the request actually in flight. Reassigning it each hop is load-bearing
        // twice over, and both halves were wrong while this stayed pinned to the initial
        // request: (1) a relative `Location` on hop >= 2 resolved against the *original*
        // host, so a third-party redirect could steer the request back onto the origin at a
        // path of its choosing; (2) `takeFrom(request)` re-copied the `Authorization`/`Cookie`
        // headers from the original request, restoring credentials that an earlier
        // cross-origin hop had deliberately stripped. Chaining from the previous hop's
        // builder makes the strip sticky — once dropped, a header cannot come back.
        var currentRequest = request
        var call = execute(currentRequest)
        var hops = 0
        while (call.response.status.value in redirectStatuses && hops++ < 10) {
            val locationHeader = call.response.headers[HttpHeaders.Location] ?: break

            // Location may be relative (RFC 7231 §7.1.2 — e.g. "/v2/resource"), which is
            // common behind reverse proxies. SecurityValidator.validateURL requires an
            // absolute http(s):// URL, so validating the raw header would reject every
            // legitimate same-origin relative redirect. Resolve it against the current
            // request's URL first — URLBuilder.takeFrom(String) keeps the base's
            // protocol/host/port when the string omits them (a relative path), exactly
            // like Ktor's own built-in HttpRedirect plugin resolves Location headers.
            val location = URLBuilder(currentRequest.url).apply { takeFromUrlString(locationHeader) }.buildString()

            if (!SecurityValidator.validateURL(location)) {
                throw UnsafeRedirectException(
                    "Redirect to unsafe URL blocked: ${SecurityValidator.sanitizedURL(location)}"
                )
            }
            val status = call.response.status.value
            val redirectRequest = HttpRequestBuilder().apply {
                takeFrom(currentRequest)
                url(location)
                if (becomesGet(status, method)) {
                    method = HttpMethod.Get
                    setBody(EmptyContent)
                    headers.remove(HttpHeaders.ContentType)
                }
                // Compared against the *previous hop*, not the original: a chain that has already left
                // the origin must not regain credentials by bouncing back.
                val from = currentRequest.url.build()
                if (!isSameOriginOrUpgrade(from, url.build())) {
                    if (from.protocol == URLProtocol.HTTPS && url.protocol != URLProtocol.HTTPS && hasBody()) {
                        throw UnsafeRedirectException(
                            "Redirect would send the request body unencrypted: " +
                                SecurityValidator.sanitizedURL(location)
                        )
                    }
                    headers.names().filterNot { it.lowercase() in headersForAnyOrigin }.forEach(headers::remove)
                }
            }
            currentRequest = redirectRequest
            call = execute(currentRequest)
        }
        call
    }
    return this
}

/** Will be the same next time, so there is no point in trying again. */
internal class UnsafeRedirectException(message: String) : IllegalStateException(message)

private val redirectStatuses = setOf(301, 302, 303, 307, 308)

private fun becomesGet(status: Int, method: HttpMethod): Boolean = when (status) {
    303 -> method != HttpMethod.Head
    301, 302 -> method == HttpMethod.Post
    else -> false
}

private fun HttpRequestBuilder.hasBody() = body !is EmptyContent && body !is OutgoingContent.NoContent

/** From `http` to `https` on the same host is no other origin here: nothing gets less safe. */
private fun isSameOriginOrUpgrade(from: Url, to: Url): Boolean =
    from.host.equals(to.host, ignoreCase = true) && (
        (from.protocol == to.protocol && from.port == to.port) ||
            (from.protocol == URLProtocol.HTTP && to.protocol == URLProtocol.HTTPS &&
                from.port == from.protocol.defaultPort && to.port == to.protocol.defaultPort)
        )

private val headersForAnyOrigin = setOf(
    "accept", "accept-charset", "accept-encoding", "accept-language", "cache-control", "connection",
    "content-encoding", "content-language", "content-type", "if-range", "pragma", "range", "user-agent"
)
