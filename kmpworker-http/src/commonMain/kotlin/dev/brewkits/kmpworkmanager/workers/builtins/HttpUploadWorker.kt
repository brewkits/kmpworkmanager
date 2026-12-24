package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.workers.utils.applyRequestAuth
import dev.brewkits.kmpworkmanager.workers.utils.isRefreshUrlSafe
import dev.brewkits.kmpworkmanager.workers.utils.executeWithTokenRefresh
import dev.brewkits.kmpworkmanager.workers.utils.HttpWorkerJson
import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.AppDispatchers
import dev.brewkits.kmpworkmanager.workers.config.HttpUploadConfig
import dev.brewkits.kmpworkmanager.workers.utils.BandwidthThrottle
import dev.brewkits.kmpworkmanager.workers.utils.HttpClientProvider
import dev.brewkits.kmpworkmanager.workers.utils.SecurityValidator
import dev.brewkits.kmpworkmanager.utils.platformFileSystem
import dev.brewkits.kmpworkmanager.utils.currentTimeMillis
import io.ktor.client.*
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import kotlin.random.Random

/**
 * Built-in worker for uploading files using multipart/form-data.
 */
class HttpUploadWorker(
    private val httpClient: HttpClient = HttpClientProvider.instance,
    private val fileSystem: FileSystem = platformFileSystem
) : Worker {

    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        if (input == null) return WorkerResult.Failure("Input is null")

        return try {
            val config = HttpWorkerJson.decodeFromString<HttpUploadConfig>(input)

            if (!SecurityValidator.validateURL(config.url)) {
                return WorkerResult.Failure("Invalid or unsafe URL")
            }

            if (!isRefreshUrlSafe("HttpUploadWorker", config.tokenRefresh)) {
                return WorkerResult.Failure("Invalid or unsafe refresh URL")
            }

            // v3.5.0: this worker was the only HTTP worker that validated the URL but not the
            // path it reads from — ParallelHttpUploadWorker, HttpDownloadWorker (savePath) and
            // IosBackgroundUploadWorker all validate theirs. That mattered because `filePath`
            // is not necessarily author-controlled: in a chain step with
            // `mergeOutputFromPreviousStep = true`, the PREVIOUS step's output wins on a key
            // collision (ChainInputMerger), so an earlier, less-trusted step could redirect
            // this upload at an arbitrary local file. Same vector v3.4.0 closed for
            // FileCompressionWorker.inputPath.
            if (!SecurityValidator.validateFilePath(config.filePath)) {
                return WorkerResult.Failure("Invalid or unsafe file path: ${config.filePath}")
            }

            uploadFile(httpClient, config, env)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Network / disk / SDK exceptions are transient by default — must NOT be
            // confused with permanent contract failures. v2.5 chain semantics treat
            // `Failure(shouldRetry=false)` as immediate-abandon; without explicit
            // shouldRetry=true here, a transient HTTP timeout abandons the entire
            // chain on the first attempt.
            Logger.e("HttpUploadWorker", "Upload failed", e)
            WorkerResult.Failure("Upload failed: ${e.message}", shouldRetry = true)
        }
    }

    private suspend fun uploadFile(client: HttpClient, config: HttpUploadConfig, env: WorkerEnvironment): WorkerResult {
        val filePath = config.filePath.toPath()
        val metadata = fileSystem.metadata(filePath)
        val fileSize = metadata.size ?: return WorkerResult.Failure("Size unknown")

        // Enforce request size limit before starting the upload.
        if (fileSize > SecurityValidator.MAX_REQUEST_BODY_SIZE) {
            return WorkerResult.Failure(
                "File too large: ${SecurityValidator.formatByteSize(fileSize)} exceeds " +
                "limit of ${SecurityValidator.formatByteSize(SecurityValidator.MAX_REQUEST_BODY_SIZE.toLong())}"
            )
        }
        val boundary = "KmpWorkManagerBoundary${Random.nextInt(1000000)}"

        // The block builds a fresh streaming body, so a retry after a refresh re-reads the file.
        val response = executeWithTokenRefresh(client, config.tokenRefresh) { newToken ->
            client.post(config.url) {
                // v3.5.0: HttpUploadConfig.timeoutMs was validated in the config's `init` but never
                // applied here, so it was dead configuration — a server that accepted the
                // connection and then stalled held the multipart body open indefinitely (burning
                // an Android dataSync FGS budget, or a whole iOS BGTask window). Same three-way
                // timeout the download workers set.
                timeout {
                    requestTimeoutMillis = config.timeoutMs
                    connectTimeoutMillis = config.timeoutMs
                    socketTimeoutMillis = config.timeoutMs
                }
                headers {
                    SecurityValidator.sanitizeHeaders(config.headers)?.forEach { (k, v) -> append(k, v) }
                    append(HttpHeaders.ContentType, "multipart/form-data; boundary=$boundary")
                }
                applyRequestAuth("POST", config.url, null, newToken, config.tokenRefresh, config.hmacSigning)

                setBody(object : OutgoingContent.WriteChannelContent() {
                    override val contentType: ContentType = ContentType.MultiPart.FormData.withParameter("boundary", boundary)
                
                    override suspend fun writeTo(channel: ByteWriteChannel) {
                        // 1. Form fields
                        config.fields?.forEach { (name, value) ->
                            channel.writeStringUtf8("--$boundary\r\n")
                            channel.writeStringUtf8("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                            channel.writeStringUtf8("$value\r\n")
                        }

                        // 2. File part
                        channel.writeStringUtf8("--$boundary\r\n")
                        channel.writeStringUtf8("Content-Disposition: form-data; name=\"${config.fileFieldName}\"; filename=\"${filePath.name}\"\r\n")
                        channel.writeStringUtf8(
                            "Content-Type: ${config.mimeType ?: "application/octet-stream"}\r\n\r\n"
                        )

                        var bytesUploaded = 0L
                        var lastReportTime = 0L
                        val reportIntervalMs = 200L
                        val throttle = config.maxBytesPerSecond?.let { BandwidthThrottle(it) }

                        // Okio blocking read must be inside AppDispatchers.IO
                        withContext(AppDispatchers.IO) {
                            fileSystem.source(filePath).buffer().use { source ->
                                val chunkBuf = Buffer()
                                while (true) {
                                    if (env.isCancelled()) throw CancellationException("Upload cancelled", null)

                                    val read = source.read(chunkBuf, 65536L)
                                    if (read <= 0L) break

                                    val bytes = chunkBuf.readByteArray()
                                    channel.writeFully(bytes)
                                    bytesUploaded += read
                                    throttle?.consume(bytes.size)

                                    val now = currentTimeMillis()
                                    if (now - lastReportTime >= reportIntervalMs || bytesUploaded == fileSize) {
                                        lastReportTime = now
                                        env.progressListener?.onProgressUpdate(WorkerProgress((bytesUploaded * 100 / fileSize).toInt(), "Uploading"))
                                    }
                                }
                            }
                        }
                        channel.writeStringUtf8("\r\n--$boundary--\r\n")
                    }
                })
            }
        }

        return if (response.status.isSuccess()) WorkerResult.Success("Uploaded")
        else WorkerResult.Failure("HTTP ${response.status.value}")
    }
}
