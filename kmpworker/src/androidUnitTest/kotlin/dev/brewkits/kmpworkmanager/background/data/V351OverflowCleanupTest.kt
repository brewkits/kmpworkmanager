package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Clean-up used to delete every overflow file older than 24 hours, so work that waited longer ran
 * without its input. Matrix, for an old file: waiting work (task, chain step, alarm, alarm restored
 * after boot) keeps it; cancelled work, a due alarm and no owner do not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V351OverflowCleanupTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val large = "x".repeat(12_000)
    private lateinit var scheduler: NativeTaskScheduler

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        clear()
        scheduler = NativeTaskScheduler(context)
    }

    @After
    fun clear() {
        context.noBackupFilesDir.deleteRecursively()
        context.noBackupFilesDir.mkdirs()
        AlarmStore.getFutureAlarms(context).forEach { AlarmStore.remove(context, it.id) }
    }

    private fun files() = context.noBackupFilesDir.listFiles { f: File -> f.name.startsWith("kmp_input_") }!!.toList()

    private fun cleanUpDaysLater(): Int {
        val old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(3)
        context.noBackupFilesDir.walk().filter { it.isFile }.forEach { it.setLastModified(old) }
        return OverflowFileRegistry.deleteOrphans(context)
    }

    private fun enqueueDelayed(id: String) = runBlocking {
        scheduler.enqueue(id, TaskTrigger.OneTime(TimeUnit.DAYS.toMillis(7)), "W", inputJson = large)
    }

    @Test
    fun waitingTask_keepsItsInput_andLosesItOnceCancelled() {
        enqueueDelayed("com.example/täsk #1")
        assertEquals(0, cleanUpDaysLater())
        assertEquals(large, files().single().readText())

        // cancelByWorkerClass leaves the file to clean-up.
        scheduler.cancelByWorkerClass("W")
        assertEquals(1, cleanUpDaysLater())
        assertTrue(files().isEmpty())
    }

    @Test
    fun everyWaitingChainStep_keepsItsInput() = runBlocking {
        val step = TaskRequest(
            "W", inputJson = large,
            constraints = dev.brewkits.kmpworkmanager.background.domain.Constraints(requiresNetwork = true)
        )
        scheduler.enqueueChain(scheduler.beginWith(listOf(step, step)).then(step), "chain")
        assertEquals(3, files().size, "precondition: every step spilled")
        assertEquals(0, cleanUpDaysLater())
    }

    @Test
    fun futureAlarm_keepsItsInput_andADueOneDoesNot() {
        val dayMs = TimeUnit.DAYS.toMillis(1)
        for ((id, atMs) in listOf("future" to dayMs, "past" to -3 * dayMs)) {
            val file = File(context.noBackupFilesDir, "kmp_input_$id.json").apply { writeText(large) }
            OverflowFileRegistry.register(context, id, file.absolutePath)
            AlarmStore.save(
                context, AlarmStore.AlarmMetadata(id, System.currentTimeMillis() + atMs, "W", large)
            )
        }
        assertEquals(1, cleanUpDaysLater())
        assertEquals("kmp_input_future.json", files().single().name)
        AlarmStore.remove(context, "past")
    }

    @Test
    fun alarmRestoredAfterReboot_keepsItsInput() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        AlarmStore.save(
            context,
            AlarmStore.AlarmMetadata("boot", System.currentTimeMillis() + TimeUnit.DAYS.toMillis(9), "W", large)
        )
        object : AlarmBootReceiver() {
            override fun getAlarmReceiverClass() = DefaultAlarmReceiver::class.java
        }.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        // Since 3.5.2 the input of an alarm is only in AlarmStore.
        assertEquals(0, cleanUpDaysLater())
        assertEquals(large, AlarmStore.find(context, "boot")?.inputJson)
    }

    @Test
    fun orphans_andTheirRegistryEntries_areRemoved() {
        File(context.noBackupFilesDir, "kmp_input_unowned.json").writeText(large)
        val finished = File(context.noBackupFilesDir, "kmp_input_finished.json").apply { writeText(large) }
        OverflowFileRegistry.register(context, "finished", finished.absolutePath)
        finished.delete()

        assertEquals(0, OverflowFileRegistry.deleteOrphans(context), "a new file may not be registered yet")
        assertEquals(1, cleanUpDaysLater())
        assertTrue(File(context.noBackupFilesDir, "overflow_registry").listFiles()!!.isEmpty())
    }

    @Test
    fun workManagerUnavailable_keepsOwnedFiles() {
        enqueueDelayed("task")
        @Suppress("RestrictedApi")
        WorkManagerImpl.setDelegate(null)
        assertEquals(0, cleanUpDaysLater())
        assertEquals(1, files().size)
    }
}
