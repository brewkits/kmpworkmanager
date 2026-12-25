package dev.brewkits.kmpworkmanager.workers.config

import kotlinx.serialization.Serializable

/**
 * Configuration for HttpUploadWorker.
 *
 * @property url The HTTP/HTTPS URL to upload to
 * @property filePath Absolute path to the file to upload, which may have up to 10 MB
 * @property fileFieldName Form field name for the file (default: "file")
 * @property fileName Override the uploaded filename (optional)
 * @property mimeType MIME type of the file (default: `application/octet-stream`)
 * @property headers Optional HTTP headers
 * @property fields Additional form fields to include
 * @property timeoutMs Upload timeout in milliseconds (default: 120000ms = 2 minutes)
 * @property maxBytesPerSecond Optional cap on the AVERAGE upload rate, in bytes per second.
 *   `null` (default) means unlimited. See [HttpDownloadConfig.maxBytesPerSecond] for the
 *   full rationale — same token-bucket semantics, upload direction.
 * @property hmacSigning Optional HMAC-SHA256 request signing — see [HmacSigningConfig]. The
 *   body is streamed from disk and cannot be signed, so [HmacSigningConfig.signBody] must be
 *   `false`; anything else is rejected here rather than silently signing an empty body.
 * @property tokenRefresh Optional token refresh on `401` — see [TokenRefreshConfig].
 */
@Serializable
data class HttpUploadConfig(
    val url: String,
    val filePath: String,
    val fileFieldName: String = "file",
    val fileName: String? = null,
    val mimeType: String? = null,
    val headers: Map<String, String>? = null,
    val fields: Map<String, String>? = null,
    val timeoutMs: Long = 120000,
    val maxBytesPerSecond: Long? = null,
    val hmacSigning: HmacSigningConfig? = null,
    val tokenRefresh: TokenRefreshConfig? = null
) {
    init {
        require(hmacSigning?.signBody != true) {
            "hmacSigning.signBody must be false for uploads: the multipart body is streamed " +
                "from disk and is not available to sign"
        }
        require(url.startsWith("http://") || url.startsWith("https://")) {
            "URL must start with http:// or https://"
        }
        require(filePath.isNotBlank()) {
            "File path cannot be blank"
        }
        require(fileFieldName.isNotBlank()) {
            "File field name cannot be blank"
        }
        require(timeoutMs > 0) {
            "Timeout must be positive"
        }
        if (maxBytesPerSecond != null) {
            require(maxBytesPerSecond > 0) { "maxBytesPerSecond must be positive when set, got $maxBytesPerSecond" }
        }
    }
}
