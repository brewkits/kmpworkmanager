package dev.brewkits.kmpworkmanager.background.domain

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.PowerManager
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.brewkits.kmpworkmanager.background.data.AlarmStore
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import kotlinx.coroutines.guava.await

/**
 * Android-specific diagnostics implementation
 * feature for debugging task execution
 *
 * **Android-specific health checks:**
 * - Doze mode detection (affects WorkManager scheduling)
 * - Battery via BatteryManager
 * - Storage via StatFs
 * - Network via ConnectivityManager
 * - WorkManager queue inspection
 */
class AndroidWorkerDiagnostics(
    private val context: Context
) : WorkerDiagnostics {

    private val workManager = WorkManager.getInstance(context)

    private val statesByRelevance = listOf(
        WorkInfo.State.RUNNING, WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED,
        WorkInfo.State.FAILED, WorkInfo.State.CANCELLED, WorkInfo.State.SUCCEEDED
    )

    override suspend fun getSchedulerStatus(): SchedulerStatus {
        // Get all pending/running work. Must match the tag NativeTaskScheduler actually
        // applies (NativeTaskScheduler.TAG_KMP_TASK = "kmp-worker-task") — a stale literal
        // here previously never matched any WorkRequest, so this always reported 0 tasks.
        val workInfos = workManager.getWorkInfosByTag(NativeTaskScheduler.TAG_KMP_TASK).await()
        val pendingTasks = workInfos.count { !it.state.isFinished } + AlarmStore.all(context).size

        return SchedulerStatus(
            isReady = true,
            totalPendingTasks = pendingTasks,
            queueSize = workInfos.size,
            platform = "android",
            timestamp = System.currentTimeMillis()
        )
    }

    override suspend fun getSystemHealth(): SystemHealthReport {
        val batteryStatus = getBatteryStatus()
        val storageInfo = getStorageInfo()
        val networkAvailable = isNetworkAvailable()
        val dozeMode = isDeviceInDozeMode()

        return SystemHealthReport(
            timestamp = System.currentTimeMillis(),
            batteryLevel = batteryStatus.first,
            isCharging = batteryStatus.second,
            networkAvailable = networkAvailable,
            storageAvailable = storageInfo.first,
            isStorageLow = storageInfo.second,
            isLowPowerMode = isPowerSaveMode(),
            deviceInDozeMode = dozeMode
        )
    }

    override suspend fun getTaskStatus(id: String): TaskStatusDetail? {
        // Try lookup by UUID first (for tasks enqueued without a unique name)
        val workInfo = try {
            workManager.getWorkInfoById(java.util.UUID.fromString(id)).await()
        } catch (_: IllegalArgumentException) {
            // id is not a UUID — fall through to named work lookup
            null
        } catch (_: Exception) {
            null
        } ?: run {
            // Fallback: look up by unique work name (used for chains and named tasks)
            try {
                workManager.getWorkInfosForUniqueWork(id).await()
                    // A chain has one entry for each step: the one that tells how the chain is doing.
                    .minByOrNull { statesByRelevance.indexOf(it.state) }
            } catch (_: Exception) {
                null
            }
        } ?: return null

        return TaskStatusDetail(
            taskId = id,
            // Tag format is "worker-<className>" (hyphen), stamped by NativeTaskScheduler —
            // a stale "worker:" (colon) prefix here previously never matched, so this always
            // reported "Unknown".
            workerClassName = workInfo.tags.firstOrNull { it.startsWith("worker-") }
                ?.removePrefix("worker-") ?: "Unknown",
            state = when (workInfo.state) {
                WorkInfo.State.ENQUEUED -> "PENDING"
                WorkInfo.State.RUNNING -> "RUNNING"
                WorkInfo.State.SUCCEEDED -> "COMPLETED"
                WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> "FAILED"
                WorkInfo.State.BLOCKED -> "BLOCKED"
            },
            retryCount = workInfo.runAttemptCount,
            lastExecutionTime = null,
            lastError = workInfo.outputData.getString("error")
        )
    }

    /**
     * Get battery level and charging status
     * @return Pair(batteryLevel 0-100, isCharging)
     */
    private fun getBatteryStatus(): Pair<Int, Boolean> {
        val intentFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val batteryStatus = context.registerReceiver(null, intentFilter)

        val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPct = if (level >= 0 && scale > 0) {
            (level * 100 / scale)
        } else {
            0
        }

        val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL

        return Pair(batteryPct, isCharging)
    }

    /**
     * Get storage info
     * @return Pair(availableBytes, isLow <500MB)
     */
    private fun getStorageInfo(): Pair<Long, Boolean> {
        val stat = StatFs(Environment.getDataDirectory().path)
        val availableBytes = stat.availableBytes
        val isLow = availableBytes < 500_000_000L // <500MB

        return Pair(availableBytes, isLow)
    }

    /**
     * Check network availability
     */
    private fun isNetworkAvailable(): Boolean {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return false

        // minSdk is 26 (> API 23/M), so the modern NetworkCapabilities API is always available.
        // The legacy NetworkInfo.isConnected path was dead code and is dropped to clear the
        // CodeQL java/deprecated-call alerts.
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Check if device is in Battery Saver (Low Power) mode.
     * Battery Saver restricts background activity, equivalent to iOS Low Power Mode.
     * Available API 21+; minSdk is 24 so no version guard needed.
     */
    private fun isPowerSaveMode(): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return powerManager?.isPowerSaveMode == true
    }

    /**
     * Check if device is in doze mode
     * Doze mode affects WorkManager scheduling
     */
    private fun isDeviceInDozeMode(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            powerManager?.isDeviceIdleMode == true
        } else {
            false
        }
    }
}
