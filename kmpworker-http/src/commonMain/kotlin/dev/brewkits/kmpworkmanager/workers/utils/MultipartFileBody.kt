package dev.brewkits.kmpworkmanager.workers.utils

import dev.brewkits.kmpworkmanager.utils.AppDispatchers
import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.buffer
import okio.use
import kotlin.random.Random

/** The [fields] and one file, streamed from disk: at most one chunk is in memory. */
@Suppress("LongParameterList")
internal class MultipartFileBody(
    private val fileSystem: FileSystem,
    private val path: Path,
    private val fieldName: String,
    fileName: String?,
    mimeType: String?,
    private val fields: Map<String, String>?,
    private val throttle: BandwidthThrottle?,
    /** Called before each chunk, with the number of bytes sent so far. */
    private val onChunk: suspend (sent: Long) -> Unit
) : OutgoingContent.WriteChannelContent() {

    private val boundary = "KmpWorkManagerBoundary" + Random.nextBytes(16).joinToString("") { (it + 128).toString(36) }
    private val fileName = fileName ?: path.name
    private val mimeType = (mimeType ?: "application/octet-stream").filterNot { it == '\r' || it == '\n' }

    override val contentType: ContentType = ContentType.MultiPart.FormData.withParameter("boundary", boundary)

    override suspend fun writeTo(channel: ByteWriteChannel) {
        fields?.forEach { (name, value) ->
            channel.writeStringUtf8("--$boundary\r\n")
            channel.writeStringUtf8("Content-Disposition: form-data; name=\"${escape(name)}\"\r\n\r\n")
            channel.writeStringUtf8("$value\r\n")
        }
        channel.writeStringUtf8("--$boundary\r\n")
        channel.writeStringUtf8(
            "Content-Disposition: form-data; name=\"${escape(fieldName)}\"; filename=\"${escape(fileName)}\"\r\n"
        )
        channel.writeStringUtf8("Content-Type: $mimeType\r\n\r\n")

        // Okio blocks.
        withContext(AppDispatchers.IO) {
            fileSystem.source(path).buffer().use { source ->
                val chunk = ByteArray(CHUNK_SIZE)
                var sent = 0L
                while (true) {
                    onChunk(sent)
                    val read = source.read(chunk)
                    if (read <= 0) break
                    channel.writeFully(chunk, 0, read)
                    sent += read
                    throttle?.consume(read)
                }
            }
        }
        channel.writeStringUtf8("\r\n--$boundary--\r\n")
    }

    /** As browsers do it. A quote or a line break would end the name and could add headers. */
    private fun escape(name: String) = name.replace("\"", "%22").replace("\r", "%0D").replace("\n", "%0A")

    private companion object {
        const val CHUNK_SIZE = 64 * 1024
    }
}
