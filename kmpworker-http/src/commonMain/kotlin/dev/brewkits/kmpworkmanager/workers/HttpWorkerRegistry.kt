package dev.brewkits.kmpworkmanager.workers

import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.workers.builtins.HttpDownloadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpRequestWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpSyncWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpUploadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.ParallelHttpDownloadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.ParallelHttpUploadWorker

/**
 * Registry for the Ktor-based built-in HTTP workers shipped in the `kmpworkmanager-http`
 * artifact. Split out of the core `kmpworker` module so the core engine carries no Ktor
 * dependency (see [BuiltinWorkerRegistry] for the non-HTTP built-ins that remain in core).
 *
 * **HTTP Workers:**
 * - `HttpRequestWorker`: Generic HTTP requests (GET, POST, PUT, DELETE, PATCH)
 * - `HttpSyncWorker`: JSON synchronization (POST/GET JSON data)
 * - `HttpDownloadWorker`: Download files from HTTP/HTTPS URLs
 * - `HttpUploadWorker`: Upload files using multipart/form-data
 * - `ParallelHttpDownloadWorker`: Download one file in parallel byte ranges
 * - `ParallelHttpUploadWorker`: Upload several files at once
 *
 * **Usage (delegate from your platform `AndroidWorkerFactory` / `IosWorkerFactory`):**
 * ```kotlin
 * // Android example (wrap common Worker into AndroidWorker; same pattern with IosWorker on iOS)
 * class AppAndroidWorkerFactory(
 *     private val generated: AndroidWorkerFactory = AndroidWorkerFactoryGenerated()
 * ) : AndroidWorkerFactory {
 *     override fun createWorker(workerClassName: String): AndroidWorker? {
 *         generated.createWorker(workerClassName)?.let { return it }
 *         val common = HttpWorkerRegistry.createWorker(workerClassName)
 *             ?: BuiltinWorkerRegistry.createWorker(workerClassName)
 *             ?: return null
 *         return object : AndroidWorker {
 *             override suspend fun doWork(input: String?, env: WorkerEnvironment) =
 *                 common.doWork(input, env)
 *         }
 *     }
 * }
 * ```
 *
 * Accepts both simple names ("HttpRequestWorker") and fully qualified names
 * ("dev.brewkits.kmpworkmanager.workers.builtins.HttpRequestWorker").
 */
object HttpWorkerRegistry : WorkerFactory {

    override fun createWorker(workerClassName: String): Worker? {
        return when (workerClassName.substringAfterLast('.')) {
            "HttpRequestWorker" -> HttpRequestWorker()
            "HttpSyncWorker" -> HttpSyncWorker()
            "HttpDownloadWorker" -> HttpDownloadWorker()
            "HttpUploadWorker" -> HttpUploadWorker()
            "ParallelHttpDownloadWorker" -> ParallelHttpDownloadWorker()
            "ParallelHttpUploadWorker" -> ParallelHttpUploadWorker()
            else -> null
        }
    }

    /** Fully qualified class names of all HTTP built-in workers in this artifact. */
    fun listWorkers(): List<String> = listOf(
        "dev.brewkits.kmpworkmanager.workers.builtins.HttpRequestWorker",
        "dev.brewkits.kmpworkmanager.workers.builtins.HttpSyncWorker",
        "dev.brewkits.kmpworkmanager.workers.builtins.HttpDownloadWorker",
        "dev.brewkits.kmpworkmanager.workers.builtins.HttpUploadWorker",
        "dev.brewkits.kmpworkmanager.workers.builtins.ParallelHttpDownloadWorker",
        "dev.brewkits.kmpworkmanager.workers.builtins.ParallelHttpUploadWorker",
    )
}
