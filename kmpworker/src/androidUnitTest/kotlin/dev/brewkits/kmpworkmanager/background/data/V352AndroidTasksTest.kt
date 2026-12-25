package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerDiagnostics
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.domain.kind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a task on Android does when the worker fails, is interrupted, or is an exact alarm. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V352AndroidTasksTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val alarmManager get() = shadowOf(context.getSystemService(AlarmManager::class.java))
    private val alarms get() = alarmManager.scheduledAlarms
    private lateinit var scheduler: NativeTaskScheduler

    private val inputs = mutableListOf<String?>()
    private var closed = 0

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        OverflowFileRegistry.resetMigrationStateForTesting()
        scheduler = NativeTaskScheduler(context)
    }

    @After
    fun tearDown() {
        if (KmpWorkManager.isInitialized()) KmpWorkManager.shutdown()
    }

    private fun factory(work: suspend () -> WorkerResult) = object : AndroidWorkerFactory {
        override fun createWorker(workerClassName: String): AndroidWorker {
            require(workerClassName != "Unknown") { "Unregistered worker" }
            return object : AndroidWorker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                    inputs += input
                    return work()
                }

                override fun close() {
                    closed++
                    error("must not change the result")
                }
            }
        }
    }

    private inline fun <reified T : CoroutineWorker> worker(
        data: Data,
        attempt: Int = 0,
        id: UUID = UUID.randomUUID(),
        tags: List<String> = emptyList(),
        noinline work: suspend () -> WorkerResult
    ): T = TestListenableWorkerBuilder<T>(context).setInputData(data).setRunAttemptCount(attempt).setId(id).setTags(tags)
        .setForegroundUpdater { _, _, _ -> error("not allowed to start a foreground service") }
        .setWorkerFactory(KmpWorkerFactory(factory(work))).build()

    private fun run(
        vararg data: Pair<String, Any?>,
        attempt: Int = 0,
        id: UUID = UUID.randomUUID(),
        work: suspend () -> WorkerResult = { WorkerResult.Success() }
    ): Result = runBlocking {
        worker<KmpWorker>(workDataOf("workerClassName" to "W", *data), attempt, id, work = work).doWork()
    }

    private fun inAnHour() = System.currentTimeMillis() + 3_600_000

    // ---- Workers

    @Test
    fun maxRetries_holdsForExceptionsToo() {
        val cap = NativeTaskScheduler.KEY_MAX_RETRIES to 2
        for (attempt in 0..4) {
            val expected = if (attempt < 2) Result.retry() else Result.failure()
            assertEquals(expected, run(cap, attempt = attempt) { error("x") }, "$attempt")
            assertEquals(expected, run(cap, attempt = attempt) { WorkerResult.Failure("x", true) }, "$attempt")
        }
        assertEquals(Result.retry(), run(attempt = 50) { error("x") }, "without a limit as before")
    }

    /** WorkManager takes a CancellationException from the worker for a permanent failure. */
    @Test
    fun theWorkersOwnTimeout_isTriedAgain() {
        assertEquals(Result.retry(), run { withTimeout(1) { awaitCancellation() } })
        assertEquals(Result.retry(), run { throw OutOfMemoryError() })
        assertEquals(Result.failure(), run { TODO() })
    }

    @Test
    fun aWorkerThatTheFactoryRejects_isNotTriedForever() {
        assertEquals(Result.failure(), run("workerClassName" to "Unknown"))
    }

    @Test
    fun lostInput_isAFailure_notNull() {
        assertEquals(Result.failure(), run(NativeTaskScheduler.KEY_INPUT_JSON_FILE to "/gone.json"))
        assertTrue(inputs.isEmpty())
    }

    @Test
    fun theWorkerIsClosed_whateverHappens() {
        assertEquals(Result.success(), run())
        run { error("x") }
        assertEquals(2, closed)
    }

    @Test
    fun interruptionsAndLowBattery_costNoRetry() = runBlocking {
        val id = UUID.randomUUID()
        val data = workDataOf("workerClassName" to "W", NativeTaskScheduler.KEY_MAX_RETRIES to 1)
        repeat(5) { attempt ->
            val started = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.Default) {
                worker<KmpWorker>(data, attempt, id) { started.complete(Unit); awaitCancellation() }.doWork()
            }
            started.await()
            job.cancelAndJoin()
        }
        suspend fun fail(attempt: Int) = worker<KmpWorker>(data, attempt, id) { error("x") }.doWork()
        assertEquals(Result.retry(), fail(attempt = 5))
        assertEquals(Result.failure(), fail(attempt = 6))
        assertEquals(0, FreeAttempts.count(context, id), "forgotten once the work is over")

        // WorkManager counts each period from zero, so what one period had does not go to the next.
        FreeAttempts.add(context, id)
        worker<KmpWorker>(data, 0, id, listOf("type-periodic")) { WorkerResult.Success() }.doWork()
        assertEquals(0, FreeAttempts.count(context, id))
    }

    @Test
    fun aHeavyPeriodicTask_runsWithoutAForegroundService_ifItMustNotStartOne() = runBlocking {
        val data = workDataOf("workerClassName" to "W")
        suspend fun run(vararg tags: String) =
            worker<KmpHeavyWorker>(data, tags = tags.toList()) { WorkerResult.Success() }.doWork()
        assertEquals(Result.success(), run("type-periodic"))
        assertEquals(Result.retry(), run("type-one-time"))

        scheduler.enqueue("p", TaskTrigger.Periodic(3_600_000), "W", Constraints(isHeavyTask = true))
        val tags = WorkManager.getInstance(context).getWorkInfosForUniqueWork("p").get().single().tags
        assertTrue(KmpHeavyWorker::class.java.name in tags, "WorkManager adds the class as a tag")
    }

    @Test
    fun workersPromotedAtTheSameTime_haveTheirOwnNotification() = runBlocking {
        val ids = List(2) {
            val worker = worker<KmpWorker>(workDataOf("workerClassName" to "W")) { WorkerResult.Success() }
            worker.getForegroundInfo().notificationId
        }
        assertNotEquals(ids[0], ids[1])
    }

    // ---- Large input

    @Test
    fun largeInput_isNotInTheCache_whichTheSystemMayEmpty() = runBlocking {
        val large = "\"" + "x".repeat(20_000) + "\""
        scheduler.enqueue("t", TaskTrigger.OneTime(3_600_000), "W", inputJson = large)
        context.cacheDir.deleteRecursively()
        val file = context.noBackupFilesDir.listFiles().orEmpty().single { it.name.startsWith("kmp_input_") }
        assertEquals(large, file.readText())
        assertEquals(Result.success(), run(NativeTaskScheduler.KEY_INPUT_JSON_FILE to file.path))
        assertEquals(listOf<String?>(large), inputs)
    }

    @Test
    fun largeInputFromAnEarlierVersion_keepsItsOwner() {
        val file = File(context.cacheDir, "kmp_input_old.json").apply { writeText("{}") }
        File(context.cacheDir, "overflow_registry").apply { mkdirs() }.resolve("task.path").writeText(file.path)
        assertEquals(file.path, OverflowFileRegistry.consumeAndDelete(context, "task"))
        assertFalse(file.exists())
    }

    // ---- Scheduling

    @Test
    fun updateTurnsAOneTimeTaskIntoAPeriodicOne() = runBlocking {
        scheduler.enqueue("t", TaskTrigger.OneTime(3_600_000), "W")
        val periodic = TaskTrigger.Periodic(3_600_000, initialDelayMs = 3_600_000)
        assertEquals(ScheduleResult.ACCEPTED, scheduler.enqueue("t", periodic, "W", policy = ExistingPolicy.UPDATE))
        val waiting = WorkManager.getInstance(context).getWorkInfosForUniqueWork("t").get().filterNot { it.state.isFinished }
        assertTrue("type-periodic" in waiting.single().tags)
    }

    @Test
    fun aFailedChain_isReportedAsFailed() = runBlocking {
        KmpWorkManager.initialize(context, factory { WorkerResult.Success() })
        val step = TaskRequest("W")
        scheduler.beginWith(step).then(TaskRequest("Unknown")).then(step).withId("chain").enqueue()
        withTimeout(10_000) { while (scheduler.observeTaskState("chain").first() !is TaskState.Failed) delay(20) }
        assertEquals(TaskState.Kind.FAILED, scheduler.queryTasks().single { it.id == "chain" }.state.kind)
    }

    // ---- Exact alarms

    @Test
    fun cancelling_takesAlarmsBackToo() = runBlocking {
        val cancellations = mapOf<String, () -> Unit>(
            "all" to { scheduler.cancelAll() },
            "tag" to { scheduler.cancelByTag("a") },
            "class" to { scheduler.cancelByWorkerClass("W") }
        )
        for ((name, cancel) in cancellations) {
            scheduler.enqueue("alarm", TaskTrigger.Exact(inAnHour()), "W", tags = setOf("a"))
            assertEquals(1, alarms.size)
            cancel()
            assertEquals(0 to 0, alarms.size to AlarmStore.all(context).size, name)
        }
    }

    @Test
    fun anAlarmCanBeQueriedAndObserved() = runBlocking {
        scheduler.enqueue("alarm", TaskTrigger.Exact(inAnHour()), "W", tags = setOf("a"))
        assertEquals(TaskState.Enqueued, scheduler.observeTaskState("alarm").first())
        assertEquals(listOf("alarm"), scheduler.queryTasks(tags = setOf("a")).map { it.id })
        assertTrue(scheduler.queryTasks(tags = setOf("b")).isEmpty())
        assertEquals(1, AndroidWorkerDiagnostics(context).getSchedulerStatus().totalPendingTasks)
        scheduler.cancel("alarm")
        assertEquals(TaskState.Unknown, scheduler.observeTaskState("alarm").first())
    }

    @Test
    fun oneIdIsOneTask_whetherAlarmOrWork() = runBlocking {
        suspend fun waitingWork() = WorkManager.getInstance(context).getWorkInfosForUniqueWork("t").get()
            .count { it.state == WorkInfo.State.ENQUEUED }

        val delayed = TaskTrigger.OneTime(3_600_000)
        scheduler.enqueue("t", delayed, "W")
        scheduler.enqueue("t", TaskTrigger.Exact(inAnHour()), "W", policy = ExistingPolicy.KEEP)
        assertEquals(1 to 0, waitingWork() to alarms.size)
        scheduler.enqueue("t", TaskTrigger.Exact(inAnHour()), "W")
        assertEquals(0 to 1, waitingWork() to alarms.size)
        scheduler.enqueue("t", delayed, "W", policy = ExistingPolicy.KEEP)
        assertEquals(0 to 1, waitingWork() to alarms.size)
        scheduler.enqueue("t", delayed, "W")
        assertEquals(1 to 0, waitingWork() to alarms.size)
    }

    /** What AlarmManager does at a reboot and a force stop. [alarms] is a copy. */
    private fun forgetAlarms() {
        while (alarmManager.nextScheduledAlarm != null) Unit
        assertEquals(0, alarms.size)
    }

    /** What AlarmManager does when the time has come. */
    private fun fire(): List<Pair<String, String?>> {
        val received = mutableListOf<Pair<String, String?>>()
        val receiver = object : AlarmReceiver() {
            override fun handleAlarm(
                context: Context, taskId: String, workerClassName: String, inputJson: String?,
                pendingResult: PendingResult, overflowFilePath: String?
            ) {
                received += taskId to inputJson
            }
        }
        // Through a broadcast, which has a PendingResult.
        context.registerReceiver(receiver, IntentFilter("alarm"), Context.RECEIVER_NOT_EXPORTED)
        alarms.forEach { context.sendBroadcast(Intent("alarm").putExtras(shadowOf(it.operation).savedIntent)) }
        shadowOf(Looper.getMainLooper()).idle()
        context.unregisterReceiver(receiver)
        return received
    }

    @Test
    fun alarmsComeBackAfterAReboot_withTheirInput() = runBlocking {
        val large = "x".repeat(20_000)
        scheduler.enqueue("small", TaskTrigger.Exact(inAnHour()), "W", inputJson = "{}")
        scheduler.enqueue("large", TaskTrigger.Exact(inAnHour()), "W", inputJson = large)
        val receiver = ComponentName(context, DefaultAlarmBootReceiver::class.java)
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED, context.packageManager.getComponentEnabledSetting(receiver)
        )
        for (action in listOf(
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        )) {
            forgetAlarms()
            DefaultAlarmBootReceiver().onReceive(context, Intent(action))
            assertEquals(setOf("small" to "{}", "large" to large), fire().toSet(), action)
            val target = shadowOf(alarms.first().operation).savedIntent.component!!.className
            assertEquals(DefaultAlarmReceiver::class.java.name, target)
        }
    }

    @Test
    fun theManifestDeclaresTheRestoringReceiver() {
        val flags = PackageManager.GET_RECEIVERS or PackageManager.MATCH_DISABLED_COMPONENTS
        val receiver = context.packageManager.getPackageInfo(context.packageName, flags).receivers
            .orEmpty().single { it.name == DefaultAlarmBootReceiver::class.java.name }
        assertFalse(receiver.exported)
        assertFalse(receiver.enabled, "starts the app at every boot, so only apps with alarms get it")
    }

    @Test
    fun anAlarmThatSchedulesItselfAgain_staysStored() {
        AlarmStore.save(context, AlarmStore.AlarmMetadata("daily", System.currentTimeMillis() - 1, "W", null))
        val done = CompletableDeferred<Unit>()
        val receiver = object : BaseAlarmReceiver() {
            override suspend fun doAlarmWork(c: Context, taskId: String, workerClassName: String, inputJson: String?) {
                scheduler.enqueue(taskId, TaskTrigger.Exact(inAnHour()), workerClassName)
            }
        }
        receiver.runHandleAlarmScope(context, "daily", "W", null, null) { done.complete(Unit) }
        runBlocking { withTimeout(5_000) { done.await() } }
        assertNotNull(AlarmStore.find(context, "daily"))
        AlarmStore.save(context, AlarmStore.AlarmMetadata("once", System.currentTimeMillis() - 1, "W", null))
        AlarmStore.removeFired(context, "once")
        assertNull(AlarmStore.find(context, "once"))
    }
}
