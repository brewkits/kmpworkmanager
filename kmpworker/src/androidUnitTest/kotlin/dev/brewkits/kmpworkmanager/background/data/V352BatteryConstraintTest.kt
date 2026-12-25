package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** `ALLOW_LOW_BATTERY` cancels `REQUIRE_BATTERY_NOT_LOW` out, as on iOS and as documented. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V352BatteryConstraintTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun allowLowBattery_wins_whateverTheOrder() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val scheduler = NativeTaskScheduler(context)
        val require = SystemConstraint.REQUIRE_BATTERY_NOT_LOW
        val allow = SystemConstraint.ALLOW_LOW_BATTERY
        val cases = mapOf(
            emptyList<SystemConstraint>() to false,
            listOf(require) to true,
            listOf(allow) to false,
            listOf(require, allow) to false,
            listOf(allow, require) to false
        )
        for ((given, expected) in cases) {
            scheduler.enqueue("task", TaskTrigger.OneTime(), "Worker", Constraints(systemConstraints = given.toSet()))
            val info = WorkManager.getInstance(context).getWorkInfosForUniqueWork("task").get().single()
            assertEquals(expected, info.constraints.requiresBatteryNotLow(), "$given")
        }
    }
}
