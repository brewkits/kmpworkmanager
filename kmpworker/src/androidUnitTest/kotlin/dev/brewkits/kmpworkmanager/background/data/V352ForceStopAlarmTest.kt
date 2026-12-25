package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.delay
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
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** A force stop takes the alarms from AlarmManager. The app learns of it only when it is opened again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V352ForceStopAlarmTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val alarmManager get() = shadowOf(context.getSystemService(AlarmManager::class.java))
    private val alarms get() = alarmManager.scheduledAlarms
    private lateinit var scheduler: NativeTaskScheduler

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        scheduler = NativeTaskScheduler(context)
    }

    @After
    fun tearDown() {
        KmpWorkManager.shutdown()
        scheduler.cancelAll()
    }

    /** What AlarmManager does at a reboot and a force stop. [alarms] is a copy. */
    private fun forgetAlarms() {
        while (alarmManager.nextScheduledAlarm != null) Unit
        assertEquals(0, alarms.size)
    }

    private fun inAnHour() = System.currentTimeMillis() + 3_600_000

    @Test
    fun alarmsAreSetAgainWhenTheAppStarts() = runBlocking<Unit> {
        val due = inAnHour()
        scheduler.enqueue("a", TaskTrigger.Exact(due), "W")
        // The process may have been started for this one, and its input is read from the store.
        AlarmStore.save(context, AlarmStore.AlarmMetadata("due", System.currentTimeMillis() - 1, "W", "input"))
        forgetAlarms()

        KmpWorkManager.initialize(context, object : AndroidWorkerFactory {
            override fun createWorker(workerClassName: String): AndroidWorker? = null
        })

        withTimeout(5_000) { while (alarms.isEmpty()) delay(10) }
        assertEquals(listOf(due), alarms.map { it.triggerAtTime })
        assertNotNull(AlarmStore.find(context, "due"))
    }

    @Test
    fun alarmsChangedMeanwhile_areNotSetAgain() = runBlocking {
        for (id in listOf("cancelled", "moved")) scheduler.enqueue(id, TaskTrigger.Exact(inAnHour()), "W")
        val listed = AlarmStore.all(context)
        val later = inAnHour() + 60_000
        scheduler.cancel("cancelled")
        scheduler.enqueue("moved", TaskTrigger.Exact(later), "W")

        ExactAlarms.restore(context, listed, fallback = null)

        assertEquals(listOf(later), alarms.map { it.triggerAtTime })
    }
}
