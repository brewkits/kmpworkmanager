package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventManager
import dev.brewkits.kmpworkmanager.persistence.EventStore
import dev.brewkits.kmpworkmanager.persistence.StoredEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull

class V352TaskEventManagerTest {
    private val event = TaskCompletionEvent("V352TaskEventManagerTest", true, "ok")
    private val saving = CompletableDeferred<Unit>()

    private inner class SlowStore(private val timeoutMs: Long) : EventStore {
        override suspend fun saveEvent(event: TaskCompletionEvent): String = withTimeout(timeoutMs) {
            saving.complete(Unit)
            awaitCancellation()
        }

        override suspend fun getUnconsumedEvents(): List<StoredEvent> = emptyList()
        override suspend fun markEventConsumed(eventId: String) = Unit
        override suspend fun clearOldEvents(olderThanMs: Long) = 0
        override suspend fun clearAll() = Unit
        override suspend fun getEventCount() = 0
    }

    @BeforeTest
    fun setUp() = TaskEventManager.resetForTest()

    @AfterTest
    fun tearDown() = TaskEventManager.resetForTest()

    @Test
    fun aCancelledCaller_doesNotGoOn() = runTest {
        TaskEventManager.initialize(SlowStore(timeoutMs = 1_000_000))
        var wentOn = false
        val job = launch {
            TaskEventManager.emit(event)
            wentOn = true
        }
        saving.await()
        job.cancelAndJoin()
        assertFalse(wentOn)
    }

    @Test
    fun aTimeoutInTheStore_isAFailureToSave() = runTest {
        TaskEventManager.initialize(SlowStore(timeoutMs = 10))
        assertNull(TaskEventManager.emit(event))
    }
}
