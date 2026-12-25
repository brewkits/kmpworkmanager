package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressBus
import dev.brewkits.kmpworkmanager.background.domain.TaskProgressEvent
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.serialization.SerializationException
import platform.Foundation.NSDate
import platform.Foundation.NSUUID
import platform.Foundation.timeIntervalSince1970

/**
 * Executes a single, non-chained background task on the iOS platform.
 */
class SingleTaskExecutor(private val workerFactory: IosWorkerFactory) {

    private val job = SupervisorJob()
    private val coroutineScope = CoroutineScope(Dispatchers.Default + job)

    companion object {
        const val DEFAULT_TIMEOUT_MS = 25_000L
    }

    /**
     * Creates and runs a worker based on its class name with timeout protection.
     *
     * @param taskId The id passed to `scheduler.enqueue(id, ...)`, used as
     *   [ExecutionRecord.chainId] (there is no separate chain concept for a single task —
     *   this mirrors Android's `BaseKmpWorker`, which uses the WorkManager work id the
     *   same way). Falls back to [workerClassName] when not supplied.
     */
    suspend fun executeTask(
        workerClassName: String,
        input: String?,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        taskId: String? = null
    ): WorkerResult = execute(workerClassName, input, timeoutMs, taskId, retryCount = 0)

    /** @param retryCount How often the task has run before, for the history and the telemetry. */
    @Suppress("TooGenericExceptionCaught", "ReturnCount") // The worker and the factory are the app's code.
    internal suspend fun execute(
        workerClassName: String,
        input: String?,
        timeoutMs: Long,
        taskId: String?,
        retryCount: Int
    ): WorkerResult {
        Logger.i(LogTags.WORKER, "Executing task: $workerClassName (timeout: ${timeoutMs}ms)")

        val recordTaskId = taskId ?: workerClassName
        // Wall-clock: persisted as ExecutionRecord.startedAtMs/endedAtMs (human-readable
        // timestamps) — never used for duration math.
        val startTime = (NSDate().timeIntervalSince1970 * 1000).toLong()
        // Monotonic: used for ALL `duration` math (log lines and ExecutionRecord.durationMs).
        // A wall-clock diff here would be corrupted by an NTP sync or manual clock change
        // occurring mid-task (tasks can run up to 120s for BGProcessingTask) — the same
        // class of bug ChainExecutor's `executeStep` already guards against for exactly
        // this reason. See ChainExecutor.kt's `startMonotonic` for the sibling comment.
        val startMonotonic = TimeSource.Monotonic.markNow()

        suspend fun finish(result: WorkerResult): WorkerResult {
            Logger.i(LogTags.WORKER, "Task $workerClassName ended: $result")
            recordCompletion(recordTaskId, workerClassName, result, startTime, startMonotonic, retryCount)
            return result
        }

        val worker = try {
            workerFactory.createWorker(workerClassName)
        } catch (e: IllegalArgumentException) {
            // By contract, the factory does not know the worker.
            return finish(WorkerResult.Failure("Worker not registered: $workerClassName — ${e.message}"))
        } catch (e: Exception) {
            Logger.e(LogTags.WORKER, "The worker factory failed for $workerClassName", e)
            return finish(WorkerResult.Failure("Cannot create $workerClassName: ${e.message}", shouldRetry = true))
        } ?: return finish(WorkerResult.Failure("Worker not found: $workerClassName"))

        KmpWorkManagerRuntime.notifyTaskStarted(
            TelemetryHook.TaskStartedEvent(workerClassName, platform = "ios", startedAtMs = startTime)
        )
        return try {
            // Trying again after a timeout or an exception is right: it leaves open what was done.
            val result = withTimeoutOrNull(timeoutMs) {
                worker.doWork(input, environment(recordTaskId, workerClassName))
            } ?: WorkerResult.Failure("Timed out after ${timeoutMs}ms", shouldRetry = true)
            finish(result)
        } catch (e: CancellationException) {
            // This task is being stopped, and nothing is recorded, because it did not end. Unless the
            // exception is the worker's own, from a withTimeout or a job of its own.
            currentCoroutineContext().ensureActive()
            finish(failure(workerClassName, e))
        } catch (e: Throwable) { // Also TODO() and failed assertions, which are Errors.
            finish(failure(workerClassName, e))
        } finally {
            // Worker.close() was never called on this path — every single-task execution
            // leaked whatever the worker held (an HttpClient, an open file handle, a native
            // resource), for the lifetime of the process. ChainExecutor has done this since
            // 3.3; the single-task path simply never grew the same finally block.
            //
            // NonCancellable so cleanup still runs when the task was cancelled or timed out —
            // those are precisely the cases where the worker did not get to tidy up itself.
            withContext(NonCancellable) {
                try {
                    worker.close()
                } catch (e: Exception) {
                    Logger.w(LogTags.WORKER, "Worker.close() threw for $workerClassName: ${e.message}")
                }
            }
        }
    }

    private fun failure(workerClassName: String, e: Throwable): WorkerResult {
        Logger.e(LogTags.WORKER, "Task threw exception: $workerClassName", e)
        // As on Android: data that does not fit the worker will not fit it next time either.
        return WorkerResult.Failure("Exception: ${e.message}", shouldRetry = e !is SerializationException)
    }

    private suspend fun environment(taskId: String, workerClassName: String): WorkerEnvironment {
        val job = currentCoroutineContext()[Job]
        return WorkerEnvironment(
            progressListener = object : ProgressListener {
                override fun onProgressUpdate(progress: WorkerProgress) {
                    coroutineScope.launch {
                        // By task, not by worker: two tasks of the same class must not share a throttle entry,
                        // and the history uses the same id.
                        TaskProgressBus.emit(
                            TaskProgressEvent(taskId, workerClassName.substringAfterLast('.'), progress)
                        )
                    }
                }
            },
            isCancelled = { job?.isCancelled == true }
        )
    }

    /**
     * Persists the completion event and execution history record for a single task.
     *
     * LIFECYCLE: before 3.3.0 this fired via `coroutineScope.launch { TaskEventBus.emit(...) }`
     * — fire-and-forget on the executor's own scope, and the bus only, no persistence at all.
     * That meant (a) [cleanup] cancelling the scope in the same tick a caller moved past
     * `executeTask`'s return (e.g. the app backgrounds right after a task finishes) could lose
     * the emission entirely, and (b) nothing was ever written to [EventStore] or
     * [ExecutionHistoryStore] for a non-chained task — `getExecutionHistory()` only ever saw
     * chain executions on iOS. Awaiting this directly inside `executeTask`'s own coroutine
     * (wrapped `NonCancellable` so a late cancellation can't cut it off mid-write) guarantees
     * the record is durable before the caller observes the [WorkerResult] — matching
     * [ChainExecutor] and Android's `BaseKmpWorker`. See discussion #66 / issue #71.
     */
    @Suppress("LongParameterList")
    private suspend fun recordCompletion(
        taskId: String,
        workerClassName: String,
        result: WorkerResult,
        startTime: Long,
        startMonotonic: TimeSource.Monotonic.ValueTimeMark,
        retryCount: Int
    ) {
        val shortName = workerClassName.substringAfterLast('.')
        val event = when (result) {
            is WorkerResult.Success -> TaskCompletionEvent(
                taskName = shortName,
                success = true,
                message = result.message ?: "Task completed successfully",
                outputData = result.data
            )
            is WorkerResult.Failure -> TaskCompletionEvent(
                taskName = shortName,
                success = false,
                message = result.message,
                outputData = null
            )
            is WorkerResult.Retry -> TaskCompletionEvent(
                taskName = shortName,
                success = false,
                message = "retry requested: ${result.reason}",
                outputData = null
            )
        }

        withContext(NonCancellable) {
            // Durable emission: persists to EventStore, then forwards to TaskEventBus —
            // same contract ChainExecutor and BaseKmpWorker already rely on.
            try {
                TaskEventManager.emit(event)
            } catch (e: Exception) {
                Logger.w(LogTags.WORKER, "Failed to emit completion event for $workerClassName: ${e.message}")
            }

            // Release the per-task throttle entry so TaskProgressBus.lastEmittedAt doesn't
            // grow unbounded across single-task executions. MUST match the key the
            // ProgressListener emits under (`recordTaskId`) — clearing a different key leaks
            // one map entry per execution, the exact bug ChainExecutor already had and fixed.
            TaskProgressBus.clearThrottle(taskId)

            // Wall-clock, for the human-readable timestamp fields only.
            val endTime = (NSDate().timeIntervalSince1970 * 1000).toLong()
            // Monotonic, for durationMs — see the comment on `startMonotonic` in executeTask.
            // Using `endTime - startTime` here would silently corrupt the persisted duration
            // if the system clock changed mid-task.
            val durationMs = startMonotonic.elapsedNow().inWholeMilliseconds
            val status = if (result is WorkerResult.Success) ExecutionStatus.SUCCESS else ExecutionStatus.FAILURE
            val errorMessage = when (result) {
                is WorkerResult.Success -> null
                is WorkerResult.Failure -> result.message
                is WorkerResult.Retry -> "retry requested: ${result.reason}"
            }
            notifyTelemetry(workerClassName, result, errorMessage, durationMs, retryCount)
            val record = ExecutionRecord(
                id = NSUUID().UUIDString,
                // No chain concept for a single task — the task's own id fills this slot,
                // exactly as BaseKmpWorker uses `id.toString()` on Android.
                chainId = taskId,
                status = status,
                startedAtMs = startTime,
                endedAtMs = endTime,
                durationMs = durationMs,
                totalSteps = 1,
                completedSteps = if (status == ExecutionStatus.SUCCESS) 1 else 0,
                failedStep = if (status != ExecutionStatus.SUCCESS) 0 else null,
                errorMessage = errorMessage,
                retryCount = retryCount,
                platform = "ios",
                workerClassNames = listOf(workerClassName)
            )
            try {
                KmpWorkManagerRuntime.executionHistoryStore?.save(record)
            } catch (e: Exception) {
                Logger.w(LogTags.WORKER, "Failed to save execution history record for $workerClassName: ${e.message}")
            }
        }
    }

    /** The same calls as from [ChainExecutor] and on Android. */
    private fun notifyTelemetry(
        workerClassName: String,
        result: WorkerResult,
        error: String?,
        durationMs: Long,
        retryCount: Int
    ) {
        if (result !is WorkerResult.Retry) {
            KmpWorkManagerRuntime.notifyTaskCompleted(
                TelemetryHook.TaskCompletedEvent(
                    taskName = workerClassName,
                    platform = "ios",
                    success = error == null,
                    durationMs = durationMs,
                    errorMessage = error
                )
            )
        }
        if (error != null) {
            KmpWorkManagerRuntime.notifyTaskFailed(
                TelemetryHook.TaskFailedEvent(
                    taskName = workerClassName,
                    platform = "ios",
                    error = error,
                    durationMs = durationMs,
                    retryCount = retryCount
                )
            )
        }
    }

    /**
     * Cleanup coroutine scope (call when executor is no longer needed)
     */
    fun cleanup() {
        Logger.d(LogTags.WORKER, "Cleaning up SingleTaskExecutor")
        job.cancel()
    }
}
