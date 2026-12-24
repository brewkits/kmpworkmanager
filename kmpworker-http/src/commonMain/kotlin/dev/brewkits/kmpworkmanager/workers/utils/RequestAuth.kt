package dev.brewkits.kmpworkmanager.workers.utils

import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.workers.config.HmacSigningConfig
import dev.brewkits.kmpworkmanager.workers.config.TokenRefreshConfig
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header

/**
 * Applies the refreshed token (if any) and then the HMAC signature. The one place every HTTP
 * worker does this, so the ordering rules below cannot drift between them.
 *
 * Call it **last** in the request block: the signature has to describe the request as sent.
 *
 * @param bodyOnWire Exactly the text passed to `setBody`, or `null` when nothing signable is
 *   sent. Workers that stream their body cannot supply it, which is why their configs reject
 *   [HmacSigningConfig.signBody] instead of signing an empty body here.
 * @param newToken Token to send in place of the configured one, or `null` for the first attempt.
 */
internal fun HttpRequestBuilder.applyRequestAuth(
    method: String,
    url: String,
    bodyOnWire: String?,
    newToken: String?,
    tokenRefresh: TokenRefreshConfig?,
    hmacSigning: HmacSigningConfig?
) {
    if (newToken != null && tokenRefresh != null) {
        // `header()` APPENDS, so the stale value from config.headers must go first or the
        // request would carry both.
        headers.remove(tokenRefresh.authHeaderName)
        header(tokenRefresh.authHeaderName, "${tokenRefresh.authHeaderPrefix}$newToken")
    }
    // The signature covers METHOD/URL/BODY/TIMESTAMP, not headers. A retried request is
    // re-signed because its timestamp differs, not because its token does.
    hmacSigning?.let { applyHmacSigning(method, url, bodyOnWire, it) }
}

/**
 * True when [config] is absent or its refresh URL passes the same SSRF gate as the primary
 * URL. The refresh endpoint is a second outbound destination the worker calls directly.
 */
internal fun isRefreshUrlSafe(tag: String, config: TokenRefreshConfig?): Boolean {
    if (config == null || SecurityValidator.validateURL(config.refreshUrl)) return true
    Logger.e(tag, "Invalid or unsafe refresh URL: ${SecurityValidator.sanitizedURL(config.refreshUrl)}")
    return false
}
