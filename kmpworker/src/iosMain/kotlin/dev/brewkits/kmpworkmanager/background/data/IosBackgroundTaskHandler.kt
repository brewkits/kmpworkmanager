@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
    kotlin.experimental.ExperimentalObjCName::class
)

package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.background.data.storage.ChainWake
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.attemptCapFor
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.BackgroundTasks.BGProcessingTaskRequest
import platform.BackgroundTasks.BGTask
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.*

/**
 * iOS background task execution handler — the Kotlin-native API that replaces Swift boilerplate.
 *
 * Previously, every host app had to copy ~150 lines of Swift helper methods
 * (`handleSingleTask`, `handleChainExecutorTask`) from the demo app. This object provides
 * those same lifecycle functions as a first-class library API, reading metadata directly from
 * the library's file-based storage instead of the legacy UserDefaults format.
 *
 * ## Usage from Swift
 *
 * ### Single tasks (BGAppRefreshTask / BGProcessingTask)
 * ```swift
 * BGTaskScheduler.shared.register(forTaskWithIdentifier: "my-sync-task", using: nil) { task in
 *     IosBackgroundTaskHandler.shared.handleSingleTask(
 *         task: task,
 *         scheduler: koinIos.getScheduler(),
 *         executor: myTaskExecutor  // SingleTaskExecutor instance
 *     )
 * }
 * ```
 *
 * ### Chain executor (BGProcessingTask — must use identifier "kmp_chain_executor_task")
 * ```swift
 * BGTaskScheduler.shared.register(forTaskWithIdentifier: "kmp_chain_executor_task", using: nil) { task in
 *     IosBackgroundTaskHandler.shared.handleChainExecutorTask(
 *         task: task,
 *         chainExecutor: myChainExecutor  // ChainExecutor instance
 *     )
 * }
 * ```
 *
 * ### Typical setup (no DI framework required)
 * ```kotlin
 * // iosMain — initialize once, then expose what Swift needs
 * fun initKmpWorkManager() {
 *     KmpWorkManager.initialize(workerFactory = MyWorkerFactory())
 * }
 *
 * fun kmpScheduler() = KmpWorkManager.getInstance().backgroundTaskScheduler
 * fun kmpExecutor() = KmpWorkManager.getInstance().singleTaskExecutor
 * fun kmpChainExecutor() = KmpWorkManager.getInstance().chainExecutor
 * ```
 * ```swift
 * // Swift — wire BGTaskScheduler registrations to the handler
 * BGTaskScheduler.shared.register(forTaskWithIdentifier: "my-sync-task", using: nil) { task in
 *     IosBackgroundTaskHandler.shared.handleSingleTask(
 *         task: task,
 *         scheduler: SetupKt.kmpScheduler(),
 *         executor: SetupKt.kmpExecutor()
 *     )
 * }
 * ```
 *
 * Using Koin or Hilt? Nothing changes structurally — bind
 * `KmpWorkManager.getInstance().…` inside your own module. See
 * `docs/MIGRATION_V3.3.0.md`.
 *
 * ## What this handles for you
 * - BGTask `expirationHandler` setup
 * - Worker metadata lookup from file storage (workerClassName, inputJson, isPeriodic, etc.)
 * - Worker execution with timeout protection via [SingleTaskExecutor]
 * - Auto-rescheduling of periodic tasks after successful execution
 * - `task.setTaskCompleted(success:)` call for both success and failure paths
 * - Chain queue re-scheduling when more chains remain after a batch
 *
 * @see SingleTaskExecutor
 * @see ChainExecutor
 */
@kotlin.native.ObjCName("IosBackgroundTaskHandler")
@Suppress("TooManyFunctions") // One entry point per kind of BGTask, and what they share.
object IosBackgroundTaskHandler {

    /**
     * Shared instance for Swift access.
     */
    val shared: IosBackgroundTaskHandler get() = this

    private var internalScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Overrides the coroutine scope used for background task execution.
     * Primarily used for testing with TestScope.
     */
    internal fun setScopeForTesting(scope: CoroutineScope) {
        internalScope = scope
    }

    private val scope: CoroutineScope get() = internalScope

    private val networkStateProvider: IosNetworkStateProvider = DefaultIosNetworkStateProvider()

    // ──────────────────────────────────────────────────────────────────────────
    // Public API
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Handles a single (non-chain) background task received from BGTaskScheduler.
     *
     * Resolves the registered worker from file storage, executes it via [executor],
     * re-schedules if the task is periodic, then calls `task.setTaskCompleted`.
     *
     * @param task The [BGTask] received in the BGTaskScheduler registration closure.
     * @param scheduler The [BackgroundTaskScheduler] (must be [NativeTaskScheduler] on iOS).
     *   Used to re-schedule periodic tasks after execution.
     * @param executor The [SingleTaskExecutor] that runs the worker inside a coroutine
     *   with timeout protection.
     */
    fun handleSingleTask(
        task: BGTask,
        scheduler: BackgroundTaskScheduler,
        executor: SingleTaskExecutor
    ) {
        val nativeScheduler = scheduler as? NativeTaskScheduler ?: run {
            Logger.e(
                LogTags.SCHEDULER,
                "handleSingleTask: scheduler must be NativeTaskScheduler on iOS. " +
                    "Received: ${scheduler::class.simpleName}"
            )
            task.setTaskCompletedWithSuccess(false)
            return
        }

        val taskId = task.identifier
        Logger.i(LogTags.SCHEDULER, "handleSingleTask: '$taskId'")

        val meta = resolveTaskMetadata(taskId, nativeScheduler.fileStorage) ?: run {
            Logger.e(LogTags.SCHEDULER, "No metadata found for task '$taskId' — cannot execute")
            task.setTaskCompletedWithSuccess(false)
            return
        }

        // Deadline check for windowed tasks
        val windowLatest = meta.rawMeta?.get("windowLatest")?.toDoubleOrNull()
        if (windowLatest != null) {
            val nowMs = NSDate().timeIntervalSince1970 * 1000.0
            if (nowMs > windowLatest) {
                val overdueSeconds = ((nowMs - windowLatest) / 1000.0).toInt()
                Logger.w(
                    LogTags.SCHEDULER,
                    "DEADLINE_MISSED — Windowed task '$taskId' ran ${overdueSeconds}s past its 'latest' deadline. " +
                        "Skipping worker execution to prevent stale work."
                )
                task.setTaskCompletedWithSuccess(false)
                return
            }
        }

        // Guard against calling setTaskCompletedWithSuccess twice.
        // iOS BGTask API has undefined behavior if setTaskCompleted is called more than once.
        // Two scenarios require this guard:
        //   1. Job throws an exception AND expiration fires simultaneously.
        //   2. The window between job completion and iOS acknowledging it — iOS could still
        //      fire the expiration handler concurrently on the main thread.
        val isCompleted = kotlin.concurrent.AtomicInt(0)
        fun completeTask(success: Boolean) {
            if (isCompleted.compareAndSet(expected = 0, newValue = 1)) {
                task.setTaskCompletedWithSuccess(success)
            }
        }

        // expirationHandler MUST be set before scope.launch to close the window where
        // iOS expires the task before the handler is assigned (handler would be null → job
        // would not be cancelled → task keeps running after expiration).
        // We capture `job` via a lateinit-style holder so the handler can cancel it.
        var job: kotlinx.coroutines.Job? = null

        task.expirationHandler = {
            Logger.w(LogTags.SCHEDULER, "Task '$taskId' expired — cancelling coroutine and marking failed")
            job?.cancel()
            completeTask(false)
        }

        job = scope.launch {
            try {
                // Constraint guard for standalone tasks with a static Info.plist identifier.
                // requiresNetwork/requiresCharging are already covered by the BGTaskRequest's
                // own OS-level flags for isHeavyTask requests (see NativeTaskScheduler's
                // createBackgroundTaskRequest); requiresUnmeteredNetwork and
                // REQUIRE_BATTERY_NOT_LOW have no OS-level equivalent, so they're re-checked
                // here — same guard `DynamicTaskDispatcher` uses for the dynamic-queue path.
                val violation = if (!meta.isPeriodic) {
                    StandaloneConstraintGuard.violationReason(meta.rawMeta, networkStateProvider)
                } else {
                    null // periodic: warn-only, mirrors DynamicTaskDispatcher's periodic handling
                }

                val result = if (violation != null) {
                    Logger.w(LogTags.SCHEDULER, "Task '$taskId' deferred — $violation")
                    WorkerResult.Failure(message = violation, shouldRetry = true)
                } else {
                    executor.executeTask(meta.workerClassName, meta.inputJson, taskId = taskId)
                }

                if (meta.isPeriodic) {
                    // Periodic tasks self-re-schedule unconditionally — retry semantics
                    // apply only to one-time tasks. The next period covers the retry.
                    reschedulePeriodicTask(
                        taskId = taskId,
                        workerClassName = meta.workerClassName,
                        inputJson = meta.inputJson,
                        rawMeta = meta.rawMeta,
                        scheduler = scheduler
                    )
                } else {
                    handleOneTimeTaskResult(
                        taskId = taskId,
                        meta = meta,
                        result = result,
                        scheduler = nativeScheduler,
                        isConstraintDeferral = violation != null
                    )
                }

                // BGTask completion contract: iOS expects setTaskCompleted regardless of
                // whether we re-enqueued for retry. The retry will fire as a NEW BGTask
                // invocation on a fresh `task` handle. Mark success/failure based on the
                // worker's result — `Retry` is treated as failure for THIS invocation so
                // iOS doesn't burn extra quota on the same handle.
                val success = result is WorkerResult.Success
                Logger.i(LogTags.SCHEDULER, "Task '$taskId' finished (result=${result::class.simpleName})")
                completeTask(success)
            } catch (e: kotlinx.coroutines.CancellationException) {
                Logger.w(LogTags.SCHEDULER, "Task '$taskId' cancelled due to expiration")
                // completeTask(false) already called by expirationHandler
                throw e
            } catch (e: Exception) {
                Logger.e(LogTags.SCHEDULER, "Task '$taskId' threw exception", e)
                completeTask(false)
            }
        }
    }

    // Metadata key used to count retry attempts across BGTask invocations for
    // dedicated-identifier tasks. Mirrors [DynamicTaskDispatcher.META_ATTEMPT_COUNT].
    internal const val META_ATTEMPT_COUNT = "kmpAttemptCount"

    // Hard ceiling when the worker did not specify [WorkerResult.Retry.attemptCap].
    // Mirrors WorkManager's default backoff retry budget and [DynamicTaskDispatcher.DEFAULT_ATTEMPT_CAP].
    internal const val DEFAULT_ATTEMPT_CAP = 5

    /**
     * Handles the [WorkerResult] for a one-time task that ran with its own
     * dedicated Info.plist BGTask identifier. Pre-fix, [handleSingleTask] only
     * checked `result is WorkerResult.Success` — `Retry` and
     * `Failure(shouldRetry = true)` were silently dropped, leaving iOS with no
     * pending BGTaskRequest for that identifier and the work effectively lost.
     *
     * Contract (mirrors [DynamicTaskDispatcher.handleOneTimeResult] and Android's
     * WorkManager defaults):
     *
     *  - `Success` → drop metadata, do not re-submit
     *  - `Failure(shouldRetry = false)` → drop metadata (terminal failure)
     *  - `Failure(shouldRetry = true)` → re-submit with incremented attempt counter
     *  - `Retry(attemptCap = N)` → re-submit, abandon after `N` total attempts
     *  - `Retry(attemptCap = null)` → re-submit, abandon after [DEFAULT_ATTEMPT_CAP]
     *
     * Re-submission uses `TaskTrigger.OneTime(delayMs)` with the worker's
     * [WorkerResult.Retry.delayMs] hint (or 0 if absent). [ExistingPolicy.REPLACE]
     * ensures we overwrite the just-completed schedule.
     */
    /**
     * `internal` (not `private`) so [V250HandleSingleTaskRetryTest] can exercise the
     * retry branches without constructing a real iOS `BGTask` object (which is
     * framework-private and cannot be instantiated from tests).
     */
    internal suspend fun handleOneTimeTaskResult(
        taskId: String,
        meta: TaskMeta,
        result: WorkerResult,
        scheduler: NativeTaskScheduler,
        isConstraintDeferral: Boolean = false
    ) {
        if (isConstraintDeferral) {
            // Deferred, not failed: an unmet constraint means the task never got a chance to
            // run at all, so it must NOT consume retry budget or be subject to the attempt
            // cap. Re-submit the OS-level BGTaskRequest (the one that just fired is spent —
            // there's no local queue to fall back to like DynamicTaskDispatcher has) while
            // preserving whatever attempt count already existed, unchanged.
            val rawMeta = meta.rawMeta ?: emptyMap()
            val reconstructedConstraints = reconstructConstraintsFromMetadata(rawMeta)
            val nowMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
            val recheckDelayMs = DynamicTaskDispatcher.constraintRecheckDelayMs(rawMeta, nowMs)
            try {
                scheduler.enqueue(
                    id = taskId,
                    // Not 0: iOS would wake us straight back into the same unmet constraint.
                    trigger = TaskTrigger.OneTime(recheckDelayMs),
                    workerClassName = meta.workerClassName,
                    constraints = reconstructedConstraints,
                    inputJson = meta.inputJson,
                    policy = ExistingPolicy.REPLACE
                )
                val freshMeta = scheduler.fileStorage.loadTaskMetadata(taskId, periodic = false)
                    ?: emptyMap()
                val mergedMeta = freshMeta.toMutableMap().apply {
                    rawMeta[META_ATTEMPT_COUNT]?.let { put(META_ATTEMPT_COUNT, it) }
                    preserveFieldsLostByReenqueue(rawMeta)
                }
                scheduler.fileStorage.saveTaskMetadata(taskId, mergedMeta, periodic = false)
                Logger.i(LogTags.SCHEDULER, "Task '$taskId' re-submitted after constraint deferral (attempt count unchanged)")
            } catch (e: Exception) {
                Logger.e(LogTags.SCHEDULER, "Task '$taskId' constraint re-submit failed: ${e.message}", e)
            }
            return
        }

        data class RetryDecision(
            val shouldRetry: Boolean,
            val attemptCap: Int?,
            val delayMs: Long?,
            val reason: String?
        )
        val decision = when (result) {
            is WorkerResult.Success -> RetryDecision(false, null, null, null)
            is WorkerResult.Failure -> RetryDecision(result.shouldRetry, null, null, result.message)
            is WorkerResult.Retry -> RetryDecision(true, result.attemptCap, result.delayMs, result.reason)
        }

        if (!decision.shouldRetry) {
            // Terminal — drop metadata so storage doesn't accumulate completed tasks.
            scheduler.fileStorage.deleteTaskMetadata(taskId, periodic = false)
            return
        }

        val rawMeta = meta.rawMeta ?: emptyMap()
        val currentAttempt = rawMeta[META_ATTEMPT_COUNT]?.toIntOrNull() ?: 1  // 1 = original run
        // Same precedence as DynamicTaskDispatcher.handleOneTimeResult: Retry.attemptCap wins
        // when the worker specifies one; otherwise Constraints.maxRetries (stamped into
        // metadata as N, meaning N retries = N+1 total attempts, matching Android); otherwise
        // the platform default.
        val effectiveCap = decision.attemptCap
            ?: rawMeta[DynamicTaskDispatcher.META_MAX_RETRIES]?.toIntOrNull()?.let(::attemptCapFor)
            ?: DEFAULT_ATTEMPT_CAP
        val nextAttempt = currentAttempt + 1

        if (nextAttempt > effectiveCap) {
            Logger.w(
                LogTags.SCHEDULER,
                "Task '$taskId' exhausted retry budget after $currentAttempt attempt(s) " +
                    "(cap=$effectiveCap, reason=${decision.reason}). Abandoning."
            )
            scheduler.fileStorage.deleteTaskMetadata(taskId, periodic = false)
            return
        }

        // Reconstruct constraints from saved metadata — see reconstructConstraintsFromMetadata
        // KDoc for why this can't just be the 3 originally-hardcoded fields.
        val reconstructedConstraints = reconstructConstraintsFromMetadata(rawMeta)
        // The worker's own delay wins; otherwise the backoff the caller asked for, if any.
        val delayMs = decision.delayMs
            ?: DynamicTaskDispatcher.retryBackoffDelayMs(rawMeta, currentAttempt)
            ?: 0L

        try {
            // Re-submit via scheduler.enqueue — this writes fresh metadata + submits the
            // OS-level BGTaskRequest. The fresh metadata does NOT carry kmpAttemptCount,
            // so we MUST save the counter again *after* enqueue to preserve it across
            // the next BGTask invocation.
            scheduler.enqueue(
                id = taskId,
                trigger = TaskTrigger.OneTime(delayMs),
                workerClassName = meta.workerClassName,
                constraints = reconstructedConstraints,
                inputJson = meta.inputJson,
                policy = ExistingPolicy.REPLACE
            )

            // Merge the attempt counter into the freshly-written metadata. Order is
            // critical: if we saved BEFORE enqueue, scheduler.enqueue's REPLACE policy
            // would clobber the counter; if we saved AFTER but enqueue threw, no harm
            // done (the next attempt of this branch will start at counter+1 anyway).
            val freshMeta = scheduler.fileStorage.loadTaskMetadata(taskId, periodic = false)
                ?: emptyMap()
            val mergedMeta = freshMeta.toMutableMap().apply {
                put(META_ATTEMPT_COUNT, nextAttempt.toString())
                preserveFieldsLostByReenqueue(rawMeta)
            }
            scheduler.fileStorage.saveTaskMetadata(taskId, mergedMeta, periodic = false)

            Logger.i(
                LogTags.SCHEDULER,
                "Task '$taskId' re-submitted for attempt $nextAttempt/$effectiveCap " +
                    "(delayMs=$delayMs, reason=${decision.reason})"
            )
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "Task '$taskId' retry re-submit failed: ${e.message}", e)
        }
    }

    // Metadata key holding a Windowed task's deadline, checked in [handleSingleTask].
    // Written only by NativeTaskScheduler's windowed-scheduling path — never by
    // scheduleOneTimeTask, which is what scheduler.enqueue(trigger = TaskTrigger.OneTime(...))
    // routes through on every retry/deferral re-submission. Without carrying it forward
    // explicitly, a Windowed task's deadline enforcement silently vanishes after its FIRST
    // retry — see [preserveFieldsLostByReenqueue].
    internal const val META_WINDOW_LATEST = "windowLatest"

    /**
     * Re-submitting a one-time task via `scheduler.enqueue(...)` rebuilds its metadata from
     * scratch ([NativeTaskScheduler.scheduleOneTimeTask]'s `buildMap`), which only knows about
     * the fields that call passes explicitly (workerClassName/inputJson/constraints) — it has
     * no parameter for [META_WINDOW_LATEST], tags, or a deadline. Any retry/deferral re-submit
     * that doesn't carry these forward from the task's PRE-re-submit metadata silently and
     * permanently drops them, defeating deadline/tag features for the rest of that task's life.
     */
    private fun MutableMap<String, String>.preserveFieldsLostByReenqueue(original: Map<String, String>) {
        original[META_WINDOW_LATEST]?.let { put(META_WINDOW_LATEST, it) }
        original[DynamicTaskDispatcher.META_TAGS]?.let { put(DynamicTaskDispatcher.META_TAGS, it) }
        original[DynamicTaskDispatcher.META_DEADLINE_MS]?.let { put(DynamicTaskDispatcher.META_DEADLINE_MS, it) }
    }

    /**
     * Handles the KMP master dispatcher task received from BGTaskScheduler.
     * 
     * This handler processes the queue of dynamic tasks that do not have 
     * dedicated identifiers in Info.plist.
     * 
     * @param task The [BGTask] received in the BGTaskScheduler registration closure.
     * @param dispatcher The [DynamicTaskDispatcher] that processes the dynamic task queue.
     * @param scheduler The [BackgroundTaskScheduler] for rescheduling periodic tasks.
     */
    fun handleMasterDispatcherTask(
        task: BGTask,
        dispatcher: DynamicTaskDispatcher,
        scheduler: BackgroundTaskScheduler
    ) {
        Logger.i(LogTags.SCHEDULER, "handleMasterDispatcherTask: processing dynamic tasks")

        runBatch(
            onExpiration = { task.expirationHandler = it },
            complete = { task.setTaskCompletedWithSuccess(it) },
            reset = dispatcher::resetShutdownState,
            stop = dispatcher::requestShutdownSync
        ) {
            val count = dispatcher.executePendingTasks(scheduler)
            Logger.i(LogTags.SCHEDULER, "Master dispatcher done - $count task(s) processed")
        }
    }

    /**
     * Handles the KMP chain executor batch task received from BGTaskScheduler.
     *
     * Wires the BGTask expiration handler to [ChainExecutor.requestShutdownSync],
     * resets shutdown state from prior invocations, runs [ChainExecutor.executeChainsInBatch],
     * re-schedules the chain executor if more chains remain, then calls `task.setTaskCompleted`.
     *
     * The task identifier for this handler must be `"kmp_chain_executor_task"` and must be
     * listed in `Info.plist → BGTaskSchedulerPermittedIdentifiers`.
     *
     * @param task The [BGTask] received in the BGTaskScheduler registration closure.
     * @param chainExecutor The [ChainExecutor] that processes the pending chain queue.
     */
    fun handleChainExecutorTask(
        task: BGTask,
        chainExecutor: ChainExecutor
    ) {
        Logger.i(LogTags.CHAIN, "handleChainExecutorTask: batch execution starting")

        runBatch(
            onExpiration = { task.expirationHandler = it },
            complete = { task.setTaskCompletedWithSuccess(it) },
            reset = chainExecutor::resetShutdownState,
            stop = chainExecutor::requestShutdownSync,
            // Not left to the callback of the executor, which an app may have created without one.
            requestNext = { rescheduleChainExecutorIfNeeded(chainExecutor) }
        ) {
            val count = chainExecutor.executeChainsInBatch(maxChains = 3, totalTimeoutMs = chainExecutor.chainTimeout)
            Logger.i(LogTags.CHAIN, "Batch execution done — $count chain(s) processed")
        }
    }

    /**
     * Runs a batch for a BGTask, which has to be completed exactly once, whatever happens. The task itself
     * cannot be created in a test, so this takes its parts.
     */
    @Suppress("TooGenericExceptionCaught") // The app must not crash in the background, and iOS wants an answer.
    internal fun runBatch(
        onExpiration: (handler: () -> Unit) -> Unit,
        complete: (success: Boolean) -> Unit,
        reset: () -> Unit,
        stop: () -> Unit,
        requestNext: suspend () -> Unit = {},
        run: suspend () -> Unit
    ) {
        val isCompleted = kotlin.concurrent.AtomicInt(0)
        fun completeOnce(success: Boolean) {
            if (isCompleted.compareAndSet(0, 1)) complete(success)
        }
        // Before the handler is set: afterwards it could undo an expiration that came right away.
        reset()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val success = try {
                run()
                true
            } catch (e: Exception) {
                Logger.e(LogTags.SCHEDULER, "Batch ended early", e)
                false
            }
            // Before the task is completed, after which iOS may suspend the app at any moment.
            try {
                withContext(NonCancellable) { requestNext() }
            } catch (e: Exception) {
                Logger.e(LogTags.SCHEDULER, "Cannot request the next BGTask", e)
            }
            completeOnce(success)
        }
        onExpiration {
            Logger.w(LogTags.SCHEDULER, "BGTask expired, stopping the batch")
            stop()
            // The batch completes the task once it has saved its progress. A worker that does not stop when
            // it is cancelled must not keep it from doing so, because iOS then kills the app.
            scope.launch {
                withTimeoutOrNull(EXPIRATION_GRACE_MS) { job.join() }
                completeOnce(false)
            }
        }
        job.start()
    }

    private const val EXPIRATION_GRACE_MS = 3_000L

    // ──────────────────────────────────────────────────────────────────────────
    // Internal helpers (internal for testability from iosTest source set)
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Resolved task metadata from [IosFileStorage].
     */
    internal data class TaskMeta(
        val workerClassName: String,
        val inputJson: String?,
        val isPeriodic: Boolean,
        /** Full raw map — needed for periodic re-schedule parameters. */
        val rawMeta: Map<String, String>?
    )

    /**
     * Reads task metadata from file storage.
     *
     * Checks periodic storage first (isPeriodic=true), then falls back to one-time storage.
     * Returns null if no metadata exists or if workerClassName is blank.
     */
    internal fun resolveTaskMetadata(taskId: String, storage: IosFileStorage): TaskMeta? {
        val periodicMeta = storage.loadTaskMetadata(taskId, periodic = true)
        if (periodicMeta?.get("isPeriodic") == "true") {
            val workerClassName = periodicMeta["workerClassName"]
            if (workerClassName.isNullOrEmpty()) {
                Logger.e(LogTags.SCHEDULER, "Periodic task '$taskId' has no workerClassName in storage")
                return null
            }
            return TaskMeta(
                workerClassName = workerClassName,
                inputJson = periodicMeta["inputJson"]?.takeIf { it.isNotEmpty() },
                isPeriodic = true,
                rawMeta = periodicMeta
            )
        }

        val taskMeta = storage.loadTaskMetadata(taskId, periodic = false) ?: return null
        val workerClassName = taskMeta["workerClassName"]
        if (workerClassName.isNullOrEmpty()) {
            Logger.e(LogTags.SCHEDULER, "One-time task '$taskId' has no workerClassName in storage")
            return null
        }
        return TaskMeta(
            workerClassName = workerClassName,
            inputJson = taskMeta["inputJson"]?.takeIf { it.isNotEmpty() },
            isPeriodic = false,
            rawMeta = taskMeta
        )
    }

    /**
     * Re-schedules a periodic task after execution.
     * Uses drift-corrected scheduling via [BackgroundTaskScheduler.enqueue].
     */
    internal suspend fun reschedulePeriodicTask(
        taskId: String,
        workerClassName: String,
        inputJson: String?,
        rawMeta: Map<String, String>?,
        scheduler: BackgroundTaskScheduler
    ) {
        val intervalMs = rawMeta?.get("intervalMs")?.toLongOrNull() ?: run {
            Logger.e(LogTags.SCHEDULER, "Periodic task '$taskId' missing intervalMs — cannot reschedule")
            return
        }
        // reconstructConstraintsFromMetadata already reads isHeavyTask/requiresNetwork/
        // requiresCharging alongside the newer unmetered/systemConstraints/backoff fields.
        val reconstructedConstraints = reconstructConstraintsFromMetadata(rawMeta ?: emptyMap())

        try {
            scheduler.enqueue(
                id = taskId,
                trigger = TaskTrigger.Periodic(intervalMs, runImmediately = false),
                workerClassName = workerClassName,
                constraints = reconstructedConstraints,
                inputJson = inputJson,
                policy = ExistingPolicy.KEEP
            )
            Logger.i(LogTags.SCHEDULER, "Rescheduled periodic task '$taskId' (every ${intervalMs}ms)")
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "Failed to reschedule periodic task '$taskId'", e)
        }
    }

    /**
     * Public bridge to trigger chain executor re-scheduling from a non-suspend context.
     * Used by the [ChainExecutor] continuation callback.
     */
    fun triggerChainExecutorReschedule(chainExecutor: ChainExecutor) {
        scope.launch {
            rescheduleChainExecutorIfNeeded(chainExecutor)
        }
    }

    private suspend fun rescheduleChainExecutorIfNeeded(chainExecutor: ChainExecutor) {
        val wake = chainExecutor.fileStorage.getNextChainWake()
        if (wake == null) {
            Logger.i(LogTags.CHAIN, "Chain queue empty — no reschedule needed")
        } else {
            submitChainExecutorRequest(wake)
        }
    }

    /** Asks iOS to start the chain executor. A request that is still pending is replaced. */
    internal fun submitChainExecutorRequest(wake: ChainWake) {
        // In test environment (no app bundle), BGTaskScheduler is unavailable — skip submission.
        if (platform.Foundation.NSBundle.mainBundle.bundleIdentifier == null) {
            Logger.d(LogTags.CHAIN, "Test mode: skipping BGTaskScheduler submission")
            return
        }
        memScoped {
            val errorPtr = alloc<ObjCObjectVar<NSError?>>()
            val request = BGProcessingTaskRequest("kmp_chain_executor_task")
            request.earliestBeginDate = NSDate().dateByAddingTimeInterval(maxOf(1.0, wake.delayMs / 1000.0))
            request.requiresNetworkConnectivity = wake.requiresNetwork
            request.requiresExternalPower = wake.requiresCharging
            if (BGTaskScheduler.sharedScheduler.submitTaskRequest(request, errorPtr.ptr)) {
                Logger.i(LogTags.CHAIN, "Chain executor requested: $wake")
            } else {
                Logger.e(LogTags.CHAIN, "Failed to request chain executor: ${errorPtr.value?.localizedDescription}")
            }
        }
    }
}
