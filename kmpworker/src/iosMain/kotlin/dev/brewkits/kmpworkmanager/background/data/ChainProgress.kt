package dev.brewkits.kmpworkmanager.background.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.Transient

/**
 * Tracks the execution progress of a task chain on iOS.
 *
 * When a BGTask is interrupted (timeout, force-quit, etc.), this model
 * allows resuming the chain from where it left off instead of restarting
 * from the beginning.
 *
 * **Use Case:**
 * ```
 * Chain: [Step0, Step1, Step2, Step3, Step4]
 * - Execution starts, Step0 and Step1 complete successfully
 * - BGTask times out during Step2
 * - On next BGTask, resume from Step2 instead of Step0
 * ```
 *
 * **Retry Logic:**
 * - If a step fails, increment retryCount
 * - If retryCount >= maxRetries, abandon the chain
 * - This prevents infinite retry loops for permanently failing chains
 *
 * **Schema versioning:**
 * The [schemaVersion] field guards against data loss during upgrades. If the binary
 * structure of this class changes (field type changes, removals, renames), increment
 * [CURRENT_SCHEMA_VERSION] and add a migration branch in
 * `IosFileStorage.loadChainProgress`. Using `ignoreUnknownKeys = true` handles
 * *additive* changes (new nullable/default fields) without any migration. Only
 * *breaking* changes (type changes, removals) need an explicit migration.
 *
 * @property schemaVersion Data schema version — used for migration on upgrade
 * @property chainId Unique identifier for the chain
 * @property totalSteps Total number of steps in the chain
 * @property completedSteps Indices of successfully completed steps (e.g., [0, 1])
 * @property completedTasksInSteps Per-step tracking of which parallel task indices
 *   completed successfully. Keyed by step index; values are sorted task indices.
 *   Cleared for a step once that step is marked fully completed.
 * @property lastFailedStep Index of the step that last failed, if any
 * @property lastError Error message from the last failed task, if any
 * @property retryCount Number of failed attempts at the current step. Back to 0 when a step completes.
 * @property maxRetries Attempt budget of each step before the chain is abandoned. Derived from the chain
 *   tasks' [Constraints.maxRetries] (`N` → `N + 1` attempts); defaults to [DEFAULT_MAX_RETRIES]
 *   when no task sets it explicitly.
 * @property crashAttemptCount Number of BGTask invocations that started executing this
 *   chain but never finished cleanly (process killed, OOM, native crash). Incremented on
 *   disk BEFORE any work begins so it survives process death. When this exceeds
 *   [MAX_CRASH_ATTEMPTS] the chain is quarantined to break the crash loop.
 *
 *   **Reset to 0 by [withCompletedStep]** — this is what makes the counter mean
 *   "consecutive invocations that produced nothing" rather than "invocations, ever".
 *   Until v3.5.0 there was no reset anywhere, so the counter also accumulated *clean*
 *   pre-emptions: a chain long enough to need a 5th BGTask window to finish was deleted
 *   as a poison pill on that window, losing every completed step, even though it had been
 *   making steady forward progress. That directly contradicted [withTimeout], whose own
 *   KDoc promises "a long chain that naturally exceeds the 300s iOS BGTask window should
 *   be allowed to resume as many times as needed to finish".
 * @property stepRetryCounts Per-step attempt counter — incremented when a step's worker
 *   returns `WorkerResult.Retry` or `WorkerResult.Failure(shouldRetry = true)`. When a
 *   step's count exceeds the worker's `Retry.attemptCap`, the chain is abandoned.
 *   Kept separate from [retryCount] (which counts chain-level reschedules) so a long
 *   chain with a flaky step in the middle does not abandon as soon as the chain itself
 *   has been rescheduled a few times.
 * @property isRunning An attempt is in progress, or was when the app was killed.
 * @property isQuarantined The chain must not run any more, because a task that is not idempotent may
 *   have run already.
 * @property stepOutput What the last completed step returned, for the next one to merge.
 * @property taskOutputs The same for each finished task of the step in progress.
 * @property retryAtMs The chain must not run before this time.
 * @property recheckAtMs When to wake up again for a chain that waits for a constraint. It may run
 *   sooner if something else wakes the app.
 */
@Serializable
data class ChainProgress(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val chainId: String,
    // LIFECYCLE: set at the first attempt, raised when steps were appended (ExistingPolicy.APPEND).
    val totalSteps: Int,
    val completedSteps: List<Int> = emptyList(),
    val completedTasksInSteps: Map<Int, List<Int>> = emptyMap(),
    val lastFailedStep: Int? = null,
    val lastError: String? = null,
    // LIFECYCLE: counts the failed attempts at the current step. Back to 0 when a step completes, so that a
    //            chain that steps are appended to does not use up its attempts over its whole life.
    val retryCount: Int = 0,
    // LIFECYCLE: set at the first attempt, raised when the chain has grown and a new step asks for more.
    val maxRetries: Int = DEFAULT_MAX_RETRIES,
    val crashAttemptCount: Int = 0,
    val stepRetryCounts: Map<Int, Int> = emptyMap(),
    // LIFECYCLE: set when an attempt starts, cleared however it ends. Still set at the start of the next
    //            attempt means that the app was killed. Not derived from crashAttemptCount, which versions
    //            before 3.5.2 left above 0 after an orderly interruption too.
    val isRunning: Boolean = false,
    // LIFECYCLE: never cleared. Goes away with the file, when the chain is replaced or cancelled.
    val isQuarantined: Boolean = false,
    // LIFECYCLE: replaced when a step completes, also by null, so that a step gets the output of the one
    //            right before it.
    val stepOutput: JsonObject? = null,
    // LIFECYCLE: per task of the current step. Emptied into stepOutput when the step completes.
    val taskOutputs: Map<Int, JsonObject> = emptyMap(),
    // LIFECYCLE: set when a retry has to wait, cleared when the next attempt starts.
    val retryAtMs: Long? = null,
    // LIFECYCLE: as retryAtMs, for a chain that waits for a constraint.
    val recheckAtMs: Long? = null
) {
    companion object {
        /**
         * Increment this when making a **breaking** change to [ChainProgress] fields
         * (type change, removal, rename). Additive changes (new fields with defaults)
         * do NOT need a version bump — [ignoreUnknownKeys] handles those automatically.
         *
         * Migration history:
         *  v1 — initial release
         */
        const val CURRENT_SCHEMA_VERSION = 1

        /**
         * Default chain-level retry budget when no task in the chain sets an explicit
         * [Constraints.maxRetries]. iOS keeps this at 3 (matching the Dart default) so a
         * transient step failure gets a few whole-chain reschedules before the chain is
         * abandoned. This is deliberately distinct from Android's uncapped (`-1`) unset
         * default — see [Constraints.maxRetries].
         */
        const val DEFAULT_MAX_RETRIES = 3

        /**
         * Maximum number of BGTask invocations that can start a chain without it ever
         * completing cleanly before the chain is considered a "poison pill".
         *
         * A chain that repeatedly crashes the process (OOM, native exception) would
         * cause the app to be penalised by iOS (no more background time) if it crashes
         * every BGTask invocation. This guard quarantines the chain after N crashes so
         * subsequent BGTask invocations are not poisoned by the same chain.
         */
        const val MAX_CRASH_ATTEMPTS = 5
    }
    /**
     * Check if a specific step has been completed.
     */
    fun isStepCompleted(stepIndex: Int): Boolean {
        return stepIndex in completedSteps
    }

    /**
     * Check if a specific task within a parallel step has already completed.
     * Used to skip succeeded tasks when retrying a partially-failed step.
     */
    fun isTaskInStepCompleted(stepIndex: Int, taskIndex: Int): Boolean {
        return taskIndex in (completedTasksInSteps[stepIndex] ?: emptyList())
    }

    /**
     * Record that a single task within a parallel step completed successfully.
     */
    fun withCompletedTaskInStep(stepIndex: Int, taskIndex: Int): ChainProgress {
        val currentTasks = completedTasksInSteps[stepIndex] ?: emptyList()
        if (taskIndex in currentTasks) return this
        return copy(
            completedTasksInSteps = completedTasksInSteps + (stepIndex to (currentTasks + taskIndex).sorted())
        )
    }

    /**
     * Get the index of the next step to execute.
     * Returns null if all steps are completed.
     */
    fun getNextStepIndex(): Int? {
        for (i in 0 until totalSteps) {
            if (!isStepCompleted(i)) {
                return i
            }
        }
        return null // All steps completed
    }

    /**
     * Create a new progress with an additional completed step.
     */
    fun withCompletedStep(stepIndex: Int): ChainProgress {
        if (isStepCompleted(stepIndex)) {
            return this // Already completed
        }

        return copy(
            completedSteps = (completedSteps + stepIndex).sorted(),
            completedTasksInSteps = completedTasksInSteps - stepIndex, // Per-task data no longer needed
            lastFailedStep = null, // Clear failure on success
            // Forward progress clears the crash counter: whatever happened in the previous
            // windows, this invocation finished a step, so the chain is not crash-looping.
            // A chain that genuinely dies inside the same step still never reaches here, so
            // the poison-pill guard keeps its teeth. See the crashAttemptCount KDoc.
            crashAttemptCount = 0,
            // Each step has the whole budget, as each WorkManager request has on Android.
            retryCount = 0
        )
    }

    /**
     * Create a new progress with an incremented retry count and optional error message.
     * Used for logical failures (e.g., network error, worker exception).
     */
    fun withFailure(stepIndex: Int, errorMessage: String? = null): ChainProgress {
        return copy(
            lastFailedStep = stepIndex,
            lastError = errorMessage,
            retryCount = retryCount + 1
        )
    }

    /**
     * Create a new progress due to an OS-enforced timeout.
     *
     * **Sustainability fix:** Timeout does NOT increment [retryCount].
     * A long chain that naturally exceeds the 300s iOS BGTask window should be allowed
     * to resume as many times as needed to finish, provided each step eventually
     * succeeds. Only actual task failures (exceptions) count towards abandonment.
     */
    fun withTimeout(stepIndex: Int, errorMessage: String? = null): ChainProgress {
        return copy(
            lastFailedStep = stepIndex,
            lastError = errorMessage
            // retryCount remains UNCHANGED
        )
    }

    /**
     * Check if the chain has exceeded max retries.
     */
    fun hasExceededRetries(): Boolean {
        return retryCount >= maxRetries
    }

    /** Number of times the given step has been attempted (returns at least 1 after the first attempt). */
    fun stepAttempts(stepIndex: Int): Int = stepRetryCounts[stepIndex] ?: 0

    /**
     * Record one more attempt at [stepIndex]. Returns a new progress with the counter
     * incremented. Use this when a step's worker returns `WorkerResult.Retry` — the step
     * itself decides how many attempts before giving up via `Retry.attemptCap`.
     */
    fun withStepAttempt(stepIndex: Int): ChainProgress {
        val current = stepRetryCounts[stepIndex] ?: 0
        return copy(stepRetryCounts = stepRetryCounts + (stepIndex to (current + 1)))
    }

    /**
     * Returns a copy with [crashAttemptCount] incremented by one.
     *
     * Call this BEFORE any work begins and persist to disk immediately so the counter
     * survives a process kill. If the chain completes (success or clean failure), its
     * progress file is deleted anyway; the count only matters across process-death cycles.
     *
     * Pairs with [withCompletedStep], which resets the counter to 0 — without that reset
     * this increment counts every invocation rather than only unproductive ones.
     */
    fun withCrashAttempt(): ChainProgress = copy(crashAttemptCount = crashAttemptCount + 1)

    /**
     * Returns true when this chain has crashed enough times to be considered a poison pill.
     * A chain that consistently crashes the process should be quarantined so it does not
     * penalise the app's iOS background execution budget on every BGTask invocation.
     *
     * "Consistently" means [MAX_CRASH_ATTEMPTS] invocations **in a row with no step
     * completed** — [withCompletedStep] resets the counter — so an ordinary long-running
     * chain that simply needs many BGTask windows is never quarantined.
     */
    fun isPoisonPill(): Boolean = crashAttemptCount >= MAX_CRASH_ATTEMPTS

    /**
     * Check if all steps are completed.
     */
    fun isComplete(): Boolean {
        return completedSteps.size == totalSteps
    }

    /**
     * Get completion percentage (0-100).
     */
    fun getCompletionPercentage(): Int {
        if (totalSteps == 0) return 100
        return (completedSteps.size * 100) / totalSteps
    }
}
