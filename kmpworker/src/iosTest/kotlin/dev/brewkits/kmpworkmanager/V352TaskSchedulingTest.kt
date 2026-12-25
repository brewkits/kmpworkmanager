@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.ChainExecutor
import dev.brewkits.kmpworkmanager.background.data.ChainProgress
import dev.brewkits.kmpworkmanager.background.data.DynamicTaskDispatcher
import dev.brewkits.kmpworkmanager.background.data.IosBackgroundTaskHandler
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.IosNetworkStateProvider
import dev.brewkits.kmpworkmanager.background.data.IosWorker
import dev.brewkits.kmpworkmanager.background.data.IosWorkerFactory
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.data.SingleTaskExecutor
import dev.brewkits.kmpworkmanager.background.data.TaskRun
import dev.brewkits.kmpworkmanager.background.data.createFileStorage
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExactAlarmIOSBehavior
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A standalone task runs when it is due, once, and neither an interruption nor a cancellation is forgotten. */
class V352TaskSchedulingTest {
    private var dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + "tasks-" + NSUUID().UUIDString)
    private var storage = open()
    private var scheduler = NativeTaskScheduler(fileStorage = storage)
    private val cleanUp = mutableListOf(storage to scheduler)

    private val ran = mutableListOf<String>()
    private var isOnline = true

    @AfterTest
    fun cleanUp() {
        runBlocking { cleanUp.forEach { (storage, scheduler) -> scheduler.close(); storage.close() } }
        generateSequence(dir.path) { it.removeSuffix("+").takeIf { shorter -> shorter != it } }
            .forEach { NSFileManager.defaultManager.removeItemAtPath(it, null) }
    }

    private fun open() = createFileStorage(IosFileStorageConfig(diskSpaceBufferBytes = 0L), dir)

    /** What a new process finds: the files as they are at this moment. The old one no longer matters. */
    private fun killApp() {
        val next = NSURL.fileURLWithPath(dir.path + "+")
        assertTrue(NSFileManager.defaultManager.copyItemAtURL(dir, next, null))
        dir = next
        storage = open()
        scheduler = NativeTaskScheduler(fileStorage = storage)
        cleanUp += storage to scheduler
    }

    private fun factory(work: suspend (input: String?) -> WorkerResult) = object : IosWorkerFactory {
        override fun createWorker(workerClassName: String) = object : IosWorker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                ran += input ?: workerClassName
                return work(input)
            }
        }
    }

    private fun dispatcher(work: suspend (input: String?) -> WorkerResult = { WorkerResult.Success() }) =
        DynamicTaskDispatcher(SingleTaskExecutor(factory(work)), storage, object : IosNetworkStateProvider {
            override fun isNetworkCellular() = false
            override fun isNetworkAvailable() = isOnline
        })

    /** What happens when iOS wakes the app. */
    private suspend fun wake(work: suspend (input: String?) -> WorkerResult = { WorkerResult.Success() }) =
        dispatcher(work).executePendingTasks(scheduler)

    private fun meta(id: String) = storage.loadTaskMetadata(id, periodic = false) ?: storage.loadTaskMetadata(id, periodic = true)

    /** Lets the time of a saved task pass. */
    private fun shiftDueTime(id: String, byMs: Long) {
        val isPeriodic = storage.loadTaskMetadata(id, periodic = true) != null
        val shifted = meta(id)!!.mapValues { (key, value) ->
            if (key in setOf(TaskRun.META_NOT_BEFORE_MS, "anchoredStartMs")) "${value.toLong() - byMs}" else value
        }
        storage.saveTaskMetadata(id, shifted, isPeriodic)
    }

    // ---- When

    @Test
    fun aTaskRunsWhenItIsDue_andTheAppIsWokenForTheFirstOne() = runBlocking<Unit> {
        val now = TaskRun.nowMs()
        scheduler.enqueue("tomorrow", TaskTrigger.OneTime(24 * HOUR), "W", inputJson = "tomorrow")
        scheduler.enqueue("window", TaskTrigger.Windowed(now + 2 * HOUR, now + 3 * HOUR), "W", inputJson = "window")
        assertEquals(now + 2 * HOUR, storage.getDynamicQueueConstraintSummary().earliestBackoffFloorMs)
        scheduler.enqueue("now", TaskTrigger.OneTime(), "W", inputJson = "now")
        assertNull(storage.getDynamicQueueConstraintSummary().earliestBackoffFloorMs)
        repeat(3) { wake() }
        assertEquals(listOf("now"), ran)
        shiftDueTime("tomorrow", 24 * HOUR)
        repeat(3) { wake() }
        assertEquals(listOf("now", "tomorrow"), ran)
        assertEquals(1, storage.getTasksQueueSize())
    }

    @Test
    fun aPeriodicTaskRunsOncePerInterval_keepsItsTag_andItsRhythm() = runBlocking<Unit> {
        scheduler.enqueue("p", TaskTrigger.Periodic(24 * HOUR), "W", tags = setOf("user-1"))
        val anchor = meta("p")!!.getValue("anchoredStartMs").toLong()
        repeat(3) { wake() }
        assertEquals(1, ran.size)
        assertEquals("user-1", meta("p")!!["kmpTags"])
        assertEquals("${anchor + 24 * HOUR}", meta("p")!![TaskRun.META_NOT_BEFORE_MS])

        shiftDueTime("p", 30 * HOUR) // iOS wakes the app six hours late.
        wake()
        assertEquals(2, ran.size)
        val next = meta("p")!!.getValue(TaskRun.META_NOT_BEFORE_MS).toLong() - TaskRun.nowMs()
        assertTrue(next in 17 * HOUR..18 * HOUR, "$next")
        assertEquals(1, storage.getTasksQueueSize())
    }

    /** An app that updates its tasks at every start must not put them off every time. */
    @Test
    fun updateKeepsTheTimer_alsoWhenTheTaskIsOverdue() = runBlocking<Unit> {
        val period = TaskTrigger.Periodic(24 * HOUR, runImmediately = false)
        scheduler.enqueue("p", period, "W", inputJson = "old")
        val due = meta("p")!![TaskRun.META_NOT_BEFORE_MS]
        scheduler.enqueue("p", period, "W", inputJson = "new", policy = ExistingPolicy.UPDATE)
        assertEquals(due, meta("p")!![TaskRun.META_NOT_BEFORE_MS])
        shiftDueTime("p", 25 * HOUR)
        scheduler.enqueue("p", period, "W", inputJson = "newer", policy = ExistingPolicy.UPDATE)
        wake()
        assertEquals(listOf("newer"), ran)
    }

    @Test
    fun periodsAreCountedFromTheFirstRun() {
        assertEquals(1_000 * HOUR + 3 * HOUR, TaskRun.nextPeriodMs(1_000 * HOUR, HOUR, 1_002 * HOUR + 1_000))
        assertEquals(1_001 * HOUR, TaskRun.nextPeriodMs(1_000 * HOUR, HOUR, 1_000 * HOUR))
        // The clock was set back by a year: not a year of silence.
        assertEquals(HOUR + HOUR, TaskRun.nextPeriodMs(9_000 * HOUR, HOUR, HOUR))
        for (late in 0..200) {
            val now = 1_000 * HOUR + late * HOUR / 7
            val next = TaskRun.nextPeriodMs(1_000 * HOUR, HOUR, now)
            assertTrue(next > now && next <= now + HOUR, "$late")
        }
    }

    @Test
    fun aRetryDelay_isHonoured() = runBlocking<Unit> {
        scheduler.enqueue("t", TaskTrigger.OneTime(), "W")
        wake { WorkerResult.Retry("busy", delayMs = HOUR) }
        wake()
        assertEquals(1, ran.size)
        assertTrue(storage.getDynamicQueueConstraintSummary().earliestBackoffFloorMs!! > TaskRun.nowMs() + HOUR / 2)
    }

    @Test
    fun periodicTasksWaitForTheirConstraints() = runBlocking<Unit> {
        isOnline = false
        scheduler.enqueue("p", TaskTrigger.Periodic(HOUR), "W", Constraints(requiresNetwork = true))
        wake()
        assertEquals(0, ran.size)
        isOnline = true
        wake()
        assertEquals(1, ran.size)
    }

    // ---- Interrupted

    @Test
    fun aTaskInterruptedByIos_runsAgain() = runBlocking<Unit> {
        for ((id, trigger) in listOf("t" to TaskTrigger.OneTime(), "p" to TaskTrigger.Periodic(HOUR))) {
            scheduler.enqueue(id, trigger, "W", inputJson = id)
            val before = meta(id)
            val started = CompletableDeferred<Unit>()
            val dispatcher = dispatcher { started.complete(Unit); awaitCancellation() }
            val batch = launch(Dispatchers.Default) { dispatcher.executePendingTasks(scheduler) }
            started.await()
            dispatcher.requestShutdownSync()
            batch.join()
            assertEquals(before, meta(id), "costs no attempt and does not count as a crash")
            wake()
            assertEquals(listOf(id, id), ran)
            ran.clear()
        }
    }

    @Test
    fun aTaskRunningWhenTheAppIsKilled_runsAgainOnce() = runBlocking<Unit> {
        scheduler.enqueue("t", TaskTrigger.OneTime(), "W")
        val started = CompletableDeferred<Unit>()
        launch(Dispatchers.Default) {
            wake { started.complete(Unit); withContext(NonCancellable) { delay(1_000) }; WorkerResult.Success() }
        }
        started.await()
        killApp()
        scheduler.enqueue("other", TaskTrigger.OneTime(24 * HOUR), "W")
        withTimeout(3_000) { while (storage.getTasksQueueSize() < 2) delay(20) } // Restored by the scheduler.
        ran.clear()
        repeat(2) { wake() }
        assertEquals(1, ran.size)
    }

    @Test
    fun aTaskThatKillsTheAppEveryTime_isGivenUp_aPeriodicOneUntilItsNextPeriod() = runBlocking<Unit> {
        scheduler.enqueue("t", TaskTrigger.OneTime(), "W")
        scheduler.enqueue("p", TaskTrigger.Periodic(HOUR), "W")
        for ((id, isPeriodic) in listOf("t" to false, "p" to true)) {
            val crashed = meta(id)!! + (TaskRun.META_CRASH_COUNT to "${ChainProgress.MAX_CRASH_ATTEMPTS}")
            storage.saveTaskMetadata(id, crashed, isPeriodic)
        }
        wake()
        assertEquals(0, ran.size)
        assertNull(meta("t"))
        shiftDueTime("p", HOUR)
        wake()
        assertEquals(1, ran.size)
    }

    @Test
    fun theCrashCounterIsOnDiskBeforeTheWorkerRuns() = runBlocking<Unit> {
        scheduler.enqueue("t", TaskTrigger.OneTime(), "W")
        var saved: String? = null
        wake { saved = open().loadTaskMetadata("t", false)?.get(TaskRun.META_CRASH_COUNT); WorkerResult.Success() }
        assertEquals("1", saved)
    }

    @Test
    fun timeoutsAndExceptions_areTriedAgain_butNotForever() = runBlocking<Unit> {
        scheduler.enqueue("t", TaskTrigger.OneTime(), "W", Constraints(maxRetries = 2))
        repeat(5) { wake { if (ran.size == 1) TODO() else withTimeout(1) { awaitCancellation() } } }
        assertEquals(3, ran.size)
        assertNull(meta("t"))
    }

    // ---- Cancelled or scheduled anew

    @Test
    fun aTaskCancelledWhileItRuns_stops_andStaysCancelled() = runBlocking<Unit> {
        for ((id, trigger) in listOf("t" to TaskTrigger.OneTime(), "p" to TaskTrigger.Periodic(HOUR))) {
            scheduler.enqueue(id, trigger, "W")
            scheduler.enqueue("next", TaskTrigger.OneTime(), "W", inputJson = "next")
            val started = CompletableDeferred<Unit>()
            val batch = launch(Dispatchers.Default) {
                wake { if (it == null) { started.complete(Unit); awaitCancellation() }; WorkerResult.Success() }
            }
            started.await()
            scheduler.cancel(id)
            withTimeout(3_000) { batch.join() }
            assertEquals("next", ran.last(), "the rest of the batch goes on")
            assertNull(meta(id))
            assertEquals(0, storage.getTasksQueueSize())
        }
    }

    @Test
    fun aTaskReplacedWhileItRuns_runsWithTheNewInput() = runBlocking<Unit> {
        for (first in listOf(WorkerResult.Success(), WorkerResult.Retry("again"))) {
            scheduler.enqueue("t", TaskTrigger.OneTime(), "W", inputJson = "old")
            wake { scheduler.enqueue("t", TaskTrigger.OneTime(), "W", inputJson = "new"); first }
            wake()
            assertEquals(listOf("old", "new"), ran)
            assertNull(meta("t"))
            ran.clear()
        }
    }

    @Test
    fun keepWhileTheTaskRuns_addsNothing() = runBlocking<Unit> {
        scheduler.enqueue("p", TaskTrigger.Periodic(HOUR), "W")
        wake { scheduler.enqueue("p", TaskTrigger.Periodic(HOUR), "W", policy = ExistingPolicy.KEEP); WorkerResult.Success() }
        assertEquals(1, storage.getTasksQueueSize())
        wake()
        assertEquals(1, ran.size)
    }

    @Test
    fun replacing_leavesOneEntry_andNothingOfTheOtherKind() = runBlocking<Unit> {
        scheduler.enqueue("x", TaskTrigger.Periodic(HOUR), "W", inputJson = "periodic")
        scheduler.enqueue("x", TaskTrigger.OneTime(), "W", inputJson = "once")
        assertEquals(1, storage.getTasksQueueSize())
        repeat(2) { wake() }
        assertEquals(listOf("once"), ran)
    }

    @Test
    fun cancel_stopsAChain_waitingOrRunning_butNotTheOneEnqueuedNext() = runBlocking<Unit> {
        val chains = ChainExecutor(factory { if (ran.size == 1) awaitCancellation() else WorkerResult.Success() }, fileStorage = storage)
        scheduler.beginWith(TaskRequest("Waiting")).withId("c").enqueue()
        scheduler.cancel("c")
        assertFalse(storage.chainExists("c"))
        scheduler.beginWith(TaskRequest("Running")).withId("c").enqueue()
        val batch = launch(Dispatchers.Default) { chains.executeChainsInBatch() }
        withTimeout(3_000) { while (ran.isEmpty()) delay(10) }
        scheduler.cancel("c")
        scheduler.beginWith(TaskRequest("New")).withId("c", ExistingPolicy.KEEP).enqueue()
        withTimeout(3_000) { batch.join() }
        chains.executeChainsInBatch()
        assertEquals(listOf("Running", "New"), ran)
        chains.close()
    }

    @Test
    fun cancelAll_stopsTasksAndChains_andNotWhatIsEnqueuedNext() = runBlocking<Unit> {
        scheduler.enqueue("t", TaskTrigger.OneTime(), "W")
        scheduler.enqueue("p", TaskTrigger.Periodic(HOUR), "W")
        scheduler.beginWith(TaskRequest("Chain")).withId("c").enqueue()
        scheduler.cancelAll()
        scheduler.enqueue("t", TaskTrigger.OneTime(), "W", inputJson = "new")
        scheduler.beginWith(TaskRequest("NewChain")).withId("c").enqueue()
        wake()
        ChainExecutor(factory { WorkerResult.Success() }, fileStorage = storage).executeChainsInBatch()
        assertEquals(listOf("new", "NewChain"), ran)
        assertNull(meta("p"))
    }

    @Test
    fun replacingATask_doesNotTouchAChainWithTheSameId() = runBlocking<Unit> {
        scheduler.beginWith(TaskRequest("Chain")).withId("x").enqueue()
        repeat(2) { scheduler.enqueue("x", TaskTrigger.OneTime(), "W") }
        assertTrue(storage.chainExists("x"))
    }

    // ---- With an identifier of its own, and with another scheduler

    @Test
    fun aTaskWithItsOwnIdentifier_followsTheSameRules() = runBlocking<Unit> {
        val past = TaskRun.nowMs() - 1_000
        val executor = SingleTaskExecutor(factory { WorkerResult.Retry("again", delayMs = HOUR) })
        suspend fun run(id: String) = IosBackgroundTaskHandler.runSingleTask(id, scheduler, executor)

        scheduler.enqueue("late", TaskTrigger.OneTime(), "W", deadlineMs = past)
        assertFalse(run("late"))
        assertEquals(0, ran.size)
        assertNull(meta("late"))

        scheduler.enqueue("t", TaskTrigger.OneTime(), "W")
        repeat(2) { assertFalse(run("t")) }
        assertEquals(1, ran.size)

        scheduler.enqueue("p", TaskTrigger.Periodic(HOUR), "W")
        val started = CompletableDeferred<Unit>()
        val slow = SingleTaskExecutor(factory { started.complete(Unit); awaitCancellation() })
        storage.takeTask()
        val job = launch(Dispatchers.Default) { IosBackgroundTaskHandler.runSingleTask("p", scheduler, slow) }
        started.await()
        job.cancelAndJoin()
        assertTrue(storage.isTaskInDynamicQueue("p"), "requested again")
    }

    /** Apps wrap the scheduler, for logging for example. Such a one has only the public functions. */
    @Test
    fun aPeriodicTask_goesOnBehindAWrapper() = runBlocking<Unit> {
        val wrapper = object : BackgroundTaskScheduler by scheduler {}
        scheduler.enqueue("p", TaskTrigger.Periodic(HOUR), "W", tags = setOf("a"))
        dispatcher().executePendingTasks(wrapper)
        assertEquals("a", meta("p")!!["kmpTags"])
        assertEquals(1, storage.getTasksQueueSize())
        dispatcher().executePendingTasks(wrapper)
        assertEquals(1, ran.size)
        shiftDueTime("p", HOUR)
        dispatcher().executePendingTasks(wrapper)
        assertEquals(2, ran.size)
    }

    // ---- Exact alarms

    @Test
    fun exactAlarms_keepAllSettings_andHonourKeep() = runBlocking<Unit> {
        val constraints = Constraints(
            requiresNetwork = true, maxRetries = 1, exactAlarmIOSBehavior = ExactAlarmIOSBehavior.ATTEMPT_BACKGROUND_RUN
        )
        val at = TaskRun.nowMs() + HOUR
        scheduler.enqueue("e", TaskTrigger.Exact(at), "W", constraints, "first", tags = setOf("a"), deadlineMs = at + HOUR)
        scheduler.enqueue("e", TaskTrigger.Exact(at), "W", constraints, "second", ExistingPolicy.KEEP)
        val saved = assertNotNull(meta("e"))
        assertEquals("first", saved["inputJson"])
        assertEquals(listOf("true", "1", "a", "${at + HOUR}", "$at"), listOf(
            "requiresNetwork", "maxRetries", "kmpTags", "kmpDeadlineMs", TaskRun.META_NOT_BEFORE_MS
        ).map { saved[it] })
        wake()
        assertEquals(0, ran.size)
    }

    @Test
    fun missedExactAlarms_runOnce_whateverTheirId_unlessTheDeadlineIsOver() = runBlocking<Unit> {
        val past = TaskRun.nowMs() - HOUR
        scheduler.enqueue("user/1 é", TaskTrigger.Exact(past), "Due")
        scheduler.enqueue("late", TaskTrigger.Exact(past), "Late", deadlineMs = past + 1)
        scheduler.enqueue("future", TaskTrigger.Exact(past + 2 * HOUR), "Future")
        val executed = mutableListOf<String>()
        repeat(2) {
            scheduler.checkAndExecuteMissedExactAlarms { name, _ -> executed += name }
            delay(500)
        }
        assertEquals(listOf("Due"), executed)
        assertNull(meta("late"))
        assertNotNull(meta("future"))
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
