@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager.workers.builtins

import kotlinx.coroutines.runBlocking
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Background-transfer state in an App Group container, and the move of transfers already in flight. */
class V351AppGroupTransferStateTest {

    private val store = BackgroundDownloadStateStore
    private val container = NSURL.fileURLWithPath(NSTemporaryDirectory() + "v351_group_" + NSUUID().UUIDString())
    private val realContainer = store.appGroupContainer

    @BeforeTest
    fun setup() = runBlocking {
        store.resetLocationForTest()
        store.clearForTest()
        store.appGroupContainer = { if (it == GROUP) container else null }
    }

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        store.resetLocationForTest()
        store.clearForTest()
        store.appGroupContainer = realContainer
        store.raceHookForTest = null
        NSFileManager.defaultManager.removeItemAtURL(container, null)
    }

    private fun entry(task: Long, path: String = "/f$task") =
        BackgroundDownloadStateStore.Entry("s", task, path, "W", createdAtMs = 1)

    private fun shared() = store.readFromContainer(container).associateBy { it.taskIdentifier }

    /** What iOS does: a new process, nothing in memory, possibly before `initialize`. */
    private fun relaunch() = store.invalidateInMemoryCacheForTest()

    @Test
    fun transfersInFlight_moveWithTheState() = runBlocking {
        store.put(entry(1))
        store.useAppGroup(GROUP)
        store.put(entry(2))
        assertEquals(setOf(1L, 2L), shared().keys)
        assertEquals("/f1", store.getSync("s", 1)?.savePath)
    }

    /** The orphaned-file bug of 2.5.0 would return if the location were known only after initialize. */
    @Test
    fun relaunchedIntoADelegateCallback_findsTheEntryWithoutInitialize() = runBlocking {
        store.useAppGroup(GROUP)
        store.put(entry(1))
        relaunch()
        assertNotNull(store.getSync("s", 1))
        store.remove("s", 1)
        assertTrue(shared().isEmpty(), "a write after relaunch must go to the container too")
    }

    @Test
    fun calledOnEveryLaunch_keepsWhatIsThere() = runBlocking {
        store.useAppGroup(GROUP)
        store.put(entry(1))
        relaunch()
        store.useAppGroup(GROUP)
        assertEquals(setOf(1L), shared().keys)
    }

    /** A crash after the merge but before the marker leaves both files; the next launch must converge. */
    @Test
    fun interruptedMove_isCompletedByTheNextLaunch() = runBlocking {
        store.useAppGroup(GROUP)
        store.put(entry(1, "/stale"))
        store.put(entry(3))
        store.resetLocationForTest() // marker lost: the private file is current again
        store.put(entry(1, "/current"))
        store.put(entry(2))
        store.useAppGroup(GROUP)
        assertEquals(setOf(1L, 2L, 3L), shared().keys)
        assertEquals("/current", shared().getValue(1).savePath)
    }

    @Test
    fun unavailableGroup_changesNothing() = runBlocking {
        store.put(entry(1))
        assertFailsWith<IllegalStateException> { store.useAppGroup("group.unknown") }
        relaunch()
        assertNotNull(store.getSync("s", 1))
        assertNull(store.getSync("s", 2))
    }

    /**
     * On the first launch after an upgrade, a delegate callback (which takes no lock) can overlap
     * the move. It must find its entry, and later writes must go to the container.
     */
    @Test
    fun callbackOvertakenByTheMove_losesNothing() = runBlocking {
        for (racePoint in 0..1) {
            store.resetLocationForTest()
            store.clearForTest()
            NSFileManager.defaultManager.removeItemAtURL(container, null)
            store.put(entry(1))
            relaunch()

            var calls = 0
            store.raceHookForTest = {
                if (calls++ == racePoint) {
                    store.raceHookForTest = null
                    runBlocking { store.useAppGroup(GROUP) }
                }
            }
            assertNotNull(store.getSync("s", 1), "lookup lost the entry at race point $racePoint")
            assertNull(store.raceHookForTest, "race point $racePoint was never reached")

            store.put(entry(2))
            assertEquals(setOf(1L, 2L), shared().keys, "write went to the old location at race point $racePoint")
        }
    }

    private companion object {
        const val GROUP = "group.dev.brewkits.test"
    }
}
