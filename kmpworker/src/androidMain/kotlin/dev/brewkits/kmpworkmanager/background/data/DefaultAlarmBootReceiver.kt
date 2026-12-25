package dev.brewkits.kmpworkmanager.background.data

/** Declared in the manifest of the library. Each alarm is restored for the receiver it was scheduled with. */
internal class DefaultAlarmBootReceiver : AlarmBootReceiver() {
    override fun getAlarmReceiverClass(): Class<out AlarmReceiver>? = null
}
