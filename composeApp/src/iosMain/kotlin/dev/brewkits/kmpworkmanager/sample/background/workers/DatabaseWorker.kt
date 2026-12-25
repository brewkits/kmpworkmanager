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
import kotlin.random.Random

/**
 * Simulates database operations with batching and progress updates
 */
class DatabaseWorker : IosWorker {
    override suspend fun doWork(
        input: String?,
        env: dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
    ): WorkerResult {
        Logger.i(LogTags.WORKER, "DatabaseWorker started")

        return try {
            val totalRecords = 1000
            val batchSize = 100
            var processed = 0

            Logger.i(LogTags.WORKER, "Inserting $totalRecords records in batches of $batchSize")

            while (processed < totalRecords) {
                delay(500) // Simulate database insert time

                // Random failure injection disabled - uncomment to test error handling
                // if (Random.nextFloat() < 0.1f) {
                //     throw Exception("Database transaction failed (simulated error)")
                // }

                processed += batchSize
                val progress = (processed * 100) / totalRecords
                Logger.i(LogTags.WORKER, "Database progress: $processed/$totalRecords records ($progress%)")
            }

            Logger.i(LogTags.WORKER, "DatabaseWorker completed successfully")

            TaskEventBus.emit(
                TaskCompletionEvent(
                    taskName = "Database",
                    success = true,
                    message = "💾 Inserted $totalRecords records successfully"
                )
            )

            return WorkerResult.Success(
                message = "Inserted $totalRecords records successfully",
                data = buildJsonObject {
                    put("totalRecords", totalRecords)
                    put("batchSize", batchSize)
                }
            )
        } catch (e: CancellationException) {
            // Cancelled, replaced, or out of time: the library has to see it.
            throw e
        } catch (e: Exception) {
            Logger.e(LogTags.WORKER, "DatabaseWorker failed: ${e.message}", e)
            TaskEventBus.emit(
                TaskCompletionEvent(
                    taskName = "Database",
                    success = false,
                    message = "❌ Database operation failed: ${e.message}"
                )
            )
            WorkerResult.Failure("Database operation failed: ${e.message}")
        }
    }
}
