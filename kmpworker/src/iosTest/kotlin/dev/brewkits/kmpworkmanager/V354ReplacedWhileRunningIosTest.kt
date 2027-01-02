@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.ChainRun
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.data.TaskAttempt
import dev.brewkits.kmpworkmanager.background.data.createFileStorage
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/**
 * A run that REPLACE could not stop, because it had taken the chain but not yet registered, must leave
 * the new chain alone. A [ChainRun] that is started directly is never registered, as in that window.
 */
class V354ReplacedWhileRunningIosTest {
    private val dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + "replaced-" + NSUUID().UUIDString)
    private val storage = createFileStorage(IosFileStorageConfig(diskSpaceBufferBytes = 0L), dir)
    private val scheduler = NativeTaskScheduler(fileStorage = storage)
    private val ran = mutableListOf<String>()

    @AfterTest
    fun cleanUp() {
        runBlocking {
            scheduler.close()
            storage.close()
        }
        NSFileManager.defaultManager.removeItemAtURL(dir, null)
    }

    private suspend fun enqueue(vararg names: String, policy: ExistingPolicy = ExistingPolicy.REPLACE) {
        var chain = scheduler.beginWith(TaskRequest(names.first()))
        names.drop(1).forEach { chain = chain.then(TaskRequest(it)) }
        chain.withId("c", policy).enqueue()
    }

    /** Runs the chain, and calls [during] while its first step runs. */
    private suspend fun runOld(result: WorkerResult = WorkerResult.Success(), during: suspend () -> Unit) {
        var first = true
        ChainRun("c", storage, 1.minutes.inWholeMilliseconds) { task, _, _ ->
            ran += task.workerClassName
            if (first) {
                first = false
                during()
            }
            TaskAttempt.Ran(result)
        }.run()
    }

    private suspend fun steps() =
        storage.loadChainDefinition("c").orEmpty().map { step -> step.single().workerClassName }

    private suspend fun assertTheNewChainIsUntouched() {
        assertEquals(listOf("New"), steps())
        assertEquals(null, storage.loadChainProgress("c"))
        ran.clear()
        runOld {}
        assertEquals(listOf("New"), ran)
    }

    @Test
    fun aRunThatCompletes_doesNotDeleteTheNewChain() = runBlocking {
        enqueue("Old")

        runOld { enqueue("New") }

        assertTheNewChainIsUntouched()
    }

    @Test
    fun aRunWithStepsLeft_runsNoMoreOfThem() = runBlocking {
        enqueue("Old1", "Old2")

        runOld { enqueue("New") }

        assertEquals(listOf("Old1"), ran)
        assertTheNewChainIsUntouched()
    }

    @Test
    fun aRunThatFailsForGood_doesNotDeleteTheNewChain() = runBlocking {
        enqueue("Old")

        runOld(WorkerResult.Failure("no", shouldRetry = false)) { enqueue("New") }

        assertTheNewChainIsUntouched()
    }

    @Test
    fun cancelThenEnqueue_isNotDeletedByTheRunThatWasThere() = runBlocking {
        enqueue("Old")

        runOld {
            scheduler.cancel("c")
            enqueue("New", policy = ExistingPolicy.KEEP)
        }

        assertTheNewChainIsUntouched()
    }

    /** A run that starts while the chain is being replaced must not mix the old chain with the new one. */
    @Test
    fun aRunThatStartsDuringAReplace_runsTheNewChainAndNothingElse() = runBlocking {
        enqueue("Old")
        val lock = storage.chainLock("c")
        lock.lock()
        storage.newChainGeneration("c")
        val run = launch(Dispatchers.Default) { runOld {} }
        delay(300)
        storage.replaceChainAtomic("c", listOf(listOf(TaskRequest("New"))))
        lock.unlock()
        run.join()

        assertEquals(listOf("New"), ran)
    }
}
