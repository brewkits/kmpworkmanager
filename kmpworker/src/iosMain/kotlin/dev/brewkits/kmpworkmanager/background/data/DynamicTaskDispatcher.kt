@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class
)

package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.utils.BackoffJitter
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlinx.coroutines.*
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

/**
 * Internal dispatcher that processes the queue of dynamic tasks on iOS.
 *
 * Since iOS requires static identifiers in Info.plist, this dispatcher handles
 * all tasks that don't have a dedicated identifier. It runs them as a batch
 * under a single static identifier (kmp_master_dispatcher_task).
 */
public class DynamicTaskDispatcher(
    private val singleTaskExecutor: SingleTaskExecutor,
    private val fileStorage: IosFileStorage = createFileStorage(),
    private val networkStateProvider: IosNetworkStateProvider = DefaultIosNetworkStateProvider()
) {
    private val isShuttingDown = AtomicInt(0)

    // Job of the coroutine currently executing [executePendingTasks]. Captured on
    // entry and cleared on exit so that [requestShutdownSync] — called from a
    // non-suspend iOS expiration handler — can actually cancel the in-flight batch.
    //
    // History: previously this class held an unused SupervisorJob + CoroutineScope.
    // `requestShutdownSync` called `job.cancel()` on that scope, but
    // [executePendingTasks] ran on the *caller's* coroutine, so the cancel never
    // reached the running task. The `isShuttingDown` flag stopped the next loop
    // iteration but the current `singleTaskExecutor.executeTask(...)` kept running
    // past the budget — risking SIGKILL via Watchdog.
    private val activeJob = AtomicReference<Job?>(null)

    internal companion object {
        // BGProcessingTask gets "several minutes" from iOS — 3 minutes is a conservative
        // proactive soft limit, leaving the OS ample time to call expirationHandler cleanly.
        const val DEFAULT_BUDGET_MS = 3 * 60 * 1000L

        // Metadata key used to count retry attempts across BGTask invocations.
        // Each Retry/transient-Failure re-enqueue increments this in saved metadata so
        // that a poison-pill task can't loop forever burning quota.
        internal const val META_ATTEMPT_COUNT = "kmpAttemptCount"

        // Metadata key carrying the caller's Constraints.maxRetries (only stamped when set,
        // i.e. >= 0). Bounds a `Failure(shouldRetry = true)` retry loop that carries no
        // per-result attemptCap. Absent → fall back to [DEFAULT_ATTEMPT_CAP].
        internal const val META_MAX_RETRIES = "maxRetries"

        /**
         * Task metadata key holding [dev.brewkits.kmpworkmanager.background.domain.TaskRequest.deadlineMs]
         * (Unix epoch ms) for a standalone task. Written by `NativeTaskScheduler.enqueue`,
         * read here at dispatch time. Absent means "no deadline".
         */
        internal const val META_DEADLINE_MS = "kmpDeadlineMs"

        /**
         * Task metadata key holding a standalone task's user tags, comma-separated.
         * Read by `NativeTaskScheduler.cancelByTag` to resolve which tasks a tag covers.
         *
         * Comma is a safe separator here because [validateTaskTag] rejects it at the API
         * boundary, so a tag can never contain one.
         */
        internal const val META_TAGS = "kmpTags"

        /**
         * Task metadata key holding [dev.brewkits.kmpworkmanager.background.domain.Constraints.requiresUnmeteredNetwork]
         * for a standalone task. BGTaskScheduler has no Wi-Fi-only OS-level flag, so this is
         * checked at dispatch time via [StandaloneConstraintGuard] instead. Only written when
         * `true`.
         */
        internal const val META_REQUIRES_UNMETERED_NETWORK = "kmpRequiresUnmeteredNetwork"

        /**
         * Task metadata key holding whether
         * [dev.brewkits.kmpworkmanager.background.domain.SystemConstraint.REQUIRE_BATTERY_NOT_LOW]
         * is set on a standalone task. Only written when present.
         */
        internal const val META_REQUIRES_BATTERY_NOT_LOW = "kmpRequiresBatteryNotLow"

        /**
         * Task metadata key holding whether
         * [dev.brewkits.kmpworkmanager.background.domain.SystemConstraint.ALLOW_LOW_BATTERY]
         * is set on a standalone task — overrides [META_REQUIRES_BATTERY_NOT_LOW] for that task.
         * Only written when present.
         */
        internal const val META_ALLOW_LOW_BATTERY = "kmpAllowLowBattery"

        /**
         * Task metadata keys carrying
         * [dev.brewkits.kmpworkmanager.background.domain.Constraints.backoffPolicy]/`backoffDelayMs`
         * for a standalone task's retry timing. Only written when non-default.
         */
        internal const val META_BACKOFF_POLICY = "kmpBackoffPolicy"
        internal const val META_BACKOFF_DELAY_MS = "kmpBackoffDelayMs"

        /**
         * Task metadata key holding the epoch-ms floor before which a retried standalone task
         * must not be re-executed, computed from [META_BACKOFF_POLICY]/[META_BACKOFF_DELAY_MS].
         * Checked in [executePendingTasks] before dispatch.
         */
        internal const val META_NEXT_RETRY_EARLIEST_MS = "kmpNextRetryEarliestMs"

        /**
         * Task metadata key holding the epoch-ms time at which a task deferred by an unmet
         * constraint is worth waking up for again.
         *
         * Unlike [META_NEXT_RETRY_EARLIEST_MS] this does **not** gate execution: if some other
         * wake finds the constraint satisfied sooner, the task runs. It only stops the
         * dispatcher from asking iOS to wake it immediately, find the constraint still unmet,
         * and ask again.
         */
        // LIFECYCLE: overwritten on every constraint deferral; MUST be dropped once the task
        //            actually runs (TaskRun.afterResult), or a retry would inherit the wait.
        //            A fresh schedule starts without it.
        internal const val META_CONSTRAINT_RECHECK_MS = "kmpConstraintRecheckMs"

        /** Matches WorkManager's minimum periodic interval; iOS rarely wakes an app sooner. */
        internal const val CONSTRAINT_RECHECK_DELAY_MS = 15 * 60 * 1000L

        /**
         * How long to wait before asking iOS to wake a constraint-deferred task again.
         *
         * A deadline closer than two full waits shortens the wait to half the time left, so
         * the wait itself never costs a task its last chance to run.
         */
        internal fun constraintRecheckDelayMs(rawMeta: Map<String, String>?, nowMs: Long): Long {
            val cutoffMs = listOfNotNull(
                rawMeta?.get(META_DEADLINE_MS)?.toLongOrNull(),
                rawMeta?.get(IosBackgroundTaskHandler.META_WINDOW_LATEST)?.toLongOrNull()
            ).minOrNull() ?: return CONSTRAINT_RECHECK_DELAY_MS
            return ((cutoffMs - nowMs) / 2).coerceIn(0L, CONSTRAINT_RECHECK_DELAY_MS)
        }

        /**
         * Backoff before the retry that follows run number [attempt], or `null` when the caller
         * did not set `backoffPolicy`/`backoffDelayMs`: such retries take the next wake, as they
         * always have.
         */
        internal fun retryBackoffDelayMs(rawMeta: Map<String, String>, attempt: Int): Long? {
            if (META_BACKOFF_POLICY !in rawMeta && META_BACKOFF_DELAY_MS !in rawMeta) return null
            val policy = rawMeta[META_BACKOFF_POLICY]
                ?.let { runCatching { BackoffPolicy.valueOf(it) }.getOrNull() }
                ?: BackoffPolicy.EXPONENTIAL
            return computeBackoffDelayMs(policy, rawMeta[META_BACKOFF_DELAY_MS]?.toLongOrNull() ?: 30_000L, attempt)
        }

        /**
         * Mirrors WorkManager's backoff math (`WorkRequest.setBackoffCriteria`): LINEAR scales the
         * base delay by the attempt number, EXPONENTIAL doubles it each attempt. Capped at 1 hour,
         * the same ceiling WorkManager applies to its own backoff.
         *
         * The result is then spread by [BackoffJitter] so that installs which failed together do
         * not retry together — see that class for why a deterministic schedule turns one backend
         * outage into a synchronised retry storm. Jitter is applied after the cap and only ever
         * shortens the delay, so the 1-hour ceiling still holds.
         */
        private fun computeBackoffDelayMs(policy: BackoffPolicy, baseDelayMs: Long, attempt: Int): Long {
            val maxDelayMs = 60 * 60 * 1000L
            val delay = when (policy) {
                BackoffPolicy.LINEAR -> baseDelayMs * attempt
                BackoffPolicy.EXPONENTIAL -> baseDelayMs * (1L shl (attempt - 1).coerceIn(0, 20))
            }
            return BackoffJitter.apply(delay.coerceIn(0L, maxDelayMs))
        }

        // Hard ceiling when the worker did not specify [WorkerResult.Retry.attemptCap] and
        // the caller set no Constraints.maxRetries. Mirrors WorkManager's default backoff
        // retry budget so behaviour matches the Android side. Same magnitude as
        // ChainProgress.DEFAULT_MAX_RETRIES.
        internal const val DEFAULT_ATTEMPT_CAP = 5
    }

    /**
     * Signal to stop processing the queue. Called from the iOS expiration handler
     * (a non-suspend BGTaskScheduler callback) so this must remain non-suspend.
     *
     * Sets the shutdown flag *and* cancels whichever parent coroutine is currently
     * inside [executePendingTasks]. The cancel propagates into
     * `singleTaskExecutor.executeTask`'s `withTimeout` and stops the in-flight worker
     * cooperatively. Safe to call when no batch is running.
     */
    fun requestShutdownSync() {
        isShuttingDown.value = 1
        activeJob.value?.cancel()
    }

    /**
     * Resets the shutdown state before starting a new batch.
     */
    fun resetShutdownState() {
        isShuttingDown.value = 0
    }

    /**
     * Processes pending tasks from the internal queue.
     *
     * @param scheduler Required to reschedule periodic tasks after execution.
     * @param budgetMs Soft time budget in milliseconds. Stops before starting a new task if the
     *   remaining budget cannot cover [SingleTaskExecutor.DEFAULT_TIMEOUT_MS] plus a 5-second
     *   safety margin. The hard stop remains iOS calling [requestShutdownSync] on expiration.
     * @return Number of tasks processed in this batch.
     */
    suspend fun executePendingTasks(
        scheduler: BackgroundTaskScheduler,
        budgetMs: Long = DEFAULT_BUDGET_MS
    ): Int {
        // Register our parent Job so requestShutdownSync (iOS expirationHandler)
        // can actually cancel the in-flight work. Must be cleared in finally.
        val parentJob = currentCoroutineContext()[Job]
        activeJob.value = parentJob

        var processedCount = 0
        val batchStartMs = currentTimeMs()

        // Snapshot the current queue depth before the loop.
        // Without this bound, periodic tasks re-enqueue themselves (via reschedulePeriodicTask)
        // and the while loop picks them up immediately — creating an infinite execution loop
        // within the same BGTask invocation until SIGKILL.
        val tasksToProcess = fileStorage.getTasksQueueSize()
        var remaining = tasksToProcess

        try {
            while (isShuttingDown.value == 0 && remaining > 0) {
                // Proactive budget guard: abort before starting a task we cannot finish in time.
                // Reserves DEFAULT_TIMEOUT_MS + 5s so a max-duration worker doesn't overrun
                // the budget and risk iOS calling the expiration handler mid-execution.
                val budgetLeft = budgetMs - (currentTimeMs() - batchStartMs)
                if (budgetLeft < SingleTaskExecutor.DEFAULT_TIMEOUT_MS + 5_000L) {
                    Logger.w(LogTags.SCHEDULER,
                        "DynamicTaskDispatcher: budget almost exhausted (${budgetLeft}ms left), " +
                        "deferring $remaining remaining task(s) to next invocation")
                    break
                }

                val taskId = fileStorage.takeTask() ?: break
                remaining--
                if (run(taskId, scheduler)) processedCount++
            }
            return processedCount
        } finally {
            // Always clear so a stale Job reference can't leak across batches and
            // can't be cancelled by a late-firing expirationHandler for a prior batch.
            // Compare-and-set guards against the unlikely case where a new batch has
            // already started and registered its own job.
            activeJob.compareAndSet(parentJob, null)
            // Also after an expiration: the request that started this batch is used up.
            withContext(NonCancellable) { requestNextBatch(scheduler) }
        }
    }

    /** Runs a task that was taken from the queue. Returns whether the worker ran. */
    @Suppress("TooGenericExceptionCaught") // One task that cannot be handled must not stop the others.
    private suspend fun run(taskId: String, scheduler: BackgroundTaskScheduler): Boolean {
        val run = try {
            TaskRun(taskId, fileStorage, singleTaskExecutor, networkStateProvider).run()
        } catch (e: CancellationException) {
            Logger.w(LogTags.SCHEDULER, "Dynamic task '$taskId' was interrupted and will run again")
            withContext(NonCancellable) { fileStorage.putBackTask(taskId) }
            throw e
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "Cannot run dynamic task '$taskId' now, trying again later", e)
            TaskRun.Result(TaskRun.Next.AGAIN)
        }
        withContext(NonCancellable) {
            when (run.next) {
                TaskRun.Next.AGAIN -> fileStorage.putBackTask(taskId)
                TaskRun.Next.NEXT_PERIOD -> scheduleNextPeriod(taskId, scheduler)
                // If it was scheduled anew, it is in the queue again.
                TaskRun.Next.DONE, TaskRun.Next.TAKEN_OVER -> fileStorage.finishTask(taskId)
            }
        }
        return run.result != null
    }

    /** The due time is saved already. A task that goes back is accepted even if the queue is full. */
    private suspend fun scheduleNextPeriod(taskId: String, scheduler: BackgroundTaskScheduler) {
        if (scheduler is NativeTaskScheduler) {
            fileStorage.putBackTask(taskId)
            return
        }
        // Any other scheduler may count on being asked for every period.
        IosBackgroundTaskHandler.resolveTaskMetadata(taskId, fileStorage)?.let { meta ->
            IosBackgroundTaskHandler.reschedulePeriodicTask(
                taskId, meta.workerClassName, meta.inputJson, meta.rawMeta, scheduler
            )
        }
        fileStorage.finishTask(taskId)
    }

    private suspend fun requestNextBatch(scheduler: BackgroundTaskScheduler) {
        if (fileStorage.getTasksQueueSize() == 0) return
        if (scheduler is NativeTaskScheduler) {
            scheduler.submitMasterDispatcher()
        } else {
            IosBackgroundTaskHandler.submitMasterDispatcherRequest(fileStorage.getDynamicQueueConstraintSummary())
        }
    }

    private fun currentTimeMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()
}
