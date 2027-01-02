package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.data.ChainExecutor.NextChainResult
import dev.brewkits.kmpworkmanager.background.data.storage.EndResult
import dev.brewkits.kmpworkmanager.background.domain.ChainInputMerger
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExecutionStatus
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.attemptCapFor
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import platform.Foundation.NSDate
import platform.Foundation.NSUUID
import platform.Foundation.timeIntervalSince1970
import kotlin.time.TimeSource

/** What came of asking a task to run. */
internal sealed interface TaskAttempt {
    class Ran(val result: WorkerResult) : TaskAttempt

    /** A constraint is not met. The worker was not called, so this does not count as an attempt. */
    class Deferred(val reason: String) : TaskAttempt
}

/**
 * One attempt to run a chain, from the step it got to last time as far as it goes.
 *
 * [progress] is the only copy of what was done, and every change to it is saved. However the attempt
 * ends, by failure, timeout, or cancellation, the next one starts from there.
 */
@Suppress("TooManyFunctions") // The ways an attempt can end.
internal class ChainRun(
    private val chainId: String,
    private val storage: IosFileStorage,
    private val chainTimeoutMs: Long,
    private val runTask: suspend (task: TaskRequest, step: Int, retryCount: Int) -> TaskAttempt
) {
    /** [runAgain]: the chain is not finished and goes back to the queue. */
    class Result(val next: NextChainResult, val runAgain: Boolean)

    private val mutex = Mutex()
    private var progress = ChainProgress(chainId = chainId, totalSteps = 0)
    private var crashesBefore = 0
    private var isStarted = false

    // Read again before each step, because steps may be appended while the chain runs.
    private var steps: List<List<TaskRequest>> = emptyList()
    private val lock = storage.chainLock(chainId)

    // REPLACE or cancel cannot stop a run that has not registered yet. Such a run must neither go on
    // nor write or delete anything: what is on disk now belongs to another chain.
    private val generation = storage.chainGeneration(chainId)
    private val isReplaced get() = storage.chainGeneration(chainId) != generation

    // How the chain ended, for a timeout that fires while it does.
    private var ended: Result? = null
    private val startedAtMs = nowMs()
    private val started = TimeSource.Monotonic.markNow()

    // What the history will say. No status, no record.
    private var status: ExecutionStatus? = null
    private var failedStep: Int? = null
    private var error: String? = null

    suspend fun run(): Result = try {
        prepare() ?: attempt()
    } finally {
        withContext(NonCancellable) {
            leave()
            saveHistory()
        }
    }

    /** Loads the chain. Returns a result if it must not run. */
    @Suppress("ReturnCount", "CyclomaticComplexMethod") // One reason after the other not to run it.
    private suspend fun prepare(): Result? {
        if (storage.isChainDeleted(chainId)) {
            storage.clearDeletedMarker(chainId)
            // With a definition the chain was replaced, not cancelled, and this is the new one.
            if (!storage.chainExists(chainId)) {
                Logger.i(LogTags.CHAIN, "Chain $chainId was cancelled")
                notifySkipped("CANCELLED")
                return Result(NextChainResult.SKIPPED, runAgain = false)
            }
        }
        steps = storage.loadChainDefinition(chainId) ?: run {
            if (storage.chainExists(chainId)) {
                Logger.e(LogTags.CHAIN, "Cannot read chain $chainId now, trying again later")
                return Result(NextChainResult.SKIPPED, runAgain = true)
            }
            Logger.w(LogTags.CHAIN, "Chain $chainId has no definition, it is finished or cancelled")
            storage.deleteChainProgress(chainId)
            return Result(NextChainResult.SKIPPED, runAgain = false)
        }

        val windowLatest = storage.loadTaskMetadata(chainId, periodic = false)
            ?.get(IosBackgroundTaskHandler.META_WINDOW_LATEST)?.toLongOrNull()
        if (windowLatest != null && startedAtMs > windowLatest) return missedWindow()

        val saved = storage.loadChainProgress(chainId)
        if (saved == null && storage.hasChainProgressFile(chainId)) {
            // Starting over would repeat what is done, and forget that the chain may be quarantined.
            Logger.e(LogTags.CHAIN, "Cannot read the progress of chain $chainId now, trying again later")
            return Result(NextChainResult.SKIPPED, runAgain = true)
        }
        progress = saved ?: ChainProgress(chainId = chainId, totalSteps = steps.size, maxRetries = attemptBudget())
        if (progress.isQuarantined) {
            Logger.e(LogTags.CHAIN, "Chain $chainId is quarantined. Replace or cancel it.")
            return Result(NextChainResult.SKIPPED, runAgain = false)
        }
        val retryAt = progress.retryAtMs
        if (retryAt != null && startedAtMs < retryAt) {
            Logger.d(LogTags.CHAIN, "Chain $chainId waits another ${retryAt - startedAtMs} ms before its retry")
            return Result(NextChainResult.SKIPPED, runAgain = true)
        }
        adoptGrowth()
        return doubtfulTask(saved)?.let { quarantine(it) }
    }

    /**
     * A task that must not run twice, if it may have run already without a record of it: because the
     * record was damaged, or because the app was killed while the task's step was running.
     */
    private suspend fun doubtfulTask(saved: ChainProgress?): TaskRequest? {
        val step = progress.getNextStepIndex() ?: return null
        return when {
            saved == null && storage.consumeSelfHealedFlag(chainId) -> steps.flatten().firstOrNull { !it.isIdempotent }
            progress.isRunning -> steps[step].withIndex().firstOrNull { (index, task) ->
                !task.isIdempotent && !progress.isTaskInStepCompleted(step, index)
            }?.value
            else -> null
        }
    }

    private suspend fun attempt(): Result {
        crashesBefore = progress.crashAttemptCount
        // Counted as a crash until the attempt ends properly. On disk before any worker runs, or a worker
        // that brings the app down would do so at every launch.
        update { it.withCrashAttempt().copy(isRunning = true, retryAtMs = null, recheckAtMs = null) }
        isStarted = true
        storage.flushNow()

        if (progress.isPoisonPill()) return abandon("POISON PILL — crashed ${progress.crashAttemptCount} times")
        if (progress.hasExceededRetries()) return abandon(progress.lastError ?: "Max retries exceeded")

        Logger.i(LogTags.CHAIN, "Running chain $chainId, ${progress.completedSteps.size}/${steps.size} steps done")
        return withTimeoutOrNull(chainTimeoutMs) { runSteps() } ?: ended ?: timedOut()
    }

    private suspend fun runSteps(): Result {
        var index = 0
        while (true) {
            reload()?.let { return it }
            if (index >= steps.size) {
                completed()?.let { return it }
                continue // Steps were appended just now.
            }
            if (!progress.isStepCompleted(index)) {
                val tasks = steps[index]
                Logger.i(LogTags.CHAIN, "Chain $chainId: step ${index + 1}/${steps.size}, ${tasks.size} task(s)")
                val attempts = runStep(index, tasks)
                val results = attempts.map { (it as? TaskAttempt.Ran)?.result }
                results.firstOrNull { it != null && it !is WorkerResult.Success }
                    ?.let { return failed(index, results, it) }
                attempts.firstNotNullOfOrNull { it as? TaskAttempt.Deferred }
                    ?.let { return deferred(tasks, it.reason) }
                completeStep(index)
            }
            index++
        }
    }

    /** The next step has the whole retry budget, as each WorkManager request has on Android. */
    private suspend fun completeStep(index: Int) = update {
        it.withCompletedStep(index).copy(stepOutput = it.mergedTaskOutputs(), taskOutputs = emptyMap(), retryCount = 0)
    }

    /** Reads the definition again. Returns a result if the chain cannot go on. */
    private suspend fun reload(): Result? {
        if (isReplaced) return replaced()
        val latest = storage.loadChainDefinition(chainId)
        if (latest != null) {
            steps = latest
            adoptGrowth()
            return null
        }
        val isThere = storage.chainExists(chainId)
        Logger.w(LogTags.CHAIN, "Chain $chainId ${if (isThere) "cannot be read now" else "was cancelled"}")
        return Result(NextChainResult.SKIPPED, runAgain = isThere)
    }

    /**
     * The progress knows the chain as it was. Without the new number of steps the check for tasks that
     * must not run twice would pass over the appended ones.
     */
    private suspend fun adoptGrowth() {
        if (steps.size <= progress.totalSteps) return
        update { it.copy(totalSteps = steps.size, maxRetries = maxOf(it.maxRetries, attemptBudget())) }
    }

    /** Runs the tasks of a step at the same time, except those that succeeded in an earlier attempt. */
    private suspend fun runStep(index: Int, tasks: List<TaskRequest>): List<TaskAttempt> {
        val input = progress.stepOutput
        val done = progress
        return coroutineScope {
            tasks.mapIndexed { taskIndex, task ->
                async {
                    if (done.isTaskInStepCompleted(index, taskIndex)) {
                        return@async TaskAttempt.Ran(WorkerResult.Success())
                    }
                    val merged = if (task.mergeOutputFromPreviousStep && input != null) {
                        task.copy(inputJson = ChainInputMerger.merge(task.inputJson, input))
                    } else {
                        task
                    }
                    runTask(merged, index, done.retryCount).also { attempt ->
                        val success = (attempt as? TaskAttempt.Ran)?.result as? WorkerResult.Success ?: return@also
                        update { it.withCompletedTaskInStep(index, taskIndex).withTaskOutput(taskIndex, success.data) }
                    }
                }
            }.awaitAll()
        }
    }

    /** Ends the chain, or returns `null` if steps were appended since it was last read. */
    private suspend fun completed(): Result? = withContext(NonCancellable) {
        lock.withLock {
            if (isReplaced) return@withContext replaced()
            when (storage.endChainDefinition(chainId, steps.size)) {
                EndResult.GROWN -> return@withContext null
                // Ending it now would lose what may have been appended.
                EndResult.UNREADABLE -> return@withContext Result(NextChainResult.SKIPPED, runAgain = true)
                EndResult.ENDED -> {
                    isStarted = false
                    storage.deleteChainProgress(chainId)
                }
            }
        }
        Logger.i(LogTags.CHAIN, "Chain $chainId completed all ${steps.size} steps")
        KmpWorkManagerRuntime.notifyChainCompleted(
            TelemetryHook.ChainCompletedEvent(
                chainId = chainId,
                totalSteps = steps.size,
                platform = "ios",
                durationMs = started.elapsedNow().inWholeMilliseconds
            )
        )
        status = ExecutionStatus.SUCCESS
        Result(NextChainResult.SUCCESS, runAgain = false).also { ended = it }
    }

    private suspend fun failed(step: Int, results: List<WorkerResult?>, first: WorkerResult): Result {
        val message = when (first) {
            is WorkerResult.Failure -> first.message
            is WorkerResult.Retry -> "retry requested: ${first.reason}"
            is WorkerResult.Success -> null
        }
        return withContext(NonCancellable) {
            update { it.withFailure(step, message).withStepAttempt(step) }
            val isPermanent = results.any { (it as? WorkerResult.Failure)?.shouldRetry == false }
            val cap = (first as? WorkerResult.Retry)?.attemptCap ?: Int.MAX_VALUE
            val isOver = isPermanent || progress.hasExceededRetries() || progress.stepAttempts(step) >= cap
            status = if (isOver) ExecutionStatus.ABANDONED else ExecutionStatus.FAILURE
            failedStep = step
            error = message
            if (isOver) {
                Logger.e(LogTags.CHAIN, "Chain $chainId given up at step ${step + 1}: $message")
                discard()
            } else {
                val task = steps[step][results.indexOf(first)]
                val delay = (first as? WorkerResult.Retry)?.delayMs ?: backoffMs(task) ?: 0
                if (delay > 0) update { it.copy(retryAtMs = nowMs() + delay) }
                val attempt = "${progress.retryCount}/${progress.maxRetries}"
                Logger.w(LogTags.CHAIN, "Chain $chainId failed at step ${step + 1}, attempt $attempt: $message")
            }
            notifyFailed(willRetry = !isOver)
            Result(NextChainResult.FAILURE, runAgain = !isOver).also { ended = it }
        }
    }

    /** The backoff the caller asked for on the task that failed, if any. */
    private fun backoffMs(failed: TaskRequest): Long? {
        val constraints = failed.constraints ?: return null
        val meta = buildMap { putStandaloneConstraintMetadata(constraints) }
        return DynamicTaskDispatcher.retryBackoffDelayMs(meta, progress.retryCount)
    }

    private suspend fun deferred(tasks: List<TaskRequest>, reason: String): Result {
        Logger.i(LogTags.CHAIN, "Chain $chainId waits: $reason")
        val meta = tasks.mapNotNull { it.deadlineMs }.minOrNull()
            ?.let { mapOf(DynamicTaskDispatcher.META_DEADLINE_MS to "$it") }
        val delay = DynamicTaskDispatcher.constraintRecheckDelayMs(meta, nowMs())
        update { it.copy(recheckAtMs = nowMs() + delay) }
        return Result(NextChainResult.SKIPPED, runAgain = true)
    }

    private suspend fun timedOut(): Result {
        val step = progress.getNextStepIndex() ?: steps.lastIndex
        val message = "Chain timed out (${chainTimeoutMs}ms)"
        Logger.w(LogTags.CHAIN, "Chain $chainId: $message, ${progress.completedSteps.size}/${steps.size} steps done")
        update { it.withTimeout(step, message) }
        status = ExecutionStatus.TIMEOUT
        failedStep = step
        error = message
        notifyFailed(willRetry = true)
        return Result(NextChainResult.FAILURE, runAgain = true)
    }

    private suspend fun missedWindow(): Result {
        Logger.e(LogTags.CHAIN, "Chain $chainId is past the end of its window")
        discard()
        if (!isReplaced) storage.deleteTaskMetadata(chainId, periodic = false)
        TaskEventManager.emit(
            TaskCompletionEvent(
                taskName = "Chain-$chainId",
                success = false,
                message = "Deadline exceeded — windowed task ran after its latest time"
            )
        )
        status = ExecutionStatus.SKIPPED
        notifySkipped("DEADLINE_EXCEEDED")
        return Result(NextChainResult.FAILURE, runAgain = false)
    }

    private suspend fun abandon(reason: String): Result {
        Logger.e(LogTags.CHAIN, "Chain $chainId given up: $reason")
        status = ExecutionStatus.ABANDONED
        failedStep = progress.lastFailedStep
        error = reason
        discard()
        return Result(NextChainResult.FAILURE, runAgain = false)
    }

    /** The definition stays for inspection. Only REPLACE or a cancellation ends the quarantine. */
    private suspend fun quarantine(task: TaskRequest): Result {
        error = "QUARANTINED — ${task.workerClassName} is not idempotent and may have run already"
        Logger.e(LogTags.CHAIN, "Chain $chainId $error")
        status = ExecutionStatus.ABANDONED
        failedStep = progress.getNextStepIndex()
        // Under the lock: an append must see it.
        lock.withLock {
            updateLocked { it.copy(isQuarantined = true, isRunning = false, lastError = error) }
            storage.flushNow()
        }
        return Result(NextChainResult.FAILURE, runAgain = false)
    }

    private suspend fun discard() = withContext(NonCancellable) { lock.withLock { discardLocked() } }

    private suspend fun discardLocked() {
        isStarted = false
        if (isReplaced) return
        storage.deleteChainDefinition(chainId)
        storage.deleteChainProgress(chainId)
    }

    /** This attempt did not crash, so it must not count as one. */
    private suspend fun leave() {
        // Without a definition the chain was cancelled meanwhile, and its progress is gone for good.
        if (!isStarted || !storage.chainExists(chainId)) return
        update { it.copy(isRunning = false, crashAttemptCount = minOf(it.crashAttemptCount, crashesBefore)) }
        storage.flushNow()
    }

    /** The chain that this run was for is gone. If there is another, it goes back to the queue. */
    private fun replaced(): Result {
        Logger.w(LogTags.CHAIN, "Chain $chainId was replaced or cancelled while it ran")
        return Result(NextChainResult.SKIPPED, runAgain = true)
    }

    private suspend fun update(change: (ChainProgress) -> ChainProgress) = withContext(NonCancellable) {
        lock.withLock { updateLocked(change) }
    }

    private suspend fun updateLocked(change: (ChainProgress) -> ChainProgress) = mutex.withLock {
        progress = change(progress)
        if (!isReplaced) storage.saveChainProgress(progress)
    }

    /**
     * `Constraints.maxRetries` is per task and the budget is for the chain, so the most tolerant task
     * decides. N retries are N + 1 attempts, as on Android.
     */
    private fun attemptBudget(): Int =
        steps.flatten().mapNotNull { it.constraints?.maxRetries }.filter { it >= 0 }.maxOrNull()?.let(::attemptCapFor)
            ?: ChainProgress.DEFAULT_MAX_RETRIES

    private fun notifyFailed(willRetry: Boolean) = KmpWorkManagerRuntime.notifyChainFailed(
        TelemetryHook.ChainFailedEvent(
            chainId = chainId,
            failedStep = failedStep ?: 0,
            platform = "ios",
            error = error ?: "Unknown failure",
            retryCount = progress.retryCount,
            willRetry = willRetry
        )
    )

    private fun notifySkipped(reason: String) = KmpWorkManagerRuntime.notifyChainSkipped(
        TelemetryHook.ChainSkippedEvent(chainId = chainId, platform = "ios", reason = reason)
    )

    @Suppress("TooGenericExceptionCaught") // The store is the app's. A chain must not fail because of it.
    private suspend fun saveHistory() {
        val status = status ?: return
        val record = ExecutionRecord(
            id = NSUUID().UUIDString,
            chainId = chainId,
            status = status,
            startedAtMs = startedAtMs,
            endedAtMs = nowMs(),
            durationMs = started.elapsedNow().inWholeMilliseconds,
            totalSteps = steps.size,
            completedSteps = progress.completedSteps.size,
            failedStep = failedStep,
            errorMessage = error,
            retryCount = progress.retryCount,
            platform = "ios",
            workerClassNames = steps.flatten().map { it.workerClassName }
        )
        try {
            KmpWorkManagerRuntime.executionHistoryStore?.save(record)
        } catch (e: Exception) {
            Logger.w(LogTags.CHAIN, "Cannot save the history of chain $chainId: ${e.message}")
        }
    }

    /** Later tasks win where two tasks of a step return the same key, whichever finished first. */
    private fun ChainProgress.mergedTaskOutputs(): JsonObject? = taskOutputs.entries.sortedBy { it.key }
        .takeIf { it.isNotEmpty() }
        ?.fold(emptyMap<String, kotlinx.serialization.json.JsonElement>()) { all, (_, output) -> all + output }
        ?.let(::JsonObject)

    private fun ChainProgress.withTaskOutput(task: Int, output: JsonObject?) =
        if (output == null) this else copy(taskOutputs = taskOutputs + (task to output))

    private fun nowMs() = (NSDate().timeIntervalSince1970 * 1000).toLong()
}
