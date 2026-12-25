package dev.brewkits.kmpworkmanager.background.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger

/** Hands the alarms from [AlarmStore] to AlarmManager, which forgets them at a reboot and a force stop. */
internal object ExactAlarms {

    /**
     * Held while [AlarmStore] and AlarmManager are brought in line. Otherwise [restore] could set an alarm
     * again that was cancelled or moved after it had read the list.
     */
    val lock = Any()

    private fun alarmManager(context: Context) = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun canSchedule(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager(context).canScheduleExactAlarms()

    /** The [alarm] must be in [AlarmStore] already: it can go off at once. Throws what AlarmManager throws. */
    fun arm(context: Context, alarm: AlarmStore.AlarmMetadata, receiverClass: Class<out AlarmReceiver>) {
        val intent = Intent(context, receiverClass)
            .putExtra(AlarmReceiver.EXTRA_TASK_ID, alarm.id)
            .putExtra(AlarmReceiver.EXTRA_WORKER_CLASS, alarm.workerClassName)
        when {
            alarm.inputJson == null -> Unit
            // A large extra makes the Binder transaction fail. The receiver reads it from the store.
            alarm.inputJson.encodeToByteArray().size > NativeTaskScheduler.OVERFLOW_THRESHOLD_BYTES ->
                intent.putExtra(AlarmReceiver.EXTRA_INPUT_IN_STORE, true)
            else -> intent.putExtra(AlarmReceiver.EXTRA_INPUT_JSON, alarm.inputJson)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, PendingIntentCodes.forTaskId(alarm.id), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager(context).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, alarm.atEpochMillis, pendingIntent)
    }

    /**
     * Sets those of the [alarms] that are still to come again. Does no harm to those that are set.
     *
     * @param fallback for alarms stored by a version before 3.5.2, which did not store the receiver.
     */
    @Suppress("TooGenericExceptionCaught") // What is thrown depends on the device. The other alarms go on.
    fun restore(
        context: Context,
        alarms: List<AlarmStore.AlarmMetadata>,
        fallback: Class<out AlarmReceiver>?
    ) {
        if (alarms.isEmpty()) return
        if (!canSchedule(context)) {
            Logger.w(LogTags.ALARM, "SCHEDULE_EXACT_ALARM is not granted. Alarms are restored once it is.")
            return
        }
        for (alarm in alarms) {
            try {
                val receiverClass = alarm.receiverClassName
                    ?.let { Class.forName(it).asSubclass(AlarmReceiver::class.java) }
                    ?: fallback
                    ?: continue
                if (armIfStillWanted(context, alarm, receiverClass)) {
                    enableRestoring(context)
                    Logger.i(LogTags.ALARM, "Restored alarm '${alarm.id}', due at ${alarm.atEpochMillis}")
                }
            } catch (e: Exception) {
                Logger.e(LogTags.ALARM, "Failed to restore alarm '${alarm.id}'", e)
            }
        }
    }

    private fun armIfStillWanted(
        context: Context,
        alarm: AlarmStore.AlarmMetadata,
        receiverClass: Class<out AlarmReceiver>
    ): Boolean = synchronized(lock) {
        val isWanted = alarm.atEpochMillis > System.currentTimeMillis() && AlarmStore.find(context, alarm.id) == alarm
        if (isWanted) arm(context, alarm, receiverClass)
        isWanted
    }

    /** The receiver starts the app at every boot, so it is off until the app uses exact alarms. */
    @Suppress("TooGenericExceptionCaught") // An app may have removed the receiver from its manifest.
    fun enableRestoring(context: Context) {
        val receiver = ComponentName(context, DefaultAlarmBootReceiver::class.java)
        try {
            val isEnabled = context.packageManager.getComponentEnabledSetting(receiver) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            if (isEnabled) return
            // Android writes the setting to disk only seconds later, and a crash of the device would undo it.
            val writeNow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) PackageManager.SYNCHRONOUS else 0
            context.packageManager.setComponentEnabledSetting(
                receiver, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP or writeNow
            )
        } catch (e: Exception) {
            Logger.w(LogTags.ALARM, "Alarms will not be restored after a reboot: ${e.message}")
        }
    }
}
