@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.ChainExecutor
import dev.brewkits.kmpworkmanager.background.data.ChainProgress
import dev.brewkits.kmpworkmanager.background.data.ChainRun
import dev.brewkits.kmpworkmanager.background.data.IosFileStorage
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.IosWorker
import dev.brewkits.kmpworkmanager.background.data.IosWorkerFactory
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.data.TaskAttempt
import dev.brewkits.kmpworkmanager.background.data.createFileStorage
import dev.brewkits.kmpworkmanager.background.domain.BGTaskType
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.persistence.ExecutionHistoryStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import dev.brewkits.kmpworkmanager.utils.CustomLogger
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile
import kotlin.time.TimeSource
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Cost of a chain that grows. The bounds are wide: they catch a hang or a blow-up, not a slow machine. */
class V360AppendPerformanceIosTest {
    private val dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + "V360AppendPerformanceIosTest-" + NSUUID().UUIDString)
    private val storage = open()
    private val opened = mutableListOf(storage)
    private val scheduler = NativeTaskScheduler(fileStorage = storage)
    private val ran = mutableListOf<String>()

    @AfterTest
    fun cleanUp() {
        KmpWorkManagerRuntime.executionHistoryStore = null
        runBlocking {
            scheduler.close()
            opened.forEach { it.close() }
        }
        NSFileManager.defaultManager.removeItemAtURL(dir, null)
    }

    private fun open(): IosFileStorage = createFileStorage(IosFileStorageConfig(diskSpaceBufferBytes = 0L), dir)

    private fun executor(work: suspend (name: String) -> WorkerResult = { WorkerResult.Success() }) = ChainExecutor(
        object : IosWorkerFactory {
            override fun createWorker(workerClassName: String) = object : IosWorker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                    ran += workerClassName
                    return work(workerClassName)
                }
            }
        },
        BGTaskType.PROCESSING, null, storage
    )

    private fun task(name: String, isIdempotent: Boolean = true, maxRetries: Int? = null) = TaskRequest(
        name,
        constraints = maxRetries?.let { Constraints(maxRetries = it, backoffDelayMs = 0) },
        isIdempotent = isIdempotent
    )

    private suspend fun append(name: String, id: String = "c", on: NativeTaskScheduler = scheduler) =
        on.beginWith(task(name)).withId(id, ExistingPolicy.APPEND).enqueue()

    private suspend fun stepsOf(id: String = "c") =
        storage.loadChainDefinition(id).orEmpty().map { step -> step.single().workerClassName }

    private suspend fun drain(executor: ChainExecutor) {
        while (storage.getQueueSize() > 0) executor.executeChainsInBatch()
    }


    private suspend fun appendAndDrain(count: Int, id: String) {
        val input = "x".repeat(1_000)
        var start = TimeSource.Monotonic.markNow()
        repeat(count) {
            scheduler.beginWith(TaskRequest("S", inputJson = input)).withId(id, ExistingPolicy.APPEND).enqueue()
        }
        val appending = start.elapsedNow()
        start = TimeSource.Monotonic.markNow()
        drain(executor())
        val running = start.elapsedNow()
        println("PERF append=$count appendMs=${appending.inWholeMilliseconds} runMs=${running.inWholeMilliseconds}")
        assertTrue(appending.inWholeSeconds < 60, "appending $count took $appending")
        assertTrue(running.inWholeSeconds < 120, "running $count took $running")
    }

    @Test
    fun aChainOfFiftyAppendedSteps() = runBlocking {
        appendAndDrain(50, "short")
        assertEquals(50, ran.size)
    }

    @Test
    fun aChainOfTwoHundredAppendedSteps() = runBlocking {
        appendAndDrain(200, "long")
        assertEquals(200, ran.size)
    }

    @Test
    fun manyChainIdsShareTheLockRegistry() {
        val start = TimeSource.Monotonic.markNow()
        repeat(5_000) { storage.chainLock("id-$it") }
        val elapsed = start.elapsedNow()
        println("PERF chainLocks=5000 ms=${elapsed.inWholeMilliseconds}")
        assertTrue(elapsed.inWholeSeconds < 30, "5000 chain locks took $elapsed")
    }
}
