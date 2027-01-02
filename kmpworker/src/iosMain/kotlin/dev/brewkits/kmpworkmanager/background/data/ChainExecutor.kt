@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.BGTaskType
import dev.brewkits.kmpworkmanager.background.domain.ChainInputMerger
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventBus
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressBus
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressEvent
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.ProgressListener
import dev.brewkits.kmpworkmanager.background.domain.WorkerProgress
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import platform.UIKit.UIDevice
import platform.UIKit.UIDeviceBatteryState
import platform.Foundation.NSProcessInfo
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlinx.serialization.SerializationException
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.cinterop.*
import platform.Foundation.*
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

/**
 * Executes task chains on the iOS platform with batch processing support.
 *
 * Features:
 * - Batch processing: Execute multiple chains in one BGTask invocation
 * - File-based storage for improved performance and thread safety
 * - Timeout protection per task (APP_REFRESH: 20s, PROCESSING: 120s)
 * - Comprehensive error handling and logging
 * - Task completion event emission
 * - Memory-safe coroutine scope management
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

    /** Milliseconds until a chain in the queue can run, set at the end of a batch. */
    private var nextBgTaskDeferMs: Long = 0

    /**
     * Read by the Swift `onContinuationNeeded` callback. How long all remaining chains have to wait,
     * because of `WorkerResult.Retry.delayMs`, a backoff, or a constraint that is not met.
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
     * Returns 0 if a chain can run right away. Always non-negative.
     */
    val requestedNextBgTaskDelayMs: Long
        get() = nextBgTaskDeferMs

    // Released by close(). Not a weak reference: nothing else holds on to a lambda, so it would soon be gone.
    private val continuationCallback = AtomicReference(onContinuationNeeded)

    // Everything this executor runs is a child of this job, so that shutting down stops it.
    private val job = SupervisorJob()
    private val coroutineScope = CoroutineScope(Dispatchers.Default + job)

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
         * 20 seconds, the limit of a task with [BGTaskType.APP_REFRESH]. Not used by the executor itself:
         * with [BGTaskType.PROCESSING], the default, a task has 120 seconds.
         */
        const val TASK_TIMEOUT_MS = 20_000L

        /**
         * Not used by the executor itself. A run has 300 seconds with [BGTaskType.PROCESSING], the default,
         * and 25 seconds with [BGTaskType.APP_REFRESH].
         */
        const val CHAIN_TIMEOUT_MS = 50_000L

        /**
         * Time allowed for saving progress after shutdown signal
         */
        const val SHUTDOWN_GRACE_PERIOD_MS = 5_000L

        @Deprecated("Not used any more. A chain that is still running is stopped, however long it has run.")
        const val STALE_LOCK_TIMEOUT_MS = 3 * 60 * 1_000L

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

        Logger.i(LogTags.CHAIN, "Graceful shutdown complete")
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
        return stoppable { runBatch(maxChains, totalTimeoutMs, deadlineEpochMs) } ?: stoppedBatch()
    }

    /** iOS ended the batch. What it had not finished is back in the queue. */
    private suspend fun stoppedBatch(): Int {
        if (fileStorage.getQueueSize() > 0) scheduleNextBGTask()
        return completedInBatch.getAndSet(0)
    }

    private val completedInBatch = AtomicInt(0)

    /**
     * Runs [block] so that both the caller and a shutdown can cancel it. Returns `null` after a shutdown,
     * which is not the caller's cancellation: a BGTask handler still has to call `setTaskCompleted`.
     */
    private suspend fun <T : Any> stoppable(block: suspend CoroutineScope.() -> T): T? {
        val run = CoroutineScope(currentCoroutineContext() + job).async(block = block)
        return try {
            run.await()
        } catch (e: CancellationException) {
            run.cancel(e)
            withContext(NonCancellable) { run.join() }
            currentCoroutineContext().ensureActive()
            null
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod") // One loop, and the log lines around it.
    private suspend fun runBatch(maxChains: Int, totalTimeoutMs: Long, deadlineEpochMs: Long?): Int {
        // Check shutdown flag — if set, skip execution (called from expirationHandler or stale state).
        // Callers starting a new BGTask should call resetShutdownState() first to clear stale state
        // from the previous task's expiration.
        if (isShuttingDown.value != 0) {
            Logger.w(LogTags.CHAIN, "Batch execution skipped - shutdown in progress")
            return 0
        }

        nextBgTaskDeferMs = 0
        completedInBatch.value = 0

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

        fileStorage.restoreInterruptedChains()

        // Sort queue by priority before processing — CRITICAL/HIGH chains execute first.
        // Safe to call here because batch execution is single-threaded per BGTask.
        fileStorage.sortQueueByPriority()

        var chainsAttempted = 0
        var chainsSucceeded = 0
        var chainsFailed = 0

        // A chain that goes back to the queue during this batch comes after these, and has to wait for the
        // next one: otherwise a failing chain would use up its attempts within milliseconds.
        val waiting = fileStorage.getQueueSize()

        try {
            withTimeout(conservativeTimeout) {
                for (iteration in 0 until waiting) {
                    if (chainsAttempted >= maxChains) break
                    // Check shutdown flag — AtomicInt read is always immediate, no suspension needed.
                    if (isShuttingDown.value != 0) {
                        Logger.w(LogTags.CHAIN, "Stopping batch execution - shutdown requested")
                        break
                    }

                    val elapsedTime = startMonotonic.elapsedNow().inWholeMilliseconds
                    val remainingTime = conservativeTimeout - elapsedTime

                    // The first chain runs in any case: a short window would otherwise never run any.
                    if (chainsAttempted > 0 && remainingTime < minTimePerChain) {
                        Logger.w(LogTags.CHAIN, "⏱️ Time-slicing: Insufficient time remaining (${remainingTime}ms < ${minTimePerChain}ms), stopping early to preserve iOS credit score")
                        break
                    }

                    // Execute next chain
                    val result = runNextChain()

                    when (result) {
                        NextChainResult.SUCCESS -> {
                            chainsAttempted++
                            chainsSucceeded++
                            completedInBatch.value = chainsSucceeded

                            // Check if more chains in queue
                            if (fileStorage.getQueueSize() == 0) {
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
                            Logger.d(LogTags.CHAIN, "Chain skipped, continuing to next")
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
        val queueSizeRemaining = fileStorage.getQueueSize()

        val metrics = ExecutionMetrics(
            taskType = taskType,
            startTime = startTime,
            endTime = endTime,
            duration = duration,
            chainsAttempted = chainsAttempted,
            chainsSucceeded = chainsSucceeded,
            chainsFailed = chainsFailed,
            wasKilledBySystem = false, // Then this line is not reached.
            timeUsagePercentage = timeUsagePercentage,
            queueSizeRemaining = queueSizeRemaining
        )

        // Emit metrics event
        emitMetricsEvent(metrics)

        if (queueSizeRemaining > 0) {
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

        return stoppable { runNextChain() } ?: NextChainResult.SKIPPED
    }

    /** Takes the next chain, runs it, and puts it back if it is not finished. */
    private suspend fun runNextChain(): NextChainResult {
        val chainId = fileStorage.takeChain() ?: return NextChainResult.QUEUE_EMPTY
        // In a job of its own, so that replacing or cancelling this chain does not stop the others.
        // Undispatched: it starts, and so puts the chain back, even if this job is cancelled already.
        return supervisorScope {
            val run = async(start = CoroutineStart.UNDISPATCHED) { runAndSettle(chainId) }
            run.join()
            if (run.isCancelled) NextChainResult.SKIPPED else run.await()
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever it is, the chain must not be lost and the batch goes on.
    private suspend fun runAndSettle(chainId: String): NextChainResult {
        val self = currentCoroutineContext().job
        var result: ChainRun.Result? = null
        try {
            ChainJobRegistry.register(chainId, self)
            result = ChainRun(chainId, fileStorage, chainTimeout) { task, step, retryCount ->
                executeTask(task, chainId, step, retryCount)
            }.run()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(LogTags.CHAIN, "Unexpected error in chain $chainId", e)
            result = ChainRun.Result(NextChainResult.FAILURE, runAgain = true)
        } finally {
            withContext(NonCancellable) {
                val isTakenOver = ChainJobRegistry.unregister(chainId, self)
                settle(chainId, runAgain = !isTakenOver && result?.runAgain != false)
            }
        }
        if (result?.next == NextChainResult.FAILURE) emitChainFailureEvent(chainId)
        return result?.next ?: NextChainResult.SKIPPED
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun settle(chainId: String, runAgain: Boolean) {
        try {
            if (runAgain && fileStorage.chainExists(chainId)) {
                fileStorage.putBackChain(chainId)
                Logger.i(LogTags.CHAIN, "Chain $chainId is back in the queue")
            } else {
                fileStorage.finishChain(chainId)
            }
        } catch (e: Exception) {
            // The record that it was running stays, so the next launch puts it back.
            Logger.e(LogTags.CHAIN, "Cannot put chain $chainId back into the queue", e)
        }
    }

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
    ): TaskAttempt {
        Logger.d(LogTags.CHAIN, "▶️ Starting task: ${task.workerClassName} (timeout: ${taskTimeout}ms)")

        val unmet = task.constraints?.let { StandaloneConstraintGuard.violationReason(it, networkStateProvider) }
        if (unmet != null) return TaskAttempt.Deferred("${task.workerClassName}: $unmet")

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
                TaskEventManager.emit(
                    TaskCompletionEvent(
                        taskName = task.workerClassName,
                        success = false,
                        message = "Deadline exceeded — task skipped"
                    )
                )
                return TaskAttempt.Ran(
                    WorkerResult.Success("Deadline exceeded — task skipped (deadlineMs=$deadlineMs, nowMs=$nowMs)")
                )
            }
        }

        lowBattery()?.let { return TaskAttempt.Deferred("${task.workerClassName}: $it") }
        return TaskAttempt.Ran(runWorker(task, chainId, stepIndex, retryCount))
    }

    private fun lowBattery(): String? {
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
                    return "Battery too low (${batteryPct}% < ${minBattery}%)"
                }
            }
        }
        return null
    }

    /**
     * Creates the worker, runs it, and reports the result.
     *
     * A timeout or an exception leaves open whether the task did its work. It is tried again, unless the
     * task says that it must not happen twice.
     */
    @Suppress("TooGenericExceptionCaught", "ReturnCount") // The worker and the factory are the app's code.
    private suspend fun runWorker(task: TaskRequest, chainId: String?, stepIndex: Int?, retryCount: Int): WorkerResult {
        val worker = try {
            workerFactory.createWorker(task.workerClassName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            Logger.e(LogTags.CHAIN, "Worker not registered: ${task.workerClassName}", e)
            null // The documented way for a factory to say that it does not know the class.
        } catch (e: Exception) {
            Logger.e(LogTags.CHAIN, "The factory failed to create ${task.workerClassName}", e)
            return WorkerResult.Failure("Cannot create ${task.workerClassName}: ${e.message}", shouldRetry = true)
                .also { report(task, it, chainId, stepIndex, retryCount, durationMs = 0) }
        }
        if (worker == null) {
            Logger.e(LogTags.CHAIN, "❌ Could not create worker for ${task.workerClassName}")
            return WorkerResult.Failure("Worker not found: ${task.workerClassName}")
                .also { report(task, it, chainId, stepIndex, retryCount, durationMs = 0) }
        }

        // Durations are measured with a monotonic clock, because the wall clock may be set meanwhile.
        val started = TimeSource.Monotonic.markNow()
        KmpWorkManagerRuntime.notifyTaskStarted(
            TelemetryHook.TaskStartedEvent(
                taskName = task.workerClassName,
                chainId = chainId,
                stepIndex = stepIndex,
                platform = "ios",
                startedAtMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
            )
        )
        val result = try {
            withTimeoutOrNull(taskTimeout) { worker.doWork(task.inputJson, environment(task, chainId)) }
                ?: WorkerResult.Failure("Timeout after ${taskTimeout}ms", shouldRetry = task.isIdempotent)
        } catch (e: CancellationException) {
            // This task is being stopped, unless the exception is the worker's own, from a withTimeout
            // or a job of its own. Then it is an exception like any other.
            currentCoroutineContext().ensureActive()
            exceptionResult(task, e)
        } catch (e: Throwable) { // Also TODO() and failed assertions, which are Errors.
            exceptionResult(task, e)
        } finally {
            withContext(NonCancellable) {
                try {
                    worker.close()
                } catch (e: Exception) {
                    Logger.w(LogTags.CHAIN, "Worker.close() threw for ${task.workerClassName}: ${e.message}")
                }
                // The key that environment() emits under. Otherwise the map grows with every chain.
                TaskProgressBus.clearThrottle(chainId ?: task.workerClassName)
            }
        }
        // The task is done, so its event must get out even if the chain is stopped right now.
        withContext(NonCancellable) {
            report(task, result, chainId, stepIndex, retryCount, started.elapsedNow().inWholeMilliseconds)
        }
        return result
    }

    private fun exceptionResult(task: TaskRequest, e: Throwable): WorkerResult {
        Logger.e(LogTags.CHAIN, "Task ${task.workerClassName} threw an exception", e)
        // As on Android: data that does not fit the worker will not fit it next time either.
        return WorkerResult.Failure(
            "Exception: ${e.message}",
            shouldRetry = e !is SerializationException && task.isIdempotent
        )
    }

    private suspend fun environment(task: TaskRequest, chainId: String?): WorkerEnvironment {
        val job = currentCoroutineContext()[Job]
        return WorkerEnvironment(
            progressListener = object : ProgressListener {
                override fun onProgressUpdate(progress: WorkerProgress) {
                    coroutineScope.launch {
                        TaskProgressBus.emit(
                            TaskProgressEvent(chainId ?: task.workerClassName, task.workerClassName, progress)
                        )
                    }
                }
            },
            isCancelled = { job?.isCancelled == true || isShuttingDown.value != 0 }
        )
    }

    /** The event for the app, saved until it has seen it, and the telemetry. */
    @Suppress("LongParameterList") // What the events say about the task.
    private suspend fun report(
        task: TaskRequest,
        result: WorkerResult,
        chainId: String?,
        stepIndex: Int?,
        retryCount: Int,
        durationMs: Long
    ) {
        val success = result as? WorkerResult.Success
        val message = when (result) {
            is WorkerResult.Success -> result.message ?: "Task succeeded in ${durationMs}ms"
            is WorkerResult.Failure -> result.message
            is WorkerResult.Retry -> "retry requested: ${result.reason}"
        }
        Logger.i(LogTags.CHAIN, "Task ${task.workerClassName}: $message (${durationMs}ms of ${taskTimeout}ms)")
        TaskEventManager.emit(TaskCompletionEvent(task.workerClassName, success != null, message, success?.data))
        if (result !is WorkerResult.Retry) {
            KmpWorkManagerRuntime.notifyTaskCompleted(
                TelemetryHook.TaskCompletedEvent(
                    taskName = task.workerClassName,
                    chainId = chainId,
                    stepIndex = stepIndex,
                    platform = "ios",
                    success = success != null,
                    durationMs = durationMs,
                    errorMessage = message.takeIf { success == null }
                )
            )
        }
        if (success == null) {
            KmpWorkManagerRuntime.notifyTaskFailed(
                TelemetryHook.TaskFailedEvent(
                    taskName = task.workerClassName,
                    chainId = chainId,
                    stepIndex = stepIndex,
                    platform = "ios",
                    error = message,
                    durationMs = durationMs,
                    retryCount = retryCount
                )
            )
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
    private suspend fun scheduleNextBGTask() {
        val deferMs = fileStorage.getNextChainWake()?.delayMs ?: 0L
        nextBgTaskDeferMs = deferMs
        Logger.i(
            LogTags.CHAIN,
            "📅 Continuation needed: Queue has remaining chains" +
                if (deferMs > 0) " (in ${deferMs}ms)" else ""
        )

        // A host reads requestedNextBgTaskDelayMs in the callback to set earliestBeginDate.
        val callback = continuationCallback.value
        if (callback != null) {
            callback.invoke()
        } else {
            Logger.w(LogTags.CHAIN, "No continuation callback, so the remaining chains wait for the next BGTask")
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
            continuationCallback.value = null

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
