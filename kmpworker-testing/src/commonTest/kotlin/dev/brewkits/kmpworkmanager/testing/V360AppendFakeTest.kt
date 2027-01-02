package dev.brewkits.kmpworkmanager.testing

import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class V360AppendFakeTest {
    private val scheduler = FakeBackgroundTaskScheduler()

    @Test
    fun appendedChainsAreRecorded() = runTest {
        scheduler.beginWith(TaskRequest("A")).withId("c", ExistingPolicy.APPEND).enqueue()
        scheduler.beginWith(TaskRequest("B")).withId("c", ExistingPolicy.APPEND).enqueue()
        assertEquals(listOf(ExistingPolicy.APPEND, ExistingPolicy.APPEND), scheduler.enqueuedChains.map { it.policy })
    }

    @Test
    fun appendOfATaskIsRefusedAsOnTheDevice() = runTest {
        val result = scheduler.enqueue("t", TaskTrigger.OneTime(), "A", policy = ExistingPolicy.APPEND)
        assertEquals(ScheduleResult.REJECTED_OS_POLICY, result)
        assertEquals(emptyList(), scheduler.queryTasks())
    }
}
