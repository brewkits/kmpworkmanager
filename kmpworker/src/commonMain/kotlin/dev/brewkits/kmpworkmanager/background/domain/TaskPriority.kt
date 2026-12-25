package dev.brewkits.kmpworkmanager.background.domain

import kotlinx.serialization.Serializable

/**
 * Priority of a task in a chain. `enqueue` has none.
 *
 * - **Android:** [HIGH] and [CRITICAL] become expedited work, as long as WorkManager allows that: not for
 *   heavy tasks, nor with constraints on charging, unmetered network, battery or an idle device.
 *   [LOW] is the same as [NORMAL].
 * - **iOS:** the queue of chains is sorted by priority before each run.
 *
 * **Usage:**
 * ```kotlin
 * scheduler.beginWith(
 *     TaskRequest(
 *         workerClassName = "PaymentSyncWorker",
 *         priority = TaskPriority.CRITICAL   // Must run ASAP
 *     )
 * ).enqueue()
 *
 * scheduler.beginWith(
 *     TaskRequest(
 *         workerClassName = "ThumbnailCacheWorker",
 *         priority = TaskPriority.LOW        // Fine to defer
 *     )
 * ).enqueue()
 * ```
 */
@Serializable
enum class TaskPriority(
    /** Numeric weight — higher = runs first. Used for queue sorting on iOS. */
    internal val weight: Int
) {
    /** Runs after everything else. iOS only. */
    LOW(weight = 0),

    /** Default priority for most background tasks. */
    NORMAL(weight = 1),

    /**
     * Important work that should run before NORMAL tasks.
     */
    HIGH(weight = 2),

    /**
     * Mission-critical work (payments, security tokens, compliance uploads).
     *
     * Use sparingly — overuse degrades the app's background execution budget.
     */
    CRITICAL(weight = 3)
}
