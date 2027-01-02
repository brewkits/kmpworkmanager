package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.utils.messageWithoutInput
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import kotlinx.serialization.json.Json
import platform.Foundation.NSUserDefaults

/**
 * One-time migration from NSUserDefaults to file storage.
 * Runs automatically on first launch
 *
 * Migration Strategy:
 * 1. Check if migration has already been performed
 * 2. Read all data from NSUserDefaults (chains, metadata, queue)
 * 3. Write to file storage using IosFileStorage
 * 4. If all could be written, mark migration as complete. The old data stays until [clearOldStorage].
 *    Otherwise, remove what was migrated from NSUserDefaults. The next launch migrates the rest.
 */
internal class StorageMigration(
    private val userDefaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
    private val fileStorage: IosFileStorage = createFileStorage()
) {

    companion object {
        private const val MIGRATION_FLAG_KEY = "kmp_storage_migration_v3_completed"
        private const val CHAIN_DEFINITION_PREFIX = "kmp_chain_definition_"
        private const val TASK_META_PREFIX = "kmp_task_meta_"
        private const val PERIODIC_META_PREFIX = "kmp_periodic_meta_"
        private const val CHAIN_QUEUE_KEY = "kmp_chain_queue"
    }

    /**
     * Check if migration has already been performed
     */
    fun isMigrated(): Boolean {
        return userDefaults.boolForKey(MIGRATION_FLAG_KEY)
    }

    /**
     * Perform migration from NSUserDefaults to file storage
     * @return MigrationResult with success status and details
     */
    @Suppress("UNCHECKED_CAST")
    suspend fun migrate(): MigrationResult {
        if (isMigrated()) {
            Logger.i(LogTags.SCHEDULER, "Migration already completed, skipping")
            return MigrationResult(
                success = true,
                message = "Migration already completed",
                chainsMigrated = 0,
                metadataMigrated = 0
            )
        }

        Logger.i(LogTags.SCHEDULER, "Starting storage migration from NSUserDefaults to file storage")

        try {
            // Use separate counters for queue items vs chain definitions.
            // Previously chainCount was incremented for both, making the log/result misleading.
            var queueItemsMigrated = 0
            var chainDefinitionsMigrated = 0
            var metadataCount = 0
            // Items that could not be written now, on a full disk for example. Damaged ones do not count.
            val failedChains = mutableSetOf<String>()
            val migratedKeys = mutableListOf<String>()
            var failed = 0

            // Migrate chain definitions and metadata
            val allKeys = userDefaults.dictionaryRepresentation().keys
            allKeys.forEach { key ->
                val keyStr = key as? String ?: return@forEach

                when {
                    // Chain definitions
                    keyStr.startsWith(CHAIN_DEFINITION_PREFIX) -> {
                        val chainId = keyStr.removePrefix(CHAIN_DEFINITION_PREFIX)
                        val jsonString = userDefaults.stringForKey(keyStr)

                        if (jsonString != null) {
                            val steps = try {
                                Json.decodeFromString<List<List<TaskRequest>>>(jsonString)
                            } catch (e: IllegalArgumentException) {
                                Logger.e(
                                    LogTags.SCHEDULER,
                                    "Chain $chainId is damaged and cannot be migrated: ${e.messageWithoutInput()}"
                                )
                                return@forEach
                            }
                            try {
                                fileStorage.saveChainDefinition(chainId, steps)
                                chainDefinitionsMigrated++
                                migratedKeys += keyStr
                                Logger.d(LogTags.SCHEDULER, "Migrated chain definition: $chainId")
                            } catch (e: Exception) {
                                Logger.e(LogTags.SCHEDULER, "Failed to migrate chain $chainId", e)
                                failedChains += chainId
                                failed++
                            }
                        }
                    }

                    // Task metadata
                    keyStr.startsWith(TASK_META_PREFIX) -> {
                        val taskId = keyStr.removePrefix(TASK_META_PREFIX)
                        val metadata = userDefaults.dictionaryForKey(keyStr) as? Map<String, String>

                        if (metadata != null) {
                            try {
                                fileStorage.saveTaskMetadata(taskId, metadata, periodic = false)
                                metadataCount++
                                migratedKeys += keyStr
                                Logger.d(LogTags.SCHEDULER, "Migrated task metadata: $taskId")
                            } catch (e: Exception) {
                                Logger.e(LogTags.SCHEDULER, "Failed to migrate task metadata $taskId", e)
                                failed++
                            }
                        }
                    }

                    // Periodic metadata
                    keyStr.startsWith(PERIODIC_META_PREFIX) -> {
                        val taskId = keyStr.removePrefix(PERIODIC_META_PREFIX)
                        val metadata = userDefaults.dictionaryForKey(keyStr) as? Map<String, String>

                        if (metadata != null) {
                            try {
                                fileStorage.saveTaskMetadata(taskId, metadata, periodic = true)
                                metadataCount++
                                migratedKeys += keyStr
                                Logger.d(LogTags.SCHEDULER, "Migrated periodic metadata: $taskId")
                            } catch (e: Exception) {
                                Logger.e(LogTags.SCHEDULER, "Failed to migrate periodic metadata $taskId", e)
                                failed++
                            }
                        }
                    }
                }
            }

            // Last: a chain in the queue without its definition would be dropped.
            val queue = (userDefaults.stringArrayForKey(CHAIN_QUEUE_KEY) as? List<String>).orEmpty()
            for (chainId in queue) {
                if (chainId in failedChains) continue
                try {
                    // It is there already if the app was killed during an earlier attempt.
                    if (!fileStorage.isChainPending(chainId)) fileStorage.enqueueChain(chainId)
                    queueItemsMigrated++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.e(LogTags.SCHEDULER, "Failed to enqueue chain $chainId during migration", e)
                    failedChains += chainId
                    failed++
                }
            }

            if (failed > 0) {
                // The next launch tries these again, and only these: the others may have run by then.
                migratedKeys.filter { it.removePrefix(CHAIN_DEFINITION_PREFIX) !in failedChains }
                    .forEach { userDefaults.removeObjectForKey(it) }
                userDefaults.setObject(queue.filter { it in failedChains }, forKey = CHAIN_QUEUE_KEY)
                return MigrationResult(
                    success = false,
                    message = "$failed item(s) could not be written",
                    chainsMigrated = chainDefinitionsMigrated,
                    metadataMigrated = metadataCount
                )
            }

            // Mark migration as complete
            userDefaults.setBool(true, forKey = MIGRATION_FLAG_KEY)
            userDefaults.synchronize()

            val result = MigrationResult(
                success = true,
                message = "Migration completed successfully",
                chainsMigrated = chainDefinitionsMigrated,
                metadataMigrated = metadataCount
            )

            Logger.i(
                LogTags.SCHEDULER,
                "Migration completed: $queueItemsMigrated queue items, ${result.chainsMigrated} chain definitions, ${result.metadataMigrated} metadata items"
            )
            return result

        } catch (e: kotlinx.coroutines.CancellationException) {
            // CancellationException MUST propagate — swallowing breaks structured
            // concurrency. The caller (NativeTaskScheduler init block) is responsible
            // for completing `migrationComplete` in its own `finally`, so partial-state
            // semantics are unchanged from the non-cancel paths: the migration flag is
            // NOT set, so the next launch retries cleanly. Any chain definitions /
            // metadata that were already written to the new file storage remain — they
            // act as a checkpoint; re-migrating is idempotent (overwrites with same data).
            Logger.w(LogTags.SCHEDULER, "Migration cancelled — partial state preserved as checkpoint", e)
            throw e
        } catch (e: Exception) {
            // Same idempotency argument as the CE branch: migration flag stays unset,
            // partial state is a re-applicable checkpoint. The error is reported via
            // MigrationResult so callers can surface it to telemetry.
            Logger.e(LogTags.SCHEDULER, "Migration failed", e)
            return MigrationResult(
                success = false,
                message = "Migration failed: ${e.message}",
                chainsMigrated = 0,
                metadataMigrated = 0
            )
        }
    }

    /**
     * Clear NSUserDefaults data after successful migration (optional, for cleanup)
     * WARNING: This cannot be undone. Only call after confirming migration success.
     */
    fun clearOldStorage() {
        Logger.w(LogTags.SCHEDULER, "Clearing old NSUserDefaults storage")

        val allKeys = userDefaults.dictionaryRepresentation().keys
        allKeys.forEach { key ->
            val keyStr = key as? String ?: return@forEach

            when {
                keyStr.startsWith(CHAIN_DEFINITION_PREFIX) ||
                keyStr.startsWith(TASK_META_PREFIX) ||
                keyStr.startsWith(PERIODIC_META_PREFIX) ||
                keyStr == CHAIN_QUEUE_KEY -> {
                    userDefaults.removeObjectForKey(keyStr)
                    Logger.d(LogTags.SCHEDULER, "Removed old storage key: $keyStr")
                }
            }
        }

        userDefaults.synchronize()
        Logger.i(LogTags.SCHEDULER, "Old storage cleared (NSUserDefaults data removed)")
    }

    /**
     * Rollback to NSUserDefaults (in case of issues with file storage)
     * This resets the migration flag, allowing the system to use NSUserDefaults again.
     */
    fun rollback() {
        Logger.w(LogTags.SCHEDULER, "Rolling back to NSUserDefaults storage")
        userDefaults.setBool(false, forKey = MIGRATION_FLAG_KEY)
        userDefaults.synchronize()
        Logger.i(LogTags.SCHEDULER, "Rolled back to NSUserDefaults. File storage will not be used.")
    }
}

/**
 * Result of migration operation
 */
data class MigrationResult(
    val success: Boolean,
    val message: String,
    val chainsMigrated: Int,
    val metadataMigrated: Int
)
