package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkRequest
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

import androidx.work.OneTimeWorkRequestBuilder
import dev.brewkits.kmpworkmanager.utils.BackoffJitter

/**
 * Android implementation of BackgroundTaskScheduler using WorkManager.
 */
open class NativeTaskScheduler(private val context: Context) : BackgroundTaskScheduler {

    private val workManager = WorkManager.getInstance(context)

    init {
        // Clean up any leaked overflow JSON files from previous crashed sessions
        cleanupZombieInputFiles(context)
    }

    companion object {
        const val TAG_KMP_TASK = "kmp-worker-task"
        const val KEY_INPUT_JSON_FILE = "inputJsonFile"
        private val chainMutex = Mutex()
        private const val ENQUEUE_ID_LENGTH = 8
        // Retry ceiling stamped from Constraints.maxRetries and read back by BaseKmpWorker.
        // Absent → treated as -1 (uncapped). WorkManager has no native max-retry API.
        const val KEY_MAX_RETRIES = "maxRetries"
        // Chain identity, stamped per-step by enqueueChain()/createWorkRequest() and read back
        // by BaseKmpWorker to populate TelemetryHook events and ExecutionRecord. Namespaced
        // (kmp_ prefix) rather than a bare key because WorkContinuation.then() merges a
        // prerequisite step's outputData into the next step's inputData via the default
        // OverwritingInputMerger — a user worker whose own outputData happened to use a bare key
        // would silently clobber this stamp for step 2+.
        const val KEY_CHAIN_ID = "kmp_chain_id"
        const val KEY_STEP_INDEX = "kmp_step_index"
        const val KEY_TOTAL_STEPS = "kmp_total_steps"
        // Per-task deadline: Unix epoch ms. BaseKmpWorker checks this before calling doWork().
        const val KEY_DEADLINE_MS = "kmp_deadline_ms"
        // InputMerger: flag indicating the previous step's output should be merged into inputJson.
        const val KEY_MERGE_PREVIOUS_OUTPUT = "kmp_merge_previous_output"
        /**
         * InputMerger transport key. [BaseKmpWorker] writes the worker's
         * `WorkerResult.Success.data` here as a JSON string on success; WorkManager's default
         * `OverwritingInputMerger` then copies it into the next chain step's `inputData`,
         * where [BaseKmpWorker] reads it back if that step set [KEY_MERGE_PREVIOUS_OUTPUT].
         *
         * Namespaced for the same reason as [KEY_CHAIN_ID]: everything a prerequisite emits
         * lands in the successor's input, so a bare key could be clobbered by a user worker.
         */
        const val KEY_STEP_OUTPUT = "kmp_step_output"
        internal const val OVERFLOW_THRESHOLD_BYTES = 8192 // 8 KB

        /**
         * WorkManager's hard ceiling on one serialized [androidx.work.Data]
         * (`androidx.work.Data.MAX_DATA_BYTES`). Mirrored here rather than referenced because
         * the constant is not public API.
         */
        internal const val MAX_WORK_DATA_BYTES = 10240

        /**
         * WorkManager's floor on a periodic task's flex window
         * (`PeriodicWorkRequest.MIN_PERIODIC_FLEX_MILLIS`). Mirrored rather than referenced so
         * the clamp and the warning that reports it cannot drift apart.
         */
        internal const val MIN_FLEX_MS = 5 * 60 * 1000L

        /**
         * Spill threshold for a **chain step's** `inputJson`, and the ceiling
         * [BaseKmpWorker] applies to a chain step's forwarded output. Together they are the
         * shared budget the two sides of a chain hop have to live inside.
         *
         * **Why they are smaller than [OVERFLOW_THRESHOLD_BYTES].** A chain step's input and
         * its predecessor's output do not travel separately: WorkManager's `WorkerWrapper`
         * merges every prerequisite's `outputData` into the successor's `inputData` through
         * an `InputMerger` before the worker runs, and `InputMerger.merge` ends in
         * `Data.Builder.build()`, which enforces [MAX_WORK_DATA_BYTES]. Checking the two
         * halves independently against 8 KB let a perfectly legal pair — measured at 8 506
         * and 8 222 bytes — meet at 16 KB and blow the cap. The chain then died inside
         * WorkerWrapper with `IllegalStateException: Data cannot occupy more than 10240 bytes
         * when serialized`, before the successor's `doWork` was ever called, so no worker
         * code could observe or report it.
         *
         * The merge is unconditional: it happens for every chained step, whether or not the
         * step set [KEY_MERGE_PREVIOUS_OUTPUT] (that flag only tells [BaseKmpWorker] whether
         * to *read* the merged value). So the budget applies to all chain steps.
         *
         * **Why the split is lopsided.** Input over budget spills losslessly to a
         * file; output over budget is dropped (see [BaseKmpWorker]'s `buildStepOutputData`
         * for why spilling output has no owner to clean it up). Output therefore gets the
         * larger share — the aim is to drop as little as possible. The 2 048 left over covers
         * key names, the chain stamps, and serialization overhead, measured at ~314 bytes for
         * a typical step; standalone tasks are unaffected and keep the full 8 KB.
         */
        internal const val CHAIN_STEP_INPUT_BUDGET_BYTES = 2048
        internal const val CHAIN_STEP_OUTPUT_BUDGET_BYTES = 6144

        /**
         * Hard ceiling on the `inputJson` an exact alarm's [AlarmStore.save] will persist.
         *
         * [AlarmStore] always writes the FULL `inputJson` string into `SharedPreferences` so the
         * value survives a reboot (see [AlarmStore]'s class doc). That design has no
         * upper bound of its own — an unusually large `inputJson` would previously be written
         * as-is, growing the single `SharedPreferences` XML file every exact-alarm task
         * shares (bloating parse/write time for ALL of them, not just the large one). 200 KB
         * is generous for the input-JSON use case this trigger type targets (a small payload
         * describing what to do) while still catching a clearly-pathological value before it
         * reaches persistent storage.
         */
        private const val MAX_ALARM_PERSISTED_INPUT_JSON_BYTES = 200_000
        private val cleanupStarted = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * Resets the cleanup flag. Used only for testing.
         */
        internal fun resetCleanupStartedForTesting() {
            cleanupStarted.set(false)
        }

        /**
         * Deletes overflow input files that no waiting work needs, once per process, on
         * `Dispatchers.IO`. See [OverflowFileRegistry.deleteOrphans].
         */
        fun cleanupZombieInputFiles(context: Context) {
            if (cleanupStarted.getAndSet(true)) return
            CoroutineScope(Dispatchers.IO).launch { OverflowFileRegistry.deleteOrphans(context) }
        }
    }

    /**
     * True when unique work named [id] already exists in a non-terminal state
     * (`ENQUEUED`/`RUNNING`/`BLOCKED`) — i.e. exactly the situation in which WorkManager's
     * `ExistingWorkPolicy.KEEP` will discard an incoming request.
     *
     * **Why this has to be asked BEFORE the request is built (v3.5.0).** Building a request
     * is not side-effect-free: for an `inputJson` over [OVERFLOW_THRESHOLD_BYTES],
     * `buildWorkData` spills the payload to a file and calls
     * `OverflowFileRegistry.register`, which deletes whatever overflow file the id was
     * previously pointing at. Under `KEEP` that stale file belongs to the task WorkManager
     * is about to keep, so the kept task's payload was destroyed before it ever ran —
     * `BaseKmpWorker.resolveInputJson` then logged "Overflow input file missing" and handed
     * the worker `null`, surfacing as a confusing `Failure("Input is null")` rather than as
     * the payload loss it actually was. `scheduleExactAlarm` never had this problem because
     * it has always short-circuited KEEP first; this brings the WorkManager paths in line.
     *
     * **Known race, deliberately accepted:** the existing work can finish between this check
     * and the enqueue, in which case the incoming request is skipped where WorkManager would
     * have accepted it. The window is small, the same one `scheduleExactAlarm`'s equivalent
     * guard has always had, and its failure mode (one skipped re-schedule under KEEP, whose
     * whole contract is "there is already one of these, do nothing") is far milder than
     * silently emptying a live task's input.
     */
    private suspend fun hasPendingUniqueWork(id: String): Boolean = try {
        workManager.getWorkInfosForUniqueWork(id).await().any { !it.state.isFinished }
    } catch (e: Exception) {
        // Never let a WorkManager query failure block scheduling: fall through to the normal
        // path, which is what happened before this guard existed.
        Logger.w(LogTags.SCHEDULER, "KEEP pre-check failed for '$id', proceeding: ${e.message}")
        false
    }

    /** Whether [id] is the name of periodic work that goes on. */
    private suspend fun hasPeriodicWork(id: String): Boolean =
        workManager.getWorkInfosForUniqueWork(id).await().any { it.periodicityInfo != null && !it.state.isFinished }

    /** Not work that is running: that may be the worker which sets the alarm. */
    private suspend fun cancelWaitingWork(id: String) {
        val states = workManager.getWorkInfosForUniqueWork(id).await().map { it.state }
        if (WorkInfo.State.RUNNING !in states && states.any { !it.isFinished }) {
            workManager.cancelUniqueWork(id).result.await()
            OverflowFileRegistry.consumeAndDelete(context, id)
            OverflowFileRegistry.consumeAndDeleteForChain(context, id)
        }
    }

    /** Waits until WorkManager has stored the work. Before that the app may end, or the disk may be full. */
    @Suppress("TooGenericExceptionCaught") // Whatever the database throws.
    private suspend fun Operation.isStored(id: String): Boolean = try {
        result.await()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logger.e(LogTags.SCHEDULER, "WorkManager could not store '$id'", e)
        false
    }

    private suspend fun Operation.toScheduleResult(id: String): ScheduleResult =
        if (isStored(id)) ScheduleResult.ACCEPTED else ScheduleResult.REJECTED_OS_POLICY

    @OptIn(AndroidOnly::class)
    override suspend fun enqueue(
        id: String,
        trigger: TaskTrigger,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        tags: Set<String>,
        deadlineMs: Long?
    ): ScheduleResult {
        // Before anything is touched: APPEND adds steps to a chain, and a task has none.
        if (policy == ExistingPolicy.APPEND) {
            Logger.e(LogTags.SCHEDULER, "Task '$id': ExistingPolicy.APPEND is for chains only, use enqueueChain")
            return ScheduleResult.REJECTED_OS_POLICY
        }
        // Carries the standalone task's tags/deadline down the same path chain steps use,
        // so `enqueue(tags = ...)` and `TaskRequest(tags = ...)` are stamped identically.
        val taskMeta = TaskRequest(
            workerClassName = workerClassName,
            inputJson = inputJson,
            constraints = constraints,
            tags = tags,
            deadlineMs = deadlineMs
        )

        if (trigger is TaskTrigger.Exact && deadlineMs != null) {
            Logger.w(LogTags.SCHEDULER, "Task '$id': deadlineMs has no effect on an exact alarm")
        }

        // One id is one task, whether AlarmManager or WorkManager has it. With KEEP and a pending task return
        // before building the request, because that has destructive side effects on the kept task's file.
        val hasAlarm = AlarmStore.find(context, id)?.let { it.atEpochMillis > System.currentTimeMillis() } == true
        if (policy == ExistingPolicy.KEEP && (hasAlarm || hasPendingUniqueWork(id))) {
            Logger.i(
                LogTags.SCHEDULER,
                "Task '$id' already pending and policy is KEEP — keeping the existing task, " +
                    "discarding this request (its input is left untouched)."
            )
            return ScheduleResult.ACCEPTED
        }
        if (trigger is TaskTrigger.Exact) cancelWaitingWork(id) else if (hasAlarm) cancelAlarm(id)

        val result = when (trigger) {
            is TaskTrigger.Exact -> scheduleExactAlarm(id, trigger, workerClassName, inputJson, tags)
            is TaskTrigger.Periodic -> schedulePeriodicWork(id, trigger, workerClassName, constraints, inputJson, policy, taskMeta)
            is TaskTrigger.ContentUri -> scheduleContentUriWork(id, trigger, workerClassName, constraints, inputJson, policy, taskMeta)
            is TaskTrigger.Windowed -> {
                val now = System.currentTimeMillis()
                if (trigger.latest < now) {
                    Logger.w(LogTags.SCHEDULER, "Windowed task '$id' rejected: deadline already passed")
                    ScheduleResult.DEADLINE_ALREADY_PASSED
                } else {
                    val delayMs = (trigger.earliest - now).coerceAtLeast(0L)
                    val updatedConstraints = constraints.copy()
                    // A Windowed trigger's `latest` IS a deadline, so honour it as one even when
                    // the caller passed no explicit deadlineMs. WorkManager cannot enforce
                    // `latest` itself; stamping it here lets BaseKmpWorker skip a run the OS
                    // delayed past the window (iOS ChainExecutor already does this for chains).
                    scheduleOneTimeWork(
                        id, TaskTrigger.OneTime(initialDelayMs = delayMs),
                        workerClassName, updatedConstraints, inputJson, policy,
                        taskMeta.copy(deadlineMs = deadlineMs ?: trigger.latest)
                    )
                }
            }
            is TaskTrigger.OneTime -> scheduleOneTimeWork(id, trigger, workerClassName, constraints, inputJson, policy, taskMeta)
        }

        if (result == ScheduleResult.ACCEPTED) {
            val delayMs = when (trigger) {
                is TaskTrigger.OneTime -> trigger.initialDelayMs
                is TaskTrigger.Periodic -> trigger.initialDelayMs
                is TaskTrigger.Windowed -> (trigger.earliest - System.currentTimeMillis()).coerceAtLeast(0L)
                is TaskTrigger.Exact -> (trigger.atEpochMillis - System.currentTimeMillis()).coerceAtLeast(0L)
                else -> 0L
            }
            KmpWorkManagerRuntime.notifyTaskScheduled(
                TelemetryHook.TaskScheduledEvent(
                    taskId = id,
                    taskName = workerClassName,
                    triggerType = trigger::class.simpleName ?: "Unknown",
                    initialDelayMs = delayMs,
                    platform = "android"
                )
            )
        }
        
        return result
    }

    private suspend fun scheduleOneTimeWork(
        id: String,
        trigger: TaskTrigger.OneTime,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        taskMeta: TaskRequest? = null
    ): ScheduleResult {
        Logger.i(LogTags.SCHEDULER, "Scheduling one-time task - ID: '$id', Delay: ${trigger.initialDelayMs}ms")

        val workManagerPolicy = when (policy) {
            ExistingPolicy.KEEP -> ExistingWorkPolicy.KEEP
            ExistingPolicy.REPLACE,
            ExistingPolicy.UPDATE -> ExistingWorkPolicy.REPLACE  // UPDATE has no meaning for one-time tasks
            ExistingPolicy.APPEND -> error("enqueue() refuses APPEND")
        }

        val wmConstraints = buildWorkManagerConstraints(constraints)
        val workRequest = try {
            Logger.d(LogTags.SCHEDULER, "Building request for $workerClassName")
            buildOneTimeWorkRequest(
                id, workerClassName, constraints, inputJson,
                "one-time", trigger.initialDelayMs, wmConstraints,
                task = taskMeta
            )
        } catch (e: IllegalArgumentException) {
            Logger.e(LogTags.SCHEDULER, "Rejecting one-time task '$id': ${e.message}", e)
            return ScheduleResult.REJECTED_OS_POLICY
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "Rejecting one-time task '$id' due to unexpected error", e)
            return ScheduleResult.REJECTED_OS_POLICY
        }

        return workManager.enqueueUniqueWork(id, workManagerPolicy, workRequest).toScheduleResult(id)
    }

    private suspend fun schedulePeriodicWork(
        id: String,
        trigger: TaskTrigger.Periodic,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        taskMeta: TaskRequest? = null
    ): ScheduleResult {
        val intervalMs = trigger.intervalMs
        // WorkManager requires flexMs >= 5 min. Default to half the interval when not specified.
        // Clamp between the OS minimum and the interval (flex > interval is nonsensical).
        // If runImmediately is true, we use the full interval as flexMs to allow immediate execution.
        val effectiveFlexMs = resolveFlexMs(id, trigger, intervalMs)

        // When runImmediately = false and no explicit delay is set, defer first run by one
        // full interval. This eliminates the workaround of setting initialDelayMs = intervalMs.
        val effectiveInitialDelayMs = if (!trigger.runImmediately && trigger.initialDelayMs == 0L) {
            intervalMs
        } else {
            trigger.initialDelayMs
        }

        Logger.i(LogTags.SCHEDULER, "Scheduling periodic task - ID: '$id', Interval: ${intervalMs}ms, " +
            "Flex: ${effectiveFlexMs}ms, EffectiveInitialDelay: ${effectiveInitialDelayMs}ms, runImmediately: ${trigger.runImmediately}")

        val workManagerPolicy = when (policy) {
            ExistingPolicy.KEEP -> androidx.work.ExistingPeriodicWorkPolicy.KEEP
            ExistingPolicy.REPLACE -> androidx.work.ExistingPeriodicWorkPolicy.REPLACE
            // UPDATE: preserve the existing schedule interval — only constraints/input change.
            // Requires WorkManager 2.8+. Safe to use: minSdk for this lib is API 26 (WM 2.7 era)
            // but WM 2.8 is pulled transitively via androidx.work:work-runtime:2.8+.
            ExistingPolicy.UPDATE -> androidx.work.ExistingPeriodicWorkPolicy.UPDATE
            ExistingPolicy.APPEND -> error("enqueue() refuses APPEND")
        }

        val wmConstraints = buildWorkManagerConstraints(constraints)

        val workData = try {
            buildPeriodicWorkData(workerClassName, inputJson)
        } catch (e: IllegalArgumentException) {
            Logger.e(LogTags.SCHEDULER, "Rejecting periodic task '$id': ${e.message}")
            return ScheduleResult.REJECTED_OS_POLICY
        }

        // Wrapped in try-catch to match scheduleOneTimeTask/scheduleContentUriWork — an
        // invalid Constraints/backoff combination should reject gracefully with
        // REJECTED_OS_POLICY, not throw out of this suspend enqueue() call.
        try {
            val workerClass = if (constraints.isHeavyTask) KmpHeavyWorker::class.java else KmpWorker::class.java
            val builder = PeriodicWorkRequest.Builder(
                workerClass,
                intervalMs, TimeUnit.MILLISECONDS,
                effectiveFlexMs, TimeUnit.MILLISECONDS
            )
                .setInitialDelay(effectiveInitialDelayMs, TimeUnit.MILLISECONDS)
                .setConstraints(wmConstraints)
                .setInputData(workData)
                .applyBackoff(constraints)
                .addTag(TAG_KMP_TASK)
                .addTag("type-periodic")
                .addTag("id-$id")
                .addTag("worker-$workerClassName")

            // Same "user-" namespacing as one-time work so cancelByTag() resolves periodic tasks too.
            taskMeta?.tags?.forEach { builder.addTag("user-$it") }

            // NOTE: deadlineMs is deliberately NOT stamped for periodic work. A deadline is a
            // one-shot concept ("skip if it hasn't started by T"); applied to a recurring task it
            // would permanently disable every future run once T passes, which is a cancel, not a
            // deadline. Callers wanting that should cancel the task instead.
            if (taskMeta?.deadlineMs != null) {
                Logger.w(
                    LogTags.SCHEDULER,
                    "Periodic task '$id' declared deadlineMs — ignored. A deadline would silently kill " +
                        "every run after it elapses; cancel the task instead."
                )
            }

            return enqueuePeriodic(id, workManagerPolicy, builder.build())
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            Logger.e(LogTags.SCHEDULER, "Rejecting periodic task '$id': ${e.message}", e)
            return ScheduleResult.REJECTED_OS_POLICY
        } catch (e: Exception) {
            Logger.e(LogTags.SCHEDULER, "Rejecting periodic task '$id' due to unexpected error", e)
            return ScheduleResult.REJECTED_OS_POLICY
        }
    }

    private suspend fun enqueuePeriodic(
        id: String,
        policy: androidx.work.ExistingPeriodicWorkPolicy,
        request: PeriodicWorkRequest
    ): ScheduleResult {
        val replace = androidx.work.ExistingPeriodicWorkPolicy.REPLACE
        val isStored = workManager.enqueueUniquePeriodicWork(id, policy, request).isStored(id)
        if (isStored || policy == replace) {
            return if (isStored) ScheduleResult.ACCEPTED else ScheduleResult.REJECTED_OS_POLICY
        }
        // WorkManager refuses to UPDATE a one-time task to a periodic one.
        return workManager.enqueueUniquePeriodicWork(id, replace, request).toScheduleResult(id)
    }

    @OptIn(AndroidOnly::class)
    private suspend fun scheduleContentUriWork(
        id: String,
        trigger: TaskTrigger.ContentUri,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        taskMeta: TaskRequest? = null
    ): ScheduleResult {
        val workManagerPolicy = when (policy) {
            ExistingPolicy.KEEP -> ExistingWorkPolicy.KEEP
            ExistingPolicy.REPLACE,
            ExistingPolicy.UPDATE -> ExistingWorkPolicy.REPLACE
            ExistingPolicy.APPEND -> error("enqueue() refuses APPEND")
        }

        val wmConstraints = buildWorkManagerConstraints(constraints) { builder ->
            builder.addContentUriTrigger(
                android.net.Uri.parse(trigger.uriString),
                trigger.triggerForDescendants
            )
        }

        val workRequest = try {
            buildOneTimeWorkRequest(
                id, workerClassName, constraints, inputJson,
                "content-uri", 0L, wmConstraints,
                task = taskMeta
            )
        } catch (e: IllegalArgumentException) {
            return ScheduleResult.REJECTED_OS_POLICY
        }

        return workManager.enqueueUniqueWork(id, workManagerPolicy, workRequest).toScheduleResult(id)
    }

    @OptIn(AndroidOnly::class)
    private fun scheduleExactAlarm(
        id: String,
        trigger: TaskTrigger.Exact,
        workerClassName: String,
        inputJson: String?,
        tags: Set<String>
    ): ScheduleResult {
        if (!ExactAlarms.canSchedule(context)) {
            Logger.e(LogTags.ALARM, "SCHEDULE_EXACT_ALARM permission not granted — rejecting exact alarm for '$id'")
            return ScheduleResult.REJECTED_OS_POLICY
        }

        // AlarmStore.save() below persists the FULL inputJson into SharedPreferences —
        // reject clearly-pathological sizes now rather than silently
        // bloating the shared alarms.xml file every exact-alarm task reads/writes.
        if (inputJson != null && inputJson.encodeToByteArray().size > MAX_ALARM_PERSISTED_INPUT_JSON_BYTES) {
            Logger.e(
                LogTags.ALARM,
                "Rejecting exact alarm '$id': inputJson (${inputJson.encodeToByteArray().size} bytes) exceeds " +
                    "the $MAX_ALARM_PERSISTED_INPUT_JSON_BYTES byte limit for AlarmStore persistence. " +
                    "Exact alarms persist their full input to SharedPreferences for reboot-survival; " +
                    "use a smaller payload or a different trigger type for large inputs."
            )
            return ScheduleResult.REJECTED_OS_POLICY
        }

        val receiverClass = getAlarmReceiverClass() ?: return ScheduleResult.REJECTED_OS_POLICY

        val alarm = AlarmStore.AlarmMetadata(
            id, trigger.atEpochMillis, workerClassName, inputJson, tags, receiverClass.name
        )
        return synchronized(ExactAlarms.lock) { replaceExactAlarm(alarm, receiverClass) }
    }

    private fun replaceExactAlarm(
        alarm: AlarmStore.AlarmMetadata,
        receiverClass: Class<out AlarmReceiver>
    ): ScheduleResult {
        // Cancel any stale PendingIntent first (idempotency guard — handles divergence between
        // AlarmStore and AlarmManager state, e.g. after AlarmStore clear without AlarmManager cancel).
        cancelAlarmManagerPendingIntent(alarm.id)

        // Save BEFORE arming, on purpose: the alarm can fire the instant it is set, and
        // AlarmReceiver/AlarmBootReceiver need the metadata to already be there. The cost of
        // that ordering is that a failure to arm leaves the row behind — so undo it here.
        //
        // Arming can still fail after canScheduleExactAlarms() returned true, and it used to
        // throw straight out of the public enqueue() — a caller that reasonably expects a
        // ScheduleResult got a crash, and AlarmStore was left claiming an alarm AlarmManager
        // never accepted. See armExactAlarm for the rollback and why it catches broadly.
        AlarmStore.save(context, alarm)
        return armExactAlarm(alarm, receiverClass)
    }

    /**
     * Arms the alarm and rolls the [AlarmStore] row back if AlarmManager refuses it.
     *
     * Returns [ScheduleResult.ACCEPTED] when the alarm is armed. On refusal the stored
     * metadata and the PendingIntent are both removed, so [AlarmStore] never claims an alarm that
     * AlarmManager does not hold — a divergence the `ExistingPolicy.KEEP` guard in
     * [scheduleExactAlarm] would otherwise honour forever, silently swallowing every later
     * attempt to schedule the same id.
     *
     * Caught broadly rather than as `SecurityException` alone: the exact type varies by API
     * level and OEM (revoked SCHEDULE_EXACT_ALARM, vendor alarm quotas, and no
     * `canScheduleExactAlarms()` check at all below API 31), and guessing a narrower set
     * would reopen the orphan-row bug for every type not listed. Nothing is swallowed — the
     * failure is logged and surfaced as a typed [ScheduleResult].
     */
    @OptIn(AndroidOnly::class)
    private fun armExactAlarm(
        alarm: AlarmStore.AlarmMetadata,
        receiverClass: Class<out AlarmReceiver>
    ): ScheduleResult = try {
        ExactAlarms.arm(context, alarm, receiverClass)
        ExactAlarms.enableRestoring(context)
        ScheduleResult.ACCEPTED
    } catch (e: Exception) {
        Logger.e(LogTags.ALARM, "AlarmManager refused exact alarm '${alarm.id}' — rolling back stored metadata", e)
        cancelAlarm(alarm.id)
        ScheduleResult.REJECTED_OS_POLICY
    }

    private fun buildOneTimeWorkRequest(
        id: String,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        taskType: String,
        initialDelayMs: Long,
        wmConstraints: androidx.work.Constraints,
        chainId: String? = null,
        stepIndex: Int? = null,
        totalSteps: Int? = null,
        task: TaskRequest? = null
    ): OneTimeWorkRequest {
        val workData = buildWorkData(
            id, workerClassName, inputJson, constraints.maxRetries,
            chainId, stepIndex, totalSteps,
            deadlineMs = task?.deadlineMs,
            mergeOutputFromPreviousStep = task?.mergeOutputFromPreviousStep ?: false
        )
        val builder = if (constraints.isHeavyTask) {
            OneTimeWorkRequestBuilder<KmpHeavyWorker>()
        } else {
            OneTimeWorkRequestBuilder<KmpWorker>()
        }

        builder.setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            .setConstraints(wmConstraints)
            .setInputData(workData)
            .applyBackoff(constraints)
            .addTag(TAG_KMP_TASK)
            .addTag("type-$taskType")
            .addTag("id-$id")
            .addTag("worker-$workerClassName")

        // A chain step's own "id-" tag above is a random per-step UUID (see createWorkRequest),
        // not the caller-facing chain id — WorkInfo exposes no other way to recover which
        // chain a step belongs to (inputData, where chainId actually lives via KEY_CHAIN_ID,
        // isn't readable from WorkInfo). Stamp the real chain id separately so
        // queryTasks() can group a chain's steps back together.
        if (chainId != null) builder.addTag("chain-$chainId")

        // Stamp user-defined tags from TaskRequest so cancelByTag() can resolve them.
        // Tag format: "user-<tag>" to avoid collisions with our internal "worker-", "id-", etc.
        task?.tags?.forEach { builder.addTag("user-$it") }

        if (shouldExpedite(task, constraints, initialDelayMs)) {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }

        return builder.build()
    }

    /**
     * `TaskPriority.kt`'s KDoc documents `CRITICAL`/`HIGH` -> `setExpedited()`, `NORMAL`/`LOW` ->
     * standard work. This used to expedite unconditionally (ignoring `task?.priority` entirely),
     * so even LOW-priority chain steps jumped the WorkManager quota queue. Standalone `enqueue()`
     * tasks have no priority parameter on either platform (`TaskPriority` lives on `TaskRequest`,
     * which is chain-step-only by contract) — `task` is null there, so they never qualify. This
     * is an intentional behavior change; see CHANGELOG.
     *
     * `internal` (not `private`) so a Robolectric test can exercise this decision directly
     * without needing to inspect WorkManager's internal `WorkSpec.expedited` field, which has
     * no stable public accessor.
     */
    internal fun shouldExpedite(task: TaskRequest?, constraints: Constraints, initialDelayMs: Long): Boolean {
        val isHighPriority = task?.priority == TaskPriority.HIGH || task?.priority == TaskPriority.CRITICAL
        if (initialDelayMs != 0L || constraints.isHeavyTask || !isHighPriority) return false
        // Expedited WorkRequests only support the network-type constraint — every other
        // constraint (charging, device-idle, battery-not-low, ...) is unsupported and can
        // cause the request to be rejected/degraded. requiresCharging/requiresUnmeteredNetwork
        // were already excluded here; DEVICE_IDLE and REQUIRE_BATTERY_NOT_LOW are also stamped
        // onto the same androidx.work.Constraints object by buildWorkManagerConstraints's
        // SystemConstraint loop, so they need the same exclusion — previously a
        // HIGH/CRITICAL-priority task with either of those set was still routed through
        // setExpedited(), for a combination WorkManager doesn't actually support as expedited.
        if (SystemConstraint.DEVICE_IDLE in constraints.systemConstraints ||
            SystemConstraint.REQUIRE_BATTERY_NOT_LOW in constraints.systemConstraints
        ) return false
        // Safe to set only if it's a simple urgent task.
        return !constraints.requiresCharging && !constraints.requiresUnmeteredNetwork
    }

    private fun buildWorkData(
        taskId: String,
        workerClassName: String,
        inputJson: String?,
        maxRetries: Int,
        chainId: String? = null,
        stepIndex: Int? = null,
        totalSteps: Int? = null,
        deadlineMs: Long? = null,
        mergeOutputFromPreviousStep: Boolean = false
    ): Data {
        val builder = Data.Builder().putString("workerClassName", workerClassName)
        // Stamp the retry ceiling before any early return so null-input tasks are capped too.
        if (maxRetries >= 0) builder.putInt(KEY_MAX_RETRIES, maxRetries)
        if (chainId != null) builder.putString(KEY_CHAIN_ID, chainId)
        if (stepIndex != null) builder.putInt(KEY_STEP_INDEX, stepIndex)
        if (totalSteps != null) builder.putInt(KEY_TOTAL_STEPS, totalSteps)
        // Stamp deadline so BaseKmpWorker can skip the task if it runs too late.
        if (deadlineMs != null) builder.putLong(KEY_DEADLINE_MS, deadlineMs)
        // Stamp InputMerger flag so BaseKmpWorker merges the previous step's output.
        if (mergeOutputFromPreviousStep) builder.putBoolean(KEY_MERGE_PREVIOUS_OUTPUT, true)
        if (inputJson == null) return builder.build()

        val bytes = inputJson.encodeToByteArray()
        // A chain step shares its Data budget with the predecessor's forwarded output, which
        // WorkManager merges in before the worker runs — see CHAIN_STEP_INPUT_BUDGET_BYTES.
        // Standalone tasks have no prerequisite and keep the full 8 KB.
        val spillThreshold =
            if (chainId != null) CHAIN_STEP_INPUT_BUDGET_BYTES else OVERFLOW_THRESHOLD_BYTES
        return if (bytes.size <= spillThreshold) {
            builder.putString("inputJson", inputJson).build()
        } else {
            try {
                val path = OverflowFileRegistry.write(context, taskId, inputJson)
                builder.putString(KEY_INPUT_JSON_FILE, path).build()
            } catch (e: java.io.IOException) {
                Logger.e(LogTags.SCHEDULER, "Failed to store the large input of '$taskId'", e)
                throw IllegalArgumentException("JSON too large and failed to spill to disk", e)
            }
        }
    }

    /**
     * Resolves the flex window WorkManager will actually use, and says so when that differs
     * from what the caller asked for.
     *
     * The clamp itself is not optional — WorkManager enforces [MIN_FLEX_MS], and a flex window
     * wider than the interval is meaningless — but it used to happen in complete silence
     * (I-23, open since v2.4.2). A caller who asked for a 60 s window got 5 minutes and could
     * only discover it by observing when the task ran.
     *
     * The warning fires only for an **explicit** `flexMs`. When the caller sets none the
     * library derives one (`interval / 2`, or the full interval under `runImmediately`) and
     * that derived value is clamped by the same code — warning about it would fire on every
     * periodic schedule in every app and teach people to filter the message out.
     */
    private fun resolveFlexMs(id: String, trigger: TaskTrigger.Periodic, intervalMs: Long): Long {
        val requested = trigger.flexMs ?: if (trigger.runImmediately) intervalMs else (intervalMs / 2)
        val effective = requested.coerceAtLeast(MIN_FLEX_MS).coerceAtMost(intervalMs)
        if (trigger.flexMs != null && effective != requested) {
            Logger.w(
                LogTags.SCHEDULER,
                "Periodic task '$id': requested flexMs=${requested}ms was clamped to ${effective}ms. " +
                    "WorkManager enforces a ${MIN_FLEX_MS}ms minimum, and a flex window larger than the " +
                    "interval (${intervalMs}ms) is meaningless. The task will run with the clamped window."
            )
        }
        return effective
    }

    private fun buildPeriodicWorkData(workerClassName: String, inputJson: String?): Data {
        // maxRetries is intentionally NOT stamped for periodic work. A periodic task runs
        // indefinitely by design, so "N+1 total runs" is meaningless; and WorkManager's
        // runAttemptCount for periodic work is version-dependent (may accumulate across periods),
        // which would silently disable retries forever once the cap is hit. maxRetries applies to
        // one-time and chained tasks only — see Constraints.maxRetries.
        val builder = Data.Builder().putString("workerClassName", workerClassName)
        if (inputJson == null) return builder.build()

        val bytes = inputJson.encodeToByteArray()
        if (bytes.size > OVERFLOW_THRESHOLD_BYTES) {
            throw IllegalArgumentException("Periodic task input too large (> 8KB). WorkManager reuses Data, so disk spill is unsafe.")
        }
        return builder.putString("inputJson", inputJson).build()
    }

    @OptIn(AndroidOnly::class)
    private fun buildWorkManagerConstraints(
        constraints: Constraints,
        block: ((androidx.work.Constraints.Builder) -> Unit)? = null
    ): androidx.work.Constraints {
        val builder = androidx.work.Constraints.Builder()
            .setRequiredNetworkType(if (constraints.requiresUnmeteredNetwork) androidx.work.NetworkType.UNMETERED 
                                   else if (constraints.requiresNetwork) androidx.work.NetworkType.CONNECTED 
                                   else androidx.work.NetworkType.NOT_REQUIRED)
            .setRequiresCharging(constraints.requiresCharging)
        
        val systemConstraints = constraints.systemConstraints
        // ALLOW_LOW_BATTERY cancels REQUIRE_BATTERY_NOT_LOW out, as it does on iOS.
        builder.setRequiresBatteryNotLow(
            SystemConstraint.REQUIRE_BATTERY_NOT_LOW in systemConstraints &&
                SystemConstraint.ALLOW_LOW_BATTERY !in systemConstraints
        )
        if (SystemConstraint.DEVICE_IDLE in systemConstraints) builder.setRequiresDeviceIdle(true)
        if (SystemConstraint.ALLOW_LOW_STORAGE in systemConstraints) builder.setRequiresStorageNotLow(false)
        
        block?.invoke(builder)
        return builder.build()
    }

    /** WorkManager refuses a request that has a backoff policy and waits for an idle device. */
    private fun <B : WorkRequest.Builder<B, *>> B.applyBackoff(constraints: Constraints): B =
        if (SystemConstraint.DEVICE_IDLE in constraints.systemConstraints) {
            this
        } else {
            setBackoffCriteria(
                constraints.toWorkManagerBackoffPolicy(),
                jitteredBackoffDelayMs(constraints),
                TimeUnit.MILLISECONDS
            )
        }

    /**
     * The configured backoff base, spread by [BackoffJitter] so installs that failed together
     * do not retry together. See that class for why a deterministic schedule turns one backend
     * outage into a synchronised retry storm across every device running the app.
     *
     * **Jitter lands on the base, not on each attempt.** WorkManager derives every attempt's
     * delay from the single value stored on the WorkSpec, and there is no supported way to
     * re-randomise it between attempts without rewriting the request. Randomising the base
     * still breaks the herd — devices get different bases, so their retries fan out at every
     * attempt — it just does not re-fan them independently per attempt.
     *
     * Floored at `WorkRequest.MIN_BACKOFF_MILLIS`: WorkManager clamps anything below it
     * anyway, silently, and clamping every jittered value back to the same floor is exactly
     * the synchronisation this is meant to remove. Doing it here keeps the value we log and
     * the value WorkManager stores the same.
     *
     * [BackoffJitter] only ever shortens the delay, so WorkManager's own upper bound
     * (`MAX_BACKOFF_MILLIS`) needs no second check.
     */
    private fun jitteredBackoffDelayMs(constraints: Constraints): Long =
        BackoffJitter.apply(constraints.backoffDelayMs)
            .coerceAtLeast(androidx.work.WorkRequest.MIN_BACKOFF_MILLIS)

    private fun Constraints.toWorkManagerBackoffPolicy(): androidx.work.BackoffPolicy =
        when (this.backoffPolicy) {
            BackoffPolicy.LINEAR -> androidx.work.BackoffPolicy.LINEAR
            BackoffPolicy.EXPONENTIAL -> androidx.work.BackoffPolicy.EXPONENTIAL
        }

    protected open fun getAlarmReceiverClass(): Class<out AlarmReceiver>? = DefaultAlarmReceiver::class.java

    override fun cancel(id: String) {
        workManager.cancelUniqueWork(id)
        cancelAlarm(id)
        // Free the overflow `kmp_input_*.json` file (if any) that was associated
        // with this task. Pre-fix the file lingered until the 24 h sweep ran;
        // schedule-then-cancel-heavy workloads (e.g. user spamming draft saves) leaked
        // megabytes. v2.5 QA fix.
        OverflowFileRegistry.consumeAndDelete(context, id)
        // `id` may also be a chainId (cancel() serves both standalone tasks and chains —
        // both are enqueued as WorkManager unique work under this same id). Chain steps
        // register their overflow files under a derived per-step key (see createWorkRequest),
        // not under the chainId itself, so a separate lookup is needed to find them all.
        // A no-op for a standalone task id (no chain-step entries will match its prefix).
        OverflowFileRegistry.consumeAndDeleteForChain(context, id)
    }

    /**
     * Cancels all pending or running tasks that carry the given user-defined tag.
     *
     * Tags are stamped as `"user-<tag>"` in WorkManager so they don't collide with
     * the library's own internal tags (`"worker-*"`, `"id-*"`, `"type-*"`).
     */
    override fun cancelByTag(tag: String) {
        Logger.i(LogTags.SCHEDULER, "Cancelling tasks by tag '$tag'")
        workManager.cancelAllWorkByTag("user-$tag")
        AlarmStore.all(context).filter { tag in it.tags }.forEach { cancelAlarm(it.id) }
    }

    /**
     * Cancels all pending or running tasks whose workerClassName matches [workerClassName].
     *
     * Uses the `"worker-<className>"` tag that is stamped on every WorkRequest by
     * [buildOneTimeWorkRequest] and [schedulePeriodicWork].
     */
    override fun cancelByWorkerClass(workerClassName: String) {
        Logger.i(LogTags.SCHEDULER, "Cancelling tasks by worker class '$workerClassName'")
        workManager.cancelAllWorkByTag("worker-$workerClassName")
        AlarmStore.all(context).filter { it.workerClassName == workerClassName }.forEach { cancelAlarm(it.id) }
    }

    /** From AlarmManager as well: it would still go off if it were only removed from the store. */
    private fun cancelAlarm(id: String) = synchronized(ExactAlarms.lock) {
        AlarmStore.remove(context, id)
        cancelAlarmManagerPendingIntent(id)
    }

    /**
     * Cancels the AlarmManager PendingIntent for the given task ID.
     * Uses FLAG_NO_CREATE to look up the existing PendingIntent without creating a new one.
     * Safe to call even if no alarm was ever scheduled for this ID.
     */
    private fun cancelAlarmManagerPendingIntent(id: String) {
        val receiverClass = getAlarmReceiverClass() ?: return
        try {
            val intent = Intent(context, receiverClass).apply {
                putExtra(AlarmReceiver.EXTRA_TASK_ID, id)
            }
            val existingPi = PendingIntent.getBroadcast(
                context, PendingIntentCodes.forTaskId(id), intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (existingPi != null) {
                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                alarmManager.cancel(existingPi)
                existingPi.cancel()
                Logger.d(LogTags.ALARM, "Cancelled AlarmManager PendingIntent for '$id'")
            }
        } catch (e: Exception) {
            Logger.w(LogTags.ALARM, "Failed to cancel AlarmManager PendingIntent for '$id': ${e.message}")
        }
    }

    override fun cancelAll() {
        workManager.cancelAllWorkByTag(TAG_KMP_TASK)
        AlarmStore.all(context).forEach { cancelAlarm(it.id) }
        OverflowFileRegistry.deleteAll(context)
    }

    override fun flushPendingProgress() {}

    override fun beginWith(task: TaskRequest): TaskChain = TaskChain(this, listOf(task))
    override fun beginWith(tasks: List<TaskRequest>): TaskChain = TaskChain(this, tasks)

    // One chain at a time: after REPLACE the files of the old chain are deleted, which must not hit the
    // steps that another call appends meanwhile.
    override suspend fun enqueueChain(chain: TaskChain, id: String?, policy: ExistingPolicy) = chainMutex.withLock {
        storeChain(chain, id, policy)
    }

    private suspend fun storeChain(chain: TaskChain, id: String?, policy: ExistingPolicy) {
        val steps = chain.getSteps()
        if (steps.isEmpty()) return

        val chainId = id ?: java.util.UUID.randomUUID().toString()
        val totalSteps = steps.size
        val wmPolicy = when (policy) {
            ExistingPolicy.REPLACE,
            ExistingPolicy.UPDATE -> ExistingWorkPolicy.REPLACE
            ExistingPolicy.KEEP -> ExistingWorkPolicy.KEEP
            ExistingPolicy.APPEND -> ExistingWorkPolicy.APPEND_OR_REPLACE
        }
        // Steps appended to periodic work would never run, because it never finishes.
        check(policy != ExistingPolicy.APPEND || !hasPeriodicWork(chainId)) {
            "Cannot append to '$chainId': it is a periodic task"
        }
        // Tells the overflow files of this call from those of the steps that it may be appended to.
        val enqueueId = java.util.UUID.randomUUID().toString().take(ENQUEUE_ID_LENGTH)

        // Same KEEP pre-check as enqueue() — and it matters more here, because a chain builds
        // one request per step, so every step's overflow file for this chainId would be
        // deleted before beginUniqueWork discarded the lot. See hasPendingUniqueWork.
        if (policy == ExistingPolicy.KEEP && hasPendingUniqueWork(chainId)) {
            Logger.i(
                LogTags.SCHEDULER,
                "Chain '$chainId' already pending and policy is KEEP — keeping the existing chain, " +
                    "discarding this request (its steps' inputs are left untouched)."
            )
            return
        }

        // Stamp chainId/stepIndex/totalSteps into every step's inputData so BaseKmpWorker can
        // recover chain identity for TelemetryHook events and ExecutionRecord — WorkManager's
        // native then()-chaining carries no chain metadata of its own (only a per-step tag).
        var continuation = workManager.beginUniqueWork(
            chainId, wmPolicy,
            steps.first().mapIndexed { taskIndex, task ->
                createWorkRequest(task, chainId, 0, totalSteps, taskIndex, enqueueId)
            }
        )
        steps.drop(1).forEachIndexed { offset, step ->
            val stepIndex = offset + 1
            continuation = continuation.then(
                step.mapIndexed { taskIndex, task ->
                    createWorkRequest(task, chainId, stepIndex, totalSteps, taskIndex, enqueueId)
                }
            )
        }
        check(continuation.enqueue().isStored(chainId)) { "WorkManager could not store chain '$chainId'" }
        // The files of the chain that was replaced. Only now: if storing fails, that chain is still there.
        if (wmPolicy == ExistingWorkPolicy.REPLACE) {
            OverflowFileRegistry.consumeAndDeleteForChain(context, chainId, keepEnqueueId = enqueueId)
        }
    }

    @OptIn(AndroidOnly::class)
    private fun createWorkRequest(
        task: TaskRequest,
        chainId: String? = null,
        stepIndex: Int? = null,
        totalSteps: Int? = null,
        taskIndex: Int = 0,
        enqueueId: String? = null
    ): OneTimeWorkRequest {
        val wmConstraints = buildWorkManagerConstraints(task.constraints ?: Constraints())
        // A stable, derivable key (chainId#enqueueId#stepIndex#taskIndex) instead of a random UUID —
        // needed so a large-input step's overflow file (see buildWorkData/OverflowFileRegistry)
        // can actually be found and deleted when the chain is cancelled by chainId before this
        // step ever runs. A random UUID discarded right after this call can never be looked up
        // again, so the overflow file (and its registry entry) leaked forever. See
        // OverflowFileRegistry.consumeAndDeleteForChain.
        val overflowKey = if (chainId != null) {
            OverflowFileRegistry.chainStepKey(chainId, stepIndex ?: 0, taskIndex, enqueueId)
        } else {
            java.util.UUID.randomUUID().toString()
        }
        return buildOneTimeWorkRequest(
            overflowKey,
            task.workerClassName,
            task.constraints ?: Constraints(),
            task.inputJson,
            "chain",
            0L,
            wmConstraints,
            chainId,
            stepIndex,
            totalSteps,
            task = task  // Pass full TaskRequest to stamp tags, deadlineMs, mergeOutputFromPreviousStep
        )
    }

    override suspend fun getExecutionHistory(limit: Int): List<ExecutionRecord> =
        KmpWorkManagerRuntime.executionHistoryStore?.getRecords(limit) ?: emptyList()

    override suspend fun clearExecutionHistory() {
        KmpWorkManagerRuntime.executionHistoryStore?.clear()
    }

    override fun observeTaskState(id: String): Flow<TaskState> =
        workManager.getWorkInfosForUniqueWorkFlow(id).combine(AlarmStore.observe(context, id)) { infos, alarm ->
            // ExistingPolicy.REPLACE can briefly leave WorkManager's own history holding
            // both the just-superseded (terminal) WorkInfo and the freshly-enqueued one
            // for the same unique name — prefer whichever entry is still active so a
            // REPLACE doesn't look like the old attempt's terminal state.
            val states = infos.map { it.state.toTaskState() } + listOfNotNull(alarm?.toTaskState())
            if (states.isEmpty()) TaskState.Unknown else states.overall()
        }.distinctUntilChanged()

    /** An alarm leaves [AlarmStore] when its work is done. */
    private fun AlarmStore.AlarmMetadata.toTaskState(): TaskState =
        if (atEpochMillis > System.currentTimeMillis()) TaskState.Enqueued else TaskState.Running

    /**
     * The state of all steps of a chain together: whatever still goes on, else what went wrong. The order
     * in which WorkManager lists them means nothing.
     */
    private fun List<TaskState>.overall(): TaskState =
        minBy { overallOrder.indexOf(it.kind).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE }

    private val overallOrder = listOf(
        TaskState.Kind.RUNNING, TaskState.Kind.ENQUEUED,
        TaskState.Kind.FAILED, TaskState.Kind.CANCELLED, TaskState.Kind.SUCCEEDED
    )

    internal fun WorkInfo.State.toTaskState(): TaskState = when (this) {
        // BLOCKED: a chain step whose predecessor is not finished.
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> TaskState.Enqueued
        WorkInfo.State.RUNNING -> TaskState.Running
        WorkInfo.State.SUCCEEDED -> TaskState.Succeeded()
        WorkInfo.State.FAILED -> TaskState.Failed()
        WorkInfo.State.CANCELLED -> TaskState.Cancelled
    }

    override suspend fun queryTasks(
        tags: Set<String>,
        workerClassNames: Set<String>,
        states: Set<TaskState.Kind>
    ): List<QueriedTask> {
        // Single fetch of every WorkInfo this library has ever created (bounded by
        // WorkManager's own retention) — every one carries TAG_KMP_TASK. All three filters
        // are then applied in-memory against each WorkInfo's own tag set, avoiding N
        // round-trips through WorkManager's WorkQuery API (which also can't express
        // "workerClassName" as its own axis — it only has ids/uniqueWorkNames/tags/states).
        val infos = workManager.getWorkInfosByTag(TAG_KMP_TASK).await()

        // Group by the caller-facing id: a chain step carries "chain-<chainId>" (see
        // buildOneTimeWorkRequest); a standalone task's "id-<id>" tag IS the caller-facing
        // id, since scheduleOneTimeTask/schedulePeriodicWork use `id` as both the
        // enqueueUniqueWork name and this tag. A WorkInfo with neither (shouldn't happen for
        // anything this library created) is dropped rather than surfaced with a null id.
        val byId: Map<String, List<WorkInfo>> = infos.groupBy { info ->
            info.tags.firstOrNull { it.startsWith("chain-") }?.removePrefix("chain-")
                ?: info.tags.firstOrNull { it.startsWith("id-") }?.removePrefix("id-")
                ?: return@groupBy ""
        }.filterKeys { it.isNotEmpty() }

        val alarms = AlarmStore.all(context).filter { alarm ->
            (tags.isEmpty() || alarm.tags.any { it in tags }) &&
                (workerClassNames.isEmpty() || alarm.workerClassName in workerClassNames) &&
                (states.isEmpty() || alarm.toTaskState().kind in states)
        }.associate { it.id to QueriedTask(it.id, it.toTaskState()) }

        val work = byId.mapNotNull { (id, group) ->
            if (tags.isNotEmpty() && group.none { info -> tags.any { "user-$it" in info.tags } }) {
                return@mapNotNull null
            }
            if (workerClassNames.isNotEmpty() &&
                group.none { info -> workerClassNames.any { "worker-$it" in info.tags } }
            ) {
                return@mapNotNull null
            }

            // A chain's steps can each be in a different WorkInfo.State at once (step 2
            // RUNNING while step 4 is still ENQUEUED). Prefer the "most alive" signal —
            // Running over Enqueued over whatever terminal state is last in the list —
            // mirroring observeTaskState's own "prefer active over stale terminal" handling
            // for the ExistingPolicy.REPLACE window.
            val state = group.map { it.state.toTaskState() }.overall()

            if (states.isNotEmpty() && state.kind !in states) return@mapNotNull null

            QueriedTask(id, state)
        }
        return work.filterNot { it.id in alarms } + alarms.values
    }
}
