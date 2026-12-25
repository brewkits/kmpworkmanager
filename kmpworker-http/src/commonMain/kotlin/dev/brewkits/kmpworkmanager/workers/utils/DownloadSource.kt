package dev.brewkits.kmpworkmanager.workers.utils

import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.IOException
import okio.Path

/**
 * What a partial download was a part of. Without it, bytes of a file that has changed on the server, or of
 * another URL with the same `savePath`, would be joined to one file.
 *
 * LIFECYCLE: written beside the partial before its first byte, deleted with it.
 */
@Serializable
internal data class DownloadSource(
    /** Not the URL itself, which may contain a signature. */
    val urlHash: String,
    val eTag: String? = null,
    val lastModified: String? = null,
    val totalBytes: Long? = null
) {
    /** For the `If-Range` header, which must not have a weak tag. */
    val validator: String? get() = eTag?.takeUnless { it.startsWith("W/") } ?: lastModified

    /** False only if [other] differs in something that both know. */
    fun isSameFileAs(other: DownloadSource): Boolean =
        urlHash == other.urlHash &&
            !differs(eTag, other.eTag) &&
            !differs(lastModified, other.lastModified) &&
            !differs(totalBytes, other.totalBytes)

    private fun <T : Any> differs(a: T?, b: T?) = a != null && b != null && a != b

    companion object {
        fun hash(url: String): String = url.encodeUtf8().sha256().hex()

        fun of(url: String, response: HttpResponse, totalBytes: Long?) = DownloadSource(
            hash(url),
            response.headers[HttpHeaders.ETag],
            response.headers[HttpHeaders.LastModified],
            totalBytes?.takeIf { it > 0 }
        )
    }
}

internal fun FileSystem.readDownloadSource(path: Path): DownloadSource? = try {
    HttpWorkerJson.decodeFromString<DownloadSource>(read(path) { readUtf8() })
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null // Damaged. SerializationException is one too.
}

internal fun FileSystem.writeDownloadSource(path: Path, source: DownloadSource) {
    write(path) { writeUtf8(HttpWorkerJson.encodeToString(source)) }
}

/** The start and the total size from `Content-Range`, either `null` if not given: `bytes 0-499/1234`. */
internal fun HttpResponse.contentRange(): Pair<Long?, Long?> {
    val value = headers[HttpHeaders.ContentRange]?.substringAfter(' ', "") ?: return null to null
    return value.substringBefore('-', "").toLongOrNull() to value.substringAfterLast('/', "").toLongOrNull()
}
