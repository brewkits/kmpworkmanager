@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class
)

package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.workers.config.IosBackgroundDownloadConfig
import dev.brewkits.kmpworkmanager.workers.config.IosBackgroundUploadConfig
import dev.brewkits.kmpworkmanager.workers.utils.SecurityValidator
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileManagerItemReplacementWithoutDeletingBackupItem
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLAuthenticationChallenge
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionAuthChallengeDisposition
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDownloadDelegateProtocol
import platform.Foundation.NSURLSessionDownloadTask
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionUploadTask
import platform.Foundation.setHTTPMethod
import platform.Foundation.uploadTaskWithRequest
import platform.Foundation.setValue
import platform.Foundation.timeIntervalSince1970
import platform.darwin.NSObject
import kotlin.concurrent.AtomicReference

/**
 * Singleton that owns one or more background `NSURLSession`s so downloads survive app
 * termination on iOS.
 *
 * **Lifecycle**
 *
 * 1. Host AppDelegate calls [registerSession] (or it's auto-registered the first time
 *    a worker is enqueued with a given `sessionIdentifier`).
 * 2. Worker calls [enqueueDownload], which (a) **persists** `(sessionId, taskId,
 *    savePath, workerName)` to [BackgroundDownloadStateStore] *before* `task.resume()`,
 *    and (b) submits a `URLSessionDownloadTask` to the system daemon. The library is
 *    NOT keeping the worker alive in memory — the OS will relaunch the app when the
 *    download finishes.
 * 3. App may be evicted by the OS for RAM. The download keeps running
 *    inside `nsurlsessiond` because we used `URLSessionConfiguration.background`.
 * 4. On completion (success or failure), iOS cold-launches the app and reconnects to
 *    the saved session. Delegate callbacks fire — the **synchronous** lookup in
 *    [BackgroundDownloadStateStore.getSync] retrieves the `savePath`/`workerName` from
 *    disk (the in-memory map of the dead process is gone), the temp file is moved to
 *    `savePath` **before the delegate returns** (iOS deletes the temp file on return),
 *    and a regular [TaskCompletionEvent] is emitted.
 * 5. Host AppDelegate calls [handleBackgroundEvents] from
 *    `application(_:handleEventsForBackgroundURLSession:completionHandler:)` so iOS
 *    knows we're done processing events and can release the relaunch budget.
 *
 * **v2.5.0 fix — kill-then-relaunch survival** (issue raised in QA review). Prior to
 * v2.5.0 the manager kept `savePaths` and `taskNames` only in `MutableMap`s in process
 * memory. App kill + cold-launch wiped them, so the delegate had nothing to look up
 * and orphaned the downloaded file in `NSTemporaryDirectory` while never emitting
 * a completion event. v2.5.0 backs the maps with a JSON file in Application Support.
 *
 * **Why this is "experimental"** in v2.5: the worker's `WorkerResult` cannot be awaited
 * synchronously (the daemon is the one running the download, not us). Callers must
 * subscribe to [TaskEventManager] to learn the outcome. Real-world camera apps already
 * use this pattern; documenting it explicitly is the v2.5 step.
 */
object IosBackgroundUrlSessionManager {

    internal val sessionsMutex = Mutex()
    internal val sessions: MutableMap<String, NSURLSession> = mutableMapOf()
    internal val completionHandlers: MutableMap<String, () -> Unit> = mutableMapOf()
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Reports of finished transfers that are still being stored. */
    private val reports = AtomicReference<List<Job>>(emptyList())

    /**
     * Stores and publishes the outcome of a transfer, then forgets the transfer. In that order: if the
     * app is suspended in between, the outcome is not lost.
     */
    internal fun report(sessionId: String, taskId: Long, event: TaskCompletionEvent) {
        val job = scope.launch {
            TaskEventManager.emit(event)
            BackgroundDownloadStateStore.remove(sessionId, taskId)
        }
        while (true) {
            val old = reports.value
            if (reports.compareAndSet(old, old.filter { it.isActive } + job)) return
        }
    }

    /**
     * iOS may suspend the app as soon as its completion handler has run, so wait for the reports first.
     * Not forever: iOS also ends an app that never calls the handler.
     */
    internal suspend fun awaitReports() {
        withTimeoutOrNull(REPORT_TIMEOUT_MS) { reports.value.joinAll() }
    }

    private const val REPORT_TIMEOUT_MS = 5_000L

    /**
     * Extra server-certificate check for background transfers, or `null` for none. Set by
     * `HttpClientProvider.configurePinning` in `kmpworkmanager-http`.
     *
     * Set it at every app launch, before [handleBackgroundEvents]: it is not persisted, and iOS
     * relaunches the app to continue a transfer. A transfer that was started while its host was
     * pinned is rejected, not let through, if the gate is missing at that point.
     */
    @kotlin.concurrent.Volatile
    public var serverTrustGate: IosServerTrustGate? = null

    private fun isPinned(url: String): Boolean =
        NSURL(string = url).host?.let { serverTrustGate?.isPinned(it) } == true

    /**
     * Maximum age of a persisted [BackgroundDownloadStateStore.Entry] before
     * [sweepStaleStateOnLaunch] discards it. 7 days covers the longest realistic
     * background-download window iOS will keep alive (typical limit is hours, not
     * days, but the buffer accounts for users who turn off their device for a
     * week). Tune via your host app if you need shorter retention.
     */
    private const val MAX_ENTRY_AGE_MS: Long = 7L * 24L * 60L * 60L * 1000L

    /**
     * Register a background session for [sessionIdentifier]. Idempotent — calling twice
     * returns the existing session; [sharedContainerIdentifier] only takes effect on the
     * call that actually creates the session (the config is fixed at that point per iOS's
     * own contract — `NSURLSessionConfiguration` for an already-running background session
     * cannot be mutated).
     *
     * Safe to call from any thread; the underlying `URLSession` is thread-safe and the
     * mutex protects the cache map.
     *
     * @param sharedContainerIdentifier App Group container identifier
     *   (`group.<bundleId>...`). When set, a Share/Widget Extension in the same App Group can
     *   also initiate or observe transfers on this session. See
     *   [dev.brewkits.kmpworkmanager.workers.config.IosBackgroundDownloadConfig.sharedContainerIdentifier].
     */
    suspend fun registerSession(
        sessionIdentifier: String,
        sharedContainerIdentifier: String? = null
    ): NSURLSession = session(sessionIdentifier, sharedContainerIdentifier, isDiscretionary = null)

    /**
     * [registerSession] with the session's `discretionary` setting, which iOS also fixes when the session
     * is created. `null` if the caller does not know it, as after a relaunch.
     */
    private suspend fun session(
        sessionIdentifier: String,
        sharedContainerIdentifier: String?,
        isDiscretionary: Boolean?
    ): NSURLSession = sessionsMutex.withLock {
        sessions[sessionIdentifier]?.let { existing ->
            if (isDiscretionary != null && existing.configuration.isDiscretionary() != isDiscretionary) {
                Logger.w(
                    LogTags.WORKER,
                    "isDiscretionary=$isDiscretionary has no effect: session $sessionIdentifier already exists " +
                        "with the other value. Use another sessionIdentifier for these transfers."
                )
            }
            return@withLock existing
        }
        sessions.getOrPut(sessionIdentifier) {
            NSURLSession.sessionWithConfiguration(
                configuration = sessionConfiguration(sessionIdentifier, sharedContainerIdentifier, isDiscretionary),
                delegate = IosBackgroundUrlSessionManagerDelegate(),
                // Serial, as URLSession asks for: a transfer's callbacks must stay in order.
                delegateQueue = NSOperationQueue().apply { maxConcurrentOperationCount = 1 }
            )
        }
    }

    /** After a relaunch iOS names only the session, so what is `null` here comes from its transfers. */
    internal suspend fun sessionConfiguration(
        sessionIdentifier: String,
        sharedContainerIdentifier: String?,
        isDiscretionary: Boolean?
    ): NSURLSessionConfiguration {
        val config = NSURLSessionConfiguration.backgroundSessionConfigurationWithIdentifier(sessionIdentifier)
        config.setSessionSendsLaunchEvents(true)
        config.setDiscretionary(isDiscretionary ?: BackgroundDownloadStateStore.isDiscretionary(sessionIdentifier))
        (sharedContainerIdentifier ?: BackgroundDownloadStateStore.sharedContainerOf(sessionIdentifier))
            ?.let { config.setSharedContainerIdentifier(it) }
        return config
    }

    /**
     * Sweep persisted state entries older than [MAX_ENTRY_AGE_MS]. Call from host
     * `AppDelegate.application(_:didFinishLaunchingWithOptions:)` to clean up entries
     * for downloads that iOS gave up on (cancellation, prolonged retry exhaustion,
     * device unreachable for a week, etc.) so the state file does not grow unbounded.
     *
     * Safe to call concurrently with [enqueueDownload] — the store's internal mutex
     * serialises access.
     */
    suspend fun sweepStaleStateOnLaunch() {
        val nowMs = (NSDate().timeIntervalSince1970() * 1000.0).toLong()
        BackgroundDownloadStateStore.sweepStale(MAX_ENTRY_AGE_MS, nowMs)
    }

    /**
     * Submit a download to the background daemon. Returns immediately after the daemon
     * acknowledges the request — the actual download runs asynchronously and outlives
     * the calling process. Listen on [TaskEventManager] for completion.
     *
     * **Critical contract** — the persistence write must complete **before** `task.resume()`.
     * If the order were reversed and the app crashed between `resume()` and the persistence
     * write, the daemon would already own the download but we'd have no record of where to
     * save it on completion. The mutex inside the store ensures the write is durable before
     * we hand off to the OS.
     */
    suspend fun enqueueDownload(
        workerName: String,
        config: IosBackgroundDownloadConfig
    ): NSURLSessionDownloadTask {
        val session = session(config.sessionIdentifier, config.sharedContainerIdentifier, config.isDiscretionary)
        val request = NSMutableURLRequest.requestWithURL(NSURL(string = config.url))
        config.headers?.forEach { (k, v) -> request.setValue(v, forHTTPHeaderField = k) }
        request.setAllowsCellularAccess(config.allowsCellularAccess)
        request.setTimeoutInterval((config.timeoutMs / 1000.0))
        val task = session.downloadTaskWithRequest(request)
        val taskId = task.taskIdentifier.toLong()

        // Persist BEFORE resume — see KDoc Critical contract.
        BackgroundDownloadStateStore.put(
            BackgroundDownloadStateStore.Entry(
                sessionIdentifier = config.sessionIdentifier,
                taskIdentifier = taskId,
                savePath = config.savePath,
                workerName = workerName,
                createdAtMs = (NSDate().timeIntervalSince1970() * 1000.0).toLong(),
                transferType = BackgroundDownloadStateStore.TransferType.DOWNLOAD,
                pinned = isPinned(config.url),
                sharedContainerIdentifier = config.sharedContainerIdentifier,
                discretionary = session.configuration.isDiscretionary(),
            )
        )

        task.resume()
        Logger.i(LogTags.WORKER, queuedMessage("download", taskId, config.url, config.sessionIdentifier))
        return task
    }

    /**
     * Submit an upload to the background daemon. Mirrors [enqueueDownload]'s contract exactly
     * — persist-then-resume, async completion delivered via [TaskEventManager].
     *
     * Uses `uploadTaskWithRequest(_:fromFile:)` — background sessions require an on-disk
     * source file; in-memory (`fromData:`) request bodies are not supported for background
     * uploads by iOS itself, so there is no alternative overload to offer here.
     */
    suspend fun enqueueUpload(
        workerName: String,
        config: IosBackgroundUploadConfig
    ): NSURLSessionUploadTask {
        val session = registerSession(config.sessionIdentifier, config.sharedContainerIdentifier)
        val request = NSMutableURLRequest.requestWithURL(NSURL(string = config.url))
        request.setHTTPMethod(config.httpMethod)
        config.headers?.forEach { (k, v) -> request.setValue(v, forHTTPHeaderField = k) }
        request.setAllowsCellularAccess(config.allowsCellularAccess)
        request.setTimeoutInterval((config.timeoutMs / 1000.0))
        val fileURL = NSURL.fileURLWithPath(config.filePath)
        val task = session.uploadTaskWithRequest(request, fromFile = fileURL)
        val taskId = task.taskIdentifier.toLong()

        // Persist BEFORE resume — same "critical contract" as enqueueDownload: if the app
        // crashed between resume() and this write, the daemon would already own the upload
        // but we'd have no record of which worker to notify on completion.
        BackgroundDownloadStateStore.put(
            BackgroundDownloadStateStore.Entry(
                sessionIdentifier = config.sessionIdentifier,
                taskIdentifier = taskId,
                savePath = "", // unused for uploads — sourcePath carries the relevant path
                workerName = workerName,
                createdAtMs = (NSDate().timeIntervalSince1970() * 1000.0).toLong(),
                transferType = BackgroundDownloadStateStore.TransferType.UPLOAD,
                sourcePath = config.filePath,
                pinned = isPinned(config.url),
                sharedContainerIdentifier = config.sharedContainerIdentifier,
                discretionary = session.configuration.isDiscretionary(),
            )
        )

        task.resume()
        Logger.i(LogTags.WORKER, queuedMessage("upload", taskId, config.url, config.sessionIdentifier))
        return task
    }

    /**
     * Call from `AppDelegate.application(_:handleEventsForBackgroundURLSession:completionHandler:)`.
     *
     * The library captures [completionHandler] and invokes it once iOS reports that all
     * pending events for the session have been delivered (via the
     * `URLSessionDidFinishEventsForBackgroundURLSession` delegate callback).
     */
    fun handleBackgroundEvents(sessionIdentifier: String, completionHandler: () -> Unit) {
        scope.launch {
            sessionsMutex.withLock {
                completionHandlers[sessionIdentifier] = completionHandler
            }
            // Side effect: ensure the session exists so the delegate callbacks fire.
            registerSession(sessionIdentifier)
        }
    }
}

/** The URL of a transfer often is its credential (a presigned URL), so only its harmless part is logged. */
internal fun queuedMessage(direction: String, taskId: Long, url: String, sessionIdentifier: String): String =
    "Background URLSession $direction queued: id=$taskId url=${SecurityValidator.sanitizedURL(url)} " +
        "session=$sessionIdentifier"

/**
 * Delegate is a separate top-level class (not a nested `object`) so each
 * `NSURLSession` gets its own instance — required by Foundation. Delegate methods are
 * not suspending; iOS deletes the temporary download file the moment a delegate
 * returns, so [didFinishDownloadingToURL] must do the file move synchronously before
 * returning. We use [BackgroundDownloadStateStore.getSync] for the lookup; cleanup
 * writes (which can suspend) run on a background scope after the move is done.
 */
internal class IosBackgroundUrlSessionManagerDelegate : NSObject(), NSURLSessionDownloadDelegateProtocol {

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didFinishDownloadingToURL: NSURL
    ) {
        val id = downloadTask.taskIdentifier.toLong()
        val sessionId = session.configuration.identifier
        if (sessionId == null) {
            Logger.w(LogTags.WORKER, "Background download completed but session has no identifier (id=$id)")
            return
        }
        finishDownload(sessionId, id, didFinishDownloadingToURL, downloadTask.response)
    }

    internal fun finishDownload(
        sessionId: String,
        id: Long,
        didFinishDownloadingToURL: NSURL,
        response: NSURLResponse?
    ) {
        // Synchronous disk read — see BackgroundDownloadStateStore.getSync KDoc for why
        // this is safe (atomic writes + serial delegate callbacks).
        val entry = BackgroundDownloadStateStore.getSync(sessionId, id)
        if (entry == null) {
            Logger.w(
                LogTags.WORKER,
                "Background download completed but no persisted state for sessionId=$sessionId id=$id. " +
                    "The file at ${didFinishDownloadingToURL.path} will be orphaned. This usually means " +
                    "the state file was wiped (e.g. user reinstalled the app while the download was in flight)."
            )
            return
        }

        val savePath = entry.savePath
        val workerName = entry.workerName
        fun report(success: Boolean, message: String) = IosBackgroundUrlSessionManager
            .report(sessionId, id, TaskCompletionEvent(taskName = workerName, success = success, message = message))

        // URLSession calls this for an error page too. Whatever is at savePath now is worth more than that.
        httpFailure(response)?.let {
            Logger.e(LogTags.WORKER, "Background download failed: id=$id $it")
            return report(success = false, message = it)
        }
        try {
            val fm = NSFileManager.defaultManager
            val destURL = NSURL.fileURLWithPath(savePath)
            fm.createDirectoryAtPath(
                savePath.substringBeforeLast('/'),
                withIntermediateDirectories = true,
                attributes = null,
                error = null
            )
            val moved = if (fm.fileExistsAtPath(savePath)) {
                // Destination already exists — use replaceItemAtURL for a true atomic swap
                // instead of delete-then-move: a crash between removeItemAtPath and
                // moveItemAtURL would lose BOTH the old destination file and the newly
                // downloaded one, with no way to recover either.
                memScoped {
                    val errorPtr = alloc<ObjCObjectVar<NSError?>>()
                    val ok = fm.replaceItemAtURL(
                        originalItemURL = destURL,
                        withItemAtURL = didFinishDownloadingToURL,
                        backupItemName = null,
                        options = NSFileManagerItemReplacementWithoutDeletingBackupItem,
                        resultingItemURL = null,
                        error = errorPtr.ptr
                    )
                    if (!ok) {
                        Logger.w(
                            LogTags.WORKER,
                            "replaceItemAtURL failed for id=$id dest=$savePath: ${errorPtr.value?.localizedDescription}"
                        )
                    }
                    ok
                }
            } else {
                memScoped {
                    val errorPtr = alloc<ObjCObjectVar<NSError?>>()
                    val ok = fm.moveItemAtURL(didFinishDownloadingToURL, toURL = destURL, error = errorPtr.ptr)
                    if (!ok) {
                        Logger.w(
                            LogTags.WORKER,
                            "moveItemAtURL failed for id=$id dest=$savePath: ${errorPtr.value?.localizedDescription}"
                        )
                    }
                    ok
                }
            }
            if (moved) {
                report(success = true, message = "Background download saved to $savePath")
            } else {
                report(success = false, message = "Failed to move downloaded file to $savePath for id=$id")
            }
        } catch (e: Exception) {
            Logger.e(LogTags.WORKER, "Background download finalize failed for id=$id", e)
            report(success = false, message = "Finalize failed: ${e.message}")
        }
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?
    ) {
        val id = task.taskIdentifier.toLong()
        val sessionId = session.configuration.identifier ?: return
        finishTask(sessionId, id, task.response, didCompleteWithError)
    }

    internal fun finishTask(sessionId: String, id: Long, response: NSURLResponse?, error: NSError?) {
        val entry = BackgroundDownloadStateStore.getSync(sessionId, id)
        val isUpload = entry?.transferType == BackgroundDownloadStateStore.TransferType.UPLOAD
        // A download that did arrive was reported by finishDownload. An upload is reported only here,
        // and `error` says nothing about the server's answer.
        val failure = error?.localizedDescription ?: if (isUpload) httpFailure(response) else return
        if (failure != null) Logger.e(LogTags.WORKER, "Background transfer failed: id=$id error=$failure")
        IosBackgroundUrlSessionManager.report(
            sessionId,
            id,
            TaskCompletionEvent(
                taskName = entry?.workerName ?: "IosBackgroundDownloadWorker",
                success = failure == null,
                message = failure ?: "Background upload completed"
            )
        )
    }

    /** Why the server's answer means the transfer failed, or `null` if it did not. */
    private fun httpFailure(response: NSURLResponse?): String? =
        (response as? NSHTTPURLResponse)?.statusCode?.takeIf { it !in 200L..299L }?.let { "HTTP $it" }

    // The session-level variant is deliberately not implemented: without it, URLSession sends
    // server-trust challenges here, where the task tells us which transfer is asking.
    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didReceiveChallenge: NSURLAuthenticationChallenge,
        completionHandler: (NSURLSessionAuthChallengeDisposition, NSURLCredential?) -> Unit
    ) {
        val startedPinned = session.configuration.identifier
            ?.let { BackgroundDownloadStateStore.getSync(it, task.taskIdentifier.toLong()) }
            ?.pinned == true
        // Literals because the platform constants do not type-check in the shared iOS metadata
        // compilation: 1 = PerformDefaultHandling, 2 = CancelAuthenticationChallenge.
        val gate = IosBackgroundUrlSessionManager.serverTrustGate
        if (allowsBackgroundChallenge(didReceiveChallenge, gate, startedPinned)) {
            completionHandler(1, null)
        } else {
            completionHandler(2, null)
        }
    }

    @ObjCAction
    override fun URLSessionDidFinishEventsForBackgroundURLSession(session: NSURLSession) {
        // Find the matching completion handler stored from `handleBackgroundEvents`
        // and invoke on the main queue (UIKit requirement).
        val ident = session.configuration.identifier ?: return
        IosBackgroundUrlSessionManager.scope.launch {
            IosBackgroundUrlSessionManager.awaitReports()
            val handler = IosBackgroundUrlSessionManager.sessionsMutex.withLock {
                IosBackgroundUrlSessionManager.completionHandlers.remove(ident)
            }
            if (handler != null) {
                platform.darwin.dispatch_async(platform.darwin.dispatch_get_main_queue()) {
                    handler.invoke()
                }
            }
        }
    }
}
