@file:OptIn(kotlin.experimental.ExperimentalObjCName::class)
package dev.brewkits.kmpworkmanager.background.domain

import kotlinx.serialization.Serializable

/**
 * Defines the trigger condition for a background task.
 *
 * This sealed interface provides a type-safe way to specify when and how
 * background tasks should be executed. Each trigger type has different
 * platform support and scheduling characteristics.
 *
 * Platform Support Matrix:
 * - Periodic, OneTime, Windowed: ✅ Android ✅ iOS
 * - Exact: ✅ Android, ⚠️ iOS shows a notification by default, see [ExactAlarmIOSBehavior]
 * - ContentUri: ✅ Android only
 *
 * **Note on Windowed (iOS)**: iOS's BGTaskScheduler only accepts `earliest`, via
 * `earliestBeginDate`, so the OS cannot be asked to run the task *before* `latest` — it still
 * decides opportunistically. Since v3.4.0 the library enforces `latest` from the other side:
 * it is persisted with the task and checked at execution time, and a task whose window has
 * already closed is **skipped rather than run late** (`IosBackgroundTaskHandler` for single
 * tasks, `ChainExecutor` for chains). So `latest` is a deadline, not a target: it bounds how
 * stale the work can be, not how soon it starts.
 */
sealed interface TaskTrigger {

    /**
     * Triggers at a precise moment in time using exact alarm.
     */
    data class Exact(val atEpochMillis: Long) : TaskTrigger

    /**
     * Triggers within a time window.
     */
    data class Windowed(val earliest: Long, val latest: Long) : TaskTrigger {
        init {
            require(latest >= earliest) {
                "latest ($latest) must be >= earliest ($earliest). An inverted window is " +
                    "unschedulable: callers that default a task's deadlineMs to `latest` would " +
                    "produce a deadline earlier than the task's own earliest allowed start, so " +
                    "the task would always be skipped as deadline-exceeded before it could ever run."
            }
        }
    }

    /**
     * Triggers periodically at regular intervals.
     *
     * @param intervalMs The interval between task executions, in milliseconds.
     * @param flexMs The optional flex window for the execution, in milliseconds (Android only).
     * @param initialDelayMs The delay before the very first execution, in milliseconds.
     *   **Note on iOS**: This is a best-effort delay enforced by the system's background budget.
     * @param runImmediately Whether to run the task immediately on first schedule.
     *   When `false` and [initialDelayMs] is 0, the first execution is deferred by one full
     *   [intervalMs]. This eliminates the common workaround of setting
     *   `initialDelayMs = intervalMs` just to prevent an immediate first run.
     *   If [initialDelayMs] is already > 0, this flag has no effect — the explicit delay is used.
     */
    data class Periodic(
        val intervalMs: Long,
        val flexMs: Long? = null,
        val initialDelayMs: Long = 0,
        val runImmediately: Boolean = true
    ) : TaskTrigger {
        companion object {
            // Android WorkManager enforces this minimum; iOS BGTask has the same practical floor.
            const val MIN_INTERVAL_MS = 15 * 60 * 1000L
        }

        init {
            require(intervalMs >= MIN_INTERVAL_MS) {
                "intervalMs must be >= ${MIN_INTERVAL_MS}ms (15 minutes). " +
                "Android WorkManager silently ignores shorter intervals; " +
                "this validation surfaces the error at the call site instead."
            }
            require(runImmediately || initialDelayMs == 0L) {
                "Ambiguous: runImmediately=false has no effect when initialDelayMs=${initialDelayMs}ms is already set. Use one or the other."
            }
        }
    }

    /**
     * Triggers once after an optional initial delay.
     */
    data class OneTime(val initialDelayMs: Long = 0) : TaskTrigger

    /**
     * Triggers when a content URI changes - **ANDROID ONLY**.
     */
    @AndroidOnly
    data class ContentUri(
        val uriString: String,
        val triggerForDescendants: Boolean = false
    ) : TaskTrigger
}

/**
 * System-level constraints for task execution.
 */
@Serializable
enum class SystemConstraint {
    ALLOW_LOW_STORAGE,
    ALLOW_LOW_BATTERY,
    REQUIRE_BATTERY_NOT_LOW,
    DEVICE_IDLE
}

/**
 * Defines the constraints under which a background task can run.
 *
 * @property maxRetries Hard ceiling on retry attempts for a failing task. `maxRetries = N`
 *   allows at most `N + 1` total runs (1 initial + N retries); the scheduler stops
 *   rescheduling once the run-attempt count reaches `N`. Caps both the legacy
 *   `WorkerResult.Failure(shouldRetry = true)` path and a `WorkerResult.Retry` that carries no
 *   explicit `attemptCap` (a per-result `attemptCap` always takes precedence).
 *   - **Applies to one-time and chained tasks only.** Periodic tasks ignore it: a periodic
 *     task runs indefinitely by design, so a total-run ceiling is meaningless.
 *   - `-1` (default) → **use the platform default**, NOT a shared value. This preserves each
 *     platform's pre-3.0.2 unset behavior: Android is uncapped (WorkManager quota/backoff
 *     governs the upper bound); iOS falls back to its own defaults (5 attempts for single
 *     tasks, a budget of 3 whole-chain retries).
 *   - Explicit `>= 0` → honored on both platforms. `Int.MAX_VALUE` means no limit.
 *   - Android: stamped into the WorkRequest input and enforced in `BaseKmpWorker`, since
 *     WorkManager has no native max-retry API.
 *   - iOS: for chains, resolved into the chain-level retry budget (`ChainProgress.maxRetries`);
 *     for single tasks, persisted into task metadata and enforced by the dynamic dispatcher.
 *
 * @property allowWhileIdle Has no effect at present.
 * @property qos Has no effect at present.
 * @property extras Has no effect at present.
 */
@Serializable
data class Constraints(
    val requiresNetwork: Boolean = false,
    val requiresUnmeteredNetwork: Boolean = false,
    val requiresCharging: Boolean = false,
    val allowWhileIdle: Boolean = false,
    val qos: Qos = Qos.Background,
    val isHeavyTask: Boolean = false,
    val backoffPolicy: BackoffPolicy = BackoffPolicy.EXPONENTIAL,
    val backoffDelayMs: Long = 30_000,
    val maxRetries: Int = -1,
    val systemConstraints: Set<SystemConstraint> = emptySet(),
    val exactAlarmIOSBehavior: ExactAlarmIOSBehavior = ExactAlarmIOSBehavior.SHOW_NOTIFICATION,
    val extras: Map<String, String> = emptyMap()
)

/**
 * Total runs allowed by [Constraints.maxRetries] (`N` retries → `N + 1` runs), or `null` when it
 * is unset. Stops at [Int.MAX_VALUE]: a plain `+ 1` would wrap to a negative cap, and a task
 * asked to retry forever would be abandoned after its first run.
 */
internal fun attemptCapFor(maxRetries: Int): Int? = when {
    maxRetries < 0 -> null
    maxRetries == Int.MAX_VALUE -> Int.MAX_VALUE
    else -> maxRetries + 1
}

/**
 * Backoff policy for task retry behavior.
 */
enum class BackoffPolicy {
    LINEAR,
    EXPONENTIAL
}

/**
 * Quality of Service (QoS) enumeration for task priority.
 */
enum class Qos {
    Utility,
    Background,
    UserInitiated,
    UserInteractive
}

/**
 * iOS-specific behavior for TaskTrigger.Exact alarms.
 */
enum class ExactAlarmIOSBehavior {
    SHOW_NOTIFICATION,
    ATTEMPT_BACKGROUND_RUN,
    THROW_ERROR
}

/**
 * Policy for handling a new task when one with the same ID already exists.
 *
 * - [KEEP]: The new request is silently discarded. The existing task runs unchanged — including
 *   its already-persisted input. The discard is decided **before** the new request is built, so
 *   nothing the new request would have written can touch the surviving task's state. (It was not
 *   always so: up to v3.4.1 building the discarded request deleted the live task's spilled input
 *   file, and the kept task then ran with `input = null`.)
 * - [REPLACE]: The existing task is cancelled and replaced with the new request.
 *   For periodic tasks, this **resets the interval timer** (the next run is scheduled
 *   from `now + initialDelay`, not from the original anchor time).
 * - [UPDATE]: The existing periodic task's constraints and input are updated **without**
 *   resetting the interval timer. The next execution time is preserved. Ignored for
 *   one-time tasks (treated as [REPLACE]).
 *   - Android: maps to `ExistingPeriodicWorkPolicy.UPDATE` (WorkManager 2.8+).
 *   - iOS: preserves `anchoredStartMs` from the existing metadata and resubmits the
 *     BGTask request with the same drift-corrected `earliestBeginDate`.
 * - [APPEND]: **For chains only.** The steps of the new chain run after all steps that the chain with
 *   this id has. If there is no such chain, or it is over (succeeded, failed or cancelled), a new one
 *   starts. A chain that fails takes the steps that still wait with it. Calling it twice adds the steps
 *   twice. `enqueue` returns [ScheduleResult.REJECTED_OS_POLICY] for it. `enqueueChain` throws
 *   `IllegalStateException` for a quarantined chain (iOS) and for the id of a periodic task (Android,
 *   where chains and tasks share their names).
 */
enum class ExistingPolicy {
    KEEP,
    REPLACE,
    UPDATE,
    APPEND
}

/**
 * Result of a task scheduling operation.
 */
enum class ScheduleResult {
    /** Scheduled, or left as it was with [ExistingPolicy.KEEP]. */
    ACCEPTED,

    /** Not scheduled: the platform cannot do it, does not permit it, or refused it. The log has the reason. */
    REJECTED_OS_POLICY,

    /** The window of [TaskTrigger.Windowed] is over. */
    DEADLINE_ALREADY_PASSED,

    /** Not returned at present. */
    THROTTLED
}
