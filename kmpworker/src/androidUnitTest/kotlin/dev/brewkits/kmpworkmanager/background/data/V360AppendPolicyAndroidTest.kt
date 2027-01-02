package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** ExistingPolicy.APPEND on WorkManager: what runs, in which order, with which input. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V360AppendPolicyAndroidTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val workManager get() = WorkManager.getInstance(context)
    private lateinit var scheduler: NativeTaskScheduler

    /** Worker name and input, in the order in which the workers ran. */
    private val ran = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
    private var gate = CompletableDeferred<Unit>()

    // "Gated" waits for the test, "Fail" fails for good.
    private val factory = object : AndroidWorkerFactory {
        override fun createWorker(workerClassName: String) = object : AndroidWorker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                if (workerClassName.startsWith("Gated")) gate.await()
                ran += workerClassName to input
                return if (workerClassName.endsWith("Fail")) WorkerResult.Failure("no") else WorkerResult.Success()
            }
        }
    }

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setWorkerFactory(KmpWorkerFactory(factory)).setExecutor(SynchronousExecutor()).build()
        )
        OverflowFileRegistry.resetMigrationStateForTesting()
        OverflowFileRegistry.deleteAll(context)
        overflowFiles().forEach { it.delete() }
        scheduler = NativeTaskScheduler(context)
    }

    private suspend fun enqueue(name: String, policy: ExistingPolicy = ExistingPolicy.APPEND, input: String? = null) =
        scheduler.beginWith(TaskRequest(name, input)).withId("c", policy).enqueue()

    private fun names() = ran.toList().map { it.first }

    private fun awaitFinished() {
        val deadline = System.currentTimeMillis() + 20_000
        while (workManager.getWorkInfosForUniqueWork("c").get().any { !it.state.isFinished }) {
            check(System.currentTimeMillis() < deadline) { "Still running: ${names()}" }
            Thread.sleep(10)
        }
    }

    private fun overflowFiles() = listOf(context.noBackupFilesDir, context.cacheDir).flatMap { dir ->
        dir.listFiles { file -> file.name.startsWith("kmp_input_") }.orEmpty().toList()
    }

    private fun large(marker: String) = """{"$marker":"${"x".repeat(20_000)}"}"""

    @Test
    fun appendedStepsRunAfterThoseThatWaitOrRun() = runBlocking {
        enqueue("Gated-A")
        enqueue("B")
        enqueue("C")
        assertEquals(emptyList(), names())
        gate.complete(Unit)
        awaitFinished()
        assertEquals(listOf("Gated-A", "B", "C"), names())
    }

    @Test
    fun afterAChainThatSucceeded_theNewStepsRun() = runBlocking {
        enqueue("A")
        awaitFinished()
        enqueue("B")
        awaitFinished()
        assertEquals(listOf("A", "B"), names())
    }

    @Test
    fun aChainThatFails_takesTheWaitingStepsWithIt_andTheNextAppendStartsAnew() = runBlocking {
        enqueue("Gated-Fail")
        enqueue("Lost")
        gate.complete(Unit)
        awaitFinished()
        enqueue("B")
        awaitFinished()
        assertEquals(listOf("Gated-Fail", "B"), names())
    }

    @Test
    fun afterACancel_onlyTheNewStepsRun() = runBlocking {
        enqueue("Gated-A")
        scheduler.cancel("c")
        awaitFinished()
        enqueue("B")
        awaitFinished()
        assertEquals(listOf("B"), names())
    }

    @Test
    fun stepsAppendedToAOneTimeTask_runAfterIt() = runBlocking {
        scheduler.enqueue("c", TaskTrigger.OneTime(), "Gated-Task")
        enqueue("B")
        gate.complete(Unit)
        awaitFinished()
        assertEquals(listOf("Gated-Task", "B"), names())
    }

    @Test
    fun aPeriodicTaskTakesNoSteps() = runBlocking {
        scheduler.enqueue("c", TaskTrigger.Periodic(intervalMs = 900_000, runImmediately = false), "P")
        assertFailsWith<IllegalStateException> { enqueue("B") }
        assertEquals(1, workManager.getWorkInfosForUniqueWork("c").get().size)
    }

    @Test
    fun enqueueOfATask_refusesAppend() = runBlocking {
        val result = scheduler.enqueue("c", TaskTrigger.OneTime(), "A", policy = ExistingPolicy.APPEND)
        assertEquals(ScheduleResult.REJECTED_OS_POLICY, result)
        assertEquals(0, workManager.getWorkInfosForUniqueWork("c").get().size)
    }

    @Test
    fun largeInputsOfWaitingStepsSurviveAnAppend() = runBlocking {
        enqueue("Gated-A", input = large("a"))
        enqueue("B", input = large("b"))
        assertEquals(2, overflowFiles().size)
        gate.complete(Unit)
        awaitFinished()
        assertEquals(listOf(large("a"), large("b")), ran.toList().map { it.second })
    }

    @Test
    fun replaceLeavesOnlyTheFilesOfTheNewChain() = runBlocking {
        enqueue("Gated-A", input = large("a"))
        enqueue("B", input = large("b"))
        enqueue("Gated-New", ExistingPolicy.REPLACE, input = large("new"))
        assertEquals(listOf(large("new")), overflowFiles().map(File::readText))
    }

    @Test
    fun cancelDeletesTheFilesOfAllAppendedSteps() = runBlocking {
        enqueue("Gated-A", input = large("a"))
        enqueue("B", input = large("b"))
        scheduler.cancel("c")
        assertEquals(emptyList(), overflowFiles())
    }
}
