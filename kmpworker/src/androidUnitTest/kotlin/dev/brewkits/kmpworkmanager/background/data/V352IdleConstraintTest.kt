package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** WorkManager refuses a request that has both a backoff policy and the device-idle constraint. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V352IdleConstraintTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val whenIdle = Constraints(systemConstraints = setOf(SystemConstraint.DEVICE_IDLE))
    private lateinit var scheduler: NativeTaskScheduler

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        scheduler = NativeTaskScheduler(context)
    }

    private fun assertWaitsForIdle(id: String) {
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(id).get()
        assertTrue(infos.isNotEmpty() && infos.any { it.constraints.requiresDeviceIdle() }, "$id: $infos")
    }

    @Test
    fun everyKindOfTask_canWaitForAnIdleDevice() = runBlocking {
        val now = System.currentTimeMillis()
        val triggers = mapOf(
            "once" to TaskTrigger.OneTime(),
            "window" to TaskTrigger.Windowed(now, now + 3_600_000),
            "periodic" to TaskTrigger.Periodic(TaskTrigger.Periodic.MIN_INTERVAL_MS)
        )
        for ((id, trigger) in triggers) {
            assertEquals(ScheduleResult.ACCEPTED, scheduler.enqueue(id, trigger, "Worker", whenIdle), id)
            assertWaitsForIdle(id)
        }
    }

    @Test
    fun aChainStep_canWaitForAnIdleDevice() = runBlocking {
        scheduler.beginWith(TaskRequest("First")).then(TaskRequest("Second", constraints = whenIdle)).enqueue("chain")
        assertWaitsForIdle("chain")
    }
}
