package dev.brewkits.kmpworkmanager.workers.utils

import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerProgress
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.AppDispatchers
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.currentTimeMillis
import dev.brewkits.kmpworkmanager.workers.config.ChecksumAlgorithm
import dev.brewkits.kmpworkmanager.workers.config.HttpDownloadConfig
import io.ktor.client.HttpClient
import io.ktor.client.plugins.compression.appliedDecoders
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.HashingSource
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.blackholeSink
import okio.buffer
import okio.use

private const val TAG = "HttpDownload"
private const val SERVER_ERROR_DELAY_MS = 30_000L
private const val REPORT_INTERVAL_MS = 200L

/**
 * One download from [HttpDownloadConfig.url] to [savePath], by way of `<savePath>.partial`. Network errors
 * are thrown. The partial is kept then, if the download is resumable.
 */
@Suppress("LongParameterList", "TooManyFunctions")
internal class FileDownload(
    private val client: HttpClient,
    private val fileSystem: FileSystem,
    private val config: HttpDownloadConfig,
    private val savePath: Path,
    private val env: WorkerEnvironment,
    private val tokenRefresher: TokenRefresher
) {
    private val partial = "$savePath.partial".toPath()

    /** See [DownloadSource]. */
    private val sourceFile = "$savePath.partial.source".toPath()
    private val limit = minOf(config.maxBytes ?: Long.MAX_VALUE, SecurityValidator.MAX_RESPONSE_BODY_SIZE.toLong())

    suspend fun run(): WorkerResult {
        val source = if (config.resumable) fileSystem.readDownloadSource(sourceFile) else null
        val existing = resumableBytes(source)
        if (existing == 0L) discardPartial()
        return request(existing, source) ?: run {
            Logger.w(TAG, "The partial is not part of what the server has now — starting over")
            discardPartial()
            request(0, null)
        } ?: WorkerResult.Failure("The server answered a request for the whole file with a part of it")
    }

    private fun resumableBytes(source: DownloadSource?): Long {
        val size = fileSystem.metadataOrNull(partial)?.size ?: 0
        val isKnown = when {
            !config.resumable || size > limit -> false
            // Left by a version before 3.5.2. Only a checksum can tell whether the result is right.
            source == null -> config.expectedChecksum != null
            else -> source.urlHash == DownloadSource.hash(config.url)
        }
        return if (isKnown) size else 0
    }

    /** `null` if the partial must not be used. */
    private suspend fun request(existing: Long, source: DownloadSource?): WorkerResult? =
        tokenRefresher.execute({ newToken -> prepare(existing, source, newToken) }) { response ->
            val status = response.status
            when {
                status == HttpStatusCode.RequestedRangeNotSatisfiable && existing > 0 ->
                    finishComplete(response, existing, source)
                status.isTransient -> {
                    val delayMs = response.retryAfterMs() ?: SERVER_ERROR_DELAY_MS
                    WorkerResult.Retry("server returned HTTP ${status.value}", delayMs)
                }
                !status.isSuccess() -> WorkerResult.Failure("HTTP ${status.value} error")
                status == HttpStatusCode.PartialContent ->
                    if (isRestOf(response, existing, source)) receive(response, existing) else null
                else -> {
                    if (existing > 0) Logger.w(TAG, "The server sends the whole file (HTTP ${status.value})")
                    discardPartial()
                    receive(response, 0)
                }
            }
        }

    private suspend fun prepare(existing: Long, source: DownloadSource?, newToken: String?): HttpStatement =
        client.prepareGet(config.url) {
            timeout {
                requestTimeoutMillis = config.timeoutMs
                connectTimeoutMillis = config.timeoutMs
                socketTimeoutMillis = config.timeoutMs
            }
            SecurityValidator.sanitizeHeaders(config.headers)?.forEach { (key, value) -> header(key, value) }
            // Of a compressed body, neither the size nor a range has to do with the file on disk.
            headers[HttpHeaders.AcceptEncoding] = "identity"
            if (existing > 0) {
                headers[HttpHeaders.Range] = "bytes=$existing-"
                source?.validator?.let { headers[HttpHeaders.IfRange] = it }
                val size = SecurityValidator.formatByteSize(existing)
                Logger.i(TAG, "Resuming at $size: ${SecurityValidator.sanitizedURL(config.url)}")
            }
            applyRequestAuth("GET", config.url, null, newToken, config.tokenRefresh, config.hmacSigning)
        }

    /** `416`: there is nothing after the partial, because it is complete, or because the file is another. */
    private suspend fun finishComplete(response: HttpResponse, existing: Long, source: DownloadSource?): WorkerResult? {
        val total = response.contentRange().second ?: source?.totalBytes
        val isComplete = if (total != null) total == existing else config.expectedChecksum != null
        if (!isComplete) return null
        return finish("Resumed download already complete (${SecurityValidator.formatByteSize(existing)})")
    }

    private fun isRestOf(response: HttpResponse, existing: Long, source: DownloadSource?): Boolean {
        val (start, total) = response.contentRange()
        // A server may ignore If-Range.
        return existing > 0 && (start == null || start == existing) &&
            source?.isSameFileAs(DownloadSource.of(config.url, response, total)) != false
    }

    private suspend fun receive(response: HttpResponse, existing: Long): WorkerResult {
        val total = response.contentRange().second ?: response.contentLength()?.takeIf { it > 0 }?.plus(existing)
        if (total != null && total > limit) return tooLarge(total)
        if (existing == 0L && config.resumable && response.appliedDecoders.isEmpty()) {
            fileSystem.writeDownloadSource(sourceFile, DownloadSource.of(config.url, response, total))
        }

        val onDisk = response.readBody { withContext(AppDispatchers.IO) { copyBody(it, existing, total) } }
        if (onDisk > limit) return tooLarge(onDisk)
        if (total != null && onDisk != total) throw IOException("The body ended after $onDisk of $total bytes")

        val resumed = if (existing > 0) " (resumed from ${SecurityValidator.formatByteSize(existing)})" else ""
        val renamed = if (savePath != config.savePath.toPath()) " (renamed to ${savePath.name})" else ""
        return finish("Downloaded ${SecurityValidator.formatByteSize(onDisk)}$resumed$renamed")
    }

    /** Returns the size of the partial. Stops when it is over the [limit]. */
    private suspend fun copyBody(channel: ByteReadChannel, existing: Long, total: Long?): Long {
        val throttle = config.maxBytesPerSecond?.let { BandwidthThrottle(it) }
        val chunk = ByteArray(8192)
        var onDisk = existing
        var lastReportTime = 0L
        // Closing the buffer writes what is in it, also after an error, so that it does not have to come again.
        val file = if (existing > 0) fileSystem.appendingSink(partial) else fileSystem.sink(partial)
        file.buffer().use { sink ->
            while (onDisk <= limit) {
                if (env.isCancelled()) throw CancellationException("Download cancelled", null)
                val read = channel.readAvailable(chunk)
                if (read == -1) break
                sink.write(chunk, 0, read)
                onDisk += read
                throttle?.consume(read)

                val now = currentTimeMillis()
                if (total != null && (now - lastReportTime >= REPORT_INTERVAL_MS || onDisk == total)) {
                    lastReportTime = now
                    val percent = (onDisk * 100 / total).toInt().coerceIn(0, 100)
                    val message = "Downloaded ${SecurityValidator.formatByteSize(onDisk)}"
                    env.progressListener?.onProgressUpdate(WorkerProgress(percent, message))
                }
            }
        }
        return onDisk
    }

    private fun tooLarge(size: Long): WorkerResult {
        discardPartial()
        return WorkerResult.Failure(
            "Response too large: ${SecurityValidator.formatByteSize(size)} exceeds " +
                "limit of ${SecurityValidator.formatByteSize(limit)}"
        )
    }

    /** The only way from the partial to [savePath], so that nothing gets there unverified. */
    private suspend fun finish(message: String): WorkerResult {
        fileSystem.checksumFailure(partial, config.expectedChecksum, config.checksumAlgorithm)?.let { failure ->
            discardPartial()
            return failure
        }
        withContext(AppDispatchers.IO) { fileSystem.atomicMove(partial, savePath) } // Replaces an older file.
        fileSystem.delete(sourceFile)
        return WorkerResult.Success(message)
    }

    fun discardPartial() {
        fileSystem.delete(partial)
        fileSystem.delete(sourceFile)
    }
}

/**
 * `null` if the file at [path] has the [expected] checksum, or if there is none to compare with. No retry: the
 * same URL is likely to give the same bytes again, from a stale cache for example.
 */
internal suspend fun FileSystem.checksumFailure(
    path: Path,
    expected: String?,
    algorithm: ChecksumAlgorithm
): WorkerResult.Failure? {
    if (expected == null) return null
    val actual = withContext(AppDispatchers.IO) {
        val file = source(path)
        val hashing = when (algorithm) {
            ChecksumAlgorithm.MD5 -> HashingSource.md5(file)
            ChecksumAlgorithm.SHA1 -> HashingSource.sha1(file)
            ChecksumAlgorithm.SHA256 -> HashingSource.sha256(file)
            ChecksumAlgorithm.SHA512 -> HashingSource.sha512(file)
        }
        hashing.buffer().use { it.readAll(blackholeSink()) }
        hashing.hash.hex()
    }
    if (actual.equals(expected, ignoreCase = true)) return null
    Logger.e(TAG, "Checksum mismatch ($algorithm): expected=$expected actual=$actual")
    return WorkerResult.Failure("$algorithm mismatch — expected $expected, got $actual")
}
