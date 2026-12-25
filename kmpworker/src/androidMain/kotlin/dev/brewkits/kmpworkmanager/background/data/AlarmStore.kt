package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import android.content.SharedPreferences
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists exact alarm metadata to SharedPreferences so alarms can be rescheduled
 * after a device reboot.
 *
 * **Why this is needed:**
 * AlarmManager alarms do NOT survive device reboots. Without persistence, exact alarms
 * scheduled via [NativeTaskScheduler] are silently lost when the device restarts, with
 * no error to the user or developer.
 *
 * **Storage format:**
 * Each alarm is stored as a JSON entry in a dedicated SharedPreferences file:
 * ```
 * kmp_alarm_{id} = {"id":"...", "atMs":1234567890, "worker":"com.example.MyWorker", "json":"..."}
 * ```
 * The `json` field holds the original full input JSON (not an overflow file path), so the
 * content survives reboots.
 *
 * **Callers:**
 * - [NativeTaskScheduler.scheduleExactAlarm] — saves metadata after successful scheduling
 * - [NativeTaskScheduler.cancel] — removes metadata when an alarm is cancelled
 * - [AlarmBootReceiver] — reads all metadata on BOOT_COMPLETED to reschedule future alarms
 */
internal object AlarmStore {

    private const val PREFS_NAME = "dev.brewkits.kmpworkmanager.alarms"
    private const val KEY_PREFIX = "kmp_alarm_"

    data class AlarmMetadata(
        val id: String,
        val atEpochMillis: Long,
        val workerClassName: String,
        val inputJson: String?,
        val tags: Set<String> = emptySet(),
        /** The receiver that the alarm goes to. `null` if an earlier version stored the alarm. */
        val receiverClassName: String? = null
    )

    private fun parse(value: Any?): AlarmMetadata? = runCatching {
        val json = JSONObject(value as String)
        AlarmMetadata(
            id = json.getString("id"),
            atEpochMillis = json.getLong("atMs"),
            workerClassName = json.getString("worker"),
            inputJson = if (json.has("json")) json.getString("json") else null,
            tags = json.optJSONArray("tags")
                ?.let { array -> List(array.length()) { array.getString(it) }.toSet() }
                .orEmpty(),
            receiverClassName = if (json.has("receiver")) json.getString("receiver") else null
        )
    }.getOrNull()

    /** All alarms, also those that are over but did not finish. */
    fun all(context: Context): List<AlarmMetadata> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all
            .filterKeys { it.startsWith(KEY_PREFIX) }.values.mapNotNull(::parse)

    fun find(context: Context, id: String): AlarmMetadata? =
        parse(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_PREFIX + id, null))

    /** The alarm of [id], now and after each change. */
    fun observe(context: Context, id: String): Flow<AlarmMetadata?> = callbackFlow {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_PREFIX + id) trySend(find(context, id))
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(find(context, id))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    fun save(context: Context, metadata: AlarmMetadata) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val json = JSONObject().apply {
                put("id", metadata.id)
                put("atMs", metadata.atEpochMillis)
                put("worker", metadata.workerClassName)
                if (metadata.inputJson != null) put("json", metadata.inputJson)
                if (metadata.tags.isNotEmpty()) put("tags", JSONArray(metadata.tags))
                if (metadata.receiverClassName != null) put("receiver", metadata.receiverClassName)
            }
            prefs.edit().putString(KEY_PREFIX + metadata.id, json.toString()).apply()
            Logger.d(LogTags.ALARM, "Saved alarm metadata for '${metadata.id}' (fire at ${metadata.atEpochMillis}ms)")
        } catch (e: Exception) {
            Logger.e(LogTags.ALARM, "Failed to persist alarm metadata for '${metadata.id}'", e)
        }
    }

    /** After an alarm has done its work. If the worker scheduled the same id again, that alarm stays. */
    fun removeFired(context: Context, id: String) {
        val alarm = find(context, id)
        if (alarm == null || alarm.atEpochMillis <= System.currentTimeMillis()) remove(context, id)
    }

    fun remove(context: Context, id: String) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().remove(KEY_PREFIX + id).apply()
            Logger.d(LogTags.ALARM, "Removed alarm metadata for '$id'")
        } catch (e: Exception) {
            Logger.e(LogTags.ALARM, "Failed to remove alarm metadata for '$id'", e)
        }
    }

    /**
     * Removes stale alarm metadata (SharedPreferences) **and** orphaned overflow files
     * (`kmp_input_*.json` in `cacheDir`) older than [maxAgeMs] milliseconds.
     *
     * **Why both in one call:**
     * Alarms that were silently dropped by the OS (low battery, force-stop) leave behind:
     * 1. A ghost entry in SharedPreferences — `AlarmStore.remove()` never ran
     * 2. A physical `kmp_input_*.json` file in `cacheDir` — `overflowFilePath` never deleted
     *
     * `getFutureAlarms()` prunes past entries on BOOT_COMPLETED, but devices that rarely
     * reboot accumulate both types of stale data. Call this at app startup or periodically.
     *
     * @param maxAgeMs Cutoff relative to `now`. Entries/files older than this are removed.
     *   Default: 24 hours. The 24 h window ensures in-progress tasks (which run well within
     *   that window) are never accidentally cleaned up.
     * @return Total number of items removed (metadata entries + physical files combined).
     */
    fun cleanupStaleAlarms(context: Context, maxAgeMs: Long = 24 * 60 * 60 * 1000L): Int {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        var totalRemoved = 0

        // 1. Prune ghost SharedPreferences entries.
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val stale = prefs.all
                .filterKeys { it.startsWith(KEY_PREFIX) }
                .filter { (_, value) ->
                    try {
                        JSONObject(value as String).getLong("atMs") < cutoff
                    } catch (e: Exception) {
                        true  // Malformed entry — remove it too
                    }
                }
                .keys
            if (stale.isNotEmpty()) {
                val editor = prefs.edit()
                stale.forEach { editor.remove(it) }
                editor.apply()
                Logger.i(LogTags.ALARM, "cleanupStaleAlarms: removed ${stale.size} ghost SharedPreferences entries")
                totalRemoved += stale.size
            }
        } catch (e: Exception) {
            Logger.e(LogTags.ALARM, "cleanupStaleAlarms: failed to prune SharedPreferences entries", e)
        }

        // 2. Prune orphaned overflow files in cacheDir.
        totalRemoved += OverflowFileRegistry.deleteOrphans(context, maxAgeMs)

        return totalRemoved
    }

    /** Ids of alarms due after [epochMs]. Unlike [getFutureAlarms], never removes an entry. */
    fun idsDueAfter(context: Context, epochMs: Long): List<String> =
        all(context).filter { it.atEpochMillis > epochMs }.map { it.id }

    /**
     * Returns all persisted alarm entries whose scheduled time is in the future.
     * Past alarms are cleaned up automatically during this call.
     */
    fun getFutureAlarms(context: Context): List<AlarmMetadata> {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val expired = mutableListOf<String>()
            val result = prefs.all
                .filterKeys { it.startsWith(KEY_PREFIX) }
                .mapNotNull { (key, value) ->
                    parse(value)?.takeIf { it.atEpochMillis > now } ?: null.also { expired.add(key) }
                }
            // Clean up past / malformed entries
            if (expired.isNotEmpty()) {
                val editor = prefs.edit()
                expired.forEach { editor.remove(it) }
                editor.apply()
                Logger.d(LogTags.ALARM, "Pruned ${expired.size} expired alarm entries")
            }
            result
        } catch (e: Exception) {
            Logger.e(LogTags.ALARM, "Failed to read alarm metadata", e)
            emptyList()
        }
    }
}
