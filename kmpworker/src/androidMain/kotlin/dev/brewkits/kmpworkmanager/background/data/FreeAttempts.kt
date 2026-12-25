package dev.brewkits.kmpworkmanager.background.data

import android.annotation.SuppressLint
import android.content.Context
import java.util.UUID

/**
 * WorkManager counts every start of a worker as an attempt, also one that the system interrupted or that was
 * put off because the battery is low. Those must not use up `maxRetries`, so they are counted here.
 */
@SuppressLint("ApplySharedPref") // The process may end right after a run.
internal object FreeAttempts {
    private const val PREFS_NAME = "dev.brewkits.kmpworkmanager.free_attempts"
    private const val MAX_AGE_MS = 30 * 24 * 60 * 60 * 1000L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // LIFECYCLE: "count:time", written after a run that does not count, removed when the work is finished.
    //            Work that is cancelled meanwhile leaves its entry behind, which [add] deletes some day.
    fun count(context: Context, workId: UUID): Int =
        prefs(context).getString("$workId", null)?.substringBefore(':')?.toIntOrNull() ?: 0

    fun add(context: Context, workId: UUID) {
        val now = System.currentTimeMillis()
        val editor = prefs(context).edit()
        prefs(context).all
            .filterValues { now - ("$it".substringAfter(':').toLongOrNull() ?: 0L) > MAX_AGE_MS }
            .keys.forEach { editor.remove(it) }
        editor.putString("$workId", "${count(context, workId) + 1}:$now").commit()
    }

    fun clear(context: Context, workId: UUID) {
        if (prefs(context).contains("$workId")) prefs(context).edit().remove("$workId").commit()
    }
}
