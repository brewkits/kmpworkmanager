@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.attemptCapFor
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import platform.Foundation.NSDate
import platform.Foundation.NSLock
import platform.Foundation.timeIntervalSince1970

/**
 * One run of a standalone task: the same for a task from the dynamic queue and for one with its own
 * identifier in Info.plist. It decides whether the task may run now, runs it, and saves what is next.
 * The caller asks iOS for it.
 */
internal class TaskRun(
    private val taskId: String,
    private val storage: IosFileStorage,
    private val executor: SingleTaskExecutor,
    private val networkStateProvider: IosNetworkStateProvider
) {
    enum class Next {
        /** Nothing is left to do. */
        DONE,

        /** The task has to run again, or could not run yet. */
        AGAIN,

        /** A periodic task has run and waits for its next period. */
        NEXT_PERIOD,

        /** The task was cancelled or scheduled anew meanwhile, and this run has no say in it any more. */
        TAKEN_OVER
    }

    /** [result] is `null` if the worker did not run. */
    class Result(val next: Next, val result: WorkerResult? = null)

    private var isPeriodic = false
    private var saved: Map<String, String> = emptyMap()

    /** Throws only if the caller is cancelled. Then the task is to run again. */
    @Suppress("SwallowedException") // Only the cancellation of the task itself, which the log and the result say.
    suspend fun run(): Result {
        val job = Job(currentCoroutineContext()[Job])
        val entry = TaskRuns.start(storage.runKey(taskId), job)
        try {
            prepare(entry)?.let { return it }
            val attempt = saved[DynamicTaskDispatcher.META_ATTEMPT_COUNT]?.toIntOrNull() ?: 1
            val result = withContext(job) {
                executor.execute(worker, input, SingleTaskExecutor.DEFAULT_TIMEOUT_MS, taskId, attempt - 1)
            }
            // The result is there, so it counts even if the caller is stopped right now.
            return withContext(NonCancellable) { Result(settle(entry, result), result) }
        } catch (e: CancellationException) {
            // Not a crash: the caller was stopped, or somebody cancelled the task.
            withContext(NonCancellable) { save(entry, saved) }
            currentCoroutineContext().ensureActive()
            Logger.i(LogTags.SCHEDULER, "Task '$taskId' was cancelled while it was running")
            return Result(Next.TAKEN_OVER)
        } finally {
            TaskRuns.end(storage.runKey(taskId), entry)
            job.complete()
        }
    }

    private var worker = ""
    private var input: String? = null

    /** Returns a result if the task must not run now. */
    @Suppress("ReturnCount") // One reason after the other.
    private suspend fun prepare(entry: TaskRuns.Entry): Result? {
        val meta = IosBackgroundTaskHandler.resolveTaskMetadata(taskId, storage)
        if (meta == null) {
            if (storage.isTaskMetadataUnreadable(taskId)) {
                Logger.e(LogTags.SCHEDULER, "Cannot read task '$taskId' now, trying again later")
                return Result(Next.AGAIN)
            }
            Logger.i(LogTags.SCHEDULER, "Task '$taskId' has no metadata, it is finished or cancelled")
            return Result(Next.DONE)
        }
        worker = meta.workerClassName
        input = meta.inputJson
        isPeriodic = meta.isPeriodic
        saved = meta.rawMeta.orEmpty()
        val now = nowMs()

        // A periodic task has no deadline: it would be a delayed cancel.
        val deadline = if (isPeriodic) null else deadlineMs(saved)
        if (deadline != null && now > deadline) return missedDeadline(entry, now - deadline)

        val notBefore = notBeforeMs(saved)
        if (notBefore != null && now < notBefore) {
            Logger.d(LogTags.SCHEDULER, "Task '$taskId' is due in ${notBefore - now} ms")
            return Result(Next.AGAIN)
        }

        val violation = StandaloneConstraintGuard.violationReason(saved, networkStateProvider)
        if (violation != null) {
            Logger.i(LogTags.SCHEDULER, "Task '$taskId' has to wait: $violation")
            return Result(if (save(entry, deferred(saved, now))) Next.AGAIN else Next.TAKEN_OVER)
        }

        // LIFECYCLE: written before the worker runs, taken back when the run ends in any orderly way. What
        //            is left was written by runs during which the app died.
        val crashes = saved[META_CRASH_COUNT]?.toIntOrNull() ?: 0
        if (crashes >= ChainProgress.MAX_CRASH_ATTEMPTS) return crashedTooOften(entry, crashes)
        val started = saved + (META_CRASH_COUNT to "${crashes + 1}")
        return if (save(entry, started)) null else Result(Next.TAKEN_OVER)
    }

    private suspend fun missedDeadline(entry: TaskRuns.Entry, lateMs: Long): Result {
        Logger.w(LogTags.SCHEDULER, "Task '$taskId' is $lateMs ms too late and will not run")
        if (!delete(entry)) return Result(Next.TAKEN_OVER)
        TaskEventManager.emit(TaskCompletionEvent(worker, false, "Deadline exceeded — task skipped"))
        return Result(Next.DONE)
    }

    private suspend fun crashedTooOften(entry: TaskRuns.Entry, crashes: Int): Result {
        val message = "The app ended $crashes times in a row while this task was running"
        Logger.e(LogTags.SCHEDULER, "Task '$taskId' is given up for now: $message")
        val next = settle(entry, WorkerResult.Failure(message))
        if (next != Next.TAKEN_OVER) TaskEventManager.emit(TaskCompletionEvent(worker, false, message))
        return Result(next)
    }

    private fun settle(entry: TaskRuns.Entry, result: WorkerResult): Next {
        val now = nowMs()
        val next = if (isPeriodic) afterPeriod(saved, now) else afterResult(taskId, saved, result, now)
        return when {
            !(if (next == null) delete(entry) else save(entry, next)) -> Next.TAKEN_OVER
            next == null -> Next.DONE
            else -> if (isPeriodic) Next.NEXT_PERIOD else Next.AGAIN
        }
    }

    private fun save(entry: TaskRuns.Entry, meta: Map<String, String>): Boolean = TaskRuns.write(entry) {
        if (meta.isNotEmpty()) storage.saveTaskMetadata(taskId, meta, isPeriodic)
    }

    private fun delete(entry: TaskRuns.Entry): Boolean =
        TaskRuns.write(entry) { storage.deleteTaskMetadata(taskId, isPeriodic) }

    companion object {
        /**
         * Epoch time before which the task must not run: its delay, the start of its window, or its next
         * period. A BGTask is for whatever is in the queue, so iOS cannot know this.
         */
        // LIFECYCLE: written by NativeTaskScheduler for every schedule that starts in the future, and for a
        //            periodic task by [afterPeriod]. Stays with a one-time task until it is deleted.
        const val META_NOT_BEFORE_MS = "kmpNotBeforeMs"

        const val META_CRASH_COUNT = "kmpCrashCount"

        private const val MIN_PERIOD_DELAY_MS = 60_000L

        fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

        private fun Map<String, String>.long(key: String): Long? = get(key)?.toLongOrNull()

        /** When the task may run, or `null` if at any time. */
        fun notBeforeMs(meta: Map<String, String>): Long? = listOfNotNull(
            meta.long(META_NOT_BEFORE_MS),
            meta.long(DynamicTaskDispatcher.META_NEXT_RETRY_EARLIEST_MS)
        ).maxOrNull()

        /** When it is worth waking the app for the task, or `null` if right away. */
        fun wakeAtMs(meta: Map<String, String>): Long? = listOfNotNull(
            notBeforeMs(meta),
            meta.long(DynamicTaskDispatcher.META_CONSTRAINT_RECHECK_MS)
        ).maxOrNull()

        fun deadlineMs(meta: Map<String, String>): Long? = listOfNotNull(
            meta.long(DynamicTaskDispatcher.META_DEADLINE_MS),
            meta.long(IosBackgroundTaskHandler.META_WINDOW_LATEST)
        ).minOrNull()

        /** A constraint is not met. That costs no attempt, because the worker did not run. */
        fun deferred(meta: Map<String, String>, nowMs: Long): Map<String, String> {
            val recheckAt = nowMs + DynamicTaskDispatcher.constraintRecheckDelayMs(meta, nowMs)
            return meta + (DynamicTaskDispatcher.META_CONSTRAINT_RECHECK_MS to "$recheckAt")
        }

        /**
         * The metadata of a one-time task for its next attempt, or `null` if there is none.
         *
         * The attempts, including the first one, are limited by [WorkerResult.Retry.attemptCap], else by
         * `Constraints.maxRetries`, else by [DynamicTaskDispatcher.DEFAULT_ATTEMPT_CAP].
         */
        @Suppress("ReturnCount") // One for each way a task can be over.
        fun afterResult(
            id: String,
            meta: Map<String, String>,
            result: WorkerResult,
            nowMs: Long
        ): Map<String, String>? {
            val retry = result as? WorkerResult.Retry
            val reason = when (result) {
                is WorkerResult.Success -> return null
                is WorkerResult.Failure -> if (result.shouldRetry) result.message else return null
                is WorkerResult.Retry -> result.reason
            }
            val attempt = meta[DynamicTaskDispatcher.META_ATTEMPT_COUNT]?.toIntOrNull() ?: 1
            val cap = retry?.attemptCap
                ?: meta[DynamicTaskDispatcher.META_MAX_RETRIES]?.toIntOrNull()?.let(::attemptCapFor)
                ?: DynamicTaskDispatcher.DEFAULT_ATTEMPT_CAP
            if (attempt >= cap) {
                Logger.w(LogTags.SCHEDULER, "Task '$id' is given up after $attempt attempt(s): $reason")
                return null
            }
            // The worker's own delay wins, then the backoff that the caller asked for.
            val delay = retry?.delayMs ?: DynamicTaskDispatcher.retryBackoffDelayMs(meta, attempt)
            Logger.i(LogTags.SCHEDULER, "Task '$id' runs again, attempt ${attempt + 1}/$cap, delay $delay ms: $reason")
            return buildMap {
                putAll(meta - transientKeys)
                put(DynamicTaskDispatcher.META_ATTEMPT_COUNT, "${attempt + 1}")
                if (delay != null) put(DynamicTaskDispatcher.META_NEXT_RETRY_EARLIEST_MS, "${nowMs + delay}")
            }
        }

        /** The metadata of a periodic task for its next period, or `null` if it has no interval. */
        private fun afterPeriod(meta: Map<String, String>, nowMs: Long): Map<String, String>? {
            val interval = meta.long("intervalMs")?.takeIf { it > 0 } ?: return null
            val next = nextPeriodMs(meta.long("anchoredStartMs"), interval, nowMs)
            return meta - transientKeys + (META_NOT_BEFORE_MS to "$next")
        }

        private val transientKeys = setOf(
            META_CRASH_COUNT,
            DynamicTaskDispatcher.META_CONSTRAINT_RECHECK_MS,
            DynamicTaskDispatcher.META_NEXT_RETRY_EARLIEST_MS
        )

        /**
         * The next multiple of the interval, counted from the first run, so that delays by iOS do not add up.
         * At most one interval away, in case the clock was set back.
         */
        fun nextPeriodMs(anchorMs: Long?, intervalMs: Long, nowMs: Long): Long {
            val elapsed = nowMs - (anchorMs ?: nowMs)
            val delay = if (elapsed >= 0) intervalMs - elapsed % intervalMs else -elapsed
            return nowMs + delay.coerceAtLeast(MIN_PERIOD_DELAY_MS).coerceAtMost(maxOf(intervalMs, MIN_PERIOD_DELAY_MS))
        }
    }
}

/**
 * The standalone tasks running in this process, so that a task can be cancelled or scheduled anew while it
 * runs. The old run must then leave the files alone, which belong to the new schedule.
 */
internal object TaskRuns {
    class Entry(val job: Job) {
        var isTakenOver = false
    }

    private val lock = NSLock()
    private val running = mutableMapOf<String, Entry>()

    private fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    fun start(key: String, job: Job): Entry = locked { Entry(job).also { running[key] = it } }

    fun end(key: String, entry: Entry) = locked { if (running[key] === entry) running.remove(key) }

    fun isRunning(key: String): Boolean = locked { key in running }

    /** Does [block] unless the task was taken over. [takeOver] cannot come in between. */
    fun write(entry: Entry, block: () -> Unit): Boolean = locked {
        if (!entry.isTakenOver) block()
        !entry.isTakenOver
    }

    /** From now on the running task changes nothing any more. With [stop] it is cancelled too. */
    fun takeOver(key: String, stop: Boolean) {
        val job = locked { running[key]?.also { it.isTakenOver = true }?.job }
        if (stop) job?.cancel()
    }
}
