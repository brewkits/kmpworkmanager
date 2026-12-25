package dev.brewkits.kmpworkmanager.background.domain

import dev.brewkits.kmpworkmanager.persistence.EventStore
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Central manager for task completion events.
 *
 * Responsibilities:
 * - Persists events to storage for zero event loss
 * - Emits events to EventBus for live UI updates
 *
 * Usage:
 * ```kotlin
 * // In worker after task completion
 * TaskEventManager.emit(TaskCompletionEvent(
 *     taskName = "MyTask",
 *     success = true,
 *     message = "Task completed successfully"
 * ))
 * ```
 */
object TaskEventManager {

    // AtomicRef provides both visibility AND atomicity for the check-then-set
    // in initialize().
    private val eventStoreRef = atomic<EventStore?>(null)

    /**
     * Initializes the event manager with an EventStore implementation.
     * Must be called during app initialization (before any workers run).
     *
     * Duplicate calls are silently ignored — the first call wins.
     * Thread-safe: guaranteed by [AtomicRef.compareAndSet].
     *
     * @param store The EventStore instance to use for persistence
     */
    fun initialize(store: EventStore) {
        if (!eventStoreRef.compareAndSet(null, store)) {
            Logger.w(LogTags.SCHEDULER, "TaskEventManager: Already initialized — ignoring duplicate call")
        } else {
            Logger.i(LogTags.SCHEDULER, "TaskEventManager: Initialized with EventStore")
        }
    }

    /**
     * Resets the event manager state. For use in tests only.
     * @suppress
     */
    internal fun resetForTest() {
        eventStoreRef.value = null
    }

    /**
     * Clears the registered store so a later [initialize] can install a new one.
     *
     * LIFECYCLE: [initialize] is deliberately compare-and-set "first call wins" so that a
     * duplicate init cannot swap the store out from under in-flight workers. That guard
     * also means a re-`initialize` after `KmpWorkManager.shutdown()` would silently keep
     * the dead registry's store — events would be written through an instance the live
     * registry no longer owns. `shutdown()` calls this to release the claim.
     */
    internal fun releaseStore() {
        eventStoreRef.value = null
    }

    /**
     * Returns the registered store, or null if [initialize] has not run.
     * For use in tests only.
     * @suppress
     */
    internal fun currentStoreForTest(): EventStore? = eventStoreRef.value

    /**
     * Emits a task completion event.
     *
     * Flow:
     * 1. Saves event to persistent storage (survives app restart)
     * 2. Emits event to EventBus (for live UI)
     *
     * @param event The task completion event to emit
     * @return Event ID if saved successfully, null otherwise
     */
    suspend fun emit(event: TaskCompletionEvent): String? {
        try {
            // 1. Save to persistent storage
            val eventId = eventStoreRef.value?.saveEvent(event)

            if (eventId != null) {
                Logger.d(LogTags.SCHEDULER, "TaskEventManager: Saved event $eventId for task ${event.taskName}")
            } else {
                Logger.w(LogTags.SCHEDULER, "TaskEventManager: EventStore not initialized, event not persisted")
            }

            // 2. Emit to EventBus for live UI (best effort)
            TaskEventBus.emit(event)

            return eventId
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive() // The caller was cancelled, which is no failure to save.
            Logger.e(LogTags.SCHEDULER, "TaskEventManager: Failed to emit event", e)

            // Still try to emit to EventBus even if persistence failed
            try {
                TaskEventBus.emit(event)
            } catch (busError: Exception) {
                Logger.e(LogTags.SCHEDULER, "TaskEventManager: EventBus emit also failed", busError)
            }

            return null
        }
    }
}
