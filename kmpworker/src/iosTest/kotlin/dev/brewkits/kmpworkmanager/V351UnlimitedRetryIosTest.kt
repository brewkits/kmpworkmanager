@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.DynamicTaskDispatcher
import dev.brewkits.kmpworkmanager.background.data.IosBackgroundTaskHandler
import dev.brewkits.kmpworkmanager.background.data.IosFileStorage
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.IosWorker
import dev.brewkits.kmpworkmanager.background.data.IosWorkerFactory
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.data.SingleTaskExecutor
import dev.brewkits.kmpworkmanager.background.domain.TaskQoSProfile
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.testing.FakeBackgroundTaskScheduler
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `maxRetries = Int.MAX_VALUE` used to overflow into a negative cap and drop the task after one run. */
class V351UnlimitedRetryIosTest {

    private val directory = NSURL.fileURLWithPath(NSTemporaryDirectory() + "v351_retry_" + NSUUID().UUIDString())
    private val storage = IosFileStorage(IosFileStorageConfig(isTestMode = true), directory)

    @AfterTest
    fun deleteDirectory() {
        NSFileManager.defaultManager.removeItemAtURL(directory, null)
    }

    @Test
    fun unlimitedRetries_goPastThePlatformDefaultCap() = runTest {
        var runs = 0
        val dispatcher = DynamicTaskDispatcher(
            SingleTaskExecutor(object : IosWorkerFactory {
                override fun createWorker(workerClassName: String) = object : IosWorker {
                    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                        runs++
                        return WorkerResult.Retry("later")
                    }
                }
            }),
            storage
        )
        storage.saveTaskMetadata(
            "t",
            mapOf("workerClassName" to "W", DynamicTaskDispatcher.META_MAX_RETRIES to "${Int.MAX_VALUE}"),
            periodic = false
        )
        storage.enqueueTask("t")

        repeat(8) { dispatcher.executePendingTasks(FakeBackgroundTaskScheduler()) }

        assertEquals(8, runs)
        assertEquals(1, storage.getTasksQueueSize())
    }

    /**
     * A task with its own Info.plist identifier re-submits itself. Without a delay, a task that
     * retries forever would ask iOS for a new wake immediately, every time.
     */
    @Test
    fun taskWithItsOwnIdentifier_backsOffBetweenRetries() = runTest {
        val scheduler = NativeTaskScheduler(additionalPermittedTaskIds = setOf("t"), fileStorage = storage)
        val delays = mutableListOf<Long>()
        scheduler.enqueue("t", TaskTrigger.OneTime(), "W", TaskQoSProfile.CRITICAL_DEFERRED.constraints)
        repeat(10) {
            IosBackgroundTaskHandler.handleOneTimeTaskResult(
                taskId = "t",
                meta = assertNotNull(IosBackgroundTaskHandler.resolveTaskMetadata("t", storage)),
                result = WorkerResult.Failure("offline", shouldRetry = true),
                scheduler = scheduler
            )
            val next = storage.loadTaskMetadata("t", periodic = false)?.get(DynamicTaskDispatcher.META_NEXT_RETRY_EARLIEST_MS)
            delays += assertNotNull(next).toLong() - (NSDate().timeIntervalSince1970 * 1000).toLong()
        }

        // Jitter returns between half the delay and all of it.
        assertTrue(delays[0] in 29_000L..60_000L, "$delays")
        assertTrue(delays[9] in 1_799_000L..3_600_000L, "$delays")
    }

    @Test
    fun withoutAnExplicitBackoff_retriesTakeTheNextWake() {
        assertNull(DynamicTaskDispatcher.retryBackoffDelayMs(emptyMap(), attempt = 3))
    }
}
