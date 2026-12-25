@file:OptIn(dev.brewkits.kmpworkmanager.background.domain.AndroidOnly::class) // iOS scheduler exhaustively handles ContentUri by rejecting it — opt-in is explicit and intentional

package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.background.data.storage.ChainWake
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import kotlinx.cinterop.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.BackgroundTasks.BGAppRefreshTaskRequest
import platform.BackgroundTasks.BGProcessingTaskRequest
import platform.BackgroundTasks.BGTaskRequest
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.*
import platform.UserNotifications.UNCalendarNotificationTrigger
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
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
         * including calls to `isTaskPending()`/`getPendingMasterDispatcherInfo()`, which await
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
            } catch (e: Exception) {
                Logger.e(LogTags.SCHEDULER, "Storage initialization error", e)
            } finally {
                Logger.d(LogTags.SCHEDULER, "Storage initialization completed (migration + maintenance)")
                // Always complete signal, even if migration/maintenance fails
                migrationComplete.complete(Unit)
            }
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
                is TaskTrigger.Exact -> scheduleExactAlarm(id, trigger, workerClassName, constraints, inputJson)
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

        // Read anchor time BEFORE handleExistingPolicy
        val existingMeta = fileStorage.loadTaskMetadata(id, periodic = true)
        val nowMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
        
        // Metadata from v2.4.0 and below lacks 'anchoredStartMs'.
        // Treat such tasks as new schedules to establish a correct anchor and allow immediate run.
        val hasValidAnchor = existingMeta?.get("anchoredStartMs") != null
        var isFirstSchedule = existingMeta == null || !hasValidAnchor

        // When runImmediately = false and no explicit delay is set, defer first run by one
        // full interval. This eliminates the workaround of setting initialDelayMs = intervalMs.
        // Only applies to the first schedule — reschedules always use drift correction.
        val effectiveInitialDelayMs = when {
            isFirstSchedule && !trigger.runImmediately && trigger.initialDelayMs == 0L -> intervalMs
            else -> trigger.initialDelayMs.coerceAtLeast(0L)
        }

        Logger.i(LogTags.SCHEDULER, "Scheduling periodic task - ID: '$id', Interval: ${intervalMs}ms, " +
            "EffectiveInitialDelay: ${effectiveInitialDelayMs}ms, runImmediately: ${trigger.runImmediately}")

        // Anchor to the first intended run time.
        // If REPLACE policy is used, we treat it as a fresh start and ignore any existing anchor.
        val anchoredStartMs = if (policy == ExistingPolicy.REPLACE) {
            (nowMs + effectiveInitialDelayMs)
        } else {
            existingMeta?.get("anchoredStartMs")?.toLongOrNull() ?: (nowMs + effectiveInitialDelayMs)
        }

        // Handle ExistingPolicy. If REPLACE, we must force isFirstSchedule = true
        // so that the nextFireMs computation is bypassed in favor of effectiveInitialDelayMs.
        if (!handleExistingPolicy(id, policy, isPeriodicMetadata = true)) {
            Logger.i(LogTags.SCHEDULER, "Task '$id' already exists, KEEP policy - skipping")
            return ScheduleResult.ACCEPTED
        }
        
        if (policy == ExistingPolicy.REPLACE) {
            isFirstSchedule = true
        }

        val delayMs = if (isFirstSchedule) {
            effectiveInitialDelayMs
        } else {
            // Compute drift-corrected delay for reschedules:
            // Find the next multiple of intervalMs from the anchor that is strictly in the future.
            val elapsedMs = nowMs - anchoredStartMs
            val nextN = if (elapsedMs >= 0) elapsedMs / intervalMs + 1 else 1L
            val nextFireMs = anchoredStartMs + nextN * intervalMs
            // Clamp: min 1 min (OS stability), max intervalMs (protects against backward clock jumps
            // that could produce a multi-year delay when nowMs < anchoredStartMs).
            maxOf(nextFireMs - nowMs, 60_000L).coerceAtMost(intervalMs)
        }

        if (!isFirstSchedule) {
            val driftSavedMs = (intervalMs - delayMs).coerceAtLeast(0)
            if (driftSavedMs > 0) {
                Logger.d(LogTags.SCHEDULER, "Drift correction for '$id': next fire in ${delayMs / 1000}s " +
                    "(saved ${driftSavedMs / 1000}s drift vs naive now+interval)")
            }
        }

        // Save metadata for re-scheduling after execution; preserve anchoredStartMs
        val periodicMetadata = buildMap {
            put("isPeriodic", "true")
            put("intervalMs", "$intervalMs")
            put("anchoredStartMs", "$anchoredStartMs")
            put("workerClassName", workerClassName)
            put("inputJson", inputJson ?: "")
            put("requiresNetwork", "${constraints.requiresNetwork}")
            put("requiresCharging", "${constraints.requiresCharging}")
            put("isHeavyTask", "${constraints.isHeavyTask}")
            if (tags.isNotEmpty()) put(DynamicTaskDispatcher.META_TAGS, tags.joinToString(","))
            // No deadline for periodic work — see the matching note in Android's
            // schedulePeriodicWork: a deadline on a recurring task is a delayed cancel.
            putStandaloneConstraintMetadata(constraints)
        }
        fileStorage.saveTaskMetadata(id, periodicMetadata, periodic = true)

        val request = createBackgroundTaskRequest(id, constraints)
        request.earliestBeginDate = NSDate().dateByAddingTimeInterval(delayMs / 1000.0)

        return submitTaskRequest(request, "periodic task '$id'")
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

        // Handle ExistingPolicy
        if (!handleExistingPolicy(id, policy, isPeriodicMetadata = false)) {
            Logger.i(LogTags.SCHEDULER, "Task '$id' already exists, KEEP policy - skipping")
            return ScheduleResult.ACCEPTED
        }

        val taskMetadata = buildMap {
            put("workerClassName", workerClassName)
            put("inputJson", inputJson ?: "")
            // Mirrors schedulePeriodicTask's own metadata write below. Without these three,
            // a one-time task's isHeavyTask/requiresNetwork/requiresCharging are permanently
            // unrecoverable from disk — getDynamicQueueConstraintSummary() undercounts them
            // as light/unconstrained (they were simply absent from every metadata read), and
            // worse, a dedicated-identifier task's FIRST retry (which round-trips through
            // reconstructConstraintsFromMetadata → scheduler.enqueue → createBackgroundTaskRequest)
            // would silently see isHeavyTask=false and downgrade a BGProcessingTaskRequest
            // (minutes of budget) to a BGAppRefreshTaskRequest (~30s hard ceiling) for every
            // subsequent attempt.
            put("requiresNetwork", "${constraints.requiresNetwork}")
            put("requiresCharging", "${constraints.requiresCharging}")
            put("isHeavyTask", "${constraints.isHeavyTask}")
            // Persist an explicit retry ceiling so the single-task retry loop
            // (DynamicTaskDispatcher.handleOneTimeResult) can honor Constraints.maxRetries.
            // Stored only when set (>= 0); absence means "use the platform default", matching
            // Android. Keyed by the same constant the dispatcher reads back.
            if (constraints.maxRetries >= 0) {
                put(DynamicTaskDispatcher.META_MAX_RETRIES, "${constraints.maxRetries}")
            }
            // Only written when set, so existing metadata files stay byte-identical for
            // callers that never use tags/deadlines (keeps upgrades a no-op on disk).
            if (tags.isNotEmpty()) put(DynamicTaskDispatcher.META_TAGS, tags.joinToString(","))
            if (deadlineMs != null) put(DynamicTaskDispatcher.META_DEADLINE_MS, "$deadlineMs")
            putStandaloneConstraintMetadata(constraints)
        }
        fileStorage.saveTaskMetadata(id, taskMetadata, periodic = false)

        val request = createBackgroundTaskRequest(id, constraints)
        request.earliestBeginDate = NSDate().dateByAddingTimeInterval(trigger.initialDelayMs / 1000.0)

        return submitTaskRequest(request, "one-time task '$id'")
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
                    "iOS BGTaskScheduler cannot honour the 'latest' deadline — the task may run AFTER ${latestDate}. " +
                    "If this is deadline-critical (e.g. pre-flight sync), use TaskTrigger.Exact with ExactAlarmIOSBehavior instead."
            )
        } else {
            Logger.w(
                LogTags.SCHEDULER,
                "⚠️ iOS BGTaskScheduler does not enforce 'latest' (${latestDate}). " +
                    "Task may run after the window closes. Use TaskTrigger.Exact for strict deadlines."
            )
        }

        // Handle ExistingPolicy
        if (!handleExistingPolicy(id, policy, isPeriodicMetadata = false)) {
            Logger.i(LogTags.SCHEDULER, "Task '$id' already exists, KEEP policy - skipping")
            return ScheduleResult.ACCEPTED
        }

        val taskMetadata = buildMap {
            put("workerClassName", workerClassName)
            put("inputJson", inputJson ?: "")
            // These four mirror scheduleOneTimeTask, and their absence here was the same bug
            // V340OneTimeTaskMetadataFieldsTest was written for — fixed there, missed on this
            // path. A Windowed task uses a dedicated Info.plist identifier, so its retry runs
            // through IosBackgroundTaskHandler.handleOneTimeTaskResult →
            // reconstructConstraintsFromMetadata, which reads exactly these keys. With them
            // absent every Windowed task's FIRST retry silently reconstructed
            // Constraints(requiresNetwork = false, requiresCharging = false, isHeavyTask =
            // false, maxRetries = -1) — downgrading a heavy task's re-submission from
            // BGProcessingTaskRequest (minutes of budget) to BGAppRefreshTaskRequest (~30s
            // hard ceiling) for every subsequent attempt, and dropping the caller's retry cap.
            put("requiresNetwork", "${constraints.requiresNetwork}")
            put("requiresCharging", "${constraints.requiresCharging}")
            put("isHeavyTask", "${constraints.isHeavyTask}")
            if (constraints.maxRetries >= 0) {
                put(DynamicTaskDispatcher.META_MAX_RETRIES, "${constraints.maxRetries}")
            }
            put("windowEarliest", trigger.earliest.toString())
            put("windowLatest", trigger.latest.toString())
            if (tags.isNotEmpty()) put(DynamicTaskDispatcher.META_TAGS, tags.joinToString(","))
            // A Windowed trigger's `latest` IS a deadline and iOS cannot enforce it natively,
            // so default to it when the caller gave no explicit deadline. This is what finally
            // makes `latest` mean something on iOS instead of being a logged warning.
            val effectiveDeadline = deadlineMs ?: trigger.latest
            put(DynamicTaskDispatcher.META_DEADLINE_MS, "$effectiveDeadline")
            putStandaloneConstraintMetadata(constraints)
        }
        fileStorage.saveTaskMetadata(id, taskMetadata, periodic = false)

        val request = createBackgroundTaskRequest(id, constraints)
        request.earliestBeginDate = earliestDate

        return submitTaskRequest(request, "windowed task '$id'")
    }

    /**
     * Handle ExistingPolicy - returns true if should proceed with scheduling, false if should skip.
     *
     * **Race condition note (KEEP path):**
     * `isTaskPending()` calls `getPendingTaskRequestsWithCompletionHandler` (async) and
     * `submitTaskRequest` follows separately — these are NOT a single atomic OS operation.
     * In theory, another caller could submit a task between the check and the submit.
     * In practice this window is nanoseconds wide, and iOS BGTaskScheduler semantics handle
     * it gracefully: submitting a request for an already-pending ID silently replaces it.
     * For KEEP, the worst case is an unintended replacement, which self-heals on the next
     * BGTask fire. No data loss or crash results.
     *
     * **REPLACE path:**
     * `cancel(id)` + subsequent `submitTaskRequest` is the closest to atomic the iOS API
     * allows. `cancel()` removes the pending request synchronously (within the same run-loop
     * pass), so the window between cancel and submit is negligible.
     */
    private suspend fun handleExistingPolicy(id: String, policy: ExistingPolicy, isPeriodicMetadata: Boolean): Boolean {
        val existingMetadata = fileStorage.loadTaskMetadata(id, periodic = isPeriodicMetadata)

        if (existingMetadata != null) {
            Logger.d(LogTags.SCHEDULER, "Task '$id' metadata exists, policy: $policy")

            when (policy) {
                ExistingPolicy.KEEP -> {
                    // This prevents issues with stale metadata after crashes.
                    //
                    // `isTaskPending()` queries BGTaskScheduler directly, which only ever knows
                    // about the identifiers actually submitted to it. A dynamic (non-Info.plist)
                    // id is NEVER submitted under its own identifier — submitTaskRequest's
                    // dynamic-task branch only ever submits the shared Master Dispatcher
                    // identifier (see its KDoc) — so `isTaskPending(id)` is always false for a
                    // dynamic id, in production and in tests alike. Using it here for dynamic
                    // ids made every repeat KEEP-policy enqueue() treat existing metadata as
                    // stale unconditionally: metadata got deleted and the task re-enqueued onto
                    // the dynamic queue on every call, silently behaving like REPLACE and, since
                    // the dynamic queue has no id-dedup, duplicating the task if the first
                    // enqueue's copy hadn't been dequeued yet. Fixes #101.
                    //
                    // For a dynamic id, `isTaskInDynamicQueue(id)` is the correct "is this still
                    // waiting to run" signal instead (same signal `computeIosTaskState` already
                    // uses for this exact id class). The narrow window after a dynamic task has
                    // been dequeued for execution but not yet completed still falls through to
                    // the stale-cleanup branch below, same as before this fix — there is no
                    // live in-memory registry for standalone dynamic tasks (unlike
                    // `ChainJobRegistry` for chains) to distinguish "genuinely still executing"
                    // from "crashed mid-flight, orphaned metadata" in that window.
                    val isPending = if (id in permittedTaskIds) {
                        isTaskPending(id)
                    } else {
                        fileStorage.isTaskInDynamicQueue(id)
                    }

                    if (isPending) {
                        Logger.i(LogTags.SCHEDULER, "Task '$id' is pending, keeping existing task")
                        return false
                    } else {
                        Logger.w(LogTags.SCHEDULER, "Task '$id' metadata exists but not pending (stale). Cleaning up and rescheduling.")
                        fileStorage.deleteTaskMetadata(id, periodic = isPeriodicMetadata)
                        return true
                    }
                }
                ExistingPolicy.REPLACE -> {
                    Logger.i(LogTags.SCHEDULER, "Replacing existing task '$id'")
                    // cancel() calls BGTaskScheduler.cancelTaskRequestWithIdentifier synchronously —
                    // this is the idempotent pre-cancel that makes REPLACE as atomic as iOS allows.
                    // Note: cancel() also deletes metadata; callers reading metadata for reschedule
                    // (e.g. schedulePeriodicTask) must read metadata BEFORE calling this function.
                    cancel(id)
                    return true
                }
                ExistingPolicy.UPDATE -> {
                    // UPDATE: update constraints/input without resetting the interval timer.
                    // Callers (schedulePeriodicTask) have already read anchoredStartMs from metadata
                    // BEFORE invoking this function. We cancel the pending BGTask request so the
                    // new one (with updated earliestBeginDate) can be submitted, but we do NOT
                    // delete the metadata — schedulePeriodicTask will overwrite it with updated
                    // constraints while preserving the existing anchoredStartMs.
                    Logger.i(LogTags.SCHEDULER, "UPDATE policy for task '$id': cancelling pending BGTask, preserving timer anchor")
                    BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(id)
                    // Do NOT call cancel(id) here — that deletes metadata, which would lose anchoredStartMs.
                    return true
                }
            }
        }
        return true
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
     * Snapshot of the currently-pending Master Dispatcher request, or null if none is
     * pending (or in test mode). The dispatcher is always a `BGProcessingTaskRequest`
     * (see [submitTaskRequest]'s dynamic-task branch for why it never becomes a
     * `BGAppRefreshTaskRequest`); [requiresNetwork] lets that branch decide whether the
     * aggregate queue profile now needs a different `requiresNetworkConnectivity` value,
     * not just a date change.
     */
    private data class PendingMasterDispatcherInfo(
        val earliestBeginDate: NSDate?,
        val requiresNetwork: Boolean,
        val requiresCharging: Boolean
    )

    /**
     * Returns a snapshot of the currently-pending Master Dispatcher request (date +
     * requiresNetworkConnectivity + requiresExternalPower), or null if none is pending.
     * Used to avoid pushing back the dispatcher when a later-dated dynamic task is enqueued,
     * and to detect when the aggregate queue profile now requires a different constraint flag.
     */
    private suspend fun getPendingMasterDispatcherInfo(): PendingMasterDispatcherInfo? {
        if (NSBundle.mainBundle.bundleIdentifier == null) return null
        return suspendCancellableCoroutine { continuation ->
            BGTaskScheduler.sharedScheduler.getPendingTaskRequestsWithCompletionHandler { requests ->
                if (continuation.isActive) {
                    val master = requests?.filterIsInstance<BGProcessingTaskRequest>()
                        ?.find { it.identifier == MASTER_DISPATCHER_IDENTIFIER }
                    val info = master?.let {
                        PendingMasterDispatcherInfo(
                            earliestBeginDate = it.earliestBeginDate,
                            requiresNetwork = it.requiresNetworkConnectivity,
                            requiresCharging = it.requiresExternalPower
                        )
                    }
                    continuation.resume(info)
                }
            }
            continuation.invokeOnCancellation { }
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

            try {
                fileStorage.enqueueTask(id)

                val proposedDate = request.earliestBeginDate

                // Derive the Master Dispatcher's requiresNetworkConnectivity from what's
                // actually pending now (including the task just enqueued above), instead of
                // always submitting unconstrained. See docs/ios-dynamic-task-scheduling.md § 5.
                //
                // NOTE: the dispatcher always stays a BGProcessingTaskRequest here — it does
                // NOT switch to BGAppRefreshTaskRequest for all-light queues. That looked like
                // the obvious next step but isn't safe with the current batch executor:
                // BGAppRefreshTask has a hard ~30s ceiling with no extension API
                // (docs/IOS_BGTASK_LIMITS.md § 1), while a single dequeued task may run up to
                // SingleTaskExecutor.DEFAULT_TIMEOUT_MS (25s) — there's no safe margin left for
                // wake latency + completion overhead, let alone a second task in the batch.
                // Tracked as follow-up scope in issue #79.
                val summary = fileStorage.getDynamicQueueConstraintSummary()
                val desiredRequiresNetwork = summary.allRequireNetwork
                // See DynamicQueueConstraintSummary.allRequireCharging: when every pending
                // dynamic task requires charging, hold requiresExternalPower at the OS level
                // instead of relying solely on StandaloneConstraintGuard's opt-in-gated runtime
                // check — the OS then won't even wake the process until the device is plugged in.
                val desiredRequiresCharging = summary.allRequireCharging

                val existing = getPendingMasterDispatcherInfo()
                val existingDate = existing?.earliestBeginDate
                val proposedIsNotEarlier = existingDate != null && proposedDate != null &&
                    proposedDate.timeIntervalSinceDate(existingDate) >= 0
                val constraintsUnchanged = existing != null &&
                    existing.requiresNetwork == desiredRequiresNetwork &&
                    existing.requiresCharging == desiredRequiresCharging

                // Only reschedule the Master Dispatcher if the proposed date is earlier than the
                // currently-pending one, OR the aggregate queue profile now needs different
                // constraint flags. Submitting a later date (with no flag change) would silently
                // replace an earlier pending request, delaying tasks already waiting.
                if (existing != null && proposedIsNotEarlier && constraintsUnchanged) {
                    Logger.d(LogTags.SCHEDULER,
                        "Master Dispatcher already scheduled earlier with matching constraints — keeping existing schedule for '$id'")
                    return ScheduleResult.ACCEPTED
                }

                // When resubmitting, never regress an earlier date already pending — the same
                // identifier replaces the old request on submit regardless of date, so pick the
                // earlier of the two if both exist.
                val earliestBeginDate = when {
                    existingDate != null && proposedDate != null ->
                        if (existingDate.timeIntervalSinceDate(proposedDate) < 0) existingDate else proposedDate
                    existingDate != null -> existingDate
                    else -> proposedDate
                }

                Logger.d(LogTags.SCHEDULER, "Master Dispatcher: BGProcessingTaskRequest " +
                    "(requiresNetwork=$desiredRequiresNetwork, requiresCharging=$desiredRequiresCharging)")
                val masterRequest = BGProcessingTaskRequest(MASTER_DISPATCHER_IDENTIFIER).apply {
                    requiresNetworkConnectivity = desiredRequiresNetwork
                    requiresExternalPower = desiredRequiresCharging
                    this.earliestBeginDate = earliestBeginDate
                }

                return submitTaskRequest(masterRequest, "Master Dispatcher for task '$id'")
            } catch (e: Exception) {
                Logger.e(LogTags.SCHEDULER, "Failed to enqueue dynamic task '$id': ${e.message}")
                return ScheduleResult.REJECTED_OS_POLICY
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
                    val taskId = request.identifier
                    val meta = IosBackgroundTaskHandler.resolveTaskMetadata(taskId, fileStorage)
                    if (meta != null) {
                        singleTaskExecutor.executeTask(meta.workerClassName, meta.inputJson, taskId = taskId)
                        if (meta.isPeriodic && meta.rawMeta != null) {
                            IosBackgroundTaskHandler.reschedulePeriodicTask(
                                taskId, meta.workerClassName, meta.inputJson, meta.rawMeta, this@NativeTaskScheduler
                            )
                        }
                    }
                }
                return ScheduleResult.ACCEPTED
            } else {
                Logger.e(LogTags.SCHEDULER, "Simulator fallback failed: singleTaskExecutor not provided to NativeTaskScheduler")
                // Fall through to OS call which will fail with error 1, providing standard diagnostic
            }
        }

        // iOS silently discards BGTask requests while Low Power Mode is active.
        // Surface this as REJECTED_OS_POLICY so callers can react (e.g. retry later).
        if (NSProcessInfo.processInfo.isLowPowerModeEnabled()) {
            Logger.w(LogTags.SCHEDULER, "Low Power Mode is active — BGTask request for $taskDescription rejected by OS policy")
            return ScheduleResult.REJECTED_OS_POLICY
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
        inputJson: String?
    ): ScheduleResult {
        val behavior = constraints.exactAlarmIOSBehavior

        Logger.i(
            LogTags.ALARM,
            "Scheduling exact alarm - ID: '$id', Time: ${trigger.atEpochMillis}, Behavior: $behavior"
        )

        return when (behavior) {
            ExactAlarmIOSBehavior.SHOW_NOTIFICATION -> {
                scheduleExactNotification(id, trigger, workerClassName, inputJson)
            }

            ExactAlarmIOSBehavior.ATTEMPT_BACKGROUND_RUN -> {
                Logger.w(
                    LogTags.ALARM,
                    "⚠️ ATTEMPT_BACKGROUND_RUN: iOS will TRY to run around specified time, but timing is NOT guaranteed"
                )
                scheduleExactBackgroundTask(id, trigger, workerClassName, constraints, inputJson)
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
        inputJson: String?
    ): ScheduleResult {
        Logger.i(LogTags.ALARM, "Scheduling exact notification - ID: '$id', Time: ${trigger.atEpochMillis}")

        // Save metadata so catch-up can execute this task if the notification is missed
        fileStorage.saveTaskMetadata(id, mapOf(
            "workerClassName" to workerClassName,
            "inputJson" to (inputJson ?: ""),
            "targetTime" to trigger.atEpochMillis.toString(),
            "exactAlarm" to "true"
        ), periodic = false)

        val content = UNMutableNotificationContent().apply {
            setTitle("Scheduled Task")
            setBody("Task '$workerClassName' is ready to run")
            setSound(UNNotificationSound.defaultSound)
        }

        val unixTimestampInSeconds = trigger.atEpochMillis / 1000.0
        val appleTimestamp = unixTimestampInSeconds - APPLE_TO_UNIX_EPOCH_OFFSET_SECONDS
        val date = NSDate(timeIntervalSinceReferenceDate = appleTimestamp)

        val dateComponents = NSCalendar.currentCalendar.components(
            (NSCalendarUnitYear or NSCalendarUnitMonth or NSCalendarUnitDay or
             NSCalendarUnitHour or NSCalendarUnitMinute or NSCalendarUnitSecond),
            fromDate = date
        )

        val notifTrigger = UNCalendarNotificationTrigger.triggerWithDateMatchingComponents(
            dateComponents,
            repeats = false
        )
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
     * Schedule background task to run around the exact time (best effort).
     *
     * **IMPORTANT**: iOS decides when to actually run the task. May be delayed by
     * minutes to hours, or may not run at all.
     *
     */
    private suspend fun scheduleExactBackgroundTask(
        id: String,
        trigger: TaskTrigger.Exact,
        workerClassName: String,
        constraints: Constraints,
        inputJson: String?
    ): ScheduleResult {
        Logger.i(
            LogTags.ALARM,
            "Scheduling best-effort background task - ID: '$id', Target time: ${trigger.atEpochMillis}"
        )

        // Save metadata for task execution (also enables catch-up via checkAndExecuteMissedExactAlarms)
        val taskMetadata = mapOf(
            "workerClassName" to workerClassName,
            "inputJson" to (inputJson ?: ""),
            "targetTime" to trigger.atEpochMillis.toString(),
            "exactAlarm" to "true"
        )
        fileStorage.saveTaskMetadata(id, taskMetadata, periodic = false)

        // Schedule BGAppRefreshTask with earliestBeginDate = exact time
        val request = createBackgroundTaskRequest(id, constraints)

        val unixTimestampInSeconds = trigger.atEpochMillis / 1000.0
        val appleTimestamp = unixTimestampInSeconds - APPLE_TO_UNIX_EPOCH_OFFSET_SECONDS
        val targetDate = NSDate(timeIntervalSinceReferenceDate = appleTimestamp)

        request.earliestBeginDate = targetDate

        Logger.w(
            LogTags.ALARM,
            """
            ⚠️ Best-effort scheduling - iOS will ATTEMPT to run around ${targetDate}
            - Timing is NOT guaranteed (may be delayed significantly)
            - May not run if device is in Low Power Mode
            - May not run if app exceeded background budget
            """.trimIndent()
        )

        return submitTaskRequest(request, "best-effort background task '$id'")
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
     * ```swift
     * // AppDelegate.swift
     * func applicationDidBecomeActive(_ application: UIApplication) {
     *     KmpWorkManager.shared.backgroundTaskScheduler.checkAndExecuteMissedExactAlarms { workerName, inputJson in
     *         // Called on a background thread — dispatch to main if needed
     *         DispatchQueue.main.async {
     *             let worker = workerFactory.createWorker(workerName)
     *             worker?.doWork(inputJson: inputJson)
     *         }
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
            val nowMs = NSDate().timeIntervalSince1970 * 1000.0

            val taskIds = fileStorage.listTaskIds()
            Logger.d(LogTags.ALARM, "Catch-up scan: streaming metadata entries for missed exact alarms")

            var scanned = 0
            taskIds.forEach { taskId ->
                scanned++
                val metadata = fileStorage.loadTaskMetadata(taskId, periodic = false) ?: return@forEach
                if (metadata["exactAlarm"] != "true") return@forEach

                val targetTimeMs = metadata["targetTime"]?.toDoubleOrNull() ?: return@forEach
                if (nowMs < targetTimeMs) return@forEach  // not yet due

                val workerClassName = metadata["workerClassName"] ?: return@forEach
                val inputJson = metadata["inputJson"]?.takeIf { it.isNotEmpty() }

                val overdueSeconds = ((nowMs - targetTimeMs) / 1000.0).toLong()
                Logger.i(LogTags.ALARM, "🔄 Catch-up: executing missed exact alarm '$taskId' " +
                    "(worker=$workerClassName, overdue=${overdueSeconds}s)")

                try {
                    execute(workerClassName, inputJson)
                    // Clean up after successful execution
                    fileStorage.deleteTaskMetadata(taskId, periodic = false)
                    cancel(taskId)  // Remove pending notification if not yet shown
                    Logger.i(LogTags.ALARM, "✅ Catch-up complete for '$taskId'")
                } catch (e: Exception) {
                    Logger.e(LogTags.ALARM, "❌ Catch-up failed for '$taskId'", e)
                    // Leave metadata intact so the next foreground attempt can retry
                }
            }
            if (scanned > 0) Logger.d(LogTags.ALARM, "Catch-up scan complete: $scanned entries checked")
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
        // Kept as an exhaustive `when` rather than a boolean: when ExistingPolicy.APPEND
        // is added, the compiler must force a decision here instead of silently routing
        // APPEND down the KEEP branch. Android's enqueueChain relies on the same guard.
        val chainPolicyIsReplace = when (policy) {
            ExistingPolicy.REPLACE, ExistingPolicy.UPDATE -> true
            ExistingPolicy.KEEP -> false
        }

        if (chainPolicyIsReplace) {
            // Cancel any running execution of this chain across ALL ChainExecutor
            // instances (e.g. a prior BGTask still running when the new request arrives).
            ChainJobRegistry.cancel(chainId)
        }

        if (fileStorage.chainExists(chainId)) {
            if (!chainPolicyIsReplace) {
                keepChain(chainId)
                return
            }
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

        BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(id)
        // UNUserNotificationCenter requires a valid app bundle.
        // Without one (e.g. in test .kexe), currentNotificationCenter() crashes with
        // NSInternalInconsistencyException: bundleProxyForCurrentProcess is nil.
        if (NSBundle.mainBundle.bundleIdentifier != null) {
            UNUserNotificationCenter.currentNotificationCenter()
                .removePendingNotificationRequestsWithIdentifiers(listOf(id))
        }

        // Clean up metadata from file storage
        fileStorage.deleteTaskMetadata(id, periodic = false)
        fileStorage.deleteTaskMetadata(id, periodic = true)

        Logger.d(LogTags.SCHEDULER, "Cancelled task '$id' and cleaned up metadata")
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
        backgroundScope.launch {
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
            // Withdraw the pending BGTask request, then drop the metadata the dispatcher
            // would otherwise resolve on its next wake-up.
            BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(taskId)
            fileStorage.deleteTaskMetadata(taskId, periodic = isPeriodic)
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
        // Order matters: publish the tombstone before removing the definition, so an executor
        // racing us sees "cancelled" rather than "definition missing".
        fileStorage.markChainAsDeleted(chainId)
        fileStorage.deleteChainDefinition(chainId)
        fileStorage.deleteChainProgress(chainId)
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
        backgroundScope.launch {
            cancelMatching(
                tag = null,
                workerClassName = workerClassName,
                reason = "worker='$workerClassName'"
            )
        }
    }

    override fun cancelAll() {
        Logger.w(LogTags.SCHEDULER, "Cancelling ALL tasks and notifications")

        BGTaskScheduler.sharedScheduler.cancelAllTaskRequests()
        // UNUserNotificationCenter requires a valid app bundle (see cancel() above)
        if (NSBundle.mainBundle.bundleIdentifier != null) {
            UNUserNotificationCenter.currentNotificationCenter().removeAllPendingNotificationRequests()
        }

        // Cleanup file storage (garbage collection)
        fileStorage.cleanupStaleMetadata(olderThanDays = 0) // Clean all metadata immediately

        Logger.d(LogTags.SCHEDULER, "Cancelled all tasks and cleaned up metadata")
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
                permittedTaskIds = permittedTaskIds,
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
        permittedTaskIds = permittedTaskIds,
        tags = tags,
        workerClassNames = workerClassNames,
        states = states,
        isChainActive = { ChainJobRegistry.isActive(it) },
        isTaskPending = { isTaskPending(it) },
        executionHistory = { KmpWorkManagerRuntime.executionHistoryStore?.getRecords() ?: emptyList() }
    )
}
