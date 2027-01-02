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
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

        val run = Job()
        var isSuccess = false
        runBatch(
            onExpiration = { task.expirationHandler = it },
            complete = { task.setTaskCompletedWithSuccess(it && isSuccess) },
            reset = {},
            stop = { run.cancel() }
        ) {
            isSuccess = withContext(run) { runSingleTask(taskId, nativeScheduler, executor, networkStateProvider) }
        }
    }

    /**
     * Runs a task that has its own identifier and asks iOS for its next run, if there is one, also if this
     * one is cancelled. Returns whether the worker succeeded.
     */
    internal suspend fun runSingleTask(
        taskId: String,
        scheduler: NativeTaskScheduler,
        executor: SingleTaskExecutor,
        networkStateProvider: IosNetworkStateProvider = this.networkStateProvider
    ): Boolean {
        val run = try {
            TaskRun(taskId, scheduler.fileStorage, executor, networkStateProvider).run()
        } catch (e: CancellationException) {
            withContext(NonCancellable) { scheduler.resubmit(taskId) }
            throw e
        }
        withContext(NonCancellable) {
            when (run.next) {
                TaskRun.Next.AGAIN, TaskRun.Next.NEXT_PERIOD -> scheduler.resubmit(taskId)
                TaskRun.Next.DONE -> scheduler.withdrawRequest(taskId)
                TaskRun.Next.TAKEN_OVER -> Unit
            }
        }
        return run.result is WorkerResult.Success
    }

    // Metadata key used to count retry attempts across BGTask invocations for
    // dedicated-identifier tasks. The same key as [DynamicTaskDispatcher.META_ATTEMPT_COUNT].
    internal const val META_ATTEMPT_COUNT = DynamicTaskDispatcher.META_ATTEMPT_COUNT

    /**
     * Saves what is next for a one-time task that has run and asks iOS for it. [isConstraintDeferral]: the
     * worker did not run, which costs no attempt.
     */
    internal suspend fun handleOneTimeTaskResult(
        taskId: String,
        meta: TaskMeta,
        result: WorkerResult,
        scheduler: NativeTaskScheduler,
        isConstraintDeferral: Boolean = false
    ) {
        val saved = meta.rawMeta.orEmpty()
        val now = TaskRun.nowMs()
        val next = when {
            isConstraintDeferral -> TaskRun.deferred(saved, now)
            else -> TaskRun.afterResult(taskId, saved, result, now)
        }
        if (next == null) {
            scheduler.fileStorage.deleteTaskMetadata(taskId, periodic = false)
        } else {
            scheduler.fileStorage.saveTaskMetadata(taskId, next, periodic = false)
            scheduler.resubmit(taskId)
        }
    }

    /** Metadata key for the end of a window, after which the task does not run any more. */
    internal const val META_WINDOW_LATEST = "windowLatest"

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
            // gate:allow-cancellation NonCancellable block; task must still complete below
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
     * Schedules the next run of a periodic task with a scheduler other than [NativeTaskScheduler], such as
     * the app's own wrapper around it. `UPDATE` keeps the time that [TaskRun] has saved, and in contrast to
     * `KEEP` does not take the run that is just ending for one that is still to come.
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
        val reconstructedConstraints = reconstructConstraintsFromMetadata(rawMeta)

        try {
            scheduler.enqueue(
                id = taskId,
                trigger = TaskTrigger.Periodic(intervalMs, runImmediately = false),
                workerClassName = workerClassName,
                constraints = reconstructedConstraints,
                inputJson = inputJson,
                policy = ExistingPolicy.UPDATE,
                tags = rawMeta[DynamicTaskDispatcher.META_TAGS]?.split(',')?.toSet().orEmpty()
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

    /** Asks iOS to start the master dispatcher when the first task is due. Replaces an earlier request. */
    internal fun submitMasterDispatcherRequest(summary: DynamicQueueConstraintSummary): Boolean = submit(
        BGProcessingTaskRequest("kmp_master_dispatcher_task").apply {
            earliestBeginDate = summary.earliestBackoffFloorMs
                ?.let { NSDate.dateWithTimeIntervalSince1970(it / 1000.0) }
            // Only if every waiting task needs it. The others must not wait for it, and each task checks its
            // own constraints. Not a BGAppRefreshTaskRequest even if all tasks are light: that has 30 seconds
            // for everything, and a single task may take 25.
            requiresNetworkConnectivity = summary.allRequireNetwork
            requiresExternalPower = summary.allRequireCharging
        }
    )

    /** Asks iOS to start the chain executor. A request that is still pending is replaced. */
    internal fun submitChainExecutorRequest(wake: ChainWake) {
        submit(
            BGProcessingTaskRequest("kmp_chain_executor_task").apply {
                earliestBeginDate = NSDate().dateByAddingTimeInterval(maxOf(1.0, wake.delayMs / 1000.0))
                requiresNetworkConnectivity = wake.requiresNetwork
                requiresExternalPower = wake.requiresCharging
            }
        )
    }

    private fun submit(request: BGProcessingTaskRequest): Boolean {
        // In test environment (no app bundle), BGTaskScheduler is unavailable — skip submission.
        if (platform.Foundation.NSBundle.mainBundle.bundleIdentifier == null) {
            Logger.d(LogTags.SCHEDULER, "Test mode: skipping BGTaskScheduler submission")
            return true
        }
        return memScoped {
            val errorPtr = alloc<ObjCObjectVar<NSError?>>()
            val isAccepted = BGTaskScheduler.sharedScheduler.submitTaskRequest(request, errorPtr.ptr)
            if (isAccepted) {
                Logger.i(LogTags.SCHEDULER, "Requested ${request.identifier}, not before ${request.earliestBeginDate}")
            } else {
                val error = errorPtr.value?.localizedDescription
                Logger.e(LogTags.SCHEDULER, "iOS refused the request for ${request.identifier}: $error")
            }
            isAccepted
        }
    }
}
