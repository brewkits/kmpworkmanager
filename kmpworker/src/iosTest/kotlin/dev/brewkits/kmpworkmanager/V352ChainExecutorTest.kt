@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.native.runtime.NativeRuntimeApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.ChainExecutor
import dev.brewkits.kmpworkmanager.background.data.ChainExecutor.NextChainResult
import dev.brewkits.kmpworkmanager.background.data.ChainProgress
import dev.brewkits.kmpworkmanager.background.data.IosBackgroundTaskHandler
import dev.brewkits.kmpworkmanager.background.data.IosFileStorage
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.IosNetworkStateProvider
import dev.brewkits.kmpworkmanager.background.data.IosWorker
import dev.brewkits.kmpworkmanager.background.data.IosWorkerFactory
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.data.createFileStorage
import dev.brewkits.kmpworkmanager.background.domain.BGTaskType
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A chain runs to its end, however often iOS stops it, kills the app, or a task fails. */
class V352ChainExecutorTest {
    private var dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + "chains-" + NSUUID().UUIDString)
    private var storage = open()
    private val opened = mutableListOf(storage)

    @AfterTest
    fun cleanUp() {
        runBlocking { opened.forEach { it.close() } }
        generateSequence(dir.path) { it.removeSuffix("+").takeIf { shorter -> shorter != it } }
            .forEach { NSFileManager.defaultManager.removeItemAtPath(it, null) }
    }

    private fun open() = createFileStorage(IosFileStorageConfig(diskSpaceBufferBytes = 0L), dir)

    /** What a new process finds: the files as they are at this moment. The old one no longer matters. */
    private fun killApp() {
        val next = NSURL.fileURLWithPath(dir.path + "+")
        assertTrue(NSFileManager.defaultManager.copyItemAtURL(dir, next, null))
        dir = next
        storage = open().also { opened += it }
    }

    private fun executor(
        type: BGTaskType = BGTaskType.PROCESSING,
        network: IosNetworkStateProvider = Network(),
        onContinuationNeeded: (() -> Unit)? = null,
        work: suspend (worker: String, input: String?) -> WorkerResult
    ) = ChainExecutor(
        object : IosWorkerFactory {
            override fun createWorker(workerClassName: String) = object : IosWorker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment) = work(workerClassName, input)
            }
        },
        type, onContinuationNeeded, storage, network
    )

    private class Network(val isCellular: Boolean = false, val isAvailable: Boolean = true) : IosNetworkStateProvider {
        override fun isNetworkCellular() = isCellular
        override fun isNetworkAvailable() = isAvailable
    }

    private suspend fun chain(id: String, vararg steps: List<TaskRequest>) {
        storage.saveChainDefinition(id, steps.toList())
        storage.enqueueChain(id)
    }

    private fun task(name: String, merge: Boolean = false, isIdempotent: Boolean = true, constraints: Constraints? = null) =
        TaskRequest(
            name, """{"own":1}""", constraints, isIdempotent = isIdempotent, mergeOutputFromPreviousStep = merge
        )

    private val ok = WorkerResult.Success()

    // ---- The app is killed

    @Test
    fun aChainRunningWhenTheAppIsKilled_continuesWhereItWas() = runBlocking {
        chain("c", listOf(task("A")), listOf(task("B")))
        val atB = CompletableDeferred<Unit>()
        launch(Dispatchers.Default) {
            executor { name, _ -> if (name == "B") { atB.complete(Unit); withContext(NonCancellable) { delay(1_500) } }; ok }
                .executeChainsInBatch()
        }
        atB.await()
        delay(300) // Progress is written after 100 ms.
        killApp()

        val ran = mutableListOf<String>()
        executor { name, _ -> ran += name; ok }.executeChainsInBatch()
        assertEquals(listOf("B"), ran)
        assertFalse(storage.chainExists("c"))
    }

    @Test
    fun theSchedulerBringsItBackAtLaunch_andKeepDoesNotAddASecond() = runBlocking {
        chain("c", listOf(task("A")))
        assertEquals("c", storage.takeChain())
        killApp()
        val scheduler = NativeTaskScheduler(fileStorage = storage)
        scheduler.beginWith(TaskRequest("New")).withId("c", ExistingPolicy.KEEP).enqueue()
        assertEquals(1, storage.getQueueSize())
        val ran = mutableListOf<String>()
        executor { name, _ -> ran += name; ok }.executeChainsInBatch()
        assertEquals(listOf("A"), ran)
        scheduler.close()
    }

    /** Versions before 3.5.2 left such chains behind, and KEEP ignored them forever. */
    @Test
    fun keep_revivesAChainThatNothingWouldRun() = runBlocking {
        storage.saveChainDefinition("c", listOf(listOf(task("A"))))
        val scheduler = NativeTaskScheduler(fileStorage = storage)
        scheduler.beginWith(TaskRequest("New")).withId("c", ExistingPolicy.KEEP).enqueue()
        assertEquals("c", storage.dequeueChain())
        scheduler.close()
    }

    @Test
    fun aTaskThatMustNotRunTwice_isNotRepeatedAfterAKill() = runBlocking {
        chain("c", listOf(task("download")), listOf(task("pay", isIdempotent = false)))
        val paying = CompletableDeferred<Unit>()
        val runs = AtomicInt(0)
        launch(Dispatchers.Default) {
            executor { name, _ ->
                if (name == "pay") {
                    runs.incrementAndGet()
                    paying.complete(Unit)
                    withContext(NonCancellable) { delay(1_500) }
                }
                ok
            }.executeChainsInBatch()
        }
        paying.await()
        delay(300)
        repeat(2) {
            killApp()
            executor { _, _ -> runs.incrementAndGet(); ok }.executeChainsInBatch()
        }
        assertEquals(1, runs.value)
        assertTrue(storage.chainExists("c"), "kept, so that the app can find out")

        // KEEP must not start it over. REPLACE is the way out.
        val scheduler = NativeTaskScheduler(fileStorage = storage)
        scheduler.beginWith(TaskRequest("pay")).withId("c", ExistingPolicy.KEEP).enqueue()
        assertEquals(0, storage.getQueueSize())
        scheduler.beginWith(TaskRequest("pay")).withId("c", ExistingPolicy.REPLACE).enqueue()
        assertEquals(1, executor { _, _ -> runs.incrementAndGet(); ok }.executeChainsInBatch())
        assertEquals(2, runs.value)
        scheduler.close()
    }

    /** Progress is buffered for 100 ms, so a worker that crashes at once was never counted. */
    @Test
    fun theCrashCounterIsOnDiskBeforeAWorkerRuns() = runBlocking {
        chain("c", listOf(task("A")))
        var saved: ChainProgress? = null
        executor { _, _ -> saved = open().loadChainProgress("c"); ok }.executeChainsInBatch()
        assertEquals(1, saved?.crashAttemptCount)
    }

    @Test
    fun aChainThatKillsTheAppEveryTime_isGivenUp() = runBlocking {
        chain("c", listOf(task("A")))
        repeat(ChainProgress.MAX_CRASH_ATTEMPTS - 1) {
            assertEquals("c", storage.takeChain())
            val before = storage.loadChainProgress("c") ?: ChainProgress(chainId = "c", totalSteps = 1)
            storage.saveChainProgress(before.withCrashAttempt().copy(isRunning = true))
            storage.flushNow()
            killApp()
            storage.restoreInterruptedChains()
        }
        var ran = 0
        executor { _, _ -> ran++; ok }.executeChainsInBatch()
        assertEquals(0, ran)
        assertFalse(storage.chainExists("c"))
    }

    /** The file is there but iOS does not let the app read it yet, before the first unlock for example. */
    @Test
    fun unreadableProgress_doesNotStartTheChainOver() = runBlocking {
        chain("c", listOf(task("A")), listOf(task("B")))
        storage.saveChainProgress(ChainProgress(chainId = "c", totalSteps = 2, completedSteps = listOf(0)))
        storage.flushNow()
        val file = dir.path + "/chains/c_progress.json"
        assertEquals(0, platform.posix.chmod(file, 0u))
        val ran = mutableListOf<String>()
        val executor = executor { name, _ -> ran += name; ok }
        executor.executeChainsInBatch()
        assertEquals(emptyList(), ran)
        platform.posix.chmod(file, 384u) // 0600
        executor.executeChainsInBatch()
        assertEquals(listOf("B"), ran)
    }

    @Test
    fun progressThatIsNotText_countsAsDamaged_notAsUnreadable() = runBlocking {
        chain("c", listOf(task("A")))
        val file = platform.posix.fopen(dir.path + "/chains/c_progress.json", "wb")!!
        platform.posix.fputc(0xFF, file)
        platform.posix.fclose(file)
        assertEquals(1, executor { _, _ -> ok }.executeChainsInBatch())
    }

    // ---- iOS ends the background time

    @Test
    fun expiry_stopsTheBatch_andTheHandlerStillCompletesTheTask() = runBlocking {
        chain("c", listOf(task("slow")))
        chain("d", listOf(task("slow")))
        val started = CompletableDeferred<Unit>()
        val executor = executor { _, _ -> started.complete(Unit); awaitCancellation() }
        lateinit var expire: () -> Unit
        val completions = mutableListOf<Boolean>()
        val completed = CompletableDeferred<Unit>()
        var waitingWhenAskedForMore = 0
        IosBackgroundTaskHandler.runBatch(
            onExpiration = { expire = it },
            complete = { completions += it; completed.complete(Unit) },
            reset = executor::resetShutdownState,
            stop = executor::requestShutdownSync,
            requestNext = { waitingWhenAskedForMore = storage.getQueueSize() }
        ) { executor.executeChainsInBatch() }
        started.await()
        expire()
        withTimeout(2_000) { completed.await() }
        delay(300)
        assertEquals(1, completions.size)
        assertEquals(2, waitingWhenAskedForMore, "the next BGTask must be requested for both chains")
    }

    @Test
    fun aWorkerThatIgnoresCancellation_doesNotKeepTheTaskOpen() = runBlocking {
        chain("c", listOf(task("stubborn")))
        val started = CompletableDeferred<Unit>()
        val executor = executor { _, _ -> started.complete(Unit); withContext(NonCancellable) { delay(6_000) }; ok }
        lateinit var expire: () -> Unit
        val completed = CompletableDeferred<Boolean>()
        IosBackgroundTaskHandler.runBatch(
            { expire = it }, { completed.complete(it) }, executor::resetShutdownState, executor::requestShutdownSync, {}
        ) { executor.executeChainsInBatch() }
        started.await()
        expire()
        assertEquals(false, withTimeoutOrNull(4_500) { completed.await() })
        executor.close()
    }

    @Test
    fun manyInterruptedWindows_doNotUseUpTheChain() = runBlocking {
        chain("c", listOf(task("slow")))
        repeat(7) {
            val started = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.Default) {
                executor { _, _ -> started.complete(Unit); awaitCancellation() }.executeNextChainFromQueue()
            }
            started.await()
            job.cancelAndJoin()
        }
        assertEquals(1, storage.getQueueSize())
        assertEquals(1, executor { _, _ -> ok }.executeChainsInBatch())
    }

    @Test
    fun aFinishedParallelTask_isNotRepeatedAfterAnInterruption() = runBlocking {
        val payments = AtomicInt(0)
        chain("c", listOf(task("pay"), task("slow")))
        val executor = executor { name, _ -> if (name == "pay") payments.incrementAndGet() else delay(60_000); ok }
        assertNull(withTimeoutOrNull(500) { executor.executeNextChainFromQueue() })
        executor { name, _ -> if (name == "pay") payments.incrementAndGet(); ok }.executeNextChainFromQueue()
        assertEquals(1, payments.value)
        assertFalse(storage.chainExists("c"))
    }

    @Test
    fun replacingARunningChain_letsTheRestOfTheBatchContinue() = runBlocking {
        chain("a", listOf(task("Old")))
        chain("b", listOf(task("B")))
        val started = CompletableDeferred<Unit>()
        val ran = mutableListOf<String>()
        val executor = executor { name, _ ->
            if (name == "Old") { started.complete(Unit); awaitCancellation() }
            ran += name
            ok
        }
        val batch = async(Dispatchers.Default) { executor.executeChainsInBatch() }
        started.await()
        val scheduler = NativeTaskScheduler(fileStorage = storage)
        scheduler.beginWith(TaskRequest("New")).withId("a", ExistingPolicy.REPLACE).enqueue()
        assertEquals(1, batch.await())
        executor.executeChainsInBatch()
        assertEquals(listOf("B", "New"), ran)
        assertEquals(0, storage.getQueueSize())
        scheduler.close()
    }

    @Test
    fun aShortWindow_stillRunsOneChain() = runBlocking {
        chain("c", listOf(task("A")))
        assertEquals(1, executor(BGTaskType.APP_REFRESH) { _, _ -> ok }.executeChainsInBatch(totalTimeoutMs = 5_000))
    }

    @Test
    fun theContinuationCallback_isStillThereAfterGarbageCollection() = runBlocking {
        repeat(2) { chain("c$it", listOf(task("A"))) }
        val calls = AtomicInt(0)
        val executor = executorWithCallback(calls)
        repeat(2) { kotlin.native.runtime.GC.collect(); delay(30) }
        executor.executeChainsInBatch(maxChains = 1)
        assertEquals(1, calls.value)
    }

    // A function of its own, so that nothing on the stack keeps the lambda.
    private fun executorWithCallback(calls: AtomicInt) =
        executor(onContinuationNeeded = { calls.incrementAndGet() }) { _, _ -> ok }

    // ---- A task fails

    @Test
    fun timeoutsAndExceptions_areTriedAgain_butNotForever() = runBlocking {
        val failures: Map<String, suspend () -> WorkerResult> = mapOf(
            "exception" to { error("connection reset") },
            "todo" to { TODO() },
            "own timeout" to { withTimeout(1) { awaitCancellation() } }
        )
        for ((name, fail) in failures) {
            chain(name, listOf(task("A")))
            var attempts = 0
            repeat(5) { executor { _, _ -> attempts++; fail() }.executeChainsInBatch() }
            assertEquals(ChainProgress.DEFAULT_MAX_RETRIES, attempts, name)
            assertFalse(storage.chainExists(name), name)
        }
    }

    @Test
    fun aTaskTimeout_leavesTheChainInTheQueue_unlessItMustNotRunTwice() = runBlocking {
        chain("again", listOf(task("slow")))
        chain("once", listOf(task("slow", isIdempotent = false)))
        val jobs = List(2) {
            launch(Dispatchers.Default) {
                executor(BGTaskType.APP_REFRESH) { _, _ -> awaitCancellation() }.executeNextChainFromQueue()
            }
        }
        jobs.forEach { it.join() }
        assertTrue(storage.chainExists("again"))
        assertFalse(storage.chainExists("once"))
        assertEquals(1, storage.getQueueSize())
    }

    @Test
    fun aFactoryThatThrows_isGivenUpAfterAWhile() = runBlocking {
        chain("c", listOf(task("A")))
        val factory = object : IosWorkerFactory {
            override fun createWorker(workerClassName: String): IosWorker = error("not ready")
        }
        repeat(2) { ChainExecutor(factory, fileStorage = storage).executeChainsInBatch() }
        assertTrue(storage.chainExists("c"))
        ChainExecutor(factory, fileStorage = storage).executeChainsInBatch()
        assertFalse(storage.chainExists("c"))
    }

    @Test
    fun aRetryDelay_holdsForTheNextBatchToo_andDoesNotBlockOthers() = runBlocking {
        chain("later", listOf(task("A")))
        executor { _, _ -> WorkerResult.Retry("busy", delayMs = 60_000) }.executeChainsInBatch()
        chain("now", listOf(task("B")))
        val ran = mutableListOf<String>()
        val executor = executor { name, _ -> ran += name; ok }
        assertEquals(1, executor.executeChainsInBatch(maxChains = 1))
        assertEquals(listOf("B"), ran)
        assertTrue(executor.requestedNextBgTaskDelayMs in 50_000L..60_000L, "${executor.requestedNextBgTaskDelayMs}")
        assertEquals(1, storage.getQueueSize())
    }

    // ---- Constraints

    @Test
    fun waitingForAConstraint_costsNoAttempt_andIsNotAskedForAtOnce() = runBlocking {
        val cases = listOf(
            Constraints(requiresUnmeteredNetwork = true) to Network(isCellular = true),
            Constraints(requiresNetwork = true) to Network(isAvailable = false)
        )
        for ((constraints, network) in cases) {
            chain("c", listOf(task("A", constraints = constraints)))
            repeat(6) {
                val executor = executor(network = network) { _, _ -> error("must not run") }
                assertEquals(0, executor.executeChainsInBatch())
                assertTrue(executor.requestedNextBgTaskDelayMs > 60_000)
            }
            assertEquals(0, storage.loadChainProgress("c")?.retryCount)
            assertTrue(storage.getNextChainWake()!!.requiresNetwork)
            // Whatever wakes the app next, the chain runs if it can.
            assertEquals(1, executor { _, _ -> ok }.executeChainsInBatch())
        }
    }

    @Test
    fun theWake_asksOnlyForWhatAllChainsNeed() = runBlocking {
        assertNull(storage.getNextChainWake())
        chain("wifi", listOf(task("A", constraints = Constraints(requiresNetwork = true, requiresCharging = true))))
        assertEquals(true to true, storage.getNextChainWake()!!.let { it.requiresNetwork to it.requiresCharging })
        chain("any", listOf(task("A")))
        assertEquals(false to false, storage.getNextChainWake()!!.let { it.requiresNetwork to it.requiresCharging })
    }

    // ---- Output of the step before

    @Test
    fun theOutputOfAStep_reachesTheNextOne_alsoAfterARetryAndAKill() = runBlocking {
        chain("c", listOf(task("A")), listOf(task("B", merge = true)))
        val inputs = mutableListOf<String?>()
        val work: suspend (String, String?) -> WorkerResult = { name, input ->
            if (name == "A") {
                WorkerResult.Success(data = buildJsonObject { put("path", "/x") })
            } else {
                inputs += input
                if (inputs.size == 1) WorkerResult.Failure("503", shouldRetry = true) else ok
            }
        }
        executor(work = work).executeChainsInBatch()
        killApp()
        executor(work = work).executeChainsInBatch()
        assertEquals(2, inputs.size)
        assertTrue("/x" in assertNotNull(inputs[0]))
        assertEquals(inputs[0], inputs[1])
    }

    @Test
    fun outputsOfParallelTasks_areAllForwarded_theLastTaskWins() = runBlocking {
        chain("c", listOf(task("slow"), task("fast")), listOf(task("B", merge = true)))
        var input: String? = null
        executor { name, given ->
            if (name == "slow") delay(100)
            if (name == "B") input = given
            WorkerResult.Success(data = buildJsonObject { put(name, true); put("winner", name) })
        }.executeChainsInBatch()
        assertEquals("""{"own":1,"slow":true,"winner":"fast","fast":true}""", input)
    }

    @Test
    fun aChainCancelledWhileWaiting_isSkippedQuietly() = runBlocking {
        chain("c", listOf(task("A")))
        storage.deleteChainDefinition("c")
        assertEquals(NextChainResult.SKIPPED, executor { _, _ -> ok }.executeNextChainFromQueue())
        assertEquals(0, storage.getQueueSize())
    }
}
