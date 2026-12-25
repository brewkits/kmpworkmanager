@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.IosFileStorage
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.StorageMigration
import dev.brewkits.kmpworkmanager.background.data.createFileStorage
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Old data is deleted once it is in the new storage, not before. */
class V352StorageMigrationTest {
    private val suite = "migration-" + NSUUID().UUIDString
    private val old = NSUserDefaults(suiteName = suite)
    private val dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + suite)
    private val opened = mutableListOf<IosFileStorage>()

    init {
        for (id in listOf("a", "b")) old.setObject("""[[{"workerClassName":"$id"}]]""", "kmp_chain_definition_$id")
        old.setObject("not json", "kmp_chain_definition_damaged")
        old.setObject(mapOf("workerClassName" to "W"), "kmp_task_meta_t")
        old.setObject(mapOf("workerClassName" to "W", "intervalMs" to "900000"), "kmp_periodic_meta_p")
        old.setObject(listOf("a", "b"), "kmp_chain_queue")
    }

    @AfterTest
    fun cleanUp() {
        runBlocking { opened.forEach { it.close() } }
        old.removePersistentDomainForName(suite)
        NSFileManager.defaultManager.removeItemAtURL(dir, null)
    }

    private fun storage(neededBytes: Long = 0) =
        createFileStorage(IosFileStorageConfig(diskSpaceBufferBytes = neededBytes), dir).also { opened += it }

    @Test
    fun aFullDisk_losesNothing() = runBlocking<Unit> {
        val full = StorageMigration(old, storage(Long.MAX_VALUE / 4))
        assertFalse(full.migrate().success)
        assertFalse(full.isMigrated())

        val storage = storage()
        val result = StorageMigration(old, storage).migrate()
        assertTrue(result.success, result.message)
        assertEquals(listOf("a", "b"), List(2) { storage.dequeueChain() })
        assertNull(storage.dequeueChain())
        assertEquals("b", storage.loadChainDefinition("b")!!.single().single().workerClassName)
        assertNotNull(storage.loadTaskMetadata("t", periodic = false))
        assertNotNull(storage.loadTaskMetadata("p", periodic = true))
    }

    /** What was migrated may have run before the next attempt. */
    @Test
    fun onlyWhatFailed_isTriedAgain() = runBlocking<Unit> {
        val storage = storage()
        // A directory in the place of the file: it cannot be written.
        val blocked = NSURL.fileURLWithPath(dir.path!! + "/chains/b.json/x")
        NSFileManager.defaultManager.createDirectoryAtURL(blocked, true, null, null)
        assertFalse(StorageMigration(old, storage).migrate().success)
        assertEquals("a", storage.dequeueChain())
        assertNull(storage.dequeueChain())
        storage.deleteChainDefinition("a")
        storage.deleteTaskMetadata("t", periodic = false)

        NSFileManager.defaultManager.removeItemAtURL(NSURL.fileURLWithPath(dir.path!! + "/chains/b.json"), null)
        assertTrue(StorageMigration(old, storage).migrate().success)
        assertEquals("b", storage.dequeueChain())
        assertNull(storage.dequeueChain())
        assertNull(storage.loadTaskMetadata("t", periodic = false))
    }
}
