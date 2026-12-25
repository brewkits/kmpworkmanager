package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.persistence.AndroidEventStore
import dev.brewkits.kmpworkmanager.persistence.EventStoreConfig
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V352EventStoresAndroidTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        KmpWorkManagerRuntime.telemetryHook = null
        if (KmpWorkManager.isInitialized()) KmpWorkManager.shutdown()
    }

    @Test
    fun aLineTornByAnAppKill_doesNotTakeTheNextOneWithIt() = runBlocking {
        val store = AndroidEventStore(context, EventStoreConfig(autoCleanup = false))
        store.saveEvent(TaskCompletionEvent("First", true, "ok"))
        File(context.filesDir, "dev.brewkits.kmpworkmanager/events/events.jsonl").appendText("{\"id\":\"to")
        store.saveEvent(TaskCompletionEvent("Second", true, "ok"))
        store.saveEvent(TaskCompletionEvent("Third", true, "ok"))
        assertEquals(listOf("First", "Second", "Third"), store.getUnconsumedEvents().map { it.event.taskName })
    }

    @Test
    fun taskStarted_isForWorkersThatRun_exactAlarmsIncluded() = runBlocking {
        val started = mutableListOf<String>()
        val factory = object : AndroidWorkerFactory {
            override fun createWorker(workerClassName: String) = object : AndroidWorker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment) = WorkerResult.Success()
            }
        }
        KmpWorkManager.initialize(context, factory)
        KmpWorkManagerRuntime.telemetryHook = object : TelemetryHook {
            override fun onTaskStarted(event: TelemetryHook.TaskStartedEvent) {
                started += event.taskName
            }
        }
        suspend fun run(name: String, deadlineMs: Long) = TestListenableWorkerBuilder<KmpWorker>(context)
            .setInputData(workDataOf("workerClassName" to name, NativeTaskScheduler.KEY_DEADLINE_MS to deadlineMs))
            .setWorkerFactory(KmpWorkerFactory(factory)).build().doWork()

        run("TooLate", deadlineMs = 1)
        run("InTime", deadlineMs = Long.MAX_VALUE)
        DefaultAlarmReceiver().doAlarmWork(context, "id", "Alarm", null)
        assertEquals(listOf("InTime", "Alarm"), started)
    }
}
