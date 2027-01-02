package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerProgress
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.AppDispatchers
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.platformFileSystem
import dev.brewkits.kmpworkmanager.workers.config.HttpDownloadConfig
import dev.brewkits.kmpworkmanager.workers.config.ParallelHttpDownloadConfig
import dev.brewkits.kmpworkmanager.workers.utils.BandwidthThrottle
import dev.brewkits.kmpworkmanager.workers.utils.DownloadSource
import dev.brewkits.kmpworkmanager.workers.utils.FileDownload
import dev.brewkits.kmpworkmanager.workers.utils.HttpClientProvider
import dev.brewkits.kmpworkmanager.workers.utils.HttpWorkerJson
import dev.brewkits.kmpworkmanager.workers.utils.SecurityValidator
import dev.brewkits.kmpworkmanager.workers.utils.TokenRefresher
import dev.brewkits.kmpworkmanager.workers.utils.UnsafeRedirectException
import dev.brewkits.kmpworkmanager.workers.utils.applyRequestAuth
import dev.brewkits.kmpworkmanager.workers.utils.checksumFailure
import dev.brewkits.kmpworkmanager.workers.utils.contentRange
import dev.brewkits.kmpworkmanager.workers.utils.failureOf
import dev.brewkits.kmpworkmanager.workers.utils.isRefreshUrlSafe
import dev.brewkits.kmpworkmanager.workers.utils.readBody
import dev.brewkits.kmpworkmanager.workers.utils.readDownloadSource
import dev.brewkits.kmpworkmanager.workers.utils.writeDownloadSource
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.prepareHead
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.Sink
import okio.buffer
import okio.use

/**
 * Built-in worker that downloads a single file as N concurrent HTTP byte-range chunks.
 *
 * **Concurrency:** [ParallelHttpDownloadConfig.numChunks] requests run in parallel via
 * a [Semaphore] so we never exceed the configured chunk count even if the server stalls
 * one request and the others race ahead.
 *
 * **Resume:** each chunk is persisted as `<savePath>.partN`. If a previous attempt left
 * some `.partN` files on disk, this run reuses them: chunk N is skipped when the partial
 * is already exactly the size of the byte range. Half-written `.partN` files are
 * truncated and re-downloaded — partial-byte-range append is not safe because we cannot
 * verify where the previous attempt left off without re-fetching headers per chunk.
 * `<savePath>.parts.source` tells what they are parts of: if the URL, the file on the server or the
 * number of chunks has changed, they are deleted.
 *
 * **Fallback:** if the server returns no `Content-Length` on the probe `HEAD` request or
 * does not advertise `Accept-Ranges: bytes`, or answers a range with the whole file, the worker degrades to a single
 * sequential download (identical to [HttpDownloadWorker] with `resumable = false`).
 *
 * **Checksum:** verified against the **merged** file before it lands at `savePath`. A
 * mismatch deletes both the merged file and the `.partN` parts so the next attempt
 * starts clean.
 */
@Suppress("TooManyFunctions")
class ParallelHttpDownloadWorker(
    private val httpClient: HttpClient = HttpClientProvider.instance,
    private val fileSystem: FileSystem = platformFileSystem
) : Worker {

    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        if (input == null) return WorkerResult.Failure("Input is null")

        // Programming errors (bad JSON, bad URL) → Failure. Transient errors → Retry.
        val config = try {
            HttpWorkerJson.decodeFromString<ParallelHttpDownloadConfig>(input)
        } catch (e: kotlinx.serialization.SerializationException) {
            return WorkerResult.Failure(
                "Invalid ParallelHttpDownloadConfig JSON: ${e.message?.substringBefore("JSON input:")?.trim()}"
            )
        } catch (e: IllegalArgumentException) {
            return WorkerResult.Failure(
                "Invalid ParallelHttpDownloadConfig: ${e.message?.substringBefore("JSON input:")?.trim()}"
            )
        }

        if (!SecurityValidator.validateURL(config.url)) {
            return WorkerResult.Failure("Invalid or unsafe URL")
        }
        if (!SecurityValidator.validateFilePath(config.savePath)) {
            return WorkerResult.Failure("Invalid or unsafe save path")
        }

        if (!isRefreshUrlSafe("ParallelHttpDownloadWorker", config.tokenRefresh)) {
            return WorkerResult.Failure("Invalid or unsafe refresh URL")
        }

        return try {
            doDownload(config, env)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnsafeRedirectException) {
            failureOf("Download failed", e)
        } catch (e: Exception) {
            Logger.e("ParallelHttpDownloadWorker", "Download failed", e)
            // attemptCap=4 guards against a degenerate retry storm — e.g. the merge step
            // hitting disk-full on every attempt. Without a cap, the chain could re-enter
            // here forever (caught in QA review double-check). 4 attempts × 15 s delay =
            // ~1 min of recovery time, enough for transient disk/network issues to clear.
            WorkerResult.Retry(
                reason = "download failed: ${e.message ?: e::class.simpleName ?: "unknown"}",
                delayMs = 15_000L,
                attemptCap = 4,
            )
        }
    }

    @Suppress("ComplexCondition")
    private suspend fun doDownload(
        config: ParallelHttpDownloadConfig,
        env: WorkerEnvironment
    ): WorkerResult {
        val savePath = config.savePath.toPath()
        savePath.parent?.let { if (!fileSystem.exists(it)) fileSystem.createDirectories(it) }

        existingFile(config)?.let { return it }

        // Shared by the probe and every chunk: one refresh serves them all.
        val tokenRefresher = TokenRefresher(httpClient, config.tokenRefresh)

        // Probe: HEAD request tells us Content-Length + Accept-Ranges. If the server
        // does not support range requests OR refuses HEAD, fall back to sequential.
        val probe = probe(config, tokenRefresher)
        val totalBytes = probe?.source?.totalBytes ?: -1L

        if (totalBytes > SecurityValidator.MAX_RESPONSE_BODY_SIZE.toLong()) {
            return WorkerResult.Failure(
                "Response too large: ${SecurityValidator.formatByteSize(totalBytes)} exceeds limit of " +
                    SecurityValidator.formatByteSize(SecurityValidator.MAX_RESPONSE_BODY_SIZE.toLong())
            )
        }

        if (probe == null || !probe.acceptsRanges || totalBytes <= 0 || config.numChunks == 1) {
            Logger.i(
                "ParallelHttpDownloadWorker",
                "Falling back to sequential download (contentLength=$totalBytes, " +
                    "acceptsRanges=${probe?.acceptsRanges}, numChunks=${config.numChunks})"
            )
            return downloadSequential(config, env, tokenRefresher)
        }

        Logger.i(
            "ParallelHttpDownloadWorker",
            "Parallel download: ${SecurityValidator.formatByteSize(totalBytes)} → " +
                "${config.numChunks} chunks at ${SecurityValidator.sanitizedURL(config.url)}"
        )

        val ranges = computeRanges(totalBytes, config.numChunks)
        val partPaths = ranges.indices.map { i -> "${config.savePath}.part$i".toPath() }
        val partsSource = "${config.savePath}.parts.source".toPath()
        discardPartsUnlessFrom(probe.source, partPaths, partsSource)
        try {
            downloadParts(config, env, tokenRefresher, probe.source, ranges, partPaths)
        } catch (e: ChunkRefusedException) {
            Logger.w("ParallelHttpDownloadWorker", "${e.message} — falling back to sequential")
            (partPaths + partsSource).forEach(::deleteIfExists)
            return downloadSequential(config, env, tokenRefresher)
        }

        return mergeAndFinish(config, partPaths, partsSource)
            ?: WorkerResult.Success(
                message = "Downloaded ${SecurityValidator.formatByteSize(totalBytes)} " +
                    "in ${ranges.size} chunks"
            )
    }

    /** @throws ChunkRefusedException if the server does not send the range that was asked for. */
    @Suppress("LongParameterList")
    private suspend fun downloadParts(
        config: ParallelHttpDownloadConfig,
        env: WorkerEnvironment,
        tokenRefresher: TokenRefresher,
        source: DownloadSource,
        ranges: List<LongRange>,
        partPaths: List<Path>
    ) {
        val totalBytes = ranges.last().last + 1
        val downloadedAcrossChunks = atomic(0L)
        var lastReportTime = 0L
        val reportIntervalMs = 200L
        // ONE throttle shared across every chunk's coroutine — a separate throttle per chunk
        // would allow numChunks * maxBytesPerSecond in aggregate, defeating the limit.
        val throttle = config.maxBytesPerSecond?.let { BandwidthThrottle(it) }

        val sem = Semaphore(permits = config.numChunks)

        // Launch chunks concurrently — semaphore bounds the in-flight count even if
        // numChunks > permits (1:1 here; defensive against future config changes).
        coroutineScope {
            ranges.mapIndexed { chunkIndex, range ->
                async(AppDispatchers.IO) {
                    sem.withPermit {
                        if (env.isCancelled()) throw CancellationException("Parallel download cancelled", null)
                        downloadOneChunk(
                            config = config,
                            chunkIndex = chunkIndex,
                            range = range,
                            source = source,
                            partPath = partPaths[chunkIndex],
                            throttle = throttle,
                            tokenRefresher = tokenRefresher,
                            onBytes = { delta ->
                                val newTotal = downloadedAcrossChunks.addAndGet(delta)
                                // Throttled aggregate progress report. Monotonic time is acceptable
                                // here because we only need rate-limiting, not wall-clock accuracy.
                                val now = dev.brewkits.kmpworkmanager.utils.currentTimeMillis()
                                if (now - lastReportTime >= reportIntervalMs || newTotal == totalBytes) {
                                    lastReportTime = now
                                    val pct = ((newTotal * 100) / totalBytes).toInt().coerceIn(0, 100)
                                    env.progressListener?.onProgressUpdate(
                                        WorkerProgress(
                                            pct,
                                            "Downloaded ${SecurityValidator.formatByteSize(newTotal)} / " +
                                                SecurityValidator.formatByteSize(totalBytes)
                                        )
                                    )
                                }
                            }
                        )
                    }
                }
            }.awaitAll()
        }
    }

    /** `null` if all went well. */
    private suspend fun mergeAndFinish(
        config: ParallelHttpDownloadConfig,
        partPaths: List<Path>,
        partsSource: Path
    ): WorkerResult.Failure? {
        // Merge .partN files into a single .merged file (NOT directly into savePath —
        // we may still need to verify checksum before user-visible move).
        val mergedPath = "${config.savePath}.merged".toPath()
        try {
            mergeChunks(partPaths, mergedPath)

            // Checksum verification — same logic as HttpDownloadWorker. Mismatch deletes
            // every artifact so the next attempt starts clean.
            fileSystem.checksumFailure(mergedPath, config.expectedChecksum, config.checksumAlgorithm)?.let { failure ->
                (partPaths + partsSource + mergedPath).forEach(::deleteIfExists)
                return failure
            }

            // Final move + cleanup of part files.
            withContext(AppDispatchers.IO) {
                fileSystem.atomicMove(mergedPath, config.savePath.toPath()) // Replaces an older file.
            }
            (partPaths + partsSource).forEach(::deleteIfExists)

            return null
        } catch (e: CancellationException) {
            throw e // The parts are as good as before.
        } catch (e: Exception) {
            // Pre-fix behaviour: leave .partN intact, only delete .merged. The QA review
            // showed this caused a retry storm for disk-pressure failures — every retry
            // would see .partN files exist at expected sizes, skip the download, then
            // hit the same disk-full mergeChunks and loop forever (still no progress).
            //
            // Fix: when merge fails (or any post-merge step), purge .partN too. The next
            // retry has to re-download — slower but guarantees forward progress. Combined
            // with the outer `Retry(attemptCap = 4)` in [doWork], a permanently full
            // disk fails the worker cleanly after ~1 minute instead of looping forever.
            Logger.w(
                "ParallelHttpDownloadWorker",
                "Merge/finalize failed (${e::class.simpleName}: ${e.message}). " +
                    "Purging .merged and ${partPaths.size} .partN files to prevent retry storm. " +
                    "Next attempt will re-download from scratch."
            )
            (partPaths + partsSource + mergedPath).forEach(::deleteIfExists)
            throw e
        }
    }

    /** The result, if there is a file and the config says to keep it. */
    private fun existingFile(config: ParallelHttpDownloadConfig): WorkerResult? {
        val savePath = config.savePath.toPath()
        if (!config.skipExisting || !fileSystem.exists(savePath)) return null
        val size = fileSystem.metadata(savePath).size ?: 0L
        return WorkerResult.Success(
            message = "Skipped — existing file at ${config.savePath} " +
                "(${SecurityValidator.formatByteSize(size)})"
        )
    }

    /** `null` if the server refuses `HEAD`, or could not be reached. */
    private suspend fun probe(config: ParallelHttpDownloadConfig, tokenRefresher: TokenRefresher): Probe? =
        try {
            tokenRefresher.execute({ newToken ->
                httpClient.prepareHead(config.url) {
                    configure(config)
                    applyRequestAuth("HEAD", config.url, null, newToken, config.tokenRefresh, config.hmacSigning)
                }
            }) { response ->
                Probe(
                    DownloadSource.of(config.url, response, response.contentLength()),
                    acceptsRanges = response.status.isSuccess() &&
                        response.headers[HttpHeaders.AcceptRanges].equals("bytes", ignoreCase = true)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnsafeRedirectException) {
            throw e
        } catch (e: Exception) {
            Logger.w("ParallelHttpDownloadWorker", "HEAD probe failed (${e.message}) — falling back to sequential")
            null
        }

    private class Probe(val source: DownloadSource, val acceptsRanges: Boolean)

    /** The server did not send the range that was asked for, or sent it from another version of the file. */
    private class ChunkRefusedException(message: String) : IOException(message)

    private fun HttpRequestBuilder.configure(config: ParallelHttpDownloadConfig) {
        timeout {
            requestTimeoutMillis = config.timeoutMs
            connectTimeoutMillis = config.timeoutMs
            socketTimeoutMillis = config.timeoutMs
        }
        SecurityValidator.sanitizeHeaders(config.headers)?.forEach { (k, v) -> header(k, v) }
        // Of a compressed body, neither the size nor a range has to do with the file on disk.
        headers[HttpHeaders.AcceptEncoding] = "identity"
    }

    /** With another number of chunks, a part of the right size may still be another part. */
    private fun discardPartsUnlessFrom(source: DownloadSource, partPaths: List<Path>, partsSource: Path) {
        val known = fileSystem.readDownloadSource(partsSource)
        val current = source.copy(urlHash = "${source.urlHash}/${partPaths.size}")
        if (known?.isSameFileAs(current) == true) return
        partPaths.forEach(::deleteIfExists)
        fileSystem.writeDownloadSource(partsSource, current)
    }

    /**
     * Compute closed-open byte ranges that partition `[0, totalBytes)` into `numChunks`
     * roughly-equal slices. The last chunk absorbs any remainder so the partition is
     * exact.
     */
    private fun computeRanges(totalBytes: Long, numChunks: Int): List<LongRange> {
        if (totalBytes <= 0L) return emptyList()
        // Never ask for more slices than there are bytes. With totalBytes < numChunks the
        // integer division gave base = 0, so every non-final chunk got `start..start - 1` —
        // an empty range that was sent to the server verbatim as `Range: bytes=0--1`. Servers
        // answer that with 416 or 200-with-the-whole-body, and the reassembled file was
        // wrong either way. Small files are rare in a parallel downloader but not absurd:
        // numChunks is a fixed config value applied to whatever URL the caller passes.
        val effectiveChunks = numChunks.coerceIn(1, totalBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        val base = totalBytes / effectiveChunks
        val ranges = mutableListOf<LongRange>()
        var start = 0L
        for (i in 0 until effectiveChunks) {
            val end = if (i == effectiveChunks - 1) totalBytes - 1 else start + base - 1
            ranges += start..end
            start = end + 1
        }
        return ranges
    }

    /**
     * Download one chunk's byte range into `partPath`. If `partPath` already exists at
     * exactly the right size, the chunk is skipped (resume case). Otherwise the partial
     * is truncated and refetched from byte 0 of the range.
     */
    private suspend fun downloadOneChunk(
        config: ParallelHttpDownloadConfig,
        chunkIndex: Int,
        range: LongRange,
        source: DownloadSource,
        partPath: Path,
        throttle: BandwidthThrottle?,
        tokenRefresher: TokenRefresher,
        onBytes: (Long) -> Unit
    ) {
        val expectedSize = range.last - range.first + 1
        if (fileSystem.exists(partPath)) {
            val existing = fileSystem.metadata(partPath).size ?: 0L
            if (existing == expectedSize) {
                Logger.d(
                    "ParallelHttpDownloadWorker",
                    "Chunk $chunkIndex resume — part file already complete ($existing bytes)"
                )
                // Still notify aggregate progress so the percentage doesn't appear stuck.
                onBytes(existing)
                return
            }
            // Truncate and refetch — see class kdoc for rationale.
            fileSystem.delete(partPath)
        }

        val rangeHeader = "bytes=${range.first}-${range.last}"
        tokenRefresher.execute({ newToken ->
            httpClient.prepareGet(config.url) {
                configure(config)
                headers[HttpHeaders.Range] = rangeHeader
                applyRequestAuth("GET", config.url, null, newToken, config.tokenRefresh, config.hmacSigning)
            }
        }) { response ->
            if (!response.status.isSuccess()) {
                throw IOException("Chunk $chunkIndex HTTP ${response.status.value} for $rangeHeader")
            }
            val (start, total) = response.contentRange()
            val isRange = response.status == HttpStatusCode.PartialContent && (start == null || start == range.first)
            if (!isRange || !source.isSameFileAs(DownloadSource.of(config.url, response, total))) {
                throw ChunkRefusedException("The server did not send $rangeHeader of the same file")
            }
            response.readBody { writeChunk(it, chunkIndex, expectedSize, partPath, throttle, onBytes) }
        }
    }

    @Suppress("LongParameterList")
    private suspend fun writeChunk(
        channel: ByteReadChannel,
        chunkIndex: Int,
        expectedSize: Long,
        partPath: Path,
        throttle: BandwidthThrottle?,
        onBytes: (Long) -> Unit
    ) {
        withContext(AppDispatchers.IO) {
            fileSystem.sink(partPath).use { rawSink: Sink ->
                val buffered = rawSink.buffer()
                val buf = ByteArray(8192)
                var written = 0L
                while (!channel.isClosedForRead) {
                    val n = channel.readAvailable(buf, 0, buf.size)
                    if (n == -1) break
                    if (n > 0) {
                        written += n
                        if (written > expectedSize) {
                            throw IOException(
                                "Chunk $chunkIndex exceeded expected size ($expectedSize bytes) — " +
                                    "server may have ignored the Range header"
                            )
                        }
                        buffered.write(buf, 0, n)
                        throttle?.consume(n)
                        onBytes(n.toLong())
                    }
                }
                buffered.flush()
                if (written != expectedSize) {
                    throw IOException(
                        "Chunk $chunkIndex truncated: got $written bytes, expected $expectedSize"
                    )
                }
            }
        }
    }

    /**
     * Concatenate `.partN` files into a single file at `mergedPath`. Buffered I/O so the
     * RAM footprint stays bounded regardless of file size.
     */
    private suspend fun mergeChunks(partPaths: List<Path>, mergedPath: Path) {
        withContext(AppDispatchers.IO) {
            if (fileSystem.exists(mergedPath)) fileSystem.delete(mergedPath)
            fileSystem.sink(mergedPath).buffer().use { out ->
                for (part in partPaths) {
                    fileSystem.source(part).buffer().use { src ->
                        out.writeAll(src)
                    }
                }
                out.flush()
            }
        }
    }

    /**
     * Sequential fallback — used when the server does not support range requests OR the
     * caller asked for `numChunks = 1`.
     */
    private suspend fun downloadSequential(
        config: ParallelHttpDownloadConfig,
        env: WorkerEnvironment,
        tokenRefresher: TokenRefresher
    ): WorkerResult {
        val sequential = HttpDownloadConfig(
            url = config.url,
            savePath = config.savePath,
            headers = config.headers,
            timeoutMs = config.timeoutMs,
            resumable = false,
            expectedChecksum = config.expectedChecksum,
            checksumAlgorithm = config.checksumAlgorithm,
            maxBytesPerSecond = config.maxBytesPerSecond,
            hmacSigning = config.hmacSigning,
            tokenRefresh = config.tokenRefresh
        )
        val savePath = config.savePath.toPath()
        val result = FileDownload(httpClient, fileSystem, sequential, savePath, env, tokenRefresher).run()
        return if (result is WorkerResult.Success) result.copy(message = "${result.message} (sequential)") else result
    }

    private fun deleteIfExists(path: Path) {
        try {
            if (fileSystem.exists(path)) fileSystem.delete(path)
        } catch (e: Exception) {
            Logger.w("ParallelHttpDownloadWorker", "Failed to delete $path: ${e.message}")
        }
    }
}
