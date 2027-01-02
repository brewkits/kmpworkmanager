package dev.brewkits.kmpworkmanager.testing

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskChain
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.kind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Test double for [BackgroundTaskScheduler].
 *
 * Captures all scheduling calls so tests can assert on them without touching
 * real Android WorkManager or iOS BGTaskScheduler.
 *
 * **Usage:**
 * ```kotlin
 * val fakeScheduler = FakeBackgroundTaskScheduler()
 *
 * // Exercise code under test
 * myViewModel.scheduleSync(fakeScheduler)
 *
 * // Assert
 * assertEquals(1, fakeScheduler.enqueuedTasks.size)
 * assertEquals("SyncWorker", fakeScheduler.enqueuedTasks.first().workerClassName)
 * assertTrue(fakeScheduler.cancelledIds.isEmpty())
 * ```
 *
 * Besides the calls, it keeps track of what is pending, as a real scheduler does: `KEEP` leaves a pending
 * task alone, any other policy replaces it, and all four ways to cancel count. It never runs a task, so a
 * task is pending until it is cancelled. Chains are cancelled by id only, not by the tags or workers of
 * their steps.
 */
@Suppress("TooManyFunctions") // Those of the interface.
class FakeBackgroundTaskScheduler(
    /** Default result returned by [enqueue]. Override per test if needed. */
    private val defaultResult: ScheduleResult = ScheduleResult.ACCEPTED
) : BackgroundTaskScheduler {

    // ── Recorded calls ────────────────────────────────────────────────────────

    /** All tasks passed to [enqueue], in call order. */
    val enqueuedTasks: MutableList<EnqueuedTask> = mutableListOf()

    /** IDs passed to [cancel]. */
    val cancelledIds: MutableList<String> = mutableListOf()

    /** Tags passed to [cancelByTag], in call order. */
    val cancelledTags: MutableList<String> = mutableListOf()

    /** Worker class names passed to [cancelByWorkerClass], in call order. */
    val cancelledWorkerClasses: MutableList<String> = mutableListOf()

    /** True if [cancelAll] was called at least once. */
    var cancelAllCalled: Boolean = false
        private set

    /** All chains passed to [enqueueChain], in call order. */
    val enqueuedChains: MutableList<EnqueuedChain> = mutableListOf()

    /** Number of times [flushPendingProgress] was called. */
    var flushCount: Int = 0
        private set

    // By id, in the order of scheduling.
    private val pendingTasks = MutableStateFlow(emptyMap<String, EnqueuedTask>())
    private val pendingChains = MutableStateFlow(emptySet<String>())

    // ── BackgroundTaskScheduler implementation ─────────────────────────────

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
        val task = EnqueuedTask(id, trigger, workerClassName, constraints, inputJson, policy, tags, deadlineMs)
        enqueuedTasks += task
        // As on both platforms: APPEND is for chains.
        if (policy == ExistingPolicy.APPEND) return ScheduleResult.REJECTED_OS_POLICY
        if (defaultResult == ScheduleResult.ACCEPTED) {
            pendingTasks.update { if (policy == ExistingPolicy.KEEP && id in it) it else it + (id to task) }
        }
        return defaultResult
    }

    override fun cancel(id: String) {
        cancelledIds += id
        cancelPending { it.id == id }
        pendingChains.update { it - id }
    }

    override fun cancelAll() {
        cancelAllCalled = true
        cancelPending { true }
        pendingChains.value = emptySet()
    }

    override fun cancelByTag(tag: String) {
        cancelledTags += tag
        cancelPending { tag in it.tags }
    }

    override fun cancelByWorkerClass(workerClassName: String) {
        cancelledWorkerClasses += workerClassName
        cancelPending { it.workerClassName == workerClassName }
    }

    private fun cancelPending(matches: (EnqueuedTask) -> Boolean) =
        pendingTasks.update { tasks -> tasks.filterValues { !matches(it) } }

    override fun flushPendingProgress() {
        flushCount++
    }

    override fun beginWith(task: TaskRequest): TaskChain =
        TaskChain(this, listOf(task))

    override fun beginWith(tasks: List<TaskRequest>): TaskChain =
        TaskChain(this, tasks)

    override suspend fun enqueueChain(chain: TaskChain, id: String?, policy: ExistingPolicy) {
        enqueuedChains += EnqueuedChain(chain, id, policy)
        if (id != null) pendingChains.update { it + id }
    }

    override suspend fun getExecutionHistory(limit: Int): List<ExecutionRecord> = emptyList()

    override suspend fun clearExecutionHistory() {}

    /** [TaskState.Enqueued] while the task is pending, or a chain if there is no such task. */
    override fun observeTaskState(id: String): Flow<TaskState> {
        val isPendingChain = pendingChains.map { id in it }
        return pendingTasks.combine(isPendingChain) { tasks, isChain ->
            if (id in tasks || isChain) TaskState.Enqueued else TaskState.Unknown
        }.distinctUntilChanged()
    }

    /** What is pending. Chains are left out if there is a filter by tag or worker. */
    override suspend fun queryTasks(
        tags: Set<String>,
        workerClassNames: Set<String>,
        states: Set<TaskState.Kind>
    ): List<QueriedTask> {
        if (states.isNotEmpty() && TaskState.Enqueued.kind !in states) return emptyList()
        val tasks = pendingTasks.value.values.filter {
            (tags.isEmpty() || it.tags.any(tags::contains)) &&
                (workerClassNames.isEmpty() || it.workerClassName in workerClassNames)
        }
        val chains = if (tags.isEmpty() && workerClassNames.isEmpty()) pendingChains.value else emptySet()
        return (tasks.map { it.id } + chains).map { QueriedTask(it, TaskState.Enqueued) }
    }

    // ── Test helpers ───────────────────────────────────────────────────────

    /** Clears all recorded state. Useful for reuse across test cases. */
    fun reset() {
        enqueuedTasks.clear()
        cancelledIds.clear()
        pendingTasks.value = emptyMap()
        pendingChains.value = emptySet()
        cancelledTags.clear()
        cancelledWorkerClasses.clear()
        cancelAllCalled = false
        enqueuedChains.clear()
        flushCount = 0
    }

    /** Returns true if a task with [workerClassName] was enqueued. */
    fun hasEnqueued(workerClassName: String): Boolean =
        enqueuedTasks.any { it.workerClassName == workerClassName }

    /** Returns true if a task with [id] was cancelled. */
    fun hasCancelled(id: String): Boolean = id in cancelledIds

    /** Returns true if a task with [id] was enqueued and accepted, and not cancelled since, in whatever way. */
    fun isPending(id: String): Boolean = id in pendingTasks.value

    /** The number of pending tasks. Scheduling the same id again adds none. */
    fun pendingTaskCount(): Int = pendingTasks.value.size

    // ── Data classes ───────────────────────────────────────────────────────

    data class EnqueuedTask(
        val id: String,
        val trigger: TaskTrigger,
        val workerClassName: String,
        val constraints: Constraints,
        val inputJson: String?,
        val policy: ExistingPolicy,
        val tags: Set<String> = emptySet(),
        val deadlineMs: Long? = null
    )

    data class EnqueuedChain(
        val chain: TaskChain,
        val id: String?,
        val policy: ExistingPolicy
    )
}
