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

/** APPEND across restarts, interruptions and damaged files. */
class V360AppendStabilityIosTest {
    private val dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + "V360AppendStabilityIosTest-" + NSUUID().UUIDString)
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


    private fun files(): List<String> {
        val all = NSFileManager.defaultManager.enumeratorAtPath(dir.path!!) ?: return emptyList()
        return generateSequence { all.nextObject() as? String }.map { "${dir.path}/$it" }.toList()
    }

    private fun read(path: String) = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)
    private fun write(path: String, text: String) {
        @Suppress("CAST_NEVER_SUCCEEDS")
        (text as NSString).writeToFile(path, true, NSUTF8StringEncoding, null)
    }

    @Test
    fun stepsAppendedBeforeARestart_allRunInOrder() = runBlocking {
        append("A")
        append("B")
        append("C")
        scheduler.close()
        storage.close()
        val reopened = open().also { opened += it }

        drain(executorOn(reopened))

        assertEquals(listOf("A", "B", "C"), ran)
        assertFalse(reopened.chainExists("c"))
    }

    private fun executorOn(other: IosFileStorage) = ChainExecutor(
        object : IosWorkerFactory {
            override fun createWorker(workerClassName: String) = object : IosWorker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                    ran += workerClassName
                    return WorkerResult.Success()
                }
            }
        },
        BGTaskType.PROCESSING, null, other
    )

    @Test
    fun aRunCancelledInTheMiddle_losesNoStep_andRepeatsNoFinishedOne() = runBlocking {
        listOf("A", "B", "C").forEach { append(it) }
        val reached = CompletableDeferred<Unit>()
        val stuck = executor { if (it == "B") { reached.complete(Unit); delay(60_000) }; WorkerResult.Success() }
        val run = launch(Dispatchers.Default) { stuck.executeChainsInBatch(maxChains = 1) }
        withTimeout(10_000) { reached.await() }
        run.cancelAndJoin()
        append("D")
        ran.clear()

        drain(executor())

        assertEquals(listOf("B", "C", "D"), ran)
    }

    @Test
    fun anUnreadableDefinition_isRefused_andLeftAsItWas() = runBlocking {
        append("A")
        val definition = files().single { it.endsWith("/chains/c.json") }
        write(definition, "{ damaged")

        assertFailsWith<IllegalStateException> { append("B") }

        assertEquals("{ damaged", read(definition))
    }

    @Test
    fun aDefinitionThatIsNotQueued_isPutBack_andRunsOnce() = runBlocking {
        append("A")
        assertEquals("c", storage.dequeueChain())
        append("B")

        drain(executor())

        assertEquals(listOf("A", "B"), ran)
    }

    /** As 3.5.3 left it: one budget for the whole chain, partly used. */
    @Test
    fun progressWrittenByAnEarlierVersion_givesLaterStepsTheirOwnRetries() = runBlocking {
        scheduler.beginWith(task("A", maxRetries = 2)).then(task("B", maxRetries = 2))
            .withId("c", ExistingPolicy.KEEP).enqueue()
        storage.saveChainProgress(
            ChainProgress(chainId = "c", totalSteps = 2, completedSteps = listOf(0), retryCount = 2, maxRetries = 3)
        )
        storage.flushNow()
        append("C")
        var failures = 2

        drain(executor { if (it == "C" && failures-- > 0) WorkerResult.Failure("no", shouldRetry = true) else WorkerResult.Success() })

        assertEquals(listOf("B", "C", "C", "C"), ran)
        assertFalse(storage.chainExists("c"))
    }

    @Test
    fun appendsFromManyCoroutinesToSeveralChains_allRunOnce() = runBlocking {
        val executor = executor()
        withTimeout(60_000) {
            coroutineScope {
                val appends = (0 until 100).map { async(Dispatchers.Default) { append("S$it", "chain${it % 5}") } }
                val run = async(Dispatchers.Default) { repeat(20) { executor.executeChainsInBatch(); delay(2) } }
                appends.awaitAll()
                run.await()
            }
            drain(executor)
        }

        assertEquals((0 until 100).map { "S$it" }.sorted(), ran.sorted())
    }
}
