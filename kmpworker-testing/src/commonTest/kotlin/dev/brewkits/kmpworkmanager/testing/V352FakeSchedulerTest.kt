package dev.brewkits.kmpworkmanager.testing

import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What is pending in the fake is what would be pending in a real scheduler. */
class V352FakeSchedulerTest {
    private val fake = FakeBackgroundTaskScheduler()

    private suspend fun FakeBackgroundTaskScheduler.add(
        id: String,
        worker: String = "W",
        policy: ExistingPolicy = ExistingPolicy.REPLACE,
        tags: Set<String> = emptySet()
    ) = enqueue(id, TaskTrigger.OneTime(), worker, policy = policy, tags = tags)

    @Test
    fun theSameId_isOneTask_andKeepLeavesTheFirst() = runTest {
        fake.add("a", worker = "First")
        fake.add("a", worker = "Second", policy = ExistingPolicy.KEEP)
        assertEquals(1, fake.pendingTaskCount())
        assertEquals(listOf(QueriedTask("a", TaskState.Enqueued)), fake.queryTasks(workerClassNames = setOf("First")))
        fake.add("a", worker = "Third")
        assertEquals(1, fake.queryTasks(workerClassNames = setOf("Third")).size)
        assertEquals(1, fake.pendingTaskCount())
        assertEquals(3, fake.enqueuedTasks.size, "every call is recorded")
    }

    @Test
    fun everyWayToCancel_counts() = runTest {
        fake.add("a", tags = setOf("sync"))
        fake.add("b", worker = "Upload")
        fake.add("c")
        fake.cancelByTag("sync")
        assertFalse(fake.isPending("a"))
        fake.cancelByWorkerClass("Upload")
        assertFalse(fake.isPending("b"))
        fake.cancel("c")
        assertEquals(0, fake.pendingTaskCount())
    }

    @Test
    fun aTaskEnqueuedAfterACancel_isPending() = runTest {
        fake.add("a")
        fake.cancel("a")
        fake.add("a")
        assertTrue(fake.isPending("a"))
        fake.cancelAll()
        fake.add("b")
        assertTrue(fake.isPending("b"))
        assertEquals(1, fake.pendingTaskCount())
    }

    @Test
    fun aRejectedTask_isNotPending() = runTest {
        val rejecting = FakeBackgroundTaskScheduler(ScheduleResult.REJECTED_OS_POLICY)
        rejecting.add("a")
        assertFalse(rejecting.isPending("a"))
    }

    @Test
    fun states_followTasksAndChains() = runTest {
        fake.beginWith(TaskRequest("W")).withId("chain").enqueue()
        fake.add("a", tags = setOf("sync"))
        assertEquals(TaskState.Enqueued, fake.observeTaskState("chain").first())
        assertEquals(TaskState.Unknown, fake.observeTaskState("none").first())
        assertEquals(setOf("a", "chain"), fake.queryTasks().map { it.id }.toSet())
        assertEquals(listOf("a"), fake.queryTasks(tags = setOf("sync")).map { it.id })
        assertEquals(emptyList(), fake.queryTasks(states = setOf(TaskState.Kind.FAILED)))
        fake.cancel("chain")
        assertEquals(TaskState.Unknown, fake.observeTaskState("chain").first())
    }
}
