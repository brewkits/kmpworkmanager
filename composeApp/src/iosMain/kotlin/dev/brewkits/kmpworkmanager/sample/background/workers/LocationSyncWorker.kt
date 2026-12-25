package dev.brewkits.kmpworkmanager.sample.background.workers

import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.sample.background.data.IosWorker
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventBus
import dev.brewkits.kmpworkmanager.sample.utils.Logger
import dev.brewkits.kmpworkmanager.sample.utils.LogTags
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Simulates GPS location data sync with batch uploads
 */
class LocationSyncWorker : IosWorker {
    override suspend fun doWork(
        input: String?,
        env: dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
    ): WorkerResult {
        Logger.i(LogTags.WORKER, "LocationSyncWorker started")

        return try {
            val locationPoints = 50
            val batchSize = 10

            Logger.i(LogTags.WORKER, "Syncing $locationPoints location points in batches")

            var synced = 0
            while (synced < locationPoints) {
                delay(500) // Simulate network upload

                val batchEnd = minOf(synced + batchSize, locationPoints)
                val batchCount = batchEnd - synced
                synced = batchEnd

                val progress = (synced * 100) / locationPoints
                Logger.i(LogTags.WORKER, "Uploaded batch: $synced/$locationPoints points ($progress%)")
            }

            Logger.i(LogTags.WORKER, "LocationSyncWorker completed successfully")

            TaskEventBus.emit(
                TaskCompletionEvent(
                    taskName = "LocationSync",
                    success = true,
                    message = "📍 Synced $locationPoints location points"
                )
            )

            return WorkerResult.Success(
                message = "Synced $locationPoints location points",
                data = buildJsonObject {
                    put("locationPoints", locationPoints)
                    put("batchSize", batchSize)
                }
            )
        } catch (e: CancellationException) {
            // Cancelled, replaced, or out of time: the library has to see it.
            throw e
        } catch (e: Exception) {
            Logger.e(LogTags.WORKER, "LocationSyncWorker failed: ${e.message}", e)
            TaskEventBus.emit(
                TaskCompletionEvent(
                    taskName = "LocationSync",
                    success = false,
                    message = "❌ Location sync failed: ${e.message}"
                )
            )
            WorkerResult.Failure("Location sync failed: ${e.message}")
        }
    }
}
