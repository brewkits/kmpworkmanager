@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.IosFileStorage
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.createFileStorage
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.dateByAddingTimeInterval
import platform.Foundation.timeIntervalSince1970
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputc
import platform.posix.fseek
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Maintenance used to delete all task metadata not written for 7 days, although iOS may leave a
 * task waiting for longer. Each test ages every file, then checks what maintenance leaves.
 */
class V351MetadataCleanupTest {

    private val dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + "v351_cleanup_" + NSUUID().UUIDString())
    private val storage: IosFileStorage =
        createFileStorage(IosFileStorageConfig(diskSpaceBufferBytes = 0L), dir)

    @AfterTest
    fun tearDown() {
        runBlocking { storage.close() }
        NSFileManager.defaultManager.removeItemAtURL(dir, null)
    }

    private fun save(id: String, periodic: Boolean = false, vararg extra: Pair<String, String>) =
        storage.saveTaskMetadata(id, mapOf("workerClassName" to "W") + extra, periodic)

    private fun ageAllFiles(days: Int) {
        val old = NSDate().dateByAddingTimeInterval(-days * 86_400.0)
        for (sub in listOf("tasks", "periodic")) {
            val path = "${dir.path}/metadata/$sub"
            NSFileManager.defaultManager.contentsOfDirectoryAtPath(path, null).orEmpty().forEach {
                NSFileManager.defaultManager.setAttributes(
                    mapOf<Any?, Any?>(NSFileModificationDate to old), "$path/$it", null
                )
            }
        }
    }

    private fun remaining() =
        (storage.listOneTimeTaskIdsDecoded() + storage.listPeriodicTaskIds()).toSet()

    @Test
    fun everythingThatCanStillRun_survives() = runBlocking {
        storage.enqueueTask("queued/with slash")
        save("queued/with slash")
        save("dedicated")
        save("periodic", periodic = true)
        save("orphan/with slash")
        ageAllFiles(days = 60)

        storage.cleanupOrphanedTaskMetadata(dedicatedTaskIds = setOf("dedicated"))

        assertEquals(setOf("queued/with slash", "dedicated", "periodic"), remaining())
    }

    @Test
    fun exactAlarms_areKeptUntilAWeekAfterTheyWereDue() = runBlocking {
        val nowMs = (NSDate().timeIntervalSince1970 * 1000).toLong()
        val dayMs = 86_400_000L
        for ((id, offsetDays) in listOf("future" to 30, "missed" to -6, "forgotten" to -8)) {
            save(id, extra = arrayOf("exactAlarm" to "true", "targetTime" to "${nowMs + offsetDays * dayMs}"))
        }
        ageAllFiles(days = 60)

        storage.cleanupOrphanedTaskMetadata(dedicatedTaskIds = setOf("x"))

        assertEquals(setOf("future", "missed"), remaining())
    }

    @Test
    fun recentMetadata_survivesEvenIfNothingRunsIt() = runBlocking {
        save("recent")
        ageAllFiles(days = 6)
        storage.cleanupOrphanedTaskMetadata(dedicatedTaskIds = setOf("x"))
        assertEquals(setOf("recent"), remaining())
    }

    @Test
    fun ifTheQueueCannotBeReadInFull_nothingIsDeleted() = runBlocking {
        for (id in listOf("task-0", "task-1", "task-2")) {
            storage.enqueueTask(id)
            save(id)
        }
        ageAllFiles(days = 60)
        // Damage the text of the second record: 8 bytes of header, 15 bytes per record.
        val file = fopen("${dir.path}/tasks_queue/queue.jsonl", "r+b")!!
        fseek(file, 8 + 15 + 5, SEEK_SET)
        fputc(0, file)
        fclose(file)

        val reopened = createFileStorage(IosFileStorageConfig(diskSpaceBufferBytes = 0L), dir)
        reopened.cleanupOrphanedTaskMetadata(dedicatedTaskIds = setOf("x"))
        reopened.close()

        assertEquals(setOf("task-0", "task-1", "task-2"), remaining())
    }

    /** An extension that opens the shared container has no task identifiers in its Info.plist. */
    @Test
    fun withoutAnyIdentifiers_nothingIsDeleted() = runBlocking {
        save("task")
        ageAllFiles(days = 60)
        storage.cleanupOrphanedTaskMetadata(dedicatedTaskIds = emptySet())
        storage.performMaintenanceTasks()
        assertEquals(setOf("task"), remaining())
    }
}
