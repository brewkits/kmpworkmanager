@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.DynamicTaskDispatcher
import dev.brewkits.kmpworkmanager.background.data.IosFileStorage
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.IosNetworkStateProvider
import dev.brewkits.kmpworkmanager.background.data.IosWorker
import dev.brewkits.kmpworkmanager.background.data.IosWorkerFactory
import dev.brewkits.kmpworkmanager.background.data.SingleTaskExecutor
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.testing.FakeBackgroundTaskScheduler
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.timeIntervalSince1970
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A task deferred by an unmet constraint used to make the dispatcher request another wake
 * immediately, find the constraint still unmet, and repeat — spending BGTask quota for nothing.
 *
 * | pending queue                         | next wake                     |
 * |---------------------------------------|-------------------------------|
 * | all constraint-deferred               | earliest recheck floor        |
 * | deferred + backing off                | earliest of the two floors    |
 * | one task both deferred and backing off| the later of its two floors   |
 * | deferred + one runnable task          | now                           |
 */
class V351ConstraintRecheckFloorTest {

    private val directory = NSURL.fileURLWithPath(NSTemporaryDirectory() + "v351_floor_" + NSUUID().UUIDString())
    private val storage = IosFileStorage(IosFileStorageConfig(isTestMode = true), directory)
    private val network = object : IosNetworkStateProvider {
        var cellular = true
        override fun isNetworkCellular() = cellular
    }
    private var workerResult: WorkerResult = WorkerResult.Success()
    private var runs = 0
    private val dispatcher = DynamicTaskDispatcher(
        SingleTaskExecutor(object : IosWorkerFactory {
            override fun createWorker(workerClassName: String) = object : IosWorker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                    runs++
                    return workerResult
                }
            }
        }),
        storage,
        network
    )

    @AfterTest
    fun deleteDirectory() {
        NSFileManager.defaultManager.removeItemAtURL(directory, null)
    }

    private fun now() = (NSDate().timeIntervalSince1970 * 1000).toLong()

    private suspend fun enqueue(id: String, vararg meta: Pair<String, String>) {
        storage.saveTaskMetadata(id, mapOf("workerClassName" to "W") + meta, periodic = false)
        storage.enqueueTask(id)
    }

    private suspend fun dispatch() = dispatcher.executePendingTasks(FakeBackgroundTaskScheduler())

    private suspend fun meta(id: String) = assertNotNull(storage.loadTaskMetadata(id, periodic = false))

    @Test
    fun afterDeferral_nextWakeIsOneRecheckDelayAway() = runTest {
        enqueue("wifi", WIFI_ONLY)
        val before = now()
        dispatch()
        val after = now()

        val wake = assertNotNull(storage.getDynamicQueueConstraintSummary().earliestBackoffFloorMs)
        assertTrue(wake in (before + DELAY)..(after + DELAY), "wake=$wake")
        assertEquals(0, runs)
    }

    /** The floor is about asking iOS for a wake, not about refusing to run. */
    @Test
    fun constraintMetBeforeTheFloor_runsOnTheNextWake() = runTest {
        enqueue("wifi", WIFI_ONLY)
        dispatch()
        network.cellular = false
        dispatch()
        assertEquals(1, runs)
        assertNull(storage.loadTaskMetadata("wifi", periodic = false))
    }

    @Test
    fun aRunnableTaskInTheQueue_stillWakesNow() = runTest {
        enqueue("wifi", WIFI_ONLY)
        dispatch()
        enqueue("plain")
        assertNull(storage.getDynamicQueueConstraintSummary().earliestBackoffFloorMs)
    }

    @Test
    fun floorsCombine_laterWithinATask_earliestAcrossTasks() = runTest {
        enqueue("both", RECHECK to "5000", RETRY to "9000")
        assertEquals(9000L, storage.getDynamicQueueConstraintSummary().earliestBackoffFloorMs)
        enqueue("backoff", RETRY to "7000")
        assertEquals(7000L, storage.getDynamicQueueConstraintSummary().earliestBackoffFloorMs)
    }

    /** A leftover floor would delay the retry of a task that is no longer constraint-blocked. */
    @Test
    fun onceTheTaskRuns_noFloorSurvivesIntoItsRetry() = runTest {
        enqueue("wifi", WIFI_ONLY)
        dispatch()
        assertNotNull(meta("wifi")[RECHECK])
        network.cellular = false
        workerResult = WorkerResult.Retry("later")
        dispatch()
        assertEquals("2", meta("wifi")[DynamicTaskDispatcher.META_ATTEMPT_COUNT])
        assertNull(meta("wifi")[RECHECK])
    }

    @Test
    fun recheckDelay_neverReachesTheDeadline() {
        val now = 1_000_000_000L
        fun delay(vararg meta: Pair<String, String>) =
            DynamicTaskDispatcher.constraintRecheckDelayMs(mapOf(*meta), now)

        assertEquals(DELAY, delay())
        assertEquals(DELAY, delay(DEADLINE to "${now + 10 * DELAY}"))
        for (left in listOf(1L, 1_000L, 60_000L, DELAY, 2 * DELAY)) {
            assertTrue(delay(DEADLINE to "${now + left}") < left, "left=$left")
        }
        assertEquals(30_000L, delay(DEADLINE to "${now + 10 * DELAY}", "windowLatest" to "${now + 60_000}"))
        assertEquals(0L, delay(DEADLINE to "${now - 1}"))
    }

    private companion object {
        const val RECHECK = DynamicTaskDispatcher.META_CONSTRAINT_RECHECK_MS
        const val RETRY = DynamicTaskDispatcher.META_NEXT_RETRY_EARLIEST_MS
        const val DEADLINE = DynamicTaskDispatcher.META_DEADLINE_MS
        const val DELAY = DynamicTaskDispatcher.CONSTRAINT_RECHECK_DELAY_MS
        val WIFI_ONLY = DynamicTaskDispatcher.META_REQUIRES_UNMETERED_NETWORK to "true"
    }
}
