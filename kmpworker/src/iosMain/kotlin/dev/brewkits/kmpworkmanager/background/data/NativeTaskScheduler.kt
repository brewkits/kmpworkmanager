@file:OptIn(dev.brewkits.kmpworkmanager.background.domain.AndroidOnly::class) // iOS scheduler exhaustively handles ContentUri by rejecting it — opt-in is explicit and intentional

package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.background.data.storage.AppendResult
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.data.storage.ChainWake
import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlin.coroutines.resume
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.cinterop.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.BackgroundTasks.BGAppRefreshTaskRequest
import platform.BackgroundTasks.BGProcessingTaskRequest
import platform.BackgroundTasks.BGTaskRequest
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.*
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNTimeIntervalNotificationTrigger
import platform.UserNotifications.UNUserNotificationCenter

/**
 * iOS implementation of [BackgroundTaskScheduler].
 *
 * We use Apple's [BGTaskScheduler] for deferrable background work and [UNUserNotificationCenter] 
 * for exact-time scheduling (leveraging the Notification Service Extension pattern).
 *
 * ## Key iOS Behaviors
 * - **Dynamic IDs**: All dynamic task IDs are queued internally and processed when a 
 *   "Master Dispatcher" task fires.
 * - **Memory Safety**: We use Okio for all file operations to ensure constant memory 
 *   usage even with large backlogs.
 * - **Drift Correction**: Periodic tasks are anchored to their initial start time to 
 *   prevent execution windows from drifting over time.
 * - **Graceful Expiration**: We automatically handle the system's expiration handler 
 *   to save state before the process is killed.
 */
@OptIn(
    ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
    dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi::class
)
public class NativeTaskScheduler(
    /**
     * Additional task IDs this scheduler will accept beyond those declared in Info.plist.
     *
     * **This relaxes validation only. It does not grant a task its own BGTask.** An id listed
     * here still goes through the dynamic-queue path, exactly like an id passed nowhere at
     * all, because `BGTaskScheduler` refuses to register an identifier that is absent from
     * `BGTaskSchedulerPermittedIdentifiers` — nothing this library does can change that. The
     * interception check in `submitTaskRequest` therefore keys on the Info.plist set alone,
     * never on this one, and widening it would submit a request under an unregistered
     * identifier that the OS would simply never fire.
     *
     * The intended uses are tests, and hosts whose Info.plist this process cannot read.
     *
     * The name reads as though it hands out BGTask slots and it does not; it is kept as-is
     * because renaming a public parameter breaks every caller using named arguments.
     */
    additionalPermittedTaskIds: Set<String> = emptySet(),
    /**
     * Minimum free disk space (bytes) required before any task data is written.
     */
    diskSpaceBufferBytes: Long = 50_000_000L,
    /**
     * Optional executor for single tasks — used for simulator fallback.
     */
    private val singleTaskExecutor: SingleTaskExecutor? = null,
    /**
     * Optional executor for task chains — used for simulator fallback.
     */
    private val chainExecutor: ChainExecutor? = null,
    /**
     * Custom storage implementation for testing and isolation.
     */
    internal val fileStorage: IosFileStorage = createFileStorage(config = IosFileStorageConfig(diskSpaceBufferBytes = diskSpaceBufferBytes)),
    /**
     * Optional scope for background operations (primarily for testing).
     */
    private val scope: CoroutineScope? = null,
    /**
     * Force the migration gate even in test mode. Set to true in integration tests that
     * verify migration-then-enqueue ordering. Prevents the isTestMode bypass from masking
     * migration sequencing bugs in multi-module consumer test suites.
     *
     * **Do not use in production.** Annotate call sites with
     * `@OptIn(InternalKmpWorkManagerApi::class)`.
     */
    @dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi
    val forceWaitMigration: Boolean = false
) : BackgroundTaskScheduler {

    private companion object {
        const val CHAIN_EXECUTOR_IDENTIFIER = "kmp_chain_executor_task"
        const val MASTER_DISPATCHER_IDENTIFIER = "kmp_master_dispatcher_task"
        const val APPLE_TO_UNIX_EPOCH_OFFSET_SECONDS = 978307200.0

        /**
         * Poll interval for [observeTaskState]'s emulated live stream. iOS has no
         * OS-level push signal for "task state changed" to observe instead — see that
         * method's KDoc. 2s balances "feels reasonably live to a UI observer" against not
         * spinning needlessly for a caller that holds a collector open a long time; a
         * BGTaskScheduler-driven task usually isn't going to transition faster than that
         * anyway (opportunistic execution, not real-time by nature).
         */
        const val OBSERVE_TASK_STATE_POLL_INTERVAL_MS = 2_000L

        /**
         * Ceiling on how long a single [enqueue] call may hold [schedulingMutex] before this
         * call gives up and rejects rather than hanging forever.
         *
         * [schedulingMutex] serializes ALL `enqueue()` calls on this instance (see its KDoc),
         * including calls to `isTaskPending()`, which await
         * an OS completion handler (`getPendingTaskRequestsWithCompletionHandler`) rather than
         * returning synchronously. Every other awaited operation in this class has an explicit
         * timeout (`migrationComplete.await()` uses 5s) specifically so a hung OS callback
         * rejects that one call instead of hanging forever — the scheduling mutex introduced a
         * new failure mode this same class had already guarded against everywhere else: without
         * this timeout, a single stuck completion handler would hold the mutex indefinitely and
         * block every OTHER concurrent `enqueue()` call on this instance too, not just the one
         * that triggered it.
         */
        const val SCHEDULING_TIMEOUT_MS = 10_000L

        const val CANCELLATION_TIMEOUT_MS = 5_000L

        const val SIMULATOR_DELAY_MS = 1_000L

        /**
         * True when running inside a unit-test binary (.kexe), Xcode XCTest harness, or
         * when bundleIdentifier is null (which only occurs in test runners, not in App
         * Extensions — extensions have their own ID).
         *
         * Detection logic centralised in [dev.brewkits.kmpworkmanager.utils.IosTestEnvironment]
         * so the cascade of signals (env vars + process-name suffix) lives in one place
         * and stays consistent across the codebase (v2.5.0 QA hardening).
         */
        val isTestMode: Boolean =
            NSBundle.mainBundle.bundleIdentifier == null ||
            dev.brewkits.kmpworkmanager.utils.IosTestEnvironment.isTestEnvironment

        /**
         * Detect if running on iOS Simulator.
         * BGTaskScheduler.submit() always fails with error 1 on simulators.
         */
        private val isSimulator: Boolean by lazy {
            val kmpEnv = platform.posix.getenv("KMP_IS_SIMULATOR")?.toKString()
            val simEnv = platform.posix.getenv("SIMULATOR_DEVICE_NAME")?.toKString()
            kmpEnv == "1" || simEnv != null
        }
    }

    private val migration = StorageMigration(fileStorage = fileStorage)

    /**
     * Serializes enqueue()'s check-then-act scheduling decision (read metadata → apply
     * ExistingPolicy → write metadata → submit) per scheduler instance — fixes #98: without
     * this, N concurrent enqueue() calls for the same brand-new task id can all observe
     * loadTaskMetadata() == null before any of them writes, race into the write path
     * concurrently, and corrupt the on-disk metadata (observed as a null read after all
     * writes should have succeeded). Mirrors IosFileStorage.enqueueMutex's established
     * "wrap check-then-act in a single Mutex" idiom (see enqueueChain()) rather than
     * ChainJobRegistry's job-cancellation registry, which solves a different problem shape.
     *
     * **Known limitation, not addressed here**: this is instance-scoped, not process-wide —
     * two NativeTaskScheduler instances sharing the same IosFileStorage (e.g. a test
     * constructing a second instance) are not mutually protected. Also does not synchronize
     * against a concurrent external cancel(id) call, which is a non-suspend interface method
     * and cannot take this lock. Both are pre-existing, narrower risk classes than #98's
     * reported race; tracked separately rather than bundled into this fix.
     */
    private val schedulingMutex = Mutex()

    /**
     * Background scope for IO operations (migration, file access)
     * Uses IosDispatchers.IO to avoid blocking the limited Dispatchers.Default pool
     * and to prevent deadlocks in tests where the main thread is blocked.
     */
    private val backgroundScope = scope ?: CoroutineScope(SupervisorJob() + IosDispatchers.IO)

    /**
     * Signal that completes when migration is done
     * Operations should await this before accessing storage
     */
    private val migrationComplete = CompletableDeferred<Unit>()

    /**
     * Task IDs read from Info.plist BGTaskSchedulerPermittedIdentifiers
     */
    private val infoPlistTaskIds: Set<String> = InfoPlistReader.readPermittedTaskIds()

    /**
     * Combined set of permitted task IDs (Info.plist + additional)
     * IMPORTANT: Tasks with IDs not in this list will be silently rejected by iOS
     */
    private val permittedTaskIds: Set<String> = infoPlistTaskIds + additionalPermittedTaskIds

    /**
     * Check if the dedicated master dispatcher task ID is registered in Info.plist.
     */
    private val isMasterDispatcherAvailable: Boolean by lazy {
        NSBundle.mainBundle.bundleIdentifier == null || MASTER_DISPATCHER_IDENTIFIER in permittedTaskIds
    }

    init {
        // Perform one-time migration from NSUserDefaults to file storage
        // Uses background thread to avoid blocking Main thread during app startup
        backgroundScope.launch(IosDispatchers.IO) {
            try {
                // 1. Check if migration is needed
                if (!migration.isMigrated()) {
                    val result = migration.migrate()
                    if (result.success) {
                        Logger.i(LogTags.SCHEDULER, "Storage migration successful: ${result.message}")
                        // Clear old storage immediately after successful migration
                        // to free up space in NSUserDefaults and prevent stale data carry-over.
                        migration.clearOldStorage()
                    } else {
                        Logger.e(LogTags.SCHEDULER, "Storage migration failed: ${result.message}")
                    }
                }

                // 2. Perform periodic maintenance (cleanup stale files, orphaned definitions)
                // Periodic maintenance is triggered by IosFileStorage init block.
                fileStorage.performMaintenanceTasks()

                // 3. The request for a BGTask that iOS had started is used up, so chains that were waiting
                //    or running when the app was killed need another one. Before migrationComplete, so that
                //    nothing is enqueued meanwhile.
                fileStorage.restoreInterruptedChains()
                if (!isTestMode) fileStorage.getNextChainWake()?.let { submitChainExecutor(it) }
                fileStorage.restoreInterruptedTasks()
                if (fileStorage.getTasksQueueSize() > 0) submitMasterDispatcher()
            } catch (e: Exception) {
                Logger.e(LogTags.SCHEDULER, "Storage initialization error", e)
            } finally {
                Logger.d(LogTags.SCHEDULER, "Storage initialization completed (migration + maintenance)")
                // Always complete signal, even if migration/maintenance fails
                migrationComplete.complete(Unit)
            }
            if (!isTestMode) resubmitLostTasks()
        }

        // Log permitted task IDs for debugging (lightweight, can stay on caller thread)
        Logger.i(LogTags.SCHEDULER, """
            iOS Task ID Configuration:
            - From Info.plist: ${infoPlistTaskIds.joinToString()}
            - Additional: ${additionalPermittedTaskIds.joinToString()}
            - Total permitted: ${permittedTaskIds.size}
        """.trimIndent())

        // Validate that the chain executor task ID is declared in Info.plist.
        // This is a HARD requirement: if missing, enqueueChain() silently does nothing —
        // iOS rejects the BGProcessingTaskRequest without error at the call site.
        // Log the error here at init time so developers catch it during first run.
        if (NSBundle.mainBundle.bundleIdentifier != null && CHAIN_EXECUTOR_IDENTIFIER !in permittedTaskIds) {
            Logger.e(LogTags.SCHEDULER, """
                ⚠️ CHAIN EXECUTOR TASK ID NOT CONFIGURED — enqueueChain() will fail silently!

                '$CHAIN_EXECUTOR_IDENTIFIER' is missing from Info.plist > BGTaskSchedulerPermittedIdentifiers.

                Fix:
                1. Add to Info.plist:
                   <key>BGTaskSchedulerPermittedIdentifiers</key>
                   <array>
                       <string>$CHAIN_EXECUTOR_IDENTIFIER</string>
                   </array>

                2. Register handler in AppDelegate/iOSApp.swift:
                   BGTaskScheduler.shared.register(forTaskWithIdentifier: "$CHAIN_EXECUTOR_IDENTIFIER") { task in
                       let executor = ChainExecutor(workerFactory: factory)
                       task.expirationHandler = { executor.requestShutdownSync() }
                       Task {
                           await executor.executeChainsInBatch()
                           task.setTaskCompleted(success: true)
                       }
                   }
            """.trimIndent())
        }
    }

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
        // Fail fast on unusable tags rather than at cancelByTag() time, where a bad tag
        // would look like "nothing matched" instead of "the tag was never storable".
        tags.forEach { validateTaskTag(it) }

        if (policy == ExistingPolicy.APPEND) {
            Logger.e(LogTags.SCHEDULER, "Task '$id': ExistingPolicy.APPEND is for chains only, use enqueueChain")
            return ScheduleResult.REJECTED_OS_POLICY
        }

        // Wait for migration to complete before accessing storage.
        // Guard with a timeout: if migration hangs (e.g. corrupted store), we reject rather than deadlock.
        if (!isTestMode || forceWaitMigration) {
            try {
                withTimeout(5_000L) { migrationComplete.await() }
            } catch (e: TimeoutCancellationException) {
                Logger.e(LogTags.SCHEDULER, "Migration did not complete within 5s — isTestMode=$isTestMode, forceWaitMigration=$forceWaitMigration. Rejecting enqueue for '$id'")
                return ScheduleResult.REJECTED_OS_POLICY
            }
        }

        Logger.i(LogTags.SCHEDULER, "Enqueue request - ID: '$id', Trigger: ${trigger::class.simpleName}, Policy: $policy")

        awaitCancellations()

        // Validate task ID against Info.plist permitted identifiers
        if (!validateTaskId(id)) {
            Logger.e(LogTags.SCHEDULER, "Task ID '$id' not in Info.plist BGTaskSchedulerPermittedIdentifiers")
            return ScheduleResult.REJECTED_OS_POLICY
        }

        @Suppress("DEPRECATION")  // Keep backward compatibility for deprecated triggers
        suspend fun dispatchScheduling(): ScheduleResult = schedulingMutex.withLock {
            when (trigger) {
                is TaskTrigger.Periodic -> schedulePeriodicTask(id, trigger, workerClassName, constraints, inputJson, policy, tags)
                is TaskTrigger.OneTime -> scheduleOneTimeTask(id, trigger, workerClassName, constraints, inputJson, policy, tags, deadlineMs)
                is TaskTrigger.Exact ->
                    scheduleExactAlarm(id, trigger, workerClassName, constraints, inputJson, policy, tags, deadlineMs)
                is TaskTrigger.Windowed -> scheduleWindowedTask(id, trigger, workerClassName, constraints, inputJson, policy, tags, deadlineMs)
                is TaskTrigger.ContentUri -> rejectUnsupportedTrigger("ContentUri")
            }
        }

        // The SCHEDULING_TIMEOUT_MS guard is skipped in test mode, mirroring
        // migrationComplete.await()'s own isTestMode check above: isTaskPending() (reached
        // via handleExistingPolicy for KEEP) suspends on a real OS completion-handler
        // callback that resumes from outside kotlinx-coroutines-test's virtual clock. Under
        // `runTest {}`, wrapping that in withTimeout races the test dispatcher's
        // idle-time auto-advance against the real (out-of-band) callback arriving — the
        // virtual timeout can win and fire before the real, normally-near-instant callback
        // ever resumes it, rejecting a schedule that would have succeeded in production.
        val result = if (isTestMode) {
            dispatchScheduling()
        } else {
            try {
                withTimeout(SCHEDULING_TIMEOUT_MS) { dispatchScheduling() }
            } catch (e: TimeoutCancellationException) {
                Logger.e(
                    LogTags.SCHEDULER,
                    "enqueue() for '$id' did not complete within ${SCHEDULING_TIMEOUT_MS}ms — " +
                        "rejecting rather than holding schedulingMutex indefinitely " +
                        "(would otherwise block every other enqueue() call)."
                )
                ScheduleResult.REJECTED_OS_POLICY
            }
        }

        if (result == ScheduleResult.ACCEPTED) {
            val delayMs = when (trigger) {
                is TaskTrigger.OneTime -> trigger.initialDelayMs
                is TaskTrigger.Periodic -> trigger.initialDelayMs
                is TaskTrigger.Windowed -> (trigger.earliest - (NSDate().timeIntervalSince1970 * 1000).toLong()).coerceAtLeast(0L)
                is TaskTrigger.Exact -> (trigger.atEpochMillis - (NSDate().timeIntervalSince1970 * 1000).toLong()).coerceAtLeast(0L)
                else -> 0L
            }
            KmpWorkManagerRuntime.notifyTaskScheduled(
                TelemetryHook.TaskScheduledEvent(
                    taskId = id,
                    taskName = workerClassName,
                    triggerType = trigger::class.simpleName ?: "Unknown",
                    initialDelayMs = delayMs,
                    platform = "ios"
                )
            )
        }
        
        return result
    }

    /**
     * Asks again for tasks with their own identifier that iOS does not know about: it had started one when
     * the app was killed, or it refused the request before.
     */
    private suspend fun resubmitLostTasks() {
        val tasks = (fileStorage.listOneTimeTaskIdsDecoded() + fileStorage.listPeriodicTaskIds())
            .filter { it in infoPlistTaskIds && !TaskRuns.isRunning(fileStorage.runKey(it)) }.toSet()
        for (id in tasks) {
            // Those are notifications, or run by checkAndExecuteMissedExactAlarms.
            if (fileStorage.loadTaskMetadata(id, periodic = false)?.get("exactAlarm") == "true") continue
            if (withTimeoutOrNull(SCHEDULING_TIMEOUT_MS) { isTaskPending(id) } == false) resubmit(id)
        }
    }

    /**
     * Validate task ID against permitted identifiers in Info.plist.
     * Returns true if the ID is explicitly permitted OR if the Master Dispatcher is available
     * to handle it as a dynamic task.
     */
    private fun validateTaskId(id: String): Boolean {
        // In test environment, skip validation - no Info.plist available or it's a dummy test.kexe
        if (isTestMode) return true

        // 1. Check if ID is explicitly registered
        if (id in permittedTaskIds) return true

        // 2. If not registered, check if Master Dispatcher is available to handle it
        if (isMasterDispatcherAvailable) {
            Logger.d(LogTags.SCHEDULER, "Task ID '$id' not in Info.plist. Will handle via Master Dispatcher.")
            return true
        }

        Logger.e(LogTags.SCHEDULER, """
            ❌ Task ID '$id' validation failed

            This ID is not in Info.plist > BGTaskSchedulerPermittedIdentifiers, 
            and the Master Dispatcher ('$MASTER_DISPATCHER_IDENTIFIER') is also missing.

            To fix, add either '$id' or '$MASTER_DISPATCHER_IDENTIFIER' to your Info.plist.
        """.trimIndent())
        return false
    }

    /**
     * Schedule a periodic task with drift-corrected re-scheduling.
     *
     * **Drift correction:**
     * Without correction: each reschedule uses `now + interval`, so iOS delays accumulate
     * (a task delayed 2h produces the next task 2h later than intended, compounding over time).
     *
     * With correction: `anchoredStartMs` is saved on the FIRST schedule and preserved on every
     * reschedule. The next fire time is always the nearest future multiple of `intervalMs` from
     * the anchor — so iOS-caused delays do NOT compound.
     *
     * Example: anchor=T0, interval=1h, iOS delayed execution until T0+2.5h
     * - Without correction: reschedule at T0+2.5h+1h = T0+3.5h (drift accumulates)
     * - With correction:     reschedule at T0+3h (next 1h multiple after T0+2.5h) ✓
     */
    private suspend fun schedulePeriodicTask(
        id: String,
        trigger: TaskTrigger.Periodic,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        tags: Set<String> = emptySet()
    ): ScheduleResult {
        val intervalMs = trigger.intervalMs
        val nowMs = TaskRun.nowMs()
        // Read before the policy is applied, which may delete it.
        val existing = fileStorage.loadTaskMetadata(id, periodic = true).takeIf { policy != ExistingPolicy.REPLACE }
        if (!handleExistingPolicy(id, policy, isPeriodic = true)) return ScheduleResult.ACCEPTED

        val firstDelayMs = when {
            trigger.initialDelayMs > 0 -> trigger.initialDelayMs
            trigger.runImmediately -> 0L
            else -> intervalMs
        }
        // Metadata from v2.4.0 and below has no anchor and starts over.
        val anchorMs = existing?.get("anchoredStartMs")?.toLongOrNull()
        val dueMs = when {
            anchorMs == null -> nowMs + firstDelayMs
            // The timer goes on. Also when it is over and iOS just did not wake the app yet: an app that
            // updates its tasks at every start would otherwise put them off every time.
            existing["intervalMs"] == "$intervalMs" && TaskRun.META_NOT_BEFORE_MS in existing ->
                existing.getValue(TaskRun.META_NOT_BEFORE_MS).toLongOrNull() ?: nowMs
            else -> TaskRun.nextPeriodMs(anchorMs, intervalMs, nowMs)
        }
        Logger.i(LogTags.SCHEDULER, "Periodic task '$id', every $intervalMs ms, next in ${dueMs - nowMs} ms")

        // No deadline for periodic work — see the matching note in Android's schedulePeriodicWork: a
        // deadline on a recurring task is a delayed cancel.
        val metadata = taskMetadata(workerClassName, constraints, inputJson, tags) + mapOf(
            "isPeriodic" to "true",
            "intervalMs" to "$intervalMs",
            "anchoredStartMs" to "${anchorMs ?: dueMs}",
            TaskRun.META_NOT_BEFORE_MS to "$dueMs"
        )
        fileStorage.saveTaskMetadata(id, metadata, periodic = true)
        return submitTask(id, metadata, "periodic task '$id'")
    }

    /** What every kind of task needs to run later, even in another process. */
    private fun taskMetadata(
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        tags: Set<String>
    ): Map<String, String> = buildMap {
        put("workerClassName", workerClassName)
        put("inputJson", inputJson ?: "")
        put("requiresNetwork", "${constraints.requiresNetwork}")
        put("requiresCharging", "${constraints.requiresCharging}")
        put("isHeavyTask", "${constraints.isHeavyTask}")
        // The keys below are only written when set. For maxRetries, absence means the platform default.
        if (constraints.maxRetries >= 0) put(DynamicTaskDispatcher.META_MAX_RETRIES, "${constraints.maxRetries}")
        if (tags.isNotEmpty()) put(DynamicTaskDispatcher.META_TAGS, tags.joinToString(","))
        putStandaloneConstraintMetadata(constraints)
    }

    /** Asks iOS for a BGTask for a task whose [metadata] is saved, or puts it in the dynamic queue. */
    private suspend fun submitTask(id: String, metadata: Map<String, String>, description: String): ScheduleResult {
        val request = createBackgroundTaskRequest(id, reconstructConstraintsFromMetadata(metadata))
        val wakeAtMs = TaskRun.wakeAtMs(metadata) ?: TaskRun.nowMs()
        request.earliestBeginDate = NSDate.dateWithTimeIntervalSince1970(wakeAtMs / 1000.0)
        return submitTaskRequest(request, description)
    }

    /**
     * Asks iOS again for a task that is not finished. The metadata says when and with what constraints.
     * Does nothing if the task was cancelled meanwhile.
     */
    internal suspend fun resubmit(id: String) = schedulingMutex.withLock {
        val metadata = IosBackgroundTaskHandler.resolveTaskMetadata(id, fileStorage)?.rawMeta ?: return@withLock
        submitTask(id, metadata, "task '$id' again")
        Unit
    }

    /**
     * Schedule a one-time task
     */
    private suspend fun scheduleOneTimeTask(
        id: String,
        trigger: TaskTrigger.OneTime,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        tags: Set<String> = emptySet(),
        deadlineMs: Long? = null
    ): ScheduleResult {
        Logger.i(LogTags.SCHEDULER, "Scheduling one-time task - ID: '$id', Delay: ${trigger.initialDelayMs}ms")

        if (!handleExistingPolicy(id, policy, isPeriodic = false)) return ScheduleResult.ACCEPTED

        val metadata = buildMap {
            putAll(taskMetadata(workerClassName, constraints, inputJson, tags))
            if (trigger.initialDelayMs > 0) {
                put(TaskRun.META_NOT_BEFORE_MS, "${TaskRun.nowMs() + trigger.initialDelayMs}")
            }
            if (deadlineMs != null) put(DynamicTaskDispatcher.META_DEADLINE_MS, "$deadlineMs")
        }
        fileStorage.saveTaskMetadata(id, metadata, periodic = false)
        return submitTask(id, metadata, "one-time task '$id'")
    }

    /**
     * Schedule a windowed task (execute within a time window).
     *
     * **iOS Limitation**: BGTaskScheduler accepts only `earliestBeginDate`; there is no way
     * to tell the OS a deadline, so it still decides opportunistically when to run the task.
     *
     * **Implementation**:
     * - `earliest` → maps to `earliestBeginDate`
     * - `latest` → persisted as the `windowLatest` metadata key and enforced by the library at
     *   execution time: [IosBackgroundTaskHandler.handleSingleTask] and
     *   [dev.brewkits.kmpworkmanager.background.data.ChainExecutor] both skip work whose window
     *   has already closed rather than running it late. A window that is already closed at
     *   schedule time is rejected outright by the guard below.
     *
     * **Best Practice**: treat `latest` as "do not run after this", not "will run by this". If
     * the work must actually start at a given moment, use an exact alarm.
     *
     * @param id Unique task identifier
     * @param trigger Windowed trigger with earliest and latest times
     * @param workerClassName Worker class name
     * @param constraints Execution constraints
     * @param inputJson Worker input data
     * @param policy Policy for handling existing tasks
     */
    private suspend fun scheduleWindowedTask(
        id: String,
        trigger: TaskTrigger.Windowed,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        tags: Set<String> = emptySet(),
        deadlineMs: Long? = null
    ): ScheduleResult {
        val nowMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
        val earliestDate = NSDate.dateWithTimeIntervalSince1970(trigger.earliest / 1000.0)
        val latestDate = NSDate.dateWithTimeIntervalSince1970(trigger.latest / 1000.0)

        Logger.i(
            LogTags.SCHEDULER,
            "Scheduling windowed task - ID: '$id', Window: $earliestDate to $latestDate"
        )

        // Deadline guard: reject immediately if the window has already closed.
        if (trigger.latest < nowMs) {
            Logger.e(
                LogTags.SCHEDULER,
                "❌ Windowed task '$id' DEADLINE_ALREADY_PASSED — latest=$latestDate is in the past. " +
                    "The business window is gone; the task will not be scheduled."
            )
            return ScheduleResult.DEADLINE_ALREADY_PASSED
        }

        // QoS-aware warning: BGTaskScheduler is opportunistic — it ignores 'latest'.
        // Warn loudly when the window is tight so developers can switch to Exact trigger.
        val windowMs = trigger.latest - maxOf(trigger.earliest, nowMs)
        val windowMinutes = windowMs / 60_000
        if (windowMinutes < 30) {
            Logger.w(
                LogTags.SCHEDULER,
                "⚠️ Windowed task '$id' has a tight window (~${windowMinutes}min). " +
                    "iOS may not wake the app before $latestDate, and after that the task is skipped. " +
                    "If this is deadline-critical (e.g. pre-flight sync), use TaskTrigger.Exact with ExactAlarmIOSBehavior instead."
            )
        } else {
            Logger.w(
                LogTags.SCHEDULER,
                "⚠️ iOS may not wake the app before the window closes ($latestDate). The task is then skipped."
            )
        }

        if (!handleExistingPolicy(id, policy, isPeriodic = false)) return ScheduleResult.ACCEPTED

        val metadata = buildMap {
            putAll(taskMetadata(workerClassName, constraints, inputJson, tags))
            put("windowEarliest", trigger.earliest.toString())
            put(IosBackgroundTaskHandler.META_WINDOW_LATEST, trigger.latest.toString())
            if (trigger.earliest > nowMs) put(TaskRun.META_NOT_BEFORE_MS, "${trigger.earliest}")
            // A Windowed trigger's `latest` IS a deadline and iOS cannot enforce it natively,
            // so default to it when the caller gave no explicit deadline.
            put(DynamicTaskDispatcher.META_DEADLINE_MS, "${deadlineMs ?: trigger.latest}")
        }
        fileStorage.saveTaskMetadata(id, metadata, periodic = false)
        return submitTask(id, metadata, "windowed task '$id'")
    }

    /**
     * Makes way for the new schedule of a task, or returns false if the existing one is kept.
     *
     * Both kinds of metadata count: a one-time task and a periodic one with the same id are the same
     * task, and the one left behind would run instead of the new one.
     */
    private suspend fun handleExistingPolicy(id: String, policy: ExistingPolicy, isPeriodic: Boolean): Boolean {
        check(policy != ExistingPolicy.APPEND) { "enqueue() refuses APPEND" }
        val existing = fileStorage.loadTaskMetadata(id, periodic = false)
            ?: fileStorage.loadTaskMetadata(id, periodic = true)
            ?: return true

        if (policy == ExistingPolicy.KEEP && isStillScheduled(id, existing)) {
            Logger.i(LogTags.SCHEDULER, "Task '$id' already exists, KEEP policy - skipping")
            return false
        }
        // Not stopped: a worker may schedule itself anew. But it must not touch the new schedule when it ends.
        TaskRuns.takeOver(fileStorage.runKey(id), stop = false)
        when (policy) {
            ExistingPolicy.KEEP -> {
                Logger.w(LogTags.SCHEDULER, "Task '$id' exists but nothing would run it. Scheduling it anew.")
                deleteMetadata(id)
            }
            ExistingPolicy.REPLACE -> withdraw(id)
            ExistingPolicy.APPEND -> error("enqueue() refuses APPEND")
            // The metadata that schedulePeriodicTask continues from stays until it is overwritten.
            ExistingPolicy.UPDATE -> {
                BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(id)
                fileStorage.deleteTaskMetadata(id, periodic = !isPeriodic)
            }
        }
        return true
    }

    /**
     * BGTaskScheduler knows only the identifiers from Info.plist. Other tasks are in the queue, and an
     * exact alarm is a notification, whose metadata is deleted once the app has caught up on it.
     */
    private suspend fun isStillScheduled(id: String, metadata: Map<String, String>): Boolean =
        metadata["exactAlarm"] == "true" ||
            TaskRuns.isRunning(fileStorage.runKey(id)) ||
            if (id in infoPlistTaskIds) isTaskPending(id) else fileStorage.isTaskPending(id)

    private fun deleteMetadata(id: String) {
        fileStorage.deleteTaskMetadata(id, periodic = false)
        fileStorage.deleteTaskMetadata(id, periodic = true)
    }

    /** Takes a standalone task back from iOS and deletes it. Does not touch a chain with the same id. */
    private fun withdraw(id: String) {
        BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(id)
        // UNUserNotificationCenter requires a valid app bundle.
        // Without one (e.g. in test .kexe), currentNotificationCenter() crashes with
        // NSInternalInconsistencyException: bundleProxyForCurrentProcess is nil.
        if (NSBundle.mainBundle.bundleIdentifier != null) {
            UNUserNotificationCenter.currentNotificationCenter()
                .removePendingNotificationRequestsWithIdentifiers(listOf(id))
        }
        deleteMetadata(id)
    }

    /** After a task with its own identifier is done: takes back a request that is no longer needed. */
    internal fun withdrawRequest(id: String) {
        if (id in infoPlistTaskIds && !isTestMode) BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(id)
    }

    /**
     * Check if a task is actually pending in BGTaskScheduler.
     */
    private suspend fun isTaskPending(taskId: String): Boolean = suspendCancellableCoroutine { continuation ->
        BGTaskScheduler.sharedScheduler.getPendingTaskRequestsWithCompletionHandler { requests ->
            if (continuation.isActive) {
                val taskList = requests?.filterIsInstance<BGTaskRequest>() ?: emptyList()
                val isPending = taskList.any { it.identifier == taskId }
                continuation.resume(isPending)
            } else {
                Logger.d(LogTags.SCHEDULER, "isTaskPending cancelled for $taskId - callback ignored")
            }
        }

        continuation.invokeOnCancellation {
            Logger.d(LogTags.SCHEDULER, "isTaskPending cancelled for $taskId")
        }
    }

    /**
     * Create appropriate background task request based on constraints
     * Note: iOS BGTaskScheduler does not have a direct QoS API. QoS is managed by iOS based on:
     * - Task type (BGAppRefreshTask vs BGProcessingTask)
     * - System conditions (battery, network, etc.)
     * - App priority and background refresh settings
     */
    private fun createBackgroundTaskRequest(id: String, constraints: Constraints): BGTaskRequest {
        // Log QoS level for developer awareness (iOS manages actual priority automatically)
        Logger.d(LogTags.SCHEDULER, "Task QoS level: ${constraints.qos} (iOS manages priority automatically)")

        return if (constraints.isHeavyTask) {
            Logger.d(LogTags.SCHEDULER, "Creating BGProcessingTaskRequest for heavy task")
            BGProcessingTaskRequest(identifier = id).apply {
                requiresExternalPower = constraints.requiresCharging
                requiresNetworkConnectivity = constraints.requiresNetwork
            }
        } else {
            Logger.d(LogTags.SCHEDULER, "Creating BGAppRefreshTaskRequest for light task")
            BGAppRefreshTaskRequest(identifier = id)
        }
    }

    /**
     * Submit task request to BGTaskScheduler with proper error handling.
     * Includes a fallback for iOS Simulator where BGTaskScheduler is unavailable.
     */
    private suspend fun submitTaskRequest(request: BGTaskRequest, taskDescription: String): ScheduleResult {
        val id = request.identifier
        
        // Handle Dynamic Tasks: If the ID is not in Info.plist, we use the internal queue + Master Dispatcher
        // Note: we check this BEFORE the bundleIdentifier == null check to allow integration testing
        // of the dispatcher logic in unit tests.
        if (id != MASTER_DISPATCHER_IDENTIFIER && id != CHAIN_EXECUTOR_IDENTIFIER && id !in infoPlistTaskIds) {
            Logger.i(LogTags.SCHEDULER, "Task '$id' is dynamic (not in Info.plist). Enqueuing for Master Dispatcher.")

            return try {
                fileStorage.enqueueTask(id)
                submitMasterDispatcher()
            } catch (e: IllegalStateException) {
                // The queue is full or the disk is. Nothing would ever run the task, so it must not stay.
                Logger.e(LogTags.SCHEDULER, "Failed to enqueue dynamic task '$id'", e)
                deleteMetadata(id)
                ScheduleResult.REJECTED_OS_POLICY
            }
        }

        // In test environment, BGTaskScheduler is unavailable - simulate success
        if (isTestMode) {
            Logger.d(LogTags.SCHEDULER, "Test mode: simulating accepted submission for $taskDescription")
            return ScheduleResult.ACCEPTED
        }

        // iOS Simulator Fallback
        //
        // ⚠️ Important contract — this fallback uses `delay()` on a coroutine, which does NOT
        // model production BGTaskScheduler behaviour:
        //
        //   • On production iOS, BGTaskScheduler hands the task off to a system daemon
        //     (`dasd` / `BackgroundTaskAgent`). The daemon decides when to wake the app.
        //     Delays are clock-wall: a task scheduled for 10 min runs ~10 min later regardless
        //     of whether the user backgrounded the app.
        //
        //   • In the simulator fallback, `delay(delayMs)` runs on a GCD-backed K/N worker
        //     thread. When the iOS Simulator suspends the app (user hits Home button), GCD
        //     queues are paused — `delay()` FREEZES. The task runs only after the user
        //     re-foregrounds the app, with the suspended time NOT counted.
        //
        // Net effect: a developer who writes a test on the simulator may see the task fire
        // "after 10 minutes" of foreground time, conclude the schedule works, then ship to
        // production where iOS may never fire the BGTask (opportunistic scheduling, see
        // docs/IOS_BGTASK_LIMITS.md). This is a DX trap, not a correctness bug — but it is
        // a real one, hence the loud warning in every fallback invocation.
        if (isSimulator) {
            Logger.w(
                LogTags.SCHEDULER,
                "iOS Simulator detected — BGTaskScheduler is unavailable. Falling back to " +
                    "coroutine `delay()` simulation. THIS IS NOT REPRESENTATIVE OF PRODUCTION " +
                    "BEHAVIOUR: delay() freezes when the simulator app is backgrounded, whereas " +
                    "production BGTaskScheduler uses wall-clock scheduling decided by the OS. " +
                    "Always validate scheduling on a real device. See docs/IOS_BGTASK_LIMITS.md."
            )

            if (singleTaskExecutor != null) {
                val delaySeconds = request.earliestBeginDate?.timeIntervalSinceNow ?: 0.0
                val delayMs = (delaySeconds * 1000.0).toLong().coerceAtLeast(0L)

                Logger.i(
                    LogTags.SCHEDULER,
                    "Simulator fallback: executing '$taskDescription' in ${delayMs}ms " +
                        "(wall-clock if app stays foregrounded; pauses if backgrounded)"
                )

                backgroundScope.launch {
                    delay(delayMs)
                    IosBackgroundTaskHandler.runSingleTask(id, this@NativeTaskScheduler, singleTaskExecutor)
                }
                return ScheduleResult.ACCEPTED
            } else {
                Logger.e(LogTags.SCHEDULER, "Simulator fallback failed: singleTaskExecutor not provided to NativeTaskScheduler")
                // Fall through to OS call which will fail with error 1, providing standard diagnostic
            }
        }

        return memScoped {
            val errorPtr = alloc<ObjCObjectVar<NSError?>>()
            val success = BGTaskScheduler.sharedScheduler.submitTaskRequest(request, errorPtr.ptr)

            if (success) {
                Logger.i(LogTags.SCHEDULER, "Successfully submitted $taskDescription")
                ScheduleResult.ACCEPTED
            } else {
                val error = errorPtr.value
                val errorMessage = error?.localizedDescription ?: "Unknown error"
                Logger.e(LogTags.SCHEDULER, "Failed to submit $taskDescription: $errorMessage")
                ScheduleResult.REJECTED_OS_POLICY
            }
        }
    }

    /**
     * Asks iOS to run the dynamic tasks when the first of them is due. There is one request for all of
     * them, so it is always derived from the whole queue.
     */
    internal suspend fun submitMasterDispatcher(): ScheduleResult {
        val summary = fileStorage.getDynamicQueueConstraintSummary()
        if (isTestMode) return ScheduleResult.ACCEPTED
        if (!isSimulator) {
            val isAccepted = IosBackgroundTaskHandler.submitMasterDispatcherRequest(summary)
            return if (isAccepted) ScheduleResult.ACCEPTED else ScheduleResult.REJECTED_OS_POLICY
        }
        if (singleTaskExecutor == null) {
            Logger.e(LogTags.SCHEDULER, "iOS Simulator has no BGTaskScheduler, and there is no executor to use instead")
            return ScheduleResult.REJECTED_OS_POLICY
        }
        val delayMs = (summary.earliestBackoffFloorMs ?: 0L) - TaskRun.nowMs()
        Logger.w(LogTags.SCHEDULER, "iOS Simulator has no BGTaskScheduler: running dynamic tasks after a delay instead")
        backgroundScope.launch {
            delay(delayMs.coerceAtLeast(SIMULATOR_DELAY_MS))
            DynamicTaskDispatcher(singleTaskExecutor, fileStorage).executePendingTasks(this@NativeTaskScheduler)
        }
        return ScheduleResult.ACCEPTED
    }

    /**
     * Schedule exact alarm with iOS-specific behavior handling.
     *
     * Implements ExactAlarmIOSBehavior for transparent exact alarm handling.
     *
     * **Background**: iOS does NOT support background code execution at exact times.
     * This method provides three explicit behaviors based on constraints.exactAlarmIOSBehavior:
     * 1. SHOW_NOTIFICATION (default): Display UNNotification at exact time
     * 2. ATTEMPT_BACKGROUND_RUN: Schedule BGAppRefreshTask (not guaranteed to run at exact time)
     * 3. THROW_ERROR: Throw exception to force developer awareness
     *
     * @param id Task identifier
     * @param trigger Exact trigger with timestamp
     * @param workerClassName Worker class (used only for ATTEMPT_BACKGROUND_RUN, ignored for SHOW_NOTIFICATION)
     * @param constraints Execution constraints (contains exactAlarmIOSBehavior)
     * @param inputJson Worker input data
     * @return ScheduleResult indicating success/failure
     * @throws UnsupportedOperationException if exactAlarmIOSBehavior is THROW_ERROR
     */
    private suspend fun scheduleExactAlarm(
        id: String,
        trigger: TaskTrigger.Exact,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?,
        policy: ExistingPolicy,
        tags: Set<String>,
        deadlineMs: Long?
    ): ScheduleResult {
        val behavior = constraints.exactAlarmIOSBehavior

        Logger.i(
            LogTags.ALARM,
            "Scheduling exact alarm - ID: '$id', Time: ${trigger.atEpochMillis}, Behavior: $behavior"
        )

        if (behavior != ExactAlarmIOSBehavior.THROW_ERROR && !handleExistingPolicy(id, policy, isPeriodic = false)) {
            return ScheduleResult.ACCEPTED
        }
        val metadata = buildMap {
            putAll(taskMetadata(workerClassName, constraints, inputJson, tags))
            put("exactAlarm", "true")
            put("targetTime", trigger.atEpochMillis.toString())
            if (deadlineMs != null) put(DynamicTaskDispatcher.META_DEADLINE_MS, "$deadlineMs")
            if (trigger.atEpochMillis > TaskRun.nowMs()) put(TaskRun.META_NOT_BEFORE_MS, "${trigger.atEpochMillis}")
        }

        return when (behavior) {
            ExactAlarmIOSBehavior.SHOW_NOTIFICATION -> {
                scheduleExactNotification(id, trigger, workerClassName, metadata)
            }

            ExactAlarmIOSBehavior.ATTEMPT_BACKGROUND_RUN -> {
                Logger.w(
                    LogTags.ALARM,
                    "⚠️ ATTEMPT_BACKGROUND_RUN: iOS will TRY to run around specified time, but timing is NOT guaranteed"
                )
                // Also lets checkAndExecuteMissedExactAlarms catch up on it.
                fileStorage.saveTaskMetadata(id, metadata, periodic = false)
                submitTask(id, metadata, "best-effort background task '$id'")
            }

            ExactAlarmIOSBehavior.THROW_ERROR -> {
                val errorMessage = """
                    ❌ iOS does not support exact alarms for background code execution.

                    TaskTrigger.Exact on iOS can only:
                    1. Show notification at exact time (SHOW_NOTIFICATION)
                    2. Attempt opportunistic background run (ATTEMPT_BACKGROUND_RUN - not guaranteed)

                    To fix this error, choose one of:

                    Option 1: Show notification (user-facing events)
                    Constraints(exactAlarmIOSBehavior = ExactAlarmIOSBehavior.SHOW_NOTIFICATION)

                    Option 2: Best-effort background run (non-critical sync)
                    Constraints(exactAlarmIOSBehavior = ExactAlarmIOSBehavior.ATTEMPT_BACKGROUND_RUN)

                    Option 3: Platform-specific implementation
                    if (Platform.isIOS) {
                        // Use notification or rethink approach
                    } else {
                        // Use TaskTrigger.Exact on Android
                    }

                    See: ExactAlarmIOSBehavior documentation
                """.trimIndent()

                Logger.e(LogTags.ALARM, errorMessage)
                throw UnsupportedOperationException(errorMessage)
            }
        }
    }

    /**
     * Schedule exact notification using UNUserNotificationCenter.
     * This is the default and recommended approach for exact alarms on iOS.
     *
     * Metadata is always saved to disk so that [checkAndExecuteMissedExactAlarms]
     * can catch up if notifications are denied or the user never taps the notification.
     *
     * NOTE: The notification body intentionally does NOT include inputJson.
     * Worker input data may contain PII or secrets; exposing it in a system
     * notification would be a privacy/security violation.
     */
    private suspend fun scheduleExactNotification(
        id: String,
        trigger: TaskTrigger.Exact,
        workerClassName: String,
        metadata: Map<String, String>
    ): ScheduleResult {
        Logger.i(LogTags.ALARM, "Scheduling exact notification - ID: '$id', Time: ${trigger.atEpochMillis}")

        // Save metadata so catch-up can execute this task if the notification is missed
        fileStorage.saveTaskMetadata(id, metadata, periodic = false)
        if (isTestMode) return ScheduleResult.ACCEPTED

        val content = UNMutableNotificationContent().apply {
            // An app can translate or replace the texts in its Localizable.strings.
            val texts = NSBundle.mainBundle
            val name = workerClassName.substringAfterLast('.')
            setTitle(texts.localizedStringForKey("kmp_exact_alarm_title", "Scheduled Task", null))
            setBody(texts.localizedStringForKey("kmp_exact_alarm_body", "Task '$name' is ready to run", null))
            setSound(UNNotificationSound.defaultSound)
        }

        // An interval, not calendar components: those would move the alarm when the user changes time zone.
        val delaySeconds = (trigger.atEpochMillis - TaskRun.nowMs()) / 1000.0
        val notifTrigger = UNTimeIntervalNotificationTrigger.triggerWithTimeInterval(maxOf(1.0, delaySeconds), false)
        val request = UNNotificationRequest.requestWithIdentifier(id, content, notifTrigger)

        UNUserNotificationCenter.currentNotificationCenter().addNotificationRequest(request) { error ->
            if (error != null) {
                Logger.e(LogTags.ALARM, "Error scheduling notification '$id': ${error.localizedDescription}")
            } else {
                Logger.i(LogTags.ALARM, "Successfully scheduled exact notification '$id'")
            }
        }
        return ScheduleResult.ACCEPTED
    }

    /**
     * Execute any exact-alarm tasks that were missed while the app was not running.
     *
     * ## ⚠️ EXACT ALARMS ON iOS ARE NOT GUARANTEED TO EXECUTE IF THE USER NEVER OPENS THE APP
     *
     * Unlike Android's `AlarmManager.setExactAndAllowWhileIdle` (which the OS will fire
     * even when the app is fully closed), iOS has **no equivalent primitive** for
     * "wake up at exactly time T and run this code". The closest iOS offers are:
     *
     *  - `UNUserNotificationCenter` local notifications — these fire at the requested time,
     *    but they only show a banner / play a sound. They do not run your code unless the
     *    user taps the notification.
     *  - `BGTaskScheduler` — opportunistic, no guaranteed timing (see `docs/IOS_BGTASK_LIMITS.md`).
     *
     * This library's exact-alarm implementation on iOS does a "best-effort + catch-up"
     * pattern: it schedules a local notification AND attempts to use BGTaskScheduler,
     * but the actual worker code only runs when one of these happens:
     *
     *  1. iOS opportunistically fires the BGTask (rare for time-critical workloads —
     *     `dasd` deprioritises apps that don't see regular foreground use).
     *  2. The user **opens the app**, triggering [applicationDidBecomeActive] → this
     *     catch-up function → missed-task execution.
     *
     * ### What this means for you
     *
     * **DO NOT** use exact alarms on iOS for any of these:
     *
     *  - 🚫 **Alarm clock / wake-up apps** — the user expects an alarm to ring at 7 AM
     *    regardless of whether they've opened your app recently. iOS will not deliver this.
     *  - 🚫 **Medication reminders** — same reason. Use a `UNCalendarNotificationTrigger`
     *    notification with sound (which iOS will fire reliably), and put your code in
     *    `userNotificationCenter(_:didReceive:)` if the user taps it.
     *  - 🚫 **Trading / financial transaction triggers** — "execute trade at 3 PM" cannot
     *    be guaranteed. Use a server-side scheduler.
     *  - 🚫 **Anything where missing the time window has irreversible cost** — invitations
     *    expiring, time-locked content unlock, etc. Drive these from a server / push.
     *
     * Exact alarms on iOS via this library are appropriate for **non-critical opportunistic
     * work** that the user is expected to open the app for anyway: "sync drafts when the
     * app opens after 2 AM", "remind the user the next time they open the app and it's
     * past 8 PM", etc.
     *
     * ### What this catch-up function actually covers
     *
     * **When to call**: From `applicationDidBecomeActive` in your AppDelegate. This catches
     * three failure modes:
     * 1. **Notification permission denied** — `UNUserNotificationCenter` never fires, so the
     *    task is silently lost without this catch-up.
     * 2. **User ignored/dismissed notification** — the notification fired but no background
     *    work was triggered. (Most common case in practice.)
     * 3. **iOS never opportunistically fired the BGTask** — `dasd` deprioritised the
     *    request, or the device was in Low Power Mode at the scheduled time.
     *
     * Tasks scheduled with [ExactAlarmIOSBehavior.ATTEMPT_BACKGROUND_RUN] are also caught here
     * if iOS never ran the BGTask opportunity.
     *
     * The scan runs on a background thread — [execute] is called from a background thread.
     * If your worker execution needs to happen on the main thread, dispatch inside [execute].
     *
     * ```kotlin
     * // iosMain, called from Swift each time the app becomes active
     * fun runMissedAlarms() {
     *     val kmp = KmpWorkManager.getInstance()
     *     (kmp.backgroundTaskScheduler as NativeTaskScheduler).checkAndExecuteMissedExactAlarms { worker, input ->
     *         scope.launch { kmp.singleTaskExecutor.executeTask(worker, input) }
     *     }
     * }
     * ```
     *
     * @param execute Called for each missed task on a **background thread**. Receives the worker
     *   class name and optional input JSON. Exceptions thrown here are caught and logged; other
     *   tasks continue.
     */
    fun checkAndExecuteMissedExactAlarms(execute: (workerClassName: String, inputJson: String?) -> Unit) {
        // Run on background scope to avoid blocking the main thread (UI jank / ANR risk).
        // runBlocking on Main was previously used here because loadTaskMetadata is suspend.
        // Moving to backgroundScope.launch eliminates the main-thread block while keeping
        // all file operations off the caller's thread.
        backgroundScope.launch {
            var scanned = 0
            fileStorage.listOneTimeTaskIdsDecoded().forEach { taskId ->
                scanned++
                catchUp(taskId, execute)
            }
            if (scanned > 0) Logger.d(LogTags.ALARM, "Catch-up scan complete: $scanned entries checked")
        }
    }

    @Suppress("TooGenericExceptionCaught") // [execute] is the app's code. The other alarms still have to run.
    private suspend fun catchUp(id: String, execute: (workerClassName: String, inputJson: String?) -> Unit) {
        val metadata = fileStorage.loadTaskMetadata(id, periodic = false) ?: return
        if (metadata["exactAlarm"] != "true") return
        val workerClassName = metadata["workerClassName"] ?: return
        val now = TaskRun.nowMs()
        val overdueMs = now - (metadata["targetTime"]?.toLongOrNull() ?: return)
        if (overdueMs < 0 || TaskRuns.isRunning(fileStorage.runKey(id))) return

        val deadline = TaskRun.deadlineMs(metadata)
        if (deadline != null && now > deadline) {
            Logger.w(LogTags.ALARM, "Missed exact alarm '$id' is past its deadline and will not run")
            withdraw(id)
            TaskEventManager.emit(TaskCompletionEvent(workerClassName, false, "Deadline exceeded — task skipped"))
            return
        }
        Logger.i(LogTags.ALARM, "Catch-up: executing missed exact alarm '$id' ($workerClassName), $overdueMs ms late")
        try {
            execute(workerClassName, metadata["inputJson"]?.takeIf { it.isNotEmpty() })
            // Unless it was scheduled anew meanwhile.
            if (fileStorage.loadTaskMetadata(id, periodic = false) == metadata) withdraw(id)
        } catch (e: Exception) {
            Logger.e(LogTags.ALARM, "❌ Catch-up failed for '$id', trying again at the next call", e)
        }
    }

    /**
     * Reject unsupported trigger type with logging
     */
    private fun rejectUnsupportedTrigger(triggerName: String): ScheduleResult {
        Logger.w(LogTags.SCHEDULER, "$triggerName triggers not supported on iOS (Android only)")
        return ScheduleResult.REJECTED_OS_POLICY
    }

    override fun beginWith(task: TaskRequest): TaskChain {
        return TaskChain(this, listOf(task))
    }

    override fun beginWith(tasks: List<TaskRequest>): TaskChain {
        return TaskChain(this, tasks)
    }

    /**
     * Enqueues a task chain for execution.
     *
     * Now suspending to prevent deadlock risks.
     * Removed runBlocking calls that could cause deadlocks under load.
     */
    override suspend fun enqueueChain(chain: TaskChain, id: String?, policy: ExistingPolicy) {
        // Await migration before accessing storage, same as enqueue().
        // Guard with a timeout: if migration hangs, we throw rather than deadlock the BGTask budget.
        try {
            withTimeout(5_000L) { migrationComplete.await() }
        } catch (e: TimeoutCancellationException) {
            Logger.e(LogTags.CHAIN, "Migration did not complete within 5s — rejecting enqueueChain")
            throw IllegalStateException("KmpWorkManager: storage migration timed out after 5s. Chain not enqueued.")
        }

        awaitCancellations()

        // HARD REQUIREMENT: Ensure the generic chain executor task ID is declared in Info.plist.
        // If missing, iOS rejects the BGProcessingTaskRequest without error at the call site.
        if (NSBundle.mainBundle.bundleIdentifier != null && CHAIN_EXECUTOR_IDENTIFIER !in permittedTaskIds) {
            val errorMsg = "CHAIN EXECUTOR TASK ID '$CHAIN_EXECUTOR_IDENTIFIER' NOT CONFIGURED. " +
                "Add it to Info.plist > BGTaskSchedulerPermittedIdentifiers or chains will never execute."
            Logger.e(LogTags.CHAIN, "❌ $errorMsg")
            throw IllegalStateException(errorMsg)
        }

        val steps = chain.getSteps()
        if (steps.isEmpty()) {
            Logger.w(LogTags.CHAIN, "Attempted to enqueue empty chain, ignoring")
            return
        }

        val chainId = id ?: NSUUID.UUID().UUIDString()
        Logger.i(LogTags.CHAIN, "Enqueuing chain - ID: $chainId, Steps: ${steps.size}, Policy: $policy")

        // UPDATE has no interval-preserving meaning for chains (there is no recurring
        // anchor to preserve — a chain is a one-shot pipeline), so it degrades to REPLACE
        // here. This matches Android, where enqueueChain maps UPDATE to
        // ExistingWorkPolicy.REPLACE for the same reason. UPDATE only carries its distinct
        // "keep the timer anchor" semantics on periodic tasks (see handleExistingPolicy).
        //
        // APPEND does not stop the run of the chain: it goes on with the new steps.
        val chainPolicyIsReplace = when (policy) {
            ExistingPolicy.REPLACE, ExistingPolicy.UPDATE -> true
            ExistingPolicy.KEEP, ExistingPolicy.APPEND -> false
        }

        if (chainPolicyIsReplace) {
            // Cancel any running execution of this chain across ALL ChainExecutor
            // instances (e.g. a prior BGTask still running when the new request arrives).
            ChainJobRegistry.cancel(chainId)
        }

        // Only now: the run that was just stopped may have needed the lock to end.
        fileStorage.chainLock(chainId).withLock {
            when {
                policy == ExistingPolicy.APPEND -> appendChain(chainId, steps)
                else -> storeChain(chainId, steps, policy, chainPolicyIsReplace)
            }
        }
    }

    private suspend fun storeChain(
        chainId: String,
        steps: List<List<TaskRequest>>,
        policy: ExistingPolicy,
        chainPolicyIsReplace: Boolean
    ) {
        if (fileStorage.chainExists(chainId)) {
            if (!chainPolicyIsReplace) {
                keepChain(chainId)
                return
            }
            fileStorage.newChainGeneration(chainId)
            Logger.i(LogTags.CHAIN, "Chain $chainId exists, $policy policy - using atomic replace...")
            try {
                fileStorage.replaceChainAtomic(chainId, steps)
                Logger.i(LogTags.CHAIN, "✅ Chain $chainId replaced atomically")
                submitChainExecutor()
                return
            } catch (e: Exception) {
                Logger.e(LogTags.CHAIN, "Failed to replace chain $chainId atomically", e)
                throw e
            }
        }

        fileStorage.newChainGeneration(chainId)

        // 1. Save the chain definition
        fileStorage.saveChainDefinition(chainId, steps)

        // 2. Add the chainId to the execution queue
        try {
            fileStorage.enqueueChain(chainId)
            Logger.d(LogTags.CHAIN, "Added chain $chainId to execution queue. Queue size: ${fileStorage.getQueueSize()}")
        } catch (e: Exception) {
            Logger.e(LogTags.CHAIN, "Failed to enqueue chain $chainId", e)
            throw e
        }

        submitChainExecutor()
    }

    /**
     * The run of the chain, if there is one, reads the definition again before each step and before it
     * ends the chain, so it is not stopped.
     */
    private suspend fun appendChain(chainId: String, steps: List<List<TaskRequest>>) {
        if (fileStorage.chainExists(chainId)) {
            val progress = fileStorage.loadChainProgress(chainId)
            // Unreadable progress may say that the chain is quarantined.
            check(progress != null || !fileStorage.hasChainProgressFile(chainId)) {
                "Cannot append to chain $chainId: its progress cannot be read now"
            }
            check(progress?.isQuarantined != true) {
                "Cannot append to chain $chainId: it is quarantined and would never run. Replace or cancel it."
            }
        }
        if (!fileStorage.chainExists(chainId)) {
            // Nothing of an earlier chain with this id may count for the new one.
            fileStorage.newChainGeneration(chainId)
            fileStorage.clearDeletedMarker(chainId)
            fileStorage.deleteChainProgress(chainId)
        }
        when (fileStorage.appendToChainDefinition(chainId, steps)) {
            AppendResult.APPENDED -> if (!fileStorage.isChainPending(chainId)) fileStorage.putBackChain(chainId)
            AppendResult.CREATED -> fileStorage.enqueueChainIfAbsent(chainId)
            AppendResult.UNREADABLE -> error("Cannot append to chain $chainId: it cannot be read now")
        }
        submitChainExecutor()
    }

    /** With KEEP the chain that is there stays. If nothing would ever run it, it goes back to the queue. */
    private suspend fun keepChain(chainId: String) {
        if (fileStorage.isChainPending(chainId) || fileStorage.loadChainProgress(chainId)?.isQuarantined == true) {
            Logger.i(LogTags.CHAIN, "Chain $chainId already exists, KEEP policy - skipping")
            return
        }
        Logger.w(LogTags.CHAIN, "Chain $chainId exists but was not in the queue, putting it back")
        fileStorage.putBackChain(chainId)
        submitChainExecutor()
    }

    /** Asks iOS to run the chain executor. Without [wake] as soon as possible, for a chain that is new. */
    private fun submitChainExecutor(wake: ChainWake = ChainWake(0, requiresNetwork = false, requiresCharging = false)) {
        // iOS Simulator Fallback for Chains
        if (isSimulator) {
            Logger.w(LogTags.CHAIN, "iOS Simulator detected — BGTaskScheduler is unavailable.")
            if (chainExecutor != null) {
                Logger.i(LogTags.CHAIN, "Simulator fallback: executing chain batch immediately")
                backgroundScope.launch {
                    delay(maxOf(1000, wake.delayMs)) // Small delay to mimic earliestBeginDate
                    chainExecutor.resetShutdownState()
                    chainExecutor.executeChainsInBatch(maxChains = 3, totalTimeoutMs = chainExecutor.chainTimeout)
                }
            } else {
                Logger.e(LogTags.CHAIN, "Simulator fallback failed: chainExecutor not provided to NativeTaskScheduler")
            }
            return
        }
        IosBackgroundTaskHandler.submitChainExecutorRequest(wake)
    }

    override fun cancel(id: String) {
        Logger.i(LogTags.SCHEDULER, "Cancelling task/notification with ID '$id'")

        cancelTask(id)
        cancelChain(id)
    }

    private fun cancelTask(id: String) {
        TaskRuns.takeOver(fileStorage.runKey(id), stop = true)
        withdraw(id)
    }

    /**
     * Deletes the chain at once, so that it is gone even if the app ends now. Stopping it takes a moment,
     * which is waited for before anything new is enqueued.
     */
    private fun cancelChain(id: String) {
        fileStorage.newChainGeneration(id)
        fileStorage.cancelChainDefinition(id)
        inBackground {
            ChainJobRegistry.cancel(id)
            fileStorage.chainLock(id).withLock { fileStorage.deleteChainProgress(id) }
        }
    }

    private val cancellations = atomic(emptySet<Job>())

    private fun inBackground(block: suspend () -> Unit) {
        val job = backgroundScope.launch(start = CoroutineStart.LAZY) { block() }
        cancellations.update { it + job }
        job.invokeOnCompletion { cancellations.update { it - job } }
        job.start()
    }

    /** What was cancelled before must not take what is enqueued after it along. */
    private suspend fun awaitCancellations() {
        val isDone = withTimeoutOrNull(CANCELLATION_TIMEOUT_MS) { cancellations.value.toList().joinAll() } != null
        if (!isDone) Logger.w(LogTags.SCHEDULER, "A cancelled worker does not stop, not waiting any longer")
    }

    /**
     * Cancels all pending or running tasks that carry the given user-defined tag.
     *
     * Scans the chain queue and cancels all chains containing a [TaskRequest] whose
     * [TaskRequest.tags] includes [tag]. Active (running) chains are cancelled via
     * [ChainJobRegistry]. Runs on the background scope to avoid blocking the caller.
     */
    override fun cancelByTag(tag: String) {
        Logger.i(LogTags.SCHEDULER, "Cancelling tasks and chains by tag '$tag'")
        inBackground {
            cancelMatching(tag = tag, workerClassName = null, reason = "tag='$tag'")
        }
    }

    /**
     * Shared body of [cancelByTag] and [cancelByWorkerClass].
     *
     * Covers **both** storage shapes a task can live in — chains (queue + definition files)
     * and standalone tasks (metadata files) — because callers think in terms of "cancel my
     * work", not in terms of which API scheduled it. Missing either half would make
     * cancellation silently partial, which is worse than not offering it.
     */
    private suspend fun cancelMatching(tag: String?, workerClassName: String?, reason: String) {
        val chainIds = fileStorage.findChainIdsByWorkerOrTag(workerClassName = workerClassName, tag = tag)
        val taskIds = fileStorage.findTaskIdsByWorkerOrTag(workerClassName = workerClassName, tag = tag)
        Logger.d(
            LogTags.SCHEDULER,
            "Found ${chainIds.size} chain(s) and ${taskIds.size} standalone task(s) matching $reason"
        )

        for (chainId in chainIds) {
            cancelChainById(chainId, reason)
        }
        for ((taskId, isPeriodic) in taskIds) {
            cancelTask(taskId)
            Logger.d(
                LogTags.SCHEDULER,
                "Cancelled standalone ${if (isPeriodic) "periodic" else "one-time"} task $taskId ($reason)"
            )
        }
    }

    /**
     * Cancels one queued or running chain and leaves the queue in a state [ChainExecutor]
     * can drain cleanly.
     *
     * The deleted-marker write is what makes this safe. Chain IDs live in an append-only
     * queue that has no random-access removal, so a cancelled ID necessarily stays queued
     * until the executor reaches it. Without the marker, the executor would dequeue the ID,
     * find no definition, and log a `Logger.e("No chain definition found")` — an error-level
     * report of a cancellation the caller deliberately requested. With the marker, it takes
     * the existing "chain was cancelled" branch: INFO log, clean skip, marker cleared.
     */
    private suspend fun cancelChainById(chainId: String, reason: String) {
        // Stop the running coroutine first so it cannot re-save progress underneath us.
        ChainJobRegistry.cancel(chainId)
        fileStorage.chainLock(chainId).withLock {
            // The tombstone goes first, so that an executor racing us sees "cancelled" and not "no definition".
            fileStorage.newChainGeneration(chainId)
            fileStorage.cancelChainDefinition(chainId)
            fileStorage.deleteChainProgress(chainId)
        }
        Logger.d(LogTags.SCHEDULER, "Cancelled chain $chainId ($reason)")
    }

    /**
     * Cancels all pending or running tasks whose [TaskRequest.workerClassName] matches
     * [workerClassName].
     *
     * Equivalent to scanning chains for the worker class name.
     */
    override fun cancelByWorkerClass(workerClassName: String) {
        Logger.i(LogTags.SCHEDULER, "Cancelling chains by worker class '$workerClassName'")
        inBackground {
            cancelMatching(
                tag = null,
                workerClassName = workerClassName,
                reason = "worker='$workerClassName'"
            )
        }
    }

    override fun cancelAll() {
        Logger.w(LogTags.SCHEDULER, "Cancelling ALL tasks and notifications")

        // One by one: the app may have BGTasks and notifications of its own.
        val tasks = (fileStorage.listOneTimeTaskIdsDecoded() + fileStorage.listPeriodicTaskIds()).toSet()
        val chains = fileStorage.listChainDefinitionIds().toList()
        tasks.forEach { cancelTask(it) }
        chains.forEach { cancelChain(it) }
        listOf(MASTER_DISPATCHER_IDENTIFIER, CHAIN_EXECUTOR_IDENTIFIER)
            .forEach { BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(it) }
        Logger.d(LogTags.SCHEDULER, "Cancelled ${tasks.size} task(s) and ${chains.size} chain(s)")
    }

    /**
     * Cancel the background scope (call when scheduler is no longer needed).
     * In production, the scheduler is typically a singleton for app lifetime.
     * Call this in tests to prevent coroutine leaks.
     */
    suspend fun close() {
        val job = backgroundScope.coroutineContext[kotlinx.coroutines.Job]
        backgroundScope.cancel()
        job?.join()
        Logger.d(LogTags.SCHEDULER, "NativeTaskScheduler background scope cancelled")
    }

    /**
     * Flush all pending progress updates immediately.
     * Implementation for iOS - delegates to IosFileStorage.
     *
     * This method ensures data durability before app suspension.
     * Critical for iOS where apps can be suspended/terminated aggressively.
     */
    override fun flushPendingProgress() {
        Logger.i(LogTags.SCHEDULER, "Flushing pending progress (iOS)")
        fileStorage.flushAllPendingProgress()
    }

    override suspend fun getExecutionHistory(limit: Int): List<dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord> =
        KmpWorkManagerRuntime.executionHistoryStore?.getRecords(limit) ?: emptyList()

    override suspend fun clearExecutionHistory() {
        KmpWorkManagerRuntime.executionHistoryStore?.clear()
    }

    override fun observeTaskState(id: String): Flow<TaskState> = kotlinx.coroutines.flow.flow {
        // Polling, not push: no OS-level "state changed" callback exists to push from, and
        // this deliberately avoids wiring a live registry into ChainExecutor/
        // SingleTaskExecutor/DynamicTaskDispatcher/IosBackgroundTaskHandler — see this
        // method's KDoc on BackgroundTaskScheduler for the full reasoning. A terminal state
        // (Succeeded/Failed/Cancelled) ends the poll loop — those never change again for a
        // given id — everything else keeps polling until the collector cancels.
        while (true) {
            val state = computeIosTaskState(
                id = id,
                fileStorage = fileStorage,
                permittedTaskIds = infoPlistTaskIds,
                isChainActive = { ChainJobRegistry.isActive(it) },
                isTaskPending = { isTaskPending(it) },
                executionHistory = { KmpWorkManagerRuntime.executionHistoryStore?.getRecords() ?: emptyList() }
            )
            emit(state)
            when (state) {
                is TaskState.Succeeded, is TaskState.Failed, is TaskState.Cancelled -> return@flow
                else -> delay(OBSERVE_TASK_STATE_POLL_INTERVAL_MS)
            }
        }
    }

    override suspend fun queryTasks(
        tags: Set<String>,
        workerClassNames: Set<String>,
        states: Set<TaskState.Kind>
    ): List<dev.brewkits.kmpworkmanager.background.domain.QueriedTask> = queryIosTasks(
        fileStorage = fileStorage,
        permittedTaskIds = infoPlistTaskIds,
        tags = tags,
        workerClassNames = workerClassNames,
        states = states,
        isChainActive = { ChainJobRegistry.isActive(it) },
        isTaskPending = { isTaskPending(it) },
        executionHistory = { KmpWorkManagerRuntime.executionHistoryStore?.getRecords() ?: emptyList() }
    )
}
