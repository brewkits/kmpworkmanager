package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.platformFileSystem
import dev.brewkits.kmpworkmanager.workers.config.DuplicatePolicy
import dev.brewkits.kmpworkmanager.workers.config.HttpDownloadConfig
import dev.brewkits.kmpworkmanager.workers.utils.FileDownload
import dev.brewkits.kmpworkmanager.workers.utils.HttpClientProvider
import dev.brewkits.kmpworkmanager.workers.utils.HttpWorkerJson
import dev.brewkits.kmpworkmanager.workers.utils.SecurityValidator
import dev.brewkits.kmpworkmanager.workers.utils.TokenRefresher
import dev.brewkits.kmpworkmanager.workers.utils.UnsafeRedirectException
import dev.brewkits.kmpworkmanager.workers.utils.failureOf
import dev.brewkits.kmpworkmanager.workers.utils.isRefreshUrlSafe
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/**
 * Built-in worker for downloading files from HTTP/HTTPS URLs.
 *
 * **Resumable downloads (v2.5+).** When [HttpDownloadConfig.resumable] is `true` (default),
 * the worker keeps the in-progress download in `<savePath>.partial` across attempts. The
 * next attempt sends `Range: bytes=N-` (where `N` is the size of the existing partial file)
 * to resume from where the previous attempt died. This is the camera-app feature-killer
 * for large media — a process kill or network blip mid-stream no longer restarts
 * from byte 0.
 *
 * Beside it, `<savePath>.partial.source` tells what it is a part of. A partial of another URL, or of a file that
 * has changed on the server (`ETag`, `Last-Modified`, size), is not used. If your server sends none of these
 * and the file may change, set [HttpDownloadConfig.expectedChecksum].
 *
 * Server contract:
 * - `206 Partial Content` with `Content-Range: bytes N-M/Total` — partial file is appended.
 * - `200 OK` (the file has changed, or the server doesn't support `Range`) — partial file is overwritten.
 * - `416 Range Not Satisfiable` — if the size fits, the partial is complete and moved to `savePath`.
 * - `408`, `425`, `429` and `5xx` — retried, after the time in `Retry-After` if there is one.
 *
 * If your endpoint cannot tolerate `Range` headers at all, set `resumable = false`.
 */
class HttpDownloadWorker(
    private val httpClient: HttpClient = HttpClientProvider.instance,
    private val fileSystem: FileSystem = platformFileSystem
) : Worker {

    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        if (input == null) return WorkerResult.Failure("Input is null")

        // Parse + validate FIRST. Programming errors (bad JSON, bad URL, bad save path)
        // are permanent — they must surface as `Failure`, never `Retry`, otherwise the
        // scheduler will burn battery looping on input that will never become valid.
        val config = try {
            HttpWorkerJson.decodeFromString<HttpDownloadConfig>(input)
        } catch (e: kotlinx.serialization.SerializationException) {
            return WorkerResult.Failure(
                "Invalid HttpDownloadConfig JSON: ${e.message?.substringBefore("JSON input:")?.trim()}"
            )
        } catch (e: IllegalArgumentException) {
            return WorkerResult.Failure(
                "Invalid HttpDownloadConfig: ${e.message?.substringBefore("JSON input:")?.trim()}"
            )
        }

        if (!SecurityValidator.validateURL(config.url)) {
            return WorkerResult.Failure("Invalid or unsafe URL")
        }
        if (!SecurityValidator.validateFilePath(config.savePath)) {
            return WorkerResult.Failure("Invalid or unsafe save path")
        }
        if (!isRefreshUrlSafe("HttpDownloadWorker", config.tokenRefresh)) {
            return WorkerResult.Failure("Invalid or unsafe refresh URL")
        }

        // Everything past this point is the actual network / disk operation. Transient
        // failures here (network drop, disk I/O blip) get the `Retry` treatment — the
        // partial file is preserved when `resumable=true` so the next attempt resumes.
        return try {
            downloadFile(config, env)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnsafeRedirectException) {
            failureOf("Download failed", e)
        } catch (e: Exception) {
            Logger.e("HttpDownloadWorker", "Download failed", e)
            WorkerResult.Retry(
                reason = "download failed: ${e.message ?: e::class.simpleName ?: "unknown"}",
                delayMs = 15_000L
            )
        }
    }

    private suspend fun downloadFile(
        config: HttpDownloadConfig,
        env: WorkerEnvironment
    ): WorkerResult {
        val originalSavePath = config.savePath.toPath()

        // Ensure parent dir exists. Done early so DuplicatePolicy.RENAME can probe
        // the directory and SKIP can stat without crashing on missing parent.
        originalSavePath.parent?.let { if (!fileSystem.exists(it)) fileSystem.createDirectories(it) }

        // DuplicatePolicy gating — happens BEFORE any network work. Each branch reasons
        // about a pre-existing file at `originalSavePath`; the chosen behaviour is fully
        // observable through the final `savePath` used below.
        val savePath: Path = when (config.onDuplicate) {
            DuplicatePolicy.OVERWRITE -> originalSavePath
            DuplicatePolicy.SKIP -> {
                if (fileSystem.exists(originalSavePath)) {
                    val size = fileSystem.metadata(originalSavePath).size ?: 0L
                    Logger.i(
                        "HttpDownloadWorker",
                        "DuplicatePolicy.SKIP — file already present at ${originalSavePath} " +
                            "(${SecurityValidator.formatByteSize(size)}). Returning Success without network call."
                    )
                    return WorkerResult.Success(
                        message = "Skipped — existing file at ${config.savePath} " +
                            "(${SecurityValidator.formatByteSize(size)})"
                    )
                }
                originalSavePath
            }
            DuplicatePolicy.RENAME -> renameIfExists(originalSavePath).also { resolved ->
                if (resolved != originalSavePath) {
                    Logger.i(
                        "HttpDownloadWorker",
                        "DuplicatePolicy.RENAME — saving to ${resolved} (original existed)"
                    )
                }
            }
        }

        val tokenRefresher = TokenRefresher(httpClient, config.tokenRefresh)
        return FileDownload(httpClient, fileSystem, config, savePath, env, tokenRefresher).run()
    }

    /**
     * Resolve a non-existing path by appending `_1`, `_2`, … before the file extension.
     * `photo.jpg` → `photo.jpg` if free, else `photo_1.jpg`, `photo_2.jpg`, … until a
     * gap is found.
     *
     * Bounded at 10 000 attempts so a directory full of `photo_*.jpg` (e.g. user has
     * 10 000 already) cannot hang the worker; if the cap is reached we return the last
     * tried path and let the download overwrite — better than infinite-looping.
     */
    private fun renameIfExists(path: Path): Path {
        if (!fileSystem.exists(path)) return path
        val name = path.name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val parent = path.parent ?: return path
        var i = 1
        while (i <= 10_000) {
            val candidate = parent.resolve("${stem}_$i$ext")
            if (!fileSystem.exists(candidate)) return candidate
            i++
        }
        Logger.w(
            "HttpDownloadWorker",
            "DuplicatePolicy.RENAME exhausted 10000 suffixes for ${path.name} — falling back to overwrite"
        )
        return path
    }
}
