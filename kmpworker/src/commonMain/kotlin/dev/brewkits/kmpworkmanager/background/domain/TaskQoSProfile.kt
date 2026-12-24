package dev.brewkits.kmpworkmanager.background.domain

/**
 * Ready-made [Constraints] + [TaskPriority] combinations for common kinds of background work.
 *
 * A profile is only a starting point: it adds no scheduling behaviour of its own, and
 * [constraints] can be adjusted with `copy()` like any other.
 *
 * ```kotlin
 * // Chain step: constraints and priority
 * scheduler.beginWith(
 *     TaskRequest("UploadWorker", input).withProfile(TaskQoSProfile.MEDIA_UPLOAD_OVER_WIFI)
 * ).enqueue()
 *
 * // Single task: `enqueue` has no priority, so only the constraints apply
 * scheduler.enqueue(
 *     id = "sync",
 *     trigger = TaskTrigger.OneTime(),
 *     workerClassName = "SyncWorker",
 *     constraints = TaskQoSProfile.META_SYNC_BACKGROUND.constraints
 * )
 * ```
 */
enum class TaskQoSProfile(
    public val constraints: Constraints,
    public val priority: TaskPriority
) {
    /**
     * Large uploads that should not use mobile data.
     *
     * Runs as a heavy task: on Android in a foreground service (type `dataSync` unless your
     * worker overrides it — the app must declare that type and its permission, see
     * `docs/ANDROID_FGS_GUIDE.md`), on iOS in a `BGProcessingTask`. [TaskPriority.HIGH] affects
     * only queue order on iOS: WorkManager cannot expedite heavy or Wi-Fi-only work.
     */
    MEDIA_UPLOAD_OVER_WIFI(
        constraints = Constraints(requiresNetwork = true, requiresUnmeteredNetwork = true, isHeavyTask = true),
        priority = TaskPriority.HIGH
    ),

    /** Small, frequent syncs that may use mobile data and can wait for more important work. */
    META_SYNC_BACKGROUND(
        constraints = Constraints(requiresNetwork = true),
        priority = TaskPriority.LOW
    ),

    /**
     * Work that must eventually succeed, however long it takes.
     *
     * A retryable failure is retried without a limit whenever the OS grants a run, backing off
     * exponentially from one minute (an iOS chain does not back off; it retries on its next
     * background run). To stop, the worker returns
     * `WorkerResult.Failure(shouldRetry = false)`, or `WorkerResult.Retry` with an `attemptCap`;
     * a worker that never does so on a permanent error keeps using background quota.
     *
     * Sets no network requirement. If the work needs one, add it, so that being offline does
     * not count as a failure: `CRITICAL_DEFERRED.constraints.copy(requiresNetwork = true)`.
     *
     * Keep `inputJson` small: on Android, input too large for WorkManager is kept in `cacheDir`
     * and removed after 24 hours, so a task that waits longer loses it.
     */
    CRITICAL_DEFERRED(
        // An explicit ceiling because -1 means "platform default", which is 5 attempts on iOS
        // (3 for a chain). An explicit backoff because iOS applies one only when asked to.
        constraints = Constraints(maxRetries = Int.MAX_VALUE, backoffDelayMs = 60_000),
        priority = TaskPriority.CRITICAL
    )
}

/** This request with the constraints and priority of [profile], replacing any it already had. */
public fun TaskRequest.withProfile(profile: TaskQoSProfile): TaskRequest =
    copy(constraints = profile.constraints, priority = profile.priority)
