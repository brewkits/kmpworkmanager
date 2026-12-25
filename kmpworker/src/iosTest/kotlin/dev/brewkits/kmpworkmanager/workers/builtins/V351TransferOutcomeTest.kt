@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUUID
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a background transfer reports, and what it does to the file already at the destination. */
class V351TransferOutcomeTest {
    private val delegate = IosBackgroundUrlSessionManagerDelegate()
    private val dir = NSTemporaryDirectory().trimEnd('/') + "/transfer-" + NSUUID().UUIDString

    /** New for every transfer: the event bus replays the last event. */
    private var worker = ""
    private val destination = "$dir/new/folder/file"

    @AfterTest
    fun cleanUp() = runBlocking<Unit> {
        BackgroundDownloadStateStore.clearForTest()
        NSFileManager.defaultManager.removeItemAtPath(dir, null)
    }

    private fun write(path: String, text: String) {
        NSFileManager.defaultManager.createDirectoryAtPath(path.substringBeforeLast('/'), true, null, null)
        @Suppress("CAST_NEVER_SUCCEEDS")
        (text as NSString).writeToFile(path, true, NSUTF8StringEncoding, null)
    }

    private fun read(path: String) = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)

    private fun response(status: Int) = NSHTTPURLResponse(NSURL(string = "https://x.example/"), status.toLong(), null, null)

    private suspend fun put(type: BackgroundDownloadStateStore.TransferType, group: String? = null) {
        worker = NSUUID().UUIDString
        BackgroundDownloadStateStore.put(
            BackgroundDownloadStateStore.Entry(
                "s", 1, destination, worker, 1, transferType = type, sharedContainerIdentifier = group
            )
        )
    }

    private suspend fun outcomeOf(action: () -> Unit): TaskCompletionEvent {
        val event = CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.UNDISPATCHED) {
            TaskEventBus.events.first { it.taskName == worker }
        }
        action()
        return withTimeout(5_000) { event.await() }
    }

    private suspend fun download(status: Int): TaskCompletionEvent {
        put(BackgroundDownloadStateStore.TransferType.DOWNLOAD)
        write("$dir/received", "body of $status")
        return outcomeOf { delegate.finishDownload("s", 1, NSURL.fileURLWithPath("$dir/received"), response(status)) }
    }

    @Test
    fun anErrorPage_neitherSucceedsNorReplacesTheFile() = runBlocking {
        write(destination, "good")
        for (status in listOf(404, 500, 302)) {
            assertEquals(false to "HTTP $status", download(status).let { it.success to it.message })
            assertEquals("good", read(destination))
        }
    }

    @Test
    fun aSuccessfulDownload_isSaved_alsoIntoANewFolder() = runBlocking {
        assertEquals(true, download(200).success)
        assertEquals("body of 200", read(destination))
        assertEquals(true, download(206).success)
        assertEquals("body of 206", read(destination))
    }

    @Test
    fun anUpload_succeedsOnlyIfTheServerAcceptedIt() = runBlocking {
        for ((status, accepted) in listOf(200 to true, 201 to true, 401 to false, 503 to false)) {
            put(BackgroundDownloadStateStore.TransferType.UPLOAD)
            val event = outcomeOf { delegate.finishTask("s", 1, response(status), null) }
            assertEquals(accepted, event.success, "HTTP $status")
        }
        put(BackgroundDownloadStateStore.TransferType.UPLOAD)
        val lost = NSError.errorWithDomain(NSURLErrorDomain, -1005, null)
        assertEquals(false, outcomeOf { delegate.finishTask("s", 1, null, lost) }.success)
    }

    /** iOS may suspend the app right after its completion handler, so nothing may still be pending then. */
    @Test
    fun awaitReports_waitsForTheStateToBeCleared() = runBlocking {
        put(BackgroundDownloadStateStore.TransferType.UPLOAD)
        delegate.finishTask("s", 1, response(200), null)
        IosBackgroundUrlSessionManager.awaitReports()
        assertNull(BackgroundDownloadStateStore.get("s", 1))
    }

    @Test
    fun theAppGroupOfASession_isKnownAfterARelaunch() = runBlocking {
        put(BackgroundDownloadStateStore.TransferType.DOWNLOAD, group = "group.x")
        BackgroundDownloadStateStore.invalidateInMemoryCacheForTest()
        assertEquals("group.x", BackgroundDownloadStateStore.sharedContainerOf("s"))
        assertNull(BackgroundDownloadStateStore.sharedContainerOf("other"))
    }
}
