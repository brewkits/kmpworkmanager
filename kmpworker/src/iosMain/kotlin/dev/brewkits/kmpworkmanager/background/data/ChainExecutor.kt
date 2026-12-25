@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.BGTaskType
import dev.brewkits.kmpworkmanager.background.domain.ChainInputMerger
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventBus
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressBus
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressEvent
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.ProgressListener
import dev.brewkits.kmpworkmanager.background.domain.WorkerProgress
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.attemptCapFor
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import platform.UIKit.UIDevice
import platform.UIKit.UIDeviceBatteryState
import platform.Foundation.NSProcessInfo
import kotlin.concurrent.AtomicInt
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.cinterop.*
import platform.Foundation.*
import platform.CoreFoundation.CFRelease
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970
import platform.SystemConfiguration.SCNetworkReachabilityCreateWithName
import platform.SystemConfiguration.SCNetworkReachabilityFlagsVar
import platform.SystemConfiguration.SCNetworkReachabilityGetFlags
import platform.SystemConfiguration.kSCNetworkReachabilityFlagsIsWWAN

/**
 * Executes task chains on the iOS platform with batch processing support.
 *
 * Features:
 * - Batch processing: Execute multiple chains in one BGTask invocation
 * - File-based storage for improved performance and thread safety
 * - Timeout protection per task (APP_REFRESH: 20s, PROCESSING: 120s)
 * - Comprehensive error handling and logging
 * - Task completion event emission
 * - Memory-safe coroutine scope management (WeakReference for Swift closures)
 *
 * **Usage:**
 * ```kotlin
 * ChainExecutor(factory, taskType).use { executor ->
 *     executor.executeChainsInBatch()
 * }
 * ```
 *
 * **Memory safety — Swift callers MUST use `[weak self]`:**
 * The `onContinuationNeeded` closure is retained by this executor until `close()` is called.
 * If the closure captures a view controller or any object that in turn holds a strong reference
 * to this executor, a retain cycle will prevent both from being deallocated.
 *
 * ```swift
 * // ✅ Correct — capture self weakly
 * let executor = ChainExecutor(
 *     workerFactory: factory,
 *     taskType: .processing,
 *     onContinuationNeeded: { [weak self] in
 *         self?.scheduleNextBGTask()
 *     }
 * )
 *
 * // ❌ Wrong — strong capture creates a retain cycle if self holds executor
 * let executor = ChainExecutor(
 *     workerFactory: factory,
 *     onContinuationNeeded: {
 *         self.scheduleNextBGTask()  // strong capture — leak!
 *     }
 * )
 * ```
 */
class ChainExecutor(
    private val workerFactory: IosWorkerFactory,
    private val taskType: BGTaskType = BGTaskType.PROCESSING,
    onContinuationNeeded: (() -> Unit)? = null,
    internal val fileStorage: IosFileStorage = createFileStorage(),
    internal val networkStateProvider: IosNetworkStateProvider = DefaultIosNetworkStateProvider()
) {

    /** Whether [close] also closes [fileStorage]. Not if the scheduler and the dispatcher use it too. */
    internal var ownsStorage = true

    // AtomicInt for lock-free isClosed check in synchronous close().
    // compareAndSet(0, 1) ensures only one caller wins the race, avoiding double-flush.
    private val closedFlag = AtomicInt(0)
    private val closeMutex = Mutex()

    /**
     * Maximum `WorkerResult.Retry.delayMs` observed across all step failures in the
     * current batch. Reset to 0 at the start of each batch (`executeChainsInBatch`),
     * propagated to [scheduleNextBGTask] so the BGProcessingTaskRequest's
     * `earliestBeginDate` is pushed back accordingly. Not persisted — iOS will fire
     * the BGTask eventually regardless; this is a best-effort defer hint.
     *
     * 64-bit reads/writes are atomic on iOS arm64 and x86_64, so no explicit memory
     * fence is required for the producer (chain executor thread) → consumer (Swift
     * continuation callback) handoff.
     */
    private var nextBgTaskDeferMs: Long = 0

    /**
     * Read by the Swift `onContinuationNeeded` callback to honour
     * `WorkerResult.Retry.delayMs` hints surfaced during the batch.
     *
     * Use it when assembling the next `BGProcessingTaskRequest`:
     *
     * ```swift
     * let executor = ChainExecutor(
     *     workerFactory: factory,
     *     onContinuationNeeded: { [weak executor] in
     *         let request = BGProcessingTaskRequest(identifier: "chain_executor")
     *         let delayMs = executor?.requestedNextBgTaskDelayMs ?? 0
     *         let secs = max(1.0, Double(delayMs) / 1000.0)
     *         request.earliestBeginDate = Date(timeIntervalSinceNow: secs)
     *         try? BGTaskScheduler.shared.submit(request)
     *     }
     * )
     * ```
     *
     * Returns 0 if no Retry.delayMs hint was emitted. Always non-negative.
     */
    val requestedNextBgTaskDelayMs: Long
        get() = nextBgTaskDeferMs

    // Stored as WeakReference to break potential Swift retain cycles.
    // If the closure captures `self` and the Swift object holds a strong reference to this
    // executor, a strong reference here would form a cycle. WeakReference allows the Swift
    // object to be deallocated even while the executor is alive.
    // Callers: use `[weak self]` in Swift closures passed as `onContinuationNeeded`.
    private val weakContinuationCallback = onContinuationNeeded?.let { kotlin.native.ref.WeakReference(it) }

    // Whether a continuation callback was ever registered. Used to distinguish "callback never
    // provided" (acceptable, developer opted out) from "callback provided but owner GC'd"
    // (a data-availability regression that deserves an ERROR log).
    private val hasContinuationCallback = onContinuationNeeded != null

    // A-3 note: NativeTaskScheduler creates its own IosFileStorage instance pointing to the
    // same default path. Counter divergence is avoided by having getQueueSize() always read
    // from disk rather than trusting the in-memory counter (see IosFileStorage.getQueueSize).
    private val job = SupervisorJob()
    private val coroutineScope = CoroutineScope(Dispatchers.Default + job)

    // Thread-safe set to track active chains (prevents duplicate execution)
    private val activeChainsMutex = Mutex()
    // Maps chainId → monotonic mark of when it was marked active, for stale-lock detection.
    // Monotonic (not NSDate wall-clock) for the same reason every other elapsed-time
    // comparison in this file uses it: a wall-clock jump (NTP resync, manual time change)
    // could make a genuinely stale lock (process killed mid-execution) look fresh forever
    // — never evicted, silently stalling that chain — or make a fresh lock look instantly
    // stale, causing a spurious double-execution race.
    private val activeChains = mutableMapOf<String, TimeSource.Monotonic.ValueTimeMark>()

    // Maps chainId → the coroutine Job currently executing that chain.
    // Used by REPLACE policy: when a new execution finds isAlreadyActive, it cancels the old
    // Job directly so it releases the activeChains lock and the replacement can run immediately.
    private val activeChainJobsMutex = Mutex()
    private val activeChainJobs = mutableMapOf<String, Job>()

    // AtomicInt for lock-free shutdown flag.
    // Using AtomicInt (not Mutex) is critical: requestShutdown() is called from the iOS
    // BGTask expiration handler which must complete instantly. If all Dispatchers.Default
    // threads are occupied by blocking NSFileCoordinator I/O, a Mutex.withLock suspension
    // would queue behind those blocked calls and never run — causing iOS to kill the process
    // before progress is saved.  An AtomicInt write is always immediate, regardless of
    // thread-pool saturation.
    private val isShuttingDown = AtomicInt(0)

    /**
     * Measured cleanup duration from previous batch execution
     * Used for adaptive time budget calculation
     */
    private var lastCleanupDurationMs: Long = 0L

    /**
     * Timeout for individual tasks within chain
     * - APP_REFRESH: 20 seconds (tight time budget)
     * - PROCESSING: 120 seconds (2 minutes - more generous)
     */
    internal val taskTimeout: Long = when (taskType) {
        BGTaskType.APP_REFRESH -> 20_000L
        BGTaskType.PROCESSING -> 120_000L
    }

    /**
     * Maximum time for chain execution
     * - APP_REFRESH: 25 seconds (iOS BGAppRefreshTask ~30s OS limit)
     * - PROCESSING: 300 seconds (5 minutes from typical 5-10 min window)
     */
    internal val chainTimeout: Long = when (taskType) {
        BGTaskType.APP_REFRESH -> 25_000L
        BGTaskType.PROCESSING -> 300_000L
    }

    companion object {
        /**
         * Default timeout for individual tasks (20 seconds)
         */
        const val TASK_TIMEOUT_MS = 20_000L

        /**
         * Default maximum time for chain execution (50 seconds)
         */
        const val CHAIN_TIMEOUT_MS = 50_000L

        /**
         * Time allowed for saving progress after shutdown signal
         */
        const val SHUTDOWN_GRACE_PERIOD_MS = 5_000L

        /**
         * Active-chain lock age after which it is considered stale and evicted.
         *
         * A lock older than this threshold indicates the process was killed mid-execution
         * (BGTask expiration, OOM) without reaching the finally block that clears the lock.
         * Evicting the stale lock allows the chain to run again on the next BGTask invocation
         * instead of being silently skipped forever.
         */
        // 3 minutes: conservative upper bound for a single BGTask (max OS-granted wall-clock budget).
        // 10 minutes was too long — if the process is killed every 5 min (notification handler),
        // chains piled up in the queue but never executed (stuck behind stale locks).
        const val STALE_LOCK_TIMEOUT_MS = 3 * 60 * 1_000L // 3 minutes

        /**
         * Merges [previousOutput] into [baseInputJson] for the InputMerger pipeline (P1-D).
         *
         * Delegates to [ChainInputMerger], which is shared with Android so both platforms
         * observe identical overwriting-merge semantics. Kept as a thin alias here because
         * the iOS chain-execution tests reference it by this name.
         */
        internal fun buildMergedInput(
            baseInputJson: String?,
            previousOutput: kotlinx.serialization.json.JsonObject
        ): String = ChainInputMerger.merge(baseInputJson, previousOutput)
    }

    /**
     * Non-suspend shutdown for use directly in the iOS BGTask `expirationHandler`.
     *
     * iOS expiration handlers must complete **instantly** (synchronously, on the calling thread).
     * A `suspend fun` cannot be called directly from Swift without a completion-callback wrapper
     * — which would compile but is awkward and easy to misuse. Use this method instead:
     *
     * ```swift
     * BGTaskScheduler.shared.register(forTaskWithIdentifier: id) { task in
     *     task.expirationHandler = {
     *         chainExecutor.requestShutdownSync()  // ← non-suspend, direct call
     *     }
     *     Task {
     *         await chainExecutor.executeChainsInBatch()
     *         task.setTaskCompleted(success: true)
     *     }
     * }
     * ```
     *
     * **What it does**:
     * 1. Sets the `isShuttingDown` flag atomically — O(1), never blocks
     * 2. Cancels all active coroutines — O(1) flag-set on coroutine machinery
     * 3. Launches a best-effort progress flush on a background coroutine
     *    (may not finish before the OS terminates the process, but improves resume accuracy)
     *
     * **NOTE**: If you have a coroutine scope available (e.g. you're inside a `Task { }`),
     * call [requestShutdown] instead — it `await`s the flush for maximum progress safety.
     */
    fun requestShutdownSync() {
        if (!isShuttingDown.compareAndSet(0, 1)) {
            Logger.w(LogTags.CHAIN, "Shutdown already in progress")
            return
        }
        Logger.w(LogTags.CHAIN, "🛑 BGTask expired — cancelling active chains (sync)")
        // O(1): sets a cancellation flag on the coroutine job; no I/O, never blocks
        job.cancelChildren()
        // Best-effort: attempt to flush buffered progress before OS terminates the process.
        // This launch returns immediately; the flush may or may not complete in time.
        coroutineScope.launch {
            try {
                fileStorage.flushNow()
                Logger.d(LogTags.CHAIN, "Progress buffer flushed after sync shutdown")
            } catch (e: Exception) {
                Logger.e(LogTags.CHAIN, "Failed to flush on expiration", e)
            }
        }
    }

    /**
     * Suspend variant of shutdown — awaits the progress flush before returning.
     *
     * Use this when you have a coroutine scope available (e.g. inside `Task { }`) and
     * want to maximise the chance that progress is saved before the OS reclaims budget.
     *
     * **Do NOT call from the BGTask `expirationHandler`** — that callback is synchronous.
     * Use [requestShutdownSync] there.
     */
    suspend fun requestShutdown() {
        checkNotClosed()

        // compareAndSet is atomic and non-blocking — safe to call from iOS expiration handler
        // even when all coroutine threads are blocked on NSFileCoordinator I/O.
        if (!isShuttingDown.compareAndSet(0, 1)) {
            Logger.w(LogTags.CHAIN, "Shutdown already in progress")
            return
        }

        Logger.w(LogTags.CHAIN, "🛑 Graceful shutdown requested - cancelling active chains")

        // Cancel all running chains — NonCancellable progress saves in executeChain will complete
        job.cancelChildren()

        // Flush buffered progress after cancellation
        fileStorage.flushNow()
        Logger.d(LogTags.CHAIN, "Progress buffer flushed during shutdown")

        Logger.i(LogTags.CHAIN, "Graceful shutdown complete. Active chains: ${activeChains.size}")
    }

    /**
     * Resets shutdown state so the executor can process a new BGTask batch.
     * Call this at the start of each new BGTask handler, before executeChainsInBatch().
     */
    fun resetShutdownState() {
        checkNotClosed()
        isShuttingDown.compareAndSet(1, 0)
        Logger.d(LogTags.CHAIN, "Shutdown state reset")
    }

    /**
     * Returns the current number of chains waiting in the execution queue.
     */
    suspend fun getChainQueueSize(): Int {
        checkNotClosed()
        return fileStorage.getQueueSize()
    }

    /**
     * Execution metrics for monitoring and telemetry
     */
    data class ExecutionMetrics(
        val taskType: BGTaskType,
        val startTime: Long,
        val endTime: Long,
        val duration: Long,
        val chainsAttempted: Int,
        val chainsSucceeded: Int,
        val chainsFailed: Int,
        val wasKilledBySystem: Boolean,
        val timeUsagePercentage: Int,
        val queueSizeRemaining: Int
    )

    /**
     * Result of executing next chain from queue
     */
    enum class NextChainResult {
        /** Chain executed successfully */
        SUCCESS,
        /** Chain executed but failed */
        FAILURE,
        /** Chain was skipped (e.g. deleted by REPLACE policy) */
        SKIPPED,
        /** Queue was empty */
        QUEUE_EMPTY
    }

    /**
     * Calculate adaptive time budget based on measured cleanup duration
     *
     * **Adaptive Strategy:**
     * - Base: 85% of total time (15% buffer)
     * - If cleanup history available: Reserve measured cleanup time + 20% safety buffer
     * - Floor: Never go below 70% to ensure meaningful work time
     *
     * **Why Adaptive?**
     * - Hardcoded 85% doesn't account for cleanup variance across devices
     * - iPhone 8: Cleanup may take 2-3s
     * - iPhone 15 Pro: Cleanup may take 200-300ms
     * - This adapts to device capability automatically
     *
     * @param totalTimeout Total available time
     * @return Conservative time budget for execution (excluding cleanup buffer)
     */
    private fun calculateAdaptiveBudget(totalTimeout: Long): Long {
        // Low Power Mode: reduce execution budgets to preserve battery.
        // 85% base → 75%; 70% floor → 50% so the device has more headroom.
        val isLowPower = NSProcessInfo.processInfo().lowPowerModeEnabled
        val baseFactor  = if (isLowPower) 0.75 else 0.85
        val floorFactor = if (isLowPower) 0.50 else 0.70

        val baseBudget = (totalTimeout * baseFactor).toLong()

        // If we have cleanup history, use measured duration + 20% safety buffer
        if (lastCleanupDurationMs > 0L) {
            val safetyBuffer = (lastCleanupDurationMs * 1.2).toLong()
            val adaptiveBudget = totalTimeout - safetyBuffer

            val minBudget = (totalTimeout * floorFactor).toLong()
            val finalBudget = maxOf(minBudget, adaptiveBudget)

            Logger.d(LogTags.CHAIN, """
                Adaptive budget calculation${if (isLowPower) " [Low Power Mode]" else ""}:
                - Total timeout: ${totalTimeout}ms
                - Last cleanup: ${lastCleanupDurationMs}ms
                - Safety buffer: ${safetyBuffer}ms (120%)
                - Base budget (${(baseFactor * 100).toInt()}%): ${baseBudget}ms
                - Adaptive budget: ${adaptiveBudget}ms
                - Floor (${(floorFactor * 100).toInt()}%): ${minBudget}ms
                - Final budget: ${finalBudget}ms
            """.trimIndent())

            return finalBudget
        }

        // No history: Use base budget
        Logger.d(LogTags.CHAIN, "No cleanup history - using base budget (${(baseFactor * 100).toInt()}%): ${baseBudget}ms${if (isLowPower) " [Low Power Mode]" else ""}")
        return baseBudget
    }

    /**
     * Execute multiple chains from the queue in batch mode.
     * This optimizes iOS BGTask usage by processing as many chains as possible
     * before the OS time limit is reached.
     *
     * **Time-slicing strategy:**
     * - Uses adaptive time budget based on measured cleanup duration
     * - Checks minimum time before each chain
     * - Stops early to prevent system kills
     * - Schedules continuation if queue not empty
     *
     * @param maxChains Maximum number of chains to process (default: 3)
     * @param totalTimeoutMs Total timeout for batch processing (default: dynamic based on taskType)
     * @param deadlineEpochMs Absolute BGTask expiration time in epoch milliseconds.
     *   When provided, the effective timeout is clamped so execution stops before this deadline
     *   (minus a grace period for progress saving).  This correctly accounts for cold-start time
     *   already consumed before this method was invoked.  Prefer this over relying solely on
     *   totalTimeoutMs when calling from an iOS BGTask handler.
     * @return Number of successfully executed chains
     * @throws IllegalStateException if executor is closed
     */
    suspend fun executeChainsInBatch(
        maxChains: Int = 3,
        totalTimeoutMs: Long = chainTimeout,
        deadlineEpochMs: Long? = null
    ): Int {
        checkNotClosed()

        // Check shutdown flag — if set, skip execution (called from expirationHandler or stale state).
        // Callers starting a new BGTask should call resetShutdownState() first to clear stale state
        // from the previous task's expiration.
        if (isShuttingDown.value != 0) {
            Logger.w(LogTags.CHAIN, "Batch execution skipped - shutdown in progress")
            return 0
        }

        // Reset the cross-batch defer accumulator. Any WorkerResult.Retry.delayMs
        // observed during step failures in this batch will push the next BGTask's
        // earliestBeginDate back. See [nextBgTaskDeferMs].
        nextBgTaskDeferMs = 0

        // Wall-clock startTime: needed for the absolute-deadline math below
        // (`deadlineEpochMs` is wall-clock, supplied by iOS).
        val startTime = (NSDate().timeIntervalSince1970 * 1000).toLong()
        // Monotonic mark: used for ALL elapsed-time comparisons inside the loop.
        // Wall-clock would drift if NTP syncs mid-execution, making `elapsedTime`
        // negative (no progress detected → infinite loop) or huge (early break →
        // half-executed batch). Monotonic is unaffected by clock adjustments.
        val startMonotonic = TimeSource.Monotonic.markNow()

        // If an absolute deadline is provided (e.g. BGTask expiration time), use it to
        // compute remaining time.  This naturally accounts for any cold-start overhead
        // already consumed before this method was called.
        val conservativeTimeout = if (deadlineEpochMs != null) {
            val remaining = deadlineEpochMs - startTime - SHUTDOWN_GRACE_PERIOD_MS
            Logger.i(LogTags.CHAIN, "Absolute deadline provided: ${remaining}ms remaining (deadline epoch: $deadlineEpochMs)")
            minOf(remaining, calculateAdaptiveBudget(totalTimeoutMs)).coerceAtLeast(0L)
        } else {
            calculateAdaptiveBudget(totalTimeoutMs)
        }
        val minTimePerChain = minOf(taskTimeout, conservativeTimeout) // Minimum time needed per chain

        Logger.i(LogTags.CHAIN, """
            Starting batch chain execution:
            - Max chains: $maxChains
            - Total timeout: ${totalTimeoutMs}ms
            - Conservative timeout: ${conservativeTimeout}ms
            - Min time per chain: ${minTimePerChain}ms
            - Task type: $taskType
        """.trimIndent())
        // If the deadline has already passed (e.g. cold start consumed all available time),
        // bail out immediately rather than calling withTimeout(0) which would throw.
        if (conservativeTimeout <= 0L) {
            Logger.w(LogTags.CHAIN, "⏱️ BGTask deadline already expired (conservativeTimeout=${conservativeTimeout}ms). No chains executed.")
            return 0
        }

        // Sort queue by priority before processing — CRITICAL/HIGH chains execute first.
        // Safe to call here because batch execution is single-threaded per BGTask.
        fileStorage.sortQueueByPriority()

        var chainsAttempted = 0
        var chainsSucceeded = 0
        var chainsFailed = 0
        var wasKilledBySystem = false

        // Snapshot the queue depth so a chain re-enqueued for retry during THIS batch (see the
        // retryable-failure path in executeChain) is NOT re-executed until the next BGTask
        // invocation. Without this bound a transiently-failing chain would be retried back-to-back
        // within one BGTask — no backoff, burning its whole retry budget in milliseconds. Mirrors
        // the snapshot the single-task DynamicTaskDispatcher uses for the same reason.
        val initialQueueSize = getChainQueueSize()
        val chainsToProcess = minOf(maxChains, initialQueueSize)

        try {
            withTimeout(conservativeTimeout) {
                for (iteration in 0 until chainsToProcess) {
                    // Check shutdown flag — AtomicInt read is always immediate, no suspension needed.
                    if (isShuttingDown.value != 0) {
                        Logger.w(LogTags.CHAIN, "Stopping batch execution - shutdown requested")
                        break
                    }

                    val elapsedTime = startMonotonic.elapsedNow().inWholeMilliseconds
                    val remainingTime = conservativeTimeout - elapsedTime

                    if (remainingTime < minTimePerChain) {
                        Logger.w(LogTags.CHAIN, "⏱️ Time-slicing: Insufficient time remaining (${remainingTime}ms < ${minTimePerChain}ms), stopping early to preserve iOS credit score")
                        break
                    }

                    // Execute next chain
                    val result = executeNextChainFromQueue()

                    when (result) {
                        NextChainResult.SUCCESS -> {
                            chainsAttempted++
                            chainsSucceeded++

                            // Check if more chains in queue
                            if (getChainQueueSize() == 0) {
                                Logger.i(LogTags.CHAIN, "Queue empty after ${chainsSucceeded} chains")
                                break
                            }
                        }
                        NextChainResult.FAILURE -> {
                            chainsAttempted++
                            chainsFailed++
                            Logger.w(LogTags.CHAIN, "Chain execution failed, continuing to next")
                        }
                        NextChainResult.SKIPPED -> {
                            Logger.d(LogTags.CHAIN, "Chain skipped (REPLACE policy), continuing to next")
                            // Don't count skipped chains in metrics
                        }
                        NextChainResult.QUEUE_EMPTY -> {
                            Logger.i(LogTags.CHAIN, "Queue empty, stopping batch")
                            break
                        }
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            Logger.e(LogTags.CHAIN, "Batch execution timed out after ${conservativeTimeout}ms")
            wasKilledBySystem = false // We timed out, but controlled
        } catch (e: CancellationException) {
            Logger.w(LogTags.CHAIN, "Batch execution cancelled - graceful shutdown in progress")
            wasKilledBySystem = true
            throw e // Re-throw to propagate cancellation
        }

        // Measure cleanup time for adaptive budget — monotonic so NTP sync mid-cleanup
        // can't poison the `lastCleanupDurationMs` value that drives next batch's budget.
        val cleanupStartMonotonic = TimeSource.Monotonic.markNow()

        // Calculate metrics. `endTime` stays wall-clock (it's a public timestamp in
        // ExecutionMetrics); `duration` is derived from the monotonic mark so it's
        // immune to clock drift.
        val endTime = (NSDate().timeIntervalSince1970 * 1000).toLong()
        val duration = startMonotonic.elapsedNow().inWholeMilliseconds
        val timeUsagePercentage = ((duration * 100) / totalTimeoutMs).toInt()
        val queueSizeRemaining = getChainQueueSize()

        val metrics = ExecutionMetrics(
            taskType = taskType,
            startTime = startTime,
            endTime = endTime,
            duration = duration,
            chainsAttempted = chainsAttempted,
            chainsSucceeded = chainsSucceeded,
            chainsFailed = chainsFailed,
            wasKilledBySystem = wasKilledBySystem,
            timeUsagePercentage = timeUsagePercentage,
            queueSizeRemaining = queueSizeRemaining
        )

        // Emit metrics event
        emitMetricsEvent(metrics)

        if (queueSizeRemaining > 0 && !wasKilledBySystem) {
            Logger.i(LogTags.CHAIN, "Queue has $queueSizeRemaining chains remaining - continuation needed")
            scheduleNextBGTask()
        }

        // Record cleanup duration for next run (monotonic — see cleanupStartMonotonic comment).
        lastCleanupDurationMs = cleanupStartMonotonic.elapsedNow().inWholeMilliseconds

        Logger.i(LogTags.CHAIN, """
            ✅ Batch execution completed:
            - Attempted: $chainsAttempted
            - Succeeded: $chainsSucceeded
            - Failed: $chainsFailed
            - Duration: ${duration}ms (${timeUsagePercentage}% of ${totalTimeoutMs}ms)
            - Cleanup time: ${lastCleanupDurationMs}ms (will be used for adaptive budget next run)
            - Remaining in queue: $queueSizeRemaining
        """.trimIndent())

        return chainsSucceeded
    }

    /**
     * Retrieves the next chain ID from the queue and executes it.
     *
     * @return [NextChainResult] indicating the outcome of the execution attempt.
     * @throws IllegalStateException if executor is closed
     */
    suspend fun executeNextChainFromQueue(): NextChainResult {
        checkNotClosed()

        // 1. Retrieve and remove the next chain ID from the queue (atomic operation)
        val chainId = fileStorage.dequeueChain() ?: run {
            Logger.d(LogTags.CHAIN, "Chain queue is empty, nothing to execute")
            return NextChainResult.QUEUE_EMPTY
        }

        if (fileStorage.isChainDeleted(chainId)) {
            fileStorage.clearDeletedMarker(chainId)

            // Distinguish CANCELLED (no new definition) from REPLACED (new definition enqueued).
            // replaceChainAtomic sets the deleted marker AND immediately re-enqueues the chain
            // with a new definition. If we return SKIPPED here the new definition is permanently
            // lost (the chain was already dequeued). We must fall through and execute it instead.
            if (!fileStorage.chainExists(chainId)) {
                Logger.i(LogTags.CHAIN, "Chain $chainId was cancelled (no definition). Skipping execution.")
                KmpWorkManagerRuntime.notifyChainSkipped(
                    TelemetryHook.ChainSkippedEvent(chainId = chainId, platform = "ios", reason = "CANCELLED")
                )
                return NextChainResult.SKIPPED
            }

            // REPLACED — new definition exists, fall through to execute it.
            Logger.i(
                LogTags.CHAIN,
                "Chain $chainId was replaced (REPLACE policy). " +
                    "Cleared stale deleted marker, proceeding to execute new definition."
            )
        }

        Logger.i(LogTags.CHAIN, "Dequeued chain $chainId for execution")

        // 2. Execute the chain and return the result.
        // Guard against unexpected Throwable (OOM, assertion errors, etc.) to prevent silent
        // queue stalling: if executeChain() throws, the chain is re-enqueued so it can be
        // retried on the next BGTask invocation instead of being silently lost.
        val success = try {
            executeChain(chainId)
        } catch (e: CancellationException) {
            // CancellationException must propagate — it means the BGTask was expired.
            throw e
        } catch (e: Throwable) {
            Logger.e(LogTags.CHAIN, "💥 Unexpected error executing chain $chainId — re-enqueueing to prevent loss", e)
            try {
                fileStorage.putBackChain(chainId)
                Logger.i(LogTags.CHAIN, "Re-enqueued chain $chainId after unexpected error")
            } catch (re: Exception) {
                Logger.e(LogTags.CHAIN, "Failed to re-enqueue chain $chainId: ${re.message}")
            }
            return NextChainResult.FAILURE
        }
        if (success) {
            Logger.i(LogTags.CHAIN, "Chain $chainId completed successfully")
        } else {
            Logger.e(LogTags.CHAIN, "Chain $chainId failed")
            emitChainFailureEvent(chainId)
        }
        return if (success) NextChainResult.SUCCESS else NextChainResult.FAILURE
    }

    /**
     * Execute a single chain by ID with progress tracking and resume support.
     *
     * This method implements state restoration:
     * - Loads existing progress (if any) to resume from last completed step
     * - Saves progress after each step completes
     * - Handles retry logic with configurable max retries
     * - Cleans up progress files on completion or abandonment
     */
    // ThrowsCount: all three `throw` sites are `throw e` rethrows of a CancellationException
    // this function must not swallow — a chain timeout, an outer batch timeout, and the
    // prologue safety net. Splitting the function to satisfy the count would separate each
    // rethrow from the re-enqueue it is paired with, which is the invariant that matters here.
    //
    // CyclomaticComplexMethod: pre-existing, and previously carried in
    // kmpworker/detekt-baseline.xml. That baseline keys on the declaration's exact text, so
    // adding the annotation above stopped it matching; the entry was removed and the
    // suppression stated here instead, where the reason is visible next to the code. Splitting
    // this function is real work with real regression surface (see
    // docs/internal/IOS_FILE_STORAGE_SPLIT.md for how that is being handled elsewhere) and
    // does not belong in a bug-fix commit.
    @Suppress("ThrowsCount", "CyclomaticComplexMethod")
    private suspend fun executeChain(chainId: String): Boolean {
        // 1. Check for duplicate execution and mark as active (thread-safe)
        val isAlreadyActive = activeChainsMutex.withLock {
            val existingMark = activeChains[chainId]
            if (existingMark != null) {
                val ageMs = existingMark.elapsedNow().inWholeMilliseconds
                if (ageMs > STALE_LOCK_TIMEOUT_MS) {
                    // Process was likely killed before the finally block could clear the lock.
                    // Evict the stale entry and allow re-execution on this invocation.
                    Logger.w(LogTags.CHAIN, "⚠️ Stale active-chain lock for $chainId (age: ${ageMs}ms > ${STALE_LOCK_TIMEOUT_MS}ms) — evicting and re-running")
                    activeChains[chainId] = TimeSource.Monotonic.markNow()
                    false
                } else {
                    true
                }
            } else {
                activeChains[chainId] = TimeSource.Monotonic.markNow()
                Logger.d(LogTags.CHAIN, "Marked chain $chainId as active (Total active: ${activeChains.size})")
                false
            }
        }

        if (isAlreadyActive) {
            // Check if this is a REPLACE scenario: a new definition was written by
            // replaceChainAtomic but the OLD coroutine is still running and holds the lock.
            // Cancel the old job so it releases the lock, then proceed with the new definition.
            val oldJob = activeChainJobsMutex.withLock { activeChainJobs[chainId] }
            if (oldJob != null && oldJob.isActive) {
                Logger.i(
                    LogTags.CHAIN,
                    "🔄 REPLACE policy: cancelling in-progress execution of chain $chainId " +
                        "so the replacement can start immediately."
                )
                oldJob.cancelAndJoin()  // Suspend until old finally-block clears activeChains
                // Re-claim the active slot for the replacement execution
                activeChainsMutex.withLock {
                    activeChains[chainId] = TimeSource.Monotonic.markNow()
                }
            } else {
                Logger.w(LogTags.CHAIN, "⚠️ Chain $chainId is already executing (no active job), skipping duplicate")
                return false
            }
        }

        // Store the current coroutine's Job so a concurrent REPLACE can cancel us if needed.
        // Register in both the per-instance map (within-instance cancellation) and the global
        // ChainJobRegistry (cross-instance cancellation from NativeTaskScheduler.REPLACE).
        currentCoroutineContext()[Job]?.let { currentJob ->
            activeChainJobsMutex.withLock { activeChainJobs[chainId] = currentJob }
            ChainJobRegistry.register(chainId, currentJob)
        }

        // History tracking — accumulated and written in the finally block.
        // historyStatus == null means "don't write a record" (e.g. duplicate / corrupt state).
        var historyStatus: ExecutionStatus? = null
        var historyStartMs: Long = 0L
        var historyTotalSteps: Int = 0
        var historyCompletedSteps: Int = 0
        var historyFailedStep: Int? = null
        var historyError: String? = null
        var historyRetryCount: Int = 0
        var historyWorkerNames: List<String> = emptyList()

        // Set by every branch below that has already put this chain back on the queue, so the
        // prologue safety net in the outer `catch (CancellationException)` does not enqueue a
        // second copy. IosFileStorage.enqueueChain does not de-duplicate.
        //
        // The flag stays false on the ABANDON branches (poison pill, retries exhausted,
        // quarantine), which delete the definition rather than re-queue. A cancellation
        // arriving in that narrow window makes the safety net re-queue a chain whose
        // definition is already gone; that is harmless and self-correcting — the next
        // window's `loadChainDefinition` returns null, logs it, clears any orphaned
        // progress and returns false. One wasted dequeue, no lost work. Suppressing it
        // would need a second flag for "deliberately abandoned", which is more state than
        // the outcome justifies.
        var reEnqueuedForResumption = false

        try {
            // 3. Load the chain definition from file storage
            val steps = fileStorage.loadChainDefinition(chainId)
            if (steps == null) {
                Logger.e(LogTags.CHAIN, "No chain definition found for ID: $chainId")
                fileStorage.deleteChainProgress(chainId) // Clean up orphaned progress
                return false
            }
            historyTotalSteps = steps.size
            historyWorkerNames = steps.flatten().map { it.workerClassName }

            // 3b. Windowed deadline guard — iOS BGTaskScheduler is opportunistic and cannot
            //     honour the `latest` field of TaskTrigger.Windowed. The system may delay the
            //     BGTask well past the business deadline (e.g. "must sync before 08:00").
            //     Check here at actual execution time and skip stale chains so workers never
            //     produce data the app can no longer use.
            val nowMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
            val windowLatestMs = fileStorage.loadTaskMetadata(chainId, periodic = false)
                ?.get("windowLatest")
                ?.toLongOrNull()
            if (windowLatestMs != null && nowMs > windowLatestMs) {
                Logger.e(
                    LogTags.CHAIN,
                    "⏰ Chain $chainId DEADLINE_EXCEEDED — window closed at " +
                        "${NSDate.dateWithTimeIntervalSince1970(windowLatestMs / 1000.0)}, " +
                        "now=${NSDate.dateWithTimeIntervalSince1970(nowMs / 1000.0)}. " +
                        "Task would produce stale data; skipping execution and cleaning up."
                )
                fileStorage.deleteChainDefinition(chainId)
                fileStorage.deleteChainProgress(chainId)
                fileStorage.deleteTaskMetadata(chainId, periodic = false)
                TaskEventBus.emit(
                    TaskCompletionEvent(
                        taskName = "Chain-$chainId",
                        success = false,
                        message = "Deadline exceeded — windowed task ran after its latest time"
                    )
                )
                historyStatus = ExecutionStatus.SKIPPED
                historyStartMs = nowMs
                KmpWorkManagerRuntime.notifyChainSkipped(
                    TelemetryHook.ChainSkippedEvent(chainId = chainId, platform = "ios", reason = "DEADLINE_EXCEEDED")
                )
                return false
            }

            // 4. Load or create progress
            val rawProgress = fileStorage.loadChainProgress(chainId)

            // 4b. Self-healing guard: if progress was absent because it was DELETED by corruption
            //     recovery, refuse to restart any chain that contains a non-idempotent task.
            //     Silently restarting a payment step, for example, would cause a double charge.
            if (rawProgress == null && fileStorage.consumeSelfHealedFlag(chainId)) {
                val nonIdempotentTasks = steps.flatten().filter { !it.isIdempotent }
                if (nonIdempotentTasks.isNotEmpty()) {
                    Logger.e(
                        LogTags.CHAIN,
                        "🚨 Chain $chainId QUARANTINED — progress file was corrupt and deleted, " +
                        "but the chain contains non-idempotent task(s): " +
                        "${nonIdempotentTasks.map { it.workerClassName }}. " +
                        "Restarting from scratch could cause duplicate side-effects (e.g. double charge). " +
                        "Manual intervention required. Chain definition preserved for inspection."
                    )
                    // Leave definition on disk for operator inspection; only remove progress.
                    fileStorage.deleteChainProgress(chainId)
                    historyStatus = ExecutionStatus.ABANDONED
                    historyStartMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
                    historyError = "QUARANTINED — non-idempotent tasks after corrupt progress"
                    return false
                }
                Logger.w(
                    LogTags.CHAIN,
                    "⚠️ Chain $chainId progress was corrupt and deleted. All tasks are idempotent — safe to restart from beginning."
                )
            }

            // Resolve the chain-level retry budget from the tasks' Constraints.maxRetries.
            // Constraints.maxRetries is per-task, but ChainProgress.maxRetries is one budget
            // for the whole chain, so we take the largest EXPLICIT value (>= 0) any node asked
            // for — a chain must not abandon before its most retry-tolerant step is satisfied.
            // If no node set it (all default -1), keep ChainProgress's platform default so iOS
            // behaviour is unchanged for callers that never touch maxRetries.
            //
            // Contract mapping: Constraints.maxRetries = N means "N+1 total attempts" (1 initial
            // + N retries), matching Android. ChainProgress abandons when retryCount >= maxRetries
            // and retryCount starts at 0 and increments per failed attempt, so `maxRetries = M`
            // permits exactly M attempts. Therefore M = N + 1.
            val explicitMaxRetries = steps.flatten()
                .mapNotNull { it.constraints?.maxRetries }
                .filter { it >= 0 }
                .maxOrNull()
            val chainAttemptBudget = explicitMaxRetries
                ?.let(::attemptCapFor)
                ?: ChainProgress.DEFAULT_MAX_RETRIES

            var progress = rawProgress ?: ChainProgress(
                chainId = chainId,
                totalSteps = steps.size,
                maxRetries = chainAttemptBudget
            )

            // 5a. Poison-pill guard: increment crash attempt counter and persist BEFORE any work.
            // If the process is killed (OOM, native crash) during execution, this counter is
            // already N+1 on disk. After MAX_CRASH_ATTEMPTS, quarantine the chain so a
            // crash-looping chain does not burn the app's iOS background execution budget.
            progress = progress.withCrashAttempt()
            fileStorage.saveChainProgress(progress)
            if (progress.isPoisonPill()) {
                Logger.e(
                    LogTags.CHAIN,
                    "☠️ Chain $chainId POISON PILL — crashed or was killed ${progress.crashAttemptCount} times " +
                        "(limit: ${ChainProgress.MAX_CRASH_ATTEMPTS}). Quarantining to protect BGTask budget."
                )
                fileStorage.deleteChainDefinition(chainId)
                fileStorage.deleteChainProgress(chainId)
                historyStatus = ExecutionStatus.ABANDONED
                historyStartMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
                historyError = "POISON PILL — crashed ${progress.crashAttemptCount} times"
                return false
            }

            // 5. Check if max retries exceeded
            if (progress.hasExceededRetries()) {
                Logger.e(
                    LogTags.CHAIN,
                    "Chain $chainId has exceeded max retries (${progress.retryCount}/${progress.maxRetries}). Abandoning."
                )
                fileStorage.deleteChainDefinition(chainId)
                fileStorage.deleteChainProgress(chainId)
                historyStatus = ExecutionStatus.ABANDONED
                historyStartMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
                historyRetryCount = progress.retryCount
                historyError = progress.lastError ?: "Max retries exceeded"
                historyFailedStep = progress.lastFailedStep
                historyCompletedSteps = progress.completedSteps.size
                return false
            }

            // 6. Log resume status
            if (progress.completedSteps.isNotEmpty()) {
                Logger.i(
                    LogTags.CHAIN,
                    "Resuming chain $chainId from step ${progress.getNextStepIndex() ?: "end"} " +
                            "(${progress.getCompletionPercentage()}% complete, ${progress.completedSteps.size}/${steps.size} steps done)"
                )
            } else {
                Logger.d(LogTags.CHAIN, "Executing chain $chainId with ${steps.size} steps")
            }

            // 6b. Warn early if the remaining work cannot fit within a single BGTask window.
            // Example: 3 pending steps × 120s task timeout = 360s > 300s chain timeout.
            // The chain will always time out and never finish unless the task implementation
            // is made faster or the chain is split into smaller pieces.
            val remainingSteps = steps.size - progress.completedSteps.size
            val worstCaseMs = taskTimeout * remainingSteps
            if (worstCaseMs > chainTimeout) {
                Logger.w(
                    LogTags.CHAIN,
                    "⚠️ Chain $chainId: $remainingSteps remaining step(s) × ${taskTimeout}ms task timeout " +
                    "= ${worstCaseMs}ms worst-case > ${chainTimeout}ms chain timeout. " +
                    "Chain will time out and retry until retries are exhausted. " +
                    "Consider splitting the chain or reducing per-task execution time."
                )
            }

            // 7. Execute steps sequentially with timeout protection
            // Wall-clock start: persisted into history records and telemetry.
            val chainStartMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
            historyStartMs = chainStartMs
            // Monotonic mark: used by the inner-vs-outer TCE disambiguation below
            // (BUG 10 fix). Wall-clock would drift if NTP syncs during execution,
            // breaking the elapsed-vs-chainTimeout comparison and either re-introducing
            // the outer-cancel misattribution or producing the opposite bug
            // (real chain timeouts attributed to outer scopes).
            val chainStartMonotonic = TimeSource.Monotonic.markNow()
            var chainSucceeded = false
            try {
                val chainOutcome = withTimeoutOrNull(chainTimeout) {
                    var allStepsSucceeded = true
                    // InputMerger (P1-D): track the output of the most recently completed step.
                    // Only non-null when the previous step returned WorkerResult.Success.data.
                    // Passed into executeStep so tasks with mergeOutputFromPreviousStep=true
                    // receive the merged JSON before their doWork() is called.
                    var previousStepOutput: kotlinx.serialization.json.JsonObject? = null

                    for ((index, step) in steps.withIndex()) {
                        // Skip already completed steps
                        if (progress.isStepCompleted(index)) {
                            Logger.d(LogTags.CHAIN, "Skipping already completed step ${index + 1}/${steps.size} for chain $chainId")
                            continue
                        }

                        Logger.i(LogTags.CHAIN, "Executing step ${index + 1}/${steps.size} for chain $chainId (${step.size} tasks)")

                        val stepOutcome = executeStep(step, index, progress, chainId, previousStepOutput)
                        progress = stepOutcome.updatedProgress
                        val stepError = stepOutcome.errorMessage
                        if (!stepOutcome.success) {
                            Logger.e(LogTags.CHAIN, "Step ${index + 1} failed. Updating progress for chain $chainId")

                            // Update progress with failure, retry count, error message, and
                            // per-step attempt counter (used to enforce WorkerResult.Retry.attemptCap).
                            withContext(NonCancellable) {
                                progress = progress
                                    .withFailure(index, stepError)
                                    .withStepAttempt(index)
                                fileStorage.saveChainProgress(progress)
                            }

                            // Per-step attemptCap enforcement (v2.5): a worker that returned
                            // `WorkerResult.Retry(attemptCap = N)` is contractually saying "do not
                            // retry me more than N times in total". If this step has now been tried
                            // N or more times, abandon the chain regardless of the chain-level retry
                            // budget. Chain-level `hasExceededRetries` remains the secondary guard.
                            val perStepCap = stepOutcome.attemptCap
                            val capReached = perStepCap != null && progress.stepAttempts(index) >= perStepCap
                            if (capReached) {
                                Logger.e(
                                    LogTags.CHAIN,
                                    "Chain $chainId step ${index + 1}: per-step attemptCap ($perStepCap) reached after " +
                                        "${progress.stepAttempts(index)} attempts. Abandoning chain."
                                )
                            }

                            // Permanent failure enforcement (v2.5): a worker that returned
                            // `WorkerResult.Failure(shouldRetry = false)` is contractually saying
                            // "this failure is terminal — retrying will never succeed". Abandon
                            // the chain immediately rather than burning the chain-level retry
                            // budget on guaranteed re-failures (wastes WorkManager quota on
                            // Android, BGTask quota on iOS).
                            val permanentFailure = stepOutcome.isPermanentFailure
                            if (permanentFailure) {
                                Logger.e(
                                    LogTags.CHAIN,
                                    "Chain $chainId step ${index + 1}: permanent failure (Failure(shouldRetry=false)). " +
                                        "Abandoning chain — retrying cannot succeed."
                                )
                            }

                            // Capture Retry.delayMs so the next BGTaskRequest is deferred. This is
                            // a hint, not a hard guarantee — iOS may dispatch the BGTask later than
                            // the requested earliest date, never earlier.
                            stepOutcome.retryDelayMs?.let { defer ->
                                if (defer > 0) {
                                    Logger.i(
                                        LogTags.CHAIN,
                                        "Chain $chainId: deferring next BGTask wake by ${defer}ms " +
                                            "(WorkerResult.Retry.delayMs)"
                                    )
                                    nextBgTaskDeferMs = maxOf(nextBgTaskDeferMs, defer)
                                }
                            }

                            // Check if we should abandon this chain (chain-level retries
                            // exhausted, per-step attemptCap reached, OR permanent failure).
                            val shouldAbandon = progress.hasExceededRetries() || capReached || permanentFailure
                            if (shouldAbandon) {
                                Logger.e(
                                    LogTags.CHAIN,
                                    "Chain $chainId abandoning: hasExceededRetries=${progress.hasExceededRetries()}, " +
                                        "capReached=$capReached, permanentFailure=$permanentFailure"
                                )
                                fileStorage.deleteChainDefinition(chainId)
                                fileStorage.deleteChainProgress(chainId)
                            } else {
                                // Retry budget remains — re-enqueue so the chain actually runs again
                                // on a later BGTask (the batch-tail scheduleNextBGTask picks up the
                                // non-empty queue). Without this the chain was dequeued and never
                                // put back: its retryCount could never climb, so Constraints.maxRetries
                                // was a no-op and the definition+progress leaked on disk. The batch's
                                // initialQueueSize snapshot prevents an immediate same-batch re-run.
                                withContext(NonCancellable) {
                                    fileStorage.putBackChain(chainId)
                                }
                                reEnqueuedForResumption = true
                                Logger.i(
                                    LogTags.CHAIN,
                                    "Chain $chainId re-enqueued for retry " +
                                        "(retryCount=${progress.retryCount}/${progress.maxRetries})"
                                )
                            }

                            KmpWorkManagerRuntime.notifyChainFailed(
                                TelemetryHook.ChainFailedEvent(
                                    chainId = chainId,
                                    failedStep = index,
                                    platform = "ios",
                                    error = stepError ?: "Unknown failure",
                                    retryCount = progress.retryCount,
                                    willRetry = !shouldAbandon
                                )
                            )
                            historyStatus = if (shouldAbandon) ExecutionStatus.ABANDONED else ExecutionStatus.FAILURE
                            historyFailedStep = index
                            historyError = stepError
                            historyRetryCount = progress.retryCount
                            historyCompletedSteps = progress.completedSteps.size
                            allStepsSucceeded = false
                            break
                        }

                        // Step succeeded - update progress and capture output for InputMerger
                        withContext(NonCancellable) {
                            progress = progress.withCompletedStep(index)
                            fileStorage.saveChainProgress(progress)
                        }
                        // Forward this step's output to the next step (InputMerger P1-D).
                        // Only set when the step produced non-null data; if null, the next
                        // step's mergeOutputFromPreviousStep tasks will receive an empty merge.
                        previousStepOutput = stepOutcome.outputData
                        val forwardedNote =
                            if (previousStepOutput != null) ", output forwarded to next step" else ""
                        Logger.d(
                            LogTags.CHAIN,
                            "Step ${index + 1}/${steps.size} completed for chain $chainId " +
                                "(${progress.getCompletionPercentage()}% complete$forwardedNote)"
                        )
                    }
                    allStepsSucceeded
                }

                if (chainOutcome == null) {
                    // GENUINE chain-level timeout. `withTimeoutOrNull` returns `null` if and
                    // only if *its own* timer fired — kotlinx.coroutines identity-checks the
                    // TimeoutCancellationException against the coroutine it created internally
                    // (see withTimeoutOrNull's implementation) before deciding whether to
                    // absorb it as `null` or let it propagate. An OUTER timeout further up the
                    // stack (executeChainsInBatch's withTimeout) is a *different* coroutine's
                    // exception, so it is never converted to `null` here — it surfaces as a
                    // real TimeoutCancellationException in the catch block below instead.
                    // No elapsed-time heuristic needed to tell the two apart.
                    val failedStep = progress.getNextStepIndex() ?: (steps.size - 1)
                    withContext(NonCancellable) {
                        progress = progress.withTimeout(failedStep, "Chain timed out (${chainTimeout}ms)")
                        fileStorage.saveChainProgress(progress)
                    }

                    fileStorage.putBackChain(chainId)
                    reEnqueuedForResumption = true
                    Logger.i(
                        LogTags.CHAIN,
                        "Chain $chainId timed out after ${chainTimeout}ms — re-queued for resumption " +
                        "(completed ${progress.completedSteps.size}/${steps.size} steps)"
                    )

                    KmpWorkManagerRuntime.notifyChainFailed(
                        TelemetryHook.ChainFailedEvent(
                            chainId = chainId,
                            failedStep = progress.getNextStepIndex() ?: (steps.size - 1),
                            platform = "ios",
                            error = "Chain timed out (${chainTimeout}ms)",
                            retryCount = progress.retryCount,
                            willRetry = true
                        )
                    )
                    historyStatus = ExecutionStatus.TIMEOUT
                    historyFailedStep = progress.getNextStepIndex() ?: (steps.size - 1)
                    historyError = "Chain timed out (${chainTimeout}ms)"
                    historyRetryCount = progress.retryCount
                    historyCompletedSteps = progress.completedSteps.size
                    return false
                }

                chainSucceeded = chainOutcome
            } catch (e: TimeoutCancellationException) {
                // Reaching here means `withTimeoutOrNull(chainTimeout)` above did NOT absorb
                // this exception as its own timeout (that case returns `chainOutcome == null`
                // and is handled above without an exception at all) — so this can only be an
                // OUTER timeout (e.g. executeChainsInBatch's withTimeout(conservativeTimeout))
                // propagating through. Previously this was inferred from an elapsed-time
                // heuristic that a CPU-starvation window could defeat; the identity check
                // kotlinx.coroutines performs internally makes that heuristic unnecessary.
                val elapsedMs = chainStartMonotonic.elapsedNow().inWholeMilliseconds
                Logger.w(
                    LogTags.CHAIN,
                    "Chain $chainId interrupted by an OUTER timeout after ${elapsedMs}ms " +
                        "(e.g. batch) — saving progress as a graceful interrupt and rethrowing."
                )
                withContext(NonCancellable) {
                    fileStorage.saveChainProgress(progress)
                }
                // Re-queue for resumption — the chain itself didn't fail; it was
                // pre-empted by the batch wall clock.
                withContext(NonCancellable) {
                    fileStorage.putBackChain(chainId)
                }
                reEnqueuedForResumption = true
                historyStatus = ExecutionStatus.FAILURE
                historyFailedStep = progress.getNextStepIndex() ?: (steps.size - 1)
                historyError = "Outer (batch) timeout pre-empted chain after ${elapsedMs}ms"
                historyRetryCount = progress.retryCount
                historyCompletedSteps = progress.completedSteps.size
                throw e
            } catch (e: CancellationException) {
                Logger.w(LogTags.CHAIN, "🛑 Chain $chainId cancelled due to graceful shutdown")

                val nextStep = progress.getNextStepIndex()
                Logger.i(
                    LogTags.CHAIN,
                    "Chain $chainId progress saved (${progress.getCompletionPercentage()}% complete). " +
                    "Will resume from step $nextStep on next BGTask execution."
                )

                // Re-queue the chain for next execution
                withContext(NonCancellable) {
                    fileStorage.putBackChain(chainId)
                }
                reEnqueuedForResumption = true
                Logger.i(LogTags.CHAIN, "Re-queued chain $chainId for resumption")

                // Schedule next BGTask to resume this chain
                scheduleNextBGTask()

                throw e // Propagate cancellation to properly terminate the outer execution loop
            }

            // 8. Only clean up on successful completion
            if (!chainSucceeded) {
                return false
            }

            // Flush buffered progress before cleanup
            fileStorage.flushNow()

            fileStorage.deleteChainDefinition(chainId)
            fileStorage.deleteChainProgress(chainId)
            Logger.i(LogTags.CHAIN, "Chain $chainId completed all ${steps.size} steps successfully")
            KmpWorkManagerRuntime.notifyChainCompleted(
                TelemetryHook.ChainCompletedEvent(
                    chainId = chainId,
                    totalSteps = steps.size,
                    platform = "ios",
                    durationMs = chainStartMonotonic.elapsedNow().inWholeMilliseconds
                )
            )
            historyStatus = ExecutionStatus.SUCCESS
            historyCompletedSteps = steps.size
            return true

        } catch (e: CancellationException) {
            // Safety net for the PROLOGUE (steps 3-6b). Every other re-enqueue in this function
            // lives inside the inner try that wraps step execution, but the chain is already
            // off the queue before executeChain is even entered — executeNextChainFromQueue
            // calls dequeueChain() first. So a cancellation while loading the definition,
            // reading the windowed-deadline metadata, or loading/saving progress — all of which
            // suspend on file coordination — dropped the chain for good: not in the queue, not
            // running, definition still on disk with nothing to pick it up. BGTask expiry
            // during the prologue is not exotic; it is the normal way an iOS window ends.
            //
            // executeNextChainFromQueue's `catch (e: Throwable)` re-enqueue does not cover this
            // case: it deliberately rethrows CancellationException untouched.
            if (!reEnqueuedForResumption) {
                withContext(NonCancellable) {
                    try {
                        fileStorage.putBackChain(chainId)
                        Logger.w(
                            LogTags.CHAIN,
                            "Chain $chainId was cancelled before step execution began — re-queued so it is not lost"
                        )
                    } catch (re: Exception) {
                        Logger.e(LogTags.CHAIN, "Failed to re-queue cancelled chain $chainId: ${re.message}")
                    }
                }
            }
            throw e
        } finally {
            withContext(NonCancellable) {
                // 9. Always remove from active set (even on failure/timeout) - thread-safe
                // Flush buffered progress before removing from active set
                // Wrap flushNow() in try-catch to guarantee cleanup
                try {
                    fileStorage.flushNow()
                } catch (e: Exception) {
                    Logger.e(LogTags.CHAIN, "Failed to flush progress in finally block for chain $chainId", e)
                    // Continue to cleanup even if flush fails
                }

                // MUST execute even if flushNow() fails - prevents chain leak
                activeChainsMutex.withLock {
                    activeChains.remove(chainId)
                    Logger.d(LogTags.CHAIN, "Removed chain $chainId from active set (Remaining active: ${activeChains.size})")
                }
                // Always remove job reference after execution completes (both per-instance and global).
                activeChainJobsMutex.withLock {
                    val removedJob = activeChainJobs.remove(chainId)
                    if (removedJob != null) ChainJobRegistry.unregister(chainId, removedJob)
                }

                // Persist execution record for history export.
                // CancellationException re-enqueues the chain — no terminal record needed.
                val status = historyStatus
                if (status != null) {
                    val nowMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
                    val record = ExecutionRecord(
                        id = NSUUID().UUIDString,
                        chainId = chainId,
                        status = status,
                        startedAtMs = historyStartMs,
                        endedAtMs = nowMs,
                        durationMs = if (historyStartMs > 0L) nowMs - historyStartMs else 0L,
                        totalSteps = historyTotalSteps,
                        completedSteps = historyCompletedSteps,
                        failedStep = historyFailedStep,
                        errorMessage = historyError,
                        retryCount = historyRetryCount,
                        platform = "ios",
                        workerClassNames = historyWorkerNames
                    )
                    try {
                        KmpWorkManagerRuntime.executionHistoryStore?.save(record)
                    } catch (e: Exception) {
                        Logger.w(LogTags.CHAIN, "Failed to save execution history record for $chainId: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * Execute all tasks in a step (parallel execution).
     *
     * Tasks that already completed in a previous attempt (recorded in progress)
     * are skipped, making retry of partially-failed parallel steps idempotent.
     *
     * **InputMerger (P1-D):**
     * When [previousStepOutput] is non-null and a task sets [TaskRequest.mergeOutputFromPreviousStep]
     * to `true`, the output JSON from the previous step is merged into the task's `inputJson`
     * before `doWork()` is called. Fields from the previous step **overwrite** same-key fields
     * in the original `inputJson` (consistent with WorkManager's `OverwritingInputMerger`).
     *
     * **Per-task progress persistence (intentional design):**
     * Each task saves progress to the buffer immediately after it succeeds — not after
     * the entire step completes. This preserves partial progress on mid-step crashes:
     * if 3 out of 5 parallel tasks complete and the app is killed, only the 2 pending
     * tasks are retried on resume rather than all 5.
     *
     * **Why [progressMutex] contention is minimal:**
     * [fileStorage.saveChainProgress] writes to a debounced in-memory buffer (100ms TTL)
     * rather than calling NSFileCoordinator directly. Each lock hold is ~1ms regardless
     * of the number of parallel tasks, so N concurrent completions serialise through
     * the mutex in ~N ms total — negligible compared to typical task durations (100ms–60s).
     * The physical I/O is batched: N saves in a 100ms window = 1 actual disk write.
     *
     * @return [StepOutcome] capturing the aggregate result of the step, including any
     *   Retry hints emitted by the FIRST failed task (used by the chain executor to set
     *   `BGProcessingTaskRequest.earliestBeginDate` and enforce per-step `attemptCap`),
     *   and the merged output data from the last successfully completing task (for InputMerger).
     */
    private suspend fun executeStep(
        tasks: List<TaskRequest>,
        stepIndex: Int,
        progress: ChainProgress,
        chainId: String,
        previousStepOutput: kotlinx.serialization.json.JsonObject? = null
    ): StepOutcome {
        if (tasks.isEmpty()) return StepOutcome(success = true, updatedProgress = progress)

        var currentProgress = progress
        // Shared across all async blocks launched below — do not extract into a separate function.
        val progressMutex = Mutex()
        // Accumulates the output data from successful tasks for InputMerger forwarding.
        // Last non-null outputData wins (tasks within a parallel step run concurrently;
        // the final value is non-deterministic for parallel steps with multiple data-producing
        // tasks — callers should use InputMerger on sequential single-task steps when ordering matters).
        var stepOutputData: kotlinx.serialization.json.JsonObject? = null
        val outputMutex = Mutex()

        // Each async block returns a TaskOutcome carrying success + (optional) Retry hints.
        val results: List<TaskOutcome> = coroutineScope {
            tasks.mapIndexed { taskIndex, task ->
                async {
                    if (progress.isTaskInStepCompleted(stepIndex, taskIndex)) {
                        Logger.d(
                            LogTags.CHAIN,
                            "Skipping already-completed task $taskIndex in step $stepIndex (${task.workerClassName})"
                        )
                        return@async TaskOutcome(success = true)
                    }

                    // InputMerger: inject previous step output into this task's input if requested.
                    val effectiveTask = if (task.mergeOutputFromPreviousStep && previousStepOutput != null) {
                        val merged = buildMergedInput(task.inputJson, previousStepOutput)
                        task.copy(inputJson = merged)
                    } else task

                    val result = executeTask(effectiveTask, chainId, stepIndex, progress.retryCount)
                    val success = result is WorkerResult.Success
                    if (success) {
                        withContext(NonCancellable) {
                            progressMutex.withLock {
                                currentProgress = currentProgress.withCompletedTaskInStep(stepIndex, taskIndex)
                                fileStorage.saveChainProgress(currentProgress)
                            }
                        }
                        // Capture output data for InputMerger forwarding to next step.
                        val successData = (result as WorkerResult.Success).data
                        if (successData != null) {
                            outputMutex.withLock { stepOutputData = successData }
                        }
                    }
                    when (result) {
                        is WorkerResult.Success -> TaskOutcome(success = true)
                        is WorkerResult.Failure -> TaskOutcome(
                            success = false,
                            errorMessage = result.message,
                            // shouldRetry=false is a contract — the worker is signalling that
                            // this failure is permanent (bad input, schema mismatch, etc.) and
                            // retrying will never succeed. Forward this so the chain executor
                            // abandons immediately rather than burning the chain-level retry
                            // budget on guaranteed re-failures.
                            isPermanentFailure = !result.shouldRetry
                        )
                        is WorkerResult.Retry -> TaskOutcome(
                            success = false,
                            errorMessage = "retry requested: ${result.reason}",
                            retryDelayMs = result.delayMs,
                            attemptCap = result.attemptCap
                        )
                    }
                }
            }.awaitAll()
        }

        val allSucceeded = results.all { it.success }
        if (!allSucceeded) {
            Logger.w(LogTags.CHAIN, "Step $stepIndex had ${results.count { !it.success }} failed task(s) out of ${tasks.size}")
        }
        val firstFailure = results.firstOrNull { !it.success }
        // A step is permanently failed if ANY of its tasks returned
        // `Failure(shouldRetry = false)`. A single permanent task failure is enough to
        // abandon the chain — re-running won't fix a contract violation in one slot.
        val hasPermanentFailure = results.any { !it.success && it.isPermanentFailure }
        return StepOutcome(
            success = allSucceeded,
            updatedProgress = currentProgress,
            outputData = stepOutputData,
            errorMessage = firstFailure?.errorMessage,
            retryDelayMs = firstFailure?.retryDelayMs,
            attemptCap = firstFailure?.attemptCap,
            isPermanentFailure = hasPermanentFailure
        )
    }

    /**
     * Result of one task within a parallel step. Captures Retry hints from `WorkerResult.Retry`
     * so the outer chain executor can honour `delayMs` (deferred next BGTask wake) and
     * `attemptCap` (per-step abandonment).
     */
    private data class TaskOutcome(
        val success: Boolean,
        val errorMessage: String? = null,
        val retryDelayMs: Long? = null,
        val attemptCap: Int? = null,
        // Set when a worker returned `Failure(shouldRetry = false)`. Forwarded up to
        // StepOutcome and consumed in executeChain to abandon the chain immediately,
        // bypassing the chain-level retry counter (re-running can never succeed for a
        // permanent failure — wasted quota).
        val isPermanentFailure: Boolean = false
    )

    /**
     * Aggregate of one step's execution. Retry hints are sourced from the first failed
     * task (deterministic by iteration order). When a step has multiple failing tasks
     * with conflicting hints, the first one wins — callers should treat the values as
     * "guidance, not contract" and ensure their workers agree if they care about ordering.
     *
     * [outputData] holds the merged output from all successful tasks in this step,
     * forwarded to the next step by the InputMerger when [TaskRequest.mergeOutputFromPreviousStep]
     * is set. Last writer wins for parallel steps with multiple data-producing tasks.
     */
    private data class StepOutcome(
        val success: Boolean,
        val updatedProgress: ChainProgress,
        val outputData: kotlinx.serialization.json.JsonObject? = null,  // InputMerger: forwarded to next step
        val errorMessage: String? = null,
        val retryDelayMs: Long? = null,
        val attemptCap: Int? = null,
        // True if any task in this step returned `Failure(shouldRetry = false)`.
        // executeChain abandons the chain unconditionally on this signal.
        val isPermanentFailure: Boolean = false
    )

    /**
     * Execute a single task with timeout protection and detailed logging.
     *
     * [Worker.close] is called in a `finally` block under [NonCancellable] so resource
     * cleanup is guaranteed regardless of success, failure, timeout, or cancellation.
     */
    private suspend fun executeTask(
        task: TaskRequest,
        chainId: String? = null,
        stepIndex: Int? = null,
        retryCount: Int = 0
    ): WorkerResult {
        Logger.d(LogTags.CHAIN, "▶️ Starting task: ${task.workerClassName} (timeout: ${taskTimeout}ms)")

        // Unmetered-network guard: iOS BGTaskScheduler has no Wi-Fi-only constraint.
        // We enforce it here at execution time to prevent silent cellular data usage.
        // The Constraints KDoc says "iOS: Not supported, falls back to requiresNetwork" —
        // this check makes the fallback explicit: retry instead of running on cellular.
        if (task.constraints?.requiresUnmeteredNetwork == true && networkStateProvider.isNetworkCellular()) {
            Logger.w(
                LogTags.CHAIN,
                "⚠️ Task ${task.workerClassName} requires unmetered network but cellular is active — " +
                    "returning Failure(shouldRetry=true). Will be retried on next BGTask execution."
            )
            return WorkerResult.Failure(
                message = "Requires unmetered (Wi-Fi) network but cellular is active",
                shouldRetry = true
            )
        }

        // SystemConstraint.REQUIRE_BATTERY_NOT_LOW guard. Uses NSProcessInfo's OS-defined Low
        // Power Mode signal rather than a raw battery percentage — matches Android's
        // `setRequiresBatteryNotLow()`, which also keys off an OS-defined "battery low"
        // threshold rather than an app-configurable one. Independent of
        // `KmpWorkManagerRuntime.minBatteryLevelPercent` (a separate, opt-in global knob
        // checked further below) — this is the per-task contract field instead.
        val systemConstraints = task.constraints?.systemConstraints.orEmpty()
        if (SystemConstraint.REQUIRE_BATTERY_NOT_LOW in systemConstraints &&
            SystemConstraint.ALLOW_LOW_BATTERY !in systemConstraints &&
            NSProcessInfo.processInfo().lowPowerModeEnabled
        ) {
            Logger.w(
                LogTags.CHAIN,
                "⚠️ Task ${task.workerClassName} requires battery not low but Low Power Mode is " +
                    "enabled — returning Failure(shouldRetry=true)."
            )
            return WorkerResult.Failure(
                message = "Requires battery not low, but Low Power Mode is enabled",
                shouldRetry = true
            )
        }

        // Deadline guard (P1-C): skip tasks whose business window has closed.
        //
        // Returns Success — deliberately, and this is the subtle part. A deadline miss is
        // not a worker failure: the task chose not to run. Returning Failure here would
        // abort the whole chain at this step, so a chain like
        // `download → (deadline-bound) analytics-ping → upload` would lose its upload
        // because an optional middle step went stale. Success skips just this task and lets
        // the chain continue, and (being terminal) it is never retried.
        //
        // This mirrors Android exactly, where BaseKmpWorker returns `Result.success()` for
        // the same condition while recording ExecutionStatus.SKIPPED. The emitted
        // TaskCompletionEvent carries success=false on both platforms so observers can still
        // see that the work did not actually happen.
        val deadlineMs = task.deadlineMs
        if (deadlineMs != null) {
            val nowMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
            if (nowMs > deadlineMs) {
                Logger.w(
                    LogTags.CHAIN,
                    "⏰ Task ${task.workerClassName} DEADLINE_EXCEEDED — deadline was " +
                        "${NSDate.dateWithTimeIntervalSince1970(deadlineMs / 1000.0)}, " +
                        "now=${NSDate.dateWithTimeIntervalSince1970(nowMs / 1000.0)}. " +
                        "Skipping task to prevent stale-data side-effects; chain continues."
                )
                TaskEventBus.emit(
                    TaskCompletionEvent(
                        taskName = task.workerClassName,
                        success = false,
                        message = "Deadline exceeded — task skipped"
                    )
                )
                return WorkerResult.Success(
                    message = "Deadline exceeded — task skipped (deadlineMs=$deadlineMs, nowMs=$nowMs)",
                    data = null  // nothing to forward to the next step's InputMerger
                )
            }
        }

        val worker = workerFactory.createWorker(task.workerClassName)
        if (worker == null) {
            Logger.e(LogTags.CHAIN, "❌ Could not create worker for ${task.workerClassName}")
            return WorkerResult.Failure("Worker not found: ${task.workerClassName}")
        }

        // Battery guard: defer task when battery is critically low and not charging.
        // Protects device battery from drain during background execution.
        //
        // **Opt-in via host app**: we read `device.batteryMonitoringEnabled` but do NOT
        // toggle it. The pre-fix toggle path had two latent issues:
        //   1. Race with the host's UI thread — `monitoringEnabled = true; read; = false`
        //      is not atomic. If the host enabled monitoring between our `read` and our
        //      `= false`, we'd disable the host's monitoring → broken battery widget.
        //   2. `UIDevice` mutable properties should be accessed from the main thread per
        //      Apple's threading contract. Calling from a BGTask coroutine is undefined.
        //
        // If the host wants the battery guard, it must enable monitoring once at app
        // launch:
        //     UIDevice.current.isBatteryMonitoringEnabled = true
        // If monitoring is disabled (default), `batteryLevel` returns -1 and `batteryState`
        // returns Unknown — we treat that as "battery info unavailable" and skip the guard
        // (the worker runs). This is safer than wrongly deferring legitimate work because
        // we couldn't read the battery state.
        val minBattery = KmpWorkManagerRuntime.minBatteryLevelPercent
        if (minBattery > 0) {
            val device = UIDevice.currentDevice()
            if (!device.batteryMonitoringEnabled) {
                Logger.v(
                    LogTags.CHAIN,
                    "Battery guard skipped — host has not enabled UIDevice.batteryMonitoringEnabled. " +
                        "Enable it once at app launch to opt in to the guard."
                )
            } else {
                val batteryFloat = device.batteryLevel
                val batteryState = device.batteryState
                val isCharging = batteryState != UIDeviceBatteryState.UIDeviceBatteryStateUnplugged &&
                    batteryState != UIDeviceBatteryState.UIDeviceBatteryStateUnknown
                val batteryPct = if (batteryFloat >= 0f) (batteryFloat * 100).toInt() else -1
                if (batteryPct in 0 until minBattery && !isCharging) {
                    Logger.w(
                        LogTags.CHAIN,
                        "🔋 Task ${task.workerClassName} deferred — battery at ${batteryPct}% " +
                            "(min: ${minBattery}%, not charging)"
                    )
                    return WorkerResult.Failure(
                        message = "Battery too low (${batteryPct}% < ${minBattery}%)",
                        shouldRetry = true
                    )
                }
            }
        }

        // Wall-clock: persisted in telemetry events (startedAtMs).
        val startTime = (NSDate().timeIntervalSince1970 * 1000).toLong()
        // Monotonic: used for ALL `duration = ... - startTime` math in this scope,
        // including the BUG 11 inner-vs-outer TCE disambiguation. NTP sync mid-task
        // would otherwise corrupt `duration` and either re-introduce the spurious-
        // task-timeout telemetry bug or invert the disambiguation.
        val startMonotonic = TimeSource.Monotonic.markNow()

        KmpWorkManagerRuntime.notifyTaskStarted(
            TelemetryHook.TaskStartedEvent(
                taskName = task.workerClassName,
                chainId = chainId,
                stepIndex = stepIndex,
                platform = "ios",
                startedAtMs = startTime
            )
        )

        try {
            return try {
                val taskOutcome = withTimeoutOrNull(taskTimeout) {
                    val currentJob = currentCoroutineContext()[Job]
                    val env = WorkerEnvironment(
                        progressListener = object : ProgressListener {
                            override fun onProgressUpdate(progress: WorkerProgress) {
                                coroutineScope.launch {
                                    TaskProgressBus.emit(
                                        TaskProgressEvent(
                                            taskId = chainId ?: task.workerClassName,
                                            taskName = task.workerClassName,
                                            progress = progress
                                        )
                                    )
                                }
                            }
                        },
                        isCancelled = { currentJob?.isCancelled == true || isShuttingDown.value != 0 }
                    )

                    val result = worker.doWork(task.inputJson, env)
                    val duration = startMonotonic.elapsedNow().inWholeMilliseconds
                    val percentage = (duration * 100 / taskTimeout).toInt()

                    if (duration > taskTimeout * 0.8) {
                        Logger.w(LogTags.CHAIN, "⚠️ Task ${task.workerClassName} used ${duration}ms / ${taskTimeout}ms (${percentage}%) - approaching timeout!")
                    }

                    when (result) {
                        is WorkerResult.Success -> {
                            val message = result.message ?: "Task succeeded in ${duration}ms"
                            Logger.d(LogTags.CHAIN, "✅ Task ${task.workerClassName} - $message (${percentage}%)")
                            
                            val completionEvent = TaskCompletionEvent(
                                taskName = task.workerClassName,
                                success = true,
                                message = message,
                                outputData = result.data
                            )
                            
                            // Durable emission
                            TaskEventManager.emit(completionEvent)
                            
                            KmpWorkManagerRuntime.notifyTaskCompleted(
                                TelemetryHook.TaskCompletedEvent(
                                    taskName = task.workerClassName,
                                    chainId = chainId,
                                    stepIndex = stepIndex,
                                    platform = "ios",
                                    success = true,
                                    durationMs = duration
                                )
                            )
                            result
                        }
                        is WorkerResult.Failure -> {
                            Logger.w(LogTags.CHAIN, "❌ Task ${task.workerClassName} failed: ${result.message} (${duration}ms)")

                            val completionEvent = TaskCompletionEvent(
                                taskName = task.workerClassName,
                                success = false,
                                message = result.message,
                                outputData = null
                            )

                            // Durable emission
                            TaskEventManager.emit(completionEvent)

                            KmpWorkManagerRuntime.notifyTaskCompleted(
                                TelemetryHook.TaskCompletedEvent(
                                    taskName = task.workerClassName,
                                    chainId = chainId,
                                    stepIndex = stepIndex,
                                    platform = "ios",
                                    success = false,
                                    durationMs = duration,
                                    errorMessage = result.message
                                )
                            )
                            KmpWorkManagerRuntime.notifyTaskFailed(
                                TelemetryHook.TaskFailedEvent(
                                    taskName = task.workerClassName,
                                    chainId = chainId,
                                    stepIndex = stepIndex,
                                    platform = "ios",
                                    error = result.message ?: "Unknown failure",
                                    durationMs = duration,
                                    retryCount = retryCount
                                )
                            )
                            result
                        }
                        is WorkerResult.Retry -> {
                            // iOS chain retry is "step not marked complete; next BGTask wake re-runs it".
                            // delayMs / attemptCap are captured into telemetry but not yet honored at the
                            // executor level — tracked under P1.3 in ROADMAP.md.
                            Logger.i(
                                LogTags.CHAIN,
                                "🔁 Task ${task.workerClassName} requested retry: ${result.reason} " +
                                    "(delayMs=${result.delayMs}, attemptCap=${result.attemptCap}, attempt=$retryCount, ${duration}ms)"
                            )
                            val msg = "retry requested: ${result.reason}"
                            TaskEventManager.emit(
                                TaskCompletionEvent(
                                    taskName = task.workerClassName,
                                    success = false,
                                    message = msg,
                                    outputData = null
                                )
                            )
                            KmpWorkManagerRuntime.notifyTaskFailed(
                                TelemetryHook.TaskFailedEvent(
                                    taskName = task.workerClassName,
                                    chainId = chainId,
                                    stepIndex = stepIndex,
                                    platform = "ios",
                                    error = msg,
                                    durationMs = duration,
                                    retryCount = retryCount
                                )
                            )
                            result
                        }
                    }
                }

                if (taskOutcome == null) {
                    // GENUINE task-level timeout. `withTimeoutOrNull` returns `null` if and
                    // only if *its own* timer fired — same identity-check mechanism as the
                    // chain-level fix above, so no elapsed-time heuristic is needed to
                    // distinguish this from an outer (chain/batch) timeout.
                    val duration = startMonotonic.elapsedNow().inWholeMilliseconds
                    Logger.e(LogTags.CHAIN, "⏱️ Task ${task.workerClassName} timed out after ${duration}ms (limit: ${taskTimeout}ms)")
                    TaskEventBus.emit(
                        TaskCompletionEvent(
                            taskName = task.workerClassName,
                            success = false,
                            message = "⏱️ Timeout after ${duration}ms",
                            outputData = null
                        )
                    )
                    KmpWorkManagerRuntime.notifyTaskFailed(
                        TelemetryHook.TaskFailedEvent(
                            taskName = task.workerClassName,
                            chainId = chainId,
                            stepIndex = stepIndex,
                            platform = "ios",
                            error = "Timeout after ${duration}ms",
                            durationMs = duration,
                            retryCount = retryCount
                        )
                    )
                    WorkerResult.Failure("Timeout after ${duration}ms")
                } else {
                    taskOutcome
                }
            } catch (e: TimeoutCancellationException) {
                // Reaching here means `withTimeoutOrNull(taskTimeout)` above did NOT absorb
                // this exception as its own timeout (that case returns `taskOutcome == null`
                // and is handled above without an exception at all) — so this can only be an
                // OUTER timeout (executeChain's withTimeout(chainTimeout) or
                // executeChainsInBatch's withTimeout(conservativeTimeout)) propagating
                // through. Previously this was inferred from an elapsed-time heuristic that a
                // CPU-starvation window could defeat; the identity check kotlinx.coroutines
                // performs internally makes that heuristic unnecessary.
                val duration = startMonotonic.elapsedNow().inWholeMilliseconds
                Logger.w(
                    LogTags.CHAIN,
                    "Task ${task.workerClassName} interrupted by an OUTER timeout after " +
                        "${duration}ms (chain/batch level) — rethrowing so the outer scope " +
                        "observes its own cancellation."
                )
                throw e
            } catch (e: CancellationException) {
                // Must re-throw — swallowing breaks coroutine cancellation protocol.
                throw e
            } catch (e: Exception) {
                val duration = startMonotonic.elapsedNow().inWholeMilliseconds
                Logger.e(LogTags.CHAIN, "💥 Task ${task.workerClassName} threw exception after ${duration}ms", e)
                TaskEventBus.emit(
                    TaskCompletionEvent(
                        taskName = task.workerClassName,
                        success = false,
                        message = "💥 Exception: ${e.message}",
                        outputData = null
                    )
                )
                KmpWorkManagerRuntime.notifyTaskFailed(
                    TelemetryHook.TaskFailedEvent(
                        taskName = task.workerClassName,
                        chainId = chainId,
                        stepIndex = stepIndex,
                        platform = "ios",
                        error = e.message ?: "Unknown exception",
                        durationMs = duration,
                        retryCount = retryCount
                    )
                )
                WorkerResult.Failure("Exception: ${e.message}")
            }
        } finally {
            // Guarantee resource cleanup regardless of outcome (success, failure, timeout, cancel).
            // NonCancellable ensures this runs even during coroutine cancellation.
            withContext(NonCancellable) {
                try {
                    worker.close()
                } catch (e: Exception) {
                    Logger.w(LogTags.CHAIN, "Worker.close() threw for ${task.workerClassName}: ${e.message}")
                }
                // Release the per-task throttle entry so the map doesn't grow unbounded.
                // MUST match the taskId used when emitting (see the ProgressListener above:
                // taskId = chainId ?: task.workerClassName) — clearing "task.workerClassName"
                // unconditionally never matched the chainId-keyed entry that's actually created
                // for every chain execution (the common case here, since this is
                // ChainExecutor), so lastEmittedAt grew by one entry per chain execution for
                // the lifetime of the process.
                TaskProgressBus.clearThrottle(chainId ?: task.workerClassName)
            }
        }
    }

    /**
     * Emit chain failure event to UI
     */
    private fun emitChainFailureEvent(chainId: String) {
        // This prevents unbounded scope creation and ensures proper lifecycle management
        coroutineScope.launch {
            TaskEventBus.emit(
                TaskCompletionEvent(
                    taskName = "Chain-$chainId",
                    success = false,
                    message = "❌ Chain execution failed"
                )
            )
        }
    }

    /**
     * Emit execution metrics event for monitoring
     */
    private fun emitMetricsEvent(metrics: ExecutionMetrics) {
        coroutineScope.launch {
            TaskEventBus.emit(
                TaskCompletionEvent(
                    taskName = "BatchExecution-${metrics.taskType}",
                    success = !metrics.wasKilledBySystem,
                    message = """
                        Completed: ${metrics.chainsSucceeded}/${metrics.chainsAttempted}
                        Duration: ${metrics.duration}ms (${metrics.timeUsagePercentage}%)
                        Remaining: ${metrics.queueSizeRemaining}
                    """.trimIndent()
                )
            )
        }

        // Analytics/Telemetry Integration Point
        // Apps can add custom analytics tracking here by:
        // 1. Listening to TaskEventBus events
        // 2. Extending ChainExecutor and overriding this method
        // 3. Using ExecutionMetrics data for reporting:
        //    - metrics.taskType, metrics.duration
        //    - metrics.chainsSucceeded, metrics.chainsFailed
        //    - metrics.timeUsagePercentage, metrics.wasKilledBySystem
        //
        // Example with custom analytics:
        // Analytics.track("bgwork_batch_complete", mapOf(
        //     "task_type" to metrics.taskType.name,
        //     "chains_succeeded" to metrics.chainsSucceeded,
        //     "chains_failed" to metrics.chainsFailed,
        //     "duration_ms" to metrics.duration,
        //     "time_usage_pct" to metrics.timeUsagePercentage
        // ))
    }

    /**
     * Schedule next BGTask for continuation
     *
     * Now calls the onContinuationNeeded callback if provided.
     *
     * **Usage from Swift:**
     * ```swift
     * let executor = ChainExecutor(
     *     workerFactory: factory,
     *     taskType: .processing,
     *     onContinuationNeeded: {
     *         let request = BGProcessingTaskRequest(identifier: "chain_executor")
     *         request.earliestBeginDate = Date(timeIntervalSinceNow: 1)
     *         try? BGTaskScheduler.shared.submit(request)
     *     }
     * )
     * ```
     */
    private fun scheduleNextBGTask() {
        val deferMs = nextBgTaskDeferMs
        Logger.i(
            LogTags.CHAIN,
            "📅 Continuation needed: Queue has remaining chains" +
                if (deferMs > 0) " (deferred ${deferMs}ms by WorkerResult.Retry.delayMs)" else ""
        )

        val callback = weakContinuationCallback?.get()
        if (callback != null) {
            // Expose `nextBgTaskDeferMs` to the Swift caller via the public property so
            // they can read it in their onContinuationNeeded callback and use it to set
            // `BGProcessingTaskRequest.earliestBeginDate = Date(timeIntervalSinceNow: delay/1000)`.
            // We do not change the callback signature to remain source-compatible with v2.4 hosts.
            Logger.d(
                LogTags.CHAIN,
                "Invoking continuation callback to schedule next BGTask. " +
                    "Read ChainExecutor.requestedNextBgTaskDelayMs to honor Retry.delayMs hints."
            )
            callback.invoke()
        } else if (!hasContinuationCallback) {
            // No callback was ever provided — developer opted out of continuation scheduling.
            Logger.w(LogTags.CHAIN, "No continuation callback provided — remaining chains will not be scheduled. Pass onContinuationNeeded to ChainExecutor to enable automatic BGTask continuation.")
        } else {
            // Callback was provided but the Swift object that owns it has been deallocated.
            // The WeakReference resolved to null, which means the closure's capture context is gone.
            // Remaining chains are stuck in the queue and will NOT execute until the next app launch
            // or the next BGTask slot — this is a data-availability regression.
            //
            // Root cause: Swift caller used a strong capture in the closure (e.g., `self.scheduleNextBGTask()`)
            // and the owning object was released before all chains in the queue were processed.
            //
            // Fix: ensure the Swift object that owns `onContinuationNeeded` outlives this executor,
            // or use a static/global scheduler reference inside the closure.
            Logger.e(LogTags.CHAIN, "ERROR: continuation callback's Swift owner was deallocated — " +
                "chains remain in queue with no way to schedule the next BGTask. " +
                "Use [weak self] inside onContinuationNeeded and ensure the owning object stays alive " +
                "for the duration of the BGTask session.")
        }

        // Emit event to notify that continuation is needed
        coroutineScope.launch {
            TaskEventBus.emit(
                TaskCompletionEvent(
                    taskName = "ContinuationNeeded",
                    success = true,
                    message = "Queue has remaining chains - schedule next BGTask"
                )
            )
        }
    }

    /**
     * Safely closes the ChainExecutor, ensuring all pending tasks are cancelled
     * and buffered progress is flushed to disk before the scope is destroyed.
     *
     * This is a suspending function to guarantee that iOS background tasks
     * await proper I/O completion instead of prematurely terminating.
     */
    suspend fun close() {
        closeMutex.withLock {
            if (!closedFlag.compareAndSet(0, 1)) {
                Logger.d(LogTags.CHAIN, "ChainExecutor already closed")
                return
            }

            Logger.d(LogTags.CHAIN, "Closing ChainExecutor")

            // cancelAndJoin() cancels all running coroutines AND waits for them to finish
            // their finally blocks before flushing or closing fileStorage.
            job.cancelAndJoin()

            try {
                // Flush buffered progress before closing
                fileStorage.flushNow()
                Logger.d(LogTags.CHAIN, "Progress buffer flushed during close")
            } finally {
                if (ownsStorage) fileStorage.close()
            }

            Logger.i(LogTags.CHAIN, "ChainExecutor closed successfully")
        }
    }

    /**
     * Check if executor is closed, throw if it is
     */
    private fun checkNotClosed() {
        if (closedFlag.value != 0) {
            throw IllegalStateException("ChainExecutor is closed and cannot be used")
        }
    }

    /**
     * Cleanup coroutine scope (call when executor is no longer needed)
     *
     * @deprecated Use close() instead
     */
    @Deprecated(
        message = "Use close() instead",
        replaceWith = ReplaceWith("close()"),
        level = DeprecationLevel.WARNING
    )
    suspend fun cleanup() {
        close()
    }
}
