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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** ExistingPolicy.APPEND: no appended step may be lost or run twice, whatever the chain is doing. */
class V360AppendPolicyIosTest {
    private val dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + "append-" + NSUUID().UUIDString)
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

    @Test
    fun withoutAChain_oneStarts_andAWaitingOneGetsLonger() = runBlocking {
        append("A")
        append("B")
        append("C")
        assertEquals(listOf("A", "B", "C"), stepsOf())
        assertEquals(1, storage.getQueueSize())
        drain(executor())
        assertEquals(listOf("A", "B", "C"), ran)
        assertFalse(storage.chainExists("c"))
    }

    @Test
    fun whileAStepRuns_theNewStepsRunInTheSameAttempt() = runBlocking {
        append("A")
        val atA = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val run = async(Dispatchers.Default) {
            executor { if (it == "A") { atA.complete(Unit); goOn.await() }; WorkerResult.Success() }
                .executeChainsInBatch()
        }
        atA.await()
        append("B")
        goOn.complete(Unit)
        run.await()
        assertEquals(listOf("A", "B"), ran)
        assertFalse(storage.chainExists("c"))
    }

    @Test
    fun aWorkerCanAppendToItsOwnChain() = runBlocking {
        append("W1")
        drain(executor {
            val next = it.drop(1).toInt() + 1
            if (next <= 4) append("W$next")
            WorkerResult.Success()
        })
        assertEquals(listOf("W1", "W2", "W3", "W4"), ran)
    }

    /** The end of the chain waits for the lock behind the append, so it has to see the new step. */
    @Test
    fun anAppendThatGetsInBeforeTheEnd_isRun() = runBlocking {
        append("A")
        val lock = storage.chainLock("c")
        lock.lock()
        val appending = async(Dispatchers.Default) { append("B") }
        delay(300)
        val run = async(Dispatchers.Default) { executor().executeChainsInBatch() }
        delay(500)
        lock.unlock()
        appending.await()
        run.await()
        assertEquals(listOf("A", "B"), ran)
        assertEquals(0, storage.getQueueSize())
    }

    /** The history is saved when the chain is gone and its queue entry is not yet settled. */
    @Test
    fun anAppendBetweenTheEndAndTheSettling_startsAChainThatRuns() = runBlocking {
        append("A")
        var isAppended = false
        KmpWorkManagerRuntime.executionHistoryStore = object : ExecutionHistoryStore {
            override suspend fun save(record: ExecutionRecord) {
                if (!isAppended) {
                    isAppended = true
                    append("B")
                }
            }

            override suspend fun getRecords(limit: Int) = emptyList<ExecutionRecord>()
            override suspend fun clear() = Unit
        }
        val executor = executor()
        executor.executeChainsInBatch()
        drain(executor)
        assertEquals(listOf("A", "B"), ran)
        assertFalse(storage.chainExists("c"))
    }

    @Test
    fun aTimeoutThatFiresWhileTheChainEnds_doesNotBringItBack() = runBlocking {
        storage.saveChainDefinition("c", listOf(listOf(task("A"))))
        val lock = storage.chainLock("c")
        lock.lock()
        val run = async(Dispatchers.Default) {
            ChainRun("c", storage, chainTimeoutMs = 200) { _, _, _ -> TaskAttempt.Ran(WorkerResult.Success()) }.run()
        }
        delay(600)
        lock.unlock()
        assertEquals(ChainExecutor.NextChainResult.SUCCESS, run.await().next)
        storage.flushNow()
        assertFalse(storage.chainExists("c"))
        assertEquals(null, storage.loadChainProgress("c"))
    }

    @Test
    fun manyAppendsWhileTheExecutorRuns_loseAndRepeatNothing() = runBlocking {
        val second = open().also { opened += it }
        val other = NativeTaskScheduler(fileStorage = second)
        val names = (1..60).map { "S$it" }
        var isDone = false
        val executor = executor()
        val running = async(Dispatchers.Default) {
            while (!isDone || storage.getQueueSize() > 0) {
                executor.executeChainsInBatch()
                delay(1)
            }
        }
        val halves = names.chunked(30).mapIndexed { index, half ->
            launch(Dispatchers.Default) {
                half.forEach {
                    append(it, on = if (index == 0) scheduler else other)
                    delay((it.length % 3).toLong())
                }
            }
        }
        withTimeout(60_000) {
            halves.forEach { it.join() }
            isDone = true
            running.await()
        }
        other.close()
        assertEquals(names.sorted(), ran.sorted())
        // In the order of the appends, for each of the two callers.
        assertEquals(names.take(30), ran.filter { it in names.take(30) })
        assertEquals(names.drop(30), ran.filter { it in names.drop(30) })
    }

    @Test
    fun afterAFailedOrCancelledChain_onlyTheNewStepsRun() = runBlocking {
        append("Bad")
        append("Waiting")
        drain(executor { WorkerResult.Failure("no", shouldRetry = false) })
        append("B")
        assertEquals(listOf("B"), stepsOf())

        scheduler.cancel("c")
        append("C")
        assertEquals(listOf("C"), stepsOf())
        ran.clear()
        drain(executor())
        assertEquals(listOf("C"), ran)
    }

    @Test
    fun cancelRacingAnAppend_neverBringsOldStepsBack() = runBlocking {
        repeat(100) { round ->
            val id = "r$round"
            append("Old", id)
            val appending = launch(Dispatchers.Default) { append("New", id) }
            scheduler.cancel(id)
            appending.join()
            assertFalse("Old" in stepsOf(id), "round $round: ${stepsOf(id)}")
        }
    }

    @Test
    fun aQuarantinedChain_takesNothing() = runBlocking {
        storage.saveChainDefinition("c", listOf(listOf(task("A"))))
        storage.saveChainProgress(ChainProgress(chainId = "c", totalSteps = 1, isQuarantined = true))
        storage.flushNow()
        assertFailsWith<IllegalStateException> { append("B") }
        assertEquals(listOf("A"), stepsOf())
    }

    @Test
    fun enqueueOfATask_refusesAppend_andStoresNothing() = runBlocking {
        val result = scheduler.enqueue("t", TaskTrigger.OneTime(), "A", policy = ExistingPolicy.APPEND)
        assertEquals(ScheduleResult.REJECTED_OS_POLICY, result)
        assertEquals(null, storage.loadTaskMetadata("t", periodic = false))
        assertEquals(0, storage.getTasksQueueSize())
    }

    @Test
    fun eachStepHasItsOwnRetries() = runBlocking {
        val failed = mutableSetOf<String>()
        scheduler.beginWith(task("A", maxRetries = 1)).withId("c").enqueue()
        listOf("B", "C").forEach {
            scheduler.beginWith(task(it, maxRetries = 1)).withId("c", ExistingPolicy.APPEND).enqueue()
        }
        drain(executor { if (failed.add(it)) WorkerResult.Failure("once", shouldRetry = true) else WorkerResult.Success() })
        assertEquals(listOf("A", "A", "B", "B", "C", "C"), ran)
    }

    @Test
    fun anAppendedStepThatAsksForMoreRetries_getsThem() = runBlocking {
        var failures = 0
        scheduler.beginWith(task("A", maxRetries = 0)).withId("c").enqueue()
        scheduler.beginWith(task("B", maxRetries = 4)).withId("c", ExistingPolicy.APPEND).enqueue()
        drain(executor { if (it == "B" && failures++ < 4) WorkerResult.Failure("x", true) else WorkerResult.Success() })
        assertEquals(5, ran.count { it == "B" })
        assertFalse(storage.chainExists("c"))
    }

    /** With a stale number of steps the check would pass over the appended task. */
    @Test
    fun anAppendedTaskThatMustNotRunTwice_isNotRunAgainAfterAKill() = runBlocking {
        storage.saveChainDefinition("c", listOf(listOf(task("A"))))
        storage.saveChainProgress(ChainProgress(chainId = "c", totalSteps = 1, completedSteps = listOf(0), isRunning = true))
        storage.flushNow()
        storage.appendToChainDefinition("c", listOf(listOf(task("Pay", isIdempotent = false))))
        storage.enqueueChain("c")
        executor().executeChainsInBatch()
        assertEquals(emptyList<String>(), ran)
        assertTrue(storage.loadChainProgress("c")?.isQuarantined == true)
    }

    @Test
    fun replaceAndCancelWhileAChainEnds_doNotHang_andLeaveNothingOfIt() = runBlocking {
        val executor = executor()
        withTimeout(60_000) {
            repeat(60) { round ->
                val id = "r$round"
                ran.clear()
                append("Old", id)
                val run = launch(Dispatchers.Default) { executor.executeChainsInBatch(maxChains = 1) }
                delay((round % 7).toLong())
                if (round % 2 == 0) {
                    scheduler.beginWith(task("New")).withId(id, ExistingPolicy.REPLACE).enqueue()
                    // The run beside us may have finished the new chain already.
                    val left = stepsOf(id)
                    assertTrue(left.isEmpty() || left == listOf("New"), "round $round: $left")
                } else {
                    scheduler.cancel(id)
                    append("New", id)
                    assertFalse("Old" in stepsOf(id), "round $round")
                }
                run.join()
                drain(executor)
                assertFalse(storage.chainExists(id), "round $round")
                assertEquals(1, ran.count { it == "New" }, "round $round: $ran")
            }
        }
    }

    @Test
    fun aChainOverTheSizeLimit_isRefused_andStaysAsItWas() = runBlocking {
        val large = TaskRequest("Large", inputJson = "x".repeat(6_000_000))
        scheduler.beginWith(large).withId("c", ExistingPolicy.APPEND).enqueue()
        assertFailsWith<IllegalStateException> {
            scheduler.beginWith(large).withId("c", ExistingPolicy.APPEND).enqueue()
        }
        assertEquals(listOf("Large"), stepsOf())
    }
}
