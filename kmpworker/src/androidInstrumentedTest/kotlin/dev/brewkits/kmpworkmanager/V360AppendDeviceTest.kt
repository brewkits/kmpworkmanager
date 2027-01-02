package dev.brewkits.kmpworkmanager

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkManager
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.UUID
import kotlin.test.assertEquals

/** ExistingPolicy.APPEND on the WorkManager of a device, not the test double of Robolectric. */
@RunWith(AndroidJUnit4::class)
class V360AppendDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val workManager get() = WorkManager.getInstance(context)
    private val id = "append-" + UUID.randomUUID()
    private lateinit var scheduler: NativeTaskScheduler

    /** Worker name and length of its input, in the order in which the workers ran. */
    private val ran = Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
    private val gate = CompletableDeferred<Unit>()

    // "Gated" waits for the test, "Fail" fails for good.
    private val factory = object : AndroidWorkerFactory {
        override fun createWorker(workerClassName: String) = object : AndroidWorker {
            override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                if (workerClassName.startsWith("Gated")) gate.await()
                ran += workerClassName to (input?.length ?: 0)
                return if (workerClassName.endsWith("Fail")) WorkerResult.Failure("no") else WorkerResult.Success()
            }
        }
    }

    @Before
    fun setUp() {
        KmpWorkManager.shutdown()
        KmpWorkManager.initialize(context, factory)
        scheduler = NativeTaskScheduler(context)
    }

    @After
    fun tearDown() {
        gate.complete(Unit)
        workManager.cancelUniqueWork(id).result.get()
        KmpWorkManager.shutdown()
    }

    private suspend fun append(name: String, input: String? = null) =
        scheduler.beginWith(TaskRequest(name, input)).withId(id, ExistingPolicy.APPEND).enqueue()

    private fun names() = ran.toList().map { it.first }

    private fun awaitFinished() {
        val deadline = System.currentTimeMillis() + 60_000
        while (workManager.getWorkInfosForUniqueWork(id).get().any { !it.state.isFinished }) {
            check(System.currentTimeMillis() < deadline) { "Still running: ${names()}" }
            Thread.sleep(50)
        }
    }

    @Test
    fun stepsAppendedWhileAStepRuns_runAfterItInOrder() = runBlocking {
        append("GatedA")
        append("B")
        append("C")
        gate.complete(Unit)
        awaitFinished()

        assertEquals(listOf("GatedA", "B", "C"), names())
    }

    @Test
    fun afterAFailedChain_theNextAppendStartsAnew() = runBlocking {
        append("GatedFail")
        append("Lost")
        gate.complete(Unit)
        awaitFinished()

        append("Next")
        awaitFinished()

        assertEquals(listOf("GatedFail", "Next"), names())
    }

    @Test
    fun largeInputsArriveWhole() = runBlocking {
        append("GatedA", "a".repeat(20_000))
        append("B", "b".repeat(30_000))
        gate.complete(Unit)
        awaitFinished()

        assertEquals(listOf("GatedA" to 20_000, "B" to 30_000), ran.toList())
    }
}
