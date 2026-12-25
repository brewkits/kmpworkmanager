package dev.brewkits.kmpworkmanager.background.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags

/**
 * Restores exact alarms after a reboot, after an update of the app, and when the user grants the permission
 * for exact alarms again. AlarmManager forgets them at a reboot and when the permission is taken away.
 *
 * **You do not need this class for new alarms.** Since 3.5.2 the library declares a receiver of its own, which
 * is enabled when the app schedules its first exact alarm. A subclass in your app does no harm. It is still of
 * use for alarms that an earlier version scheduled for a receiver of your own.
 *
 * Alarms that came due while the device was off are not made up for.
 *
 * **Note on `LOCKED_BOOT_COMPLETED` — read this before relying on it:**
 * On API 24+, `BOOT_COMPLETED` is not delivered until the user unlocks the device, and
 * `LOCKED_BOOT_COMPLETED` fires earlier. Registering it is harmless (pre-API 24 devices
 * ignore it), but **as this library stands it does not buy you a pre-unlock restore**, and
 * the snippet above is deliberately not `directBootAware`. Two things would have to change
 * together, and neither is a manifest edit the host app can make alone:
 *
 *  1. The receiver would need `android:directBootAware="true"`. Without it the system does
 *     not start the component before first unlock, so `LOCKED_BOOT_COMPLETED` never arrives
 *     no matter what the intent-filter says.
 *  2. [AlarmStore] would have to move to device-protected storage. It reads and writes
 *     through `context.getSharedPreferences(...)` on the credential-encrypted context, which
 *     is simply not readable before first unlock — so a direct-boot-aware receiver would wake
 *     up and find no alarms to restore.
 *
 * What you actually get today: alarms are restored at `BOOT_COMPLETED`, i.e. after the first
 * unlock. For the overwhelming majority of apps that is the right trade — moving alarm
 * metadata to device-protected storage means it is no longer protected by the user's
 * credential, which is a real decision, not a checkbox. If you need pre-unlock restore, file
 * an issue describing the use case.
 */
abstract class AlarmBootReceiver : BroadcastReceiver() {

    /**
     * The [AlarmReceiver] subclass for alarms that a version before 3.5.2 scheduled. Later alarms know the
     * receiver they were scheduled with. With `null` the earlier ones are not restored.
     */
    abstract fun getAlarmReceiverClass(): Class<out AlarmReceiver>?

    final override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in restoringActions) return
        Logger.i(LogTags.ALARM, "${intent.action}: checking for alarms to restore")
        NativeTaskScheduler.cleanupZombieInputFiles(context)
        ExactAlarms.restore(context, AlarmStore.getFutureAlarms(context), getAlarmReceiverClass())
    }

    private companion object {
        /** AlarmManager forgets all alarms at a reboot and when the permission is taken away. */
        val restoringActions = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
        )
    }
}
