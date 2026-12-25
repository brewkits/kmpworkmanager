@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.IosFileStorage
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.data.createFileStorage
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.workers.builtins.BackgroundDownloadStateStore
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.writeToFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class V351SharedTaskReaderTest {

    private val path = NSTemporaryDirectory() + "v351_reader_" + NSUUID().UUIDString()
    private val container = NSURL.fileURLWithPath(path)
    private val files = NSFileManager.defaultManager
    private val reader = IosSharedTaskReader(container)
    private val realContainer = BackgroundDownloadStateStore.appGroupContainer

    @BeforeTest
    fun setup() = runBlocking {
        BackgroundDownloadStateStore.resetLocationForTest()
        BackgroundDownloadStateStore.clearForTest()
        BackgroundDownloadStateStore.appGroupContainer = { container }
    }

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        BackgroundDownloadStateStore.resetLocationForTest()
        BackgroundDownloadStateStore.clearForTest()
        BackgroundDownloadStateStore.appGroupContainer = realContainer
        files.removeItemAtURL(container, null)
    }

    private fun appStorage(): IosFileStorage = createFileStorage(IosFileStorageConfig(isTestMode = true), container)

    /** Goes through the real scheduler, so a renamed metadata key breaks this test. */
    @Test
    fun seesWhatTheSchedulerWrote() = runBlocking {
        val scheduler = NativeTaskScheduler(additionalPermittedTaskIds = setOf("a/b", "p"), fileStorage = appStorage())
        scheduler.enqueue(
            "a/b", TaskTrigger.OneTime(), "Upload", inputJson = """{"x":1}""", tags = setOf("t1", "t2"),
            deadlineMs = 4_000_000_000_000
        )
        scheduler.enqueue("p", TaskTrigger.Periodic(15 * 60 * 1000L), "Sync")

        val tasks = reader.scheduledTasks().associateBy { it.id }
        assertEquals(setOf("a/b", "p"), tasks.keys)
        with(tasks.getValue("a/b")) {
            assertEquals("Upload", workerClassName)
            assertEquals("""{"x":1}""", inputJson)
            assertEquals(setOf("t1", "t2"), tags)
            assertEquals(4_000_000_000_000, deadlineMs)
            assertFalse(isPeriodic)
        }
        with(tasks.getValue("p")) {
            assertTrue(isPeriodic)
            assertNull(inputJson)
            assertTrue(tags.isEmpty())
        }
    }

    @Test
    fun seesPendingTransfers() = runBlocking {
        BackgroundDownloadStateStore.useAppGroup("group.test")
        BackgroundDownloadStateStore.put(BackgroundDownloadStateStore.Entry("s", 1, "/dest", "Down", 5))
        BackgroundDownloadStateStore.put(
            BackgroundDownloadStateStore.Entry(
                "s", 2, "", "Up", 6, BackgroundDownloadStateStore.TransferType.UPLOAD, sourcePath = "/src"
            )
        )
        assertEquals(
            setOf("Down false /dest 5", "Up true /src 6"),
            reader.pendingTransfers().map { "${it.workerName} ${it.isUpload} ${it.filePath} ${it.startedAtMs}" }.toSet()
        )
    }

    /** The reason this class exists: the old recommendation modified the app's files. */
    @Test
    fun neverChangesTheContainer() {
        assertTrue(reader.scheduledTasks().isEmpty() && reader.pendingTransfers().isEmpty())
        assertFalse(files.fileExistsAtPath(path), "reading must not create the container's directories")

        appStorage().saveTaskMetadata("good", mapOf("workerClassName" to "W"), periodic = false)
        val corrupt = "$path/metadata/tasks/bad.json"
        assertTrue(NSString.create(string = "{oops").writeToFile(corrupt, true, NSUTF8StringEncoding, null))
        val before = files.subpathsOfDirectoryAtPath(path, null)

        assertEquals(listOf("good"), reader.scheduledTasks().map { it.id })
        assertEquals(before, files.subpathsOfDirectoryAtPath(path, null))
    }
}
