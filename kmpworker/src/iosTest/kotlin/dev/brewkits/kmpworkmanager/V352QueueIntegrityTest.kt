@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.AppendOnlyQueue
import dev.brewkits.kmpworkmanager.background.data.IosFileStorage
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.IosWorkerFactory
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.data.createFileStorage
import dev.brewkits.kmpworkmanager.background.domain.TaskPriority
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSFileManager
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUUID
import platform.Foundation.writeToFile
import platform.posix.SEEK_SET
import platform.posix.chmod
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputc
import platform.posix.fseek
import platform.posix.truncate
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What is in the queue stays in it until someone takes it: across crashes, damage and other instances. */
class V352QueueIntegrityTest {
    private val dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + "queue-" + NSUUID().UUIDString)
    private val queuePath = dir.path + "/queue.jsonl"
    private val opened = mutableListOf<IosFileStorage>()

    @AfterTest
    fun cleanUp() = runBlocking<Unit> {
        opened.forEach { it.close() }
        NSFileManager.defaultManager.removeItemAtURL(dir, null)
    }

    private fun queue() = AppendOnlyQueue(dir, isTestMode = true)

    private fun storage() =
        createFileStorage(IosFileStorageConfig(diskSpaceBufferBytes = 0L), dir).also { opened += it }

    private suspend fun AppendOnlyQueue.drain() = buildList { while (true) add(dequeue() ?: break) }

    private fun setHead(value: Int) {
        @Suppress("CAST_NEVER_SUCCEEDS")
        (value.toString() as NSString).writeToFile(dir.path + "/head_pointer.txt", true, NSUTF8StringEncoding, null)
    }

    private fun damage(offset: Int, value: Int = 0) {
        val file = fopen(queuePath, "r+b")!!
        fseek(file, offset.toLong(), SEEK_SET)
        fputc(value, file)
        fclose(file)
    }

    /** Header 8 bytes; "item-N" takes 4 + 6 + 4 + 1 = 15. */
    private suspend fun fiveItems() = queue().apply { repeat(5) { enqueue("item-$it") } }

    @Test
    fun aDamagedRecord_costsOnlyItself() = runBlocking {
        val text = 8 + 15 * 2 + 5
        val length = 8 + 15 * 2
        for ((offset, value) in listOf(text to 0, length to 0, length to 200, length + 3 to 255, length to 9)) {
            fiveItems()
            damage(offset, value)
            val reopened = queue()
            reopened.enqueue("item-5")
            assertEquals(listOf(0, 1, 3, 4, 5).map { "item-$it" }, reopened.drain(), "byte $offset set to $value")
            NSFileManager.defaultManager.removeItemAtURL(dir, null)
        }
    }

    @Test
    fun aRecordCutShortByAKill_isDropped_andTheNextOneIsReadable() = runBlocking {
        for (cut in 1..14) {
            fiveItems()
            truncate(queuePath, 8L + 15 * 5 - cut)
            val reopened = queue()
            assertEquals(4, reopened.getSize())
            reopened.enqueue("new")
            assertEquals(listOf("item-0", "item-1", "item-2", "item-3", "new"), reopened.drain())
            NSFileManager.defaultManager.removeItemAtURL(dir, null)
        }
    }

    /** Before 3.5.2 a kill at the wrong moment left a head that belongs to the file before. */
    @Test
    fun aHeadBeyondTheEnd_returnsItemsAgainRatherThanNone() = runBlocking {
        fiveItems()
        setHead(6)
        assertEquals(5, queue().getSize())
        assertEquals(5, queue().drain().size)
    }

    @Test
    fun aFailedReplace_leavesTheQueueAsItWas() = runBlocking {
        val queue = fiveItems()
        queue.dequeue()
        // Makes the temporary file impossible to create.
        NSFileManager.defaultManager.createDirectoryAtPath("$queuePath.new/x", true, null, null)
        assertTrue(runCatching { queue.update { it.reversed() } }.isFailure)
        assertEquals((1..4).map { "item-$it" }, queue.drain())
    }

    @Test
    fun severalInstances_loseAndRepeatNothing() = runBlocking {
        val random = Random(7)
        val queues = List(3) { queue() }
        val expected = ArrayDeque<String>()
        repeat(1_500) { step ->
            val queue = queues[random.nextInt(3)]
            when (random.nextInt(20)) {
                in 0..9 -> "id$step-${"x".repeat(random.nextInt(40))}".let { queue.enqueue(it); expected.add(it) }
                in 10..16 -> assertEquals(expected.removeFirstOrNull(), queue.dequeue(), "step $step")
                17 -> { queue.update { it.reversed() }; expected.reverse() }
                18 -> assertEquals(expected.toList(), queue.getAllItems(), "step $step")
                else -> assertEquals(expected.size, queue.getSize(), "step $step")
            }
        }
    }

    @Test
    fun severalInstancesAtTheSameTime_loseAndRepeatNothing() = runBlocking {
        val taken = List(3) { mutableListOf<String>() }
        withTimeout(30_000) {
            repeat(3) { n ->
                val queue = queue()
                launch(Dispatchers.Default) { repeat(200) { queue.enqueue("$n-$it") } }
                launch(Dispatchers.Default) { repeat(150) { queue.dequeue()?.let(taken[n]::add) } }
                launch(Dispatchers.Default) { repeat(20) { queue.update { it.shuffled() } } }
            }
        }
        val all = taken.flatten() + queue().drain()
        assertEquals(600, all.size)
        assertEquals(600, all.toSet().size)
    }

    @Test
    fun aChainEnqueuedWhileTheQueueIsSorted_stays() = runBlocking {
        val storage = storage()
        for (round in 0 until 30) {
            val ids = List(6) { "r$round-$it" }
            for (id in ids.take(5)) enqueue(storage, id, TaskPriority.entries.random())
            val sort = launch(Dispatchers.Default) { storage.sortQueueByPriority() }
            enqueue(storage, ids[5], TaskPriority.NORMAL)
            sort.join()
            assertEquals(ids.toSet(), buildSet { while (true) add(storage.dequeueChain() ?: break) })
        }
    }

    /** The executor sorts with its own storage instance; the scheduler's must still find the chains. */
    @Test
    fun cancelByTag_findsChainsAfterAnotherInstanceSorted() = runBlocking {
        val scheduler = NativeTaskScheduler(fileStorage = storage())
        for ((i, priority) in listOf(TaskPriority.LOW, TaskPriority.NORMAL, TaskPriority.CRITICAL).withIndex()) {
            scheduler.beginWith(TaskRequest("W", priority = priority, tags = setOf("user"))).enqueue("c" + "x".repeat(i * 5))
        }
        val executorStorage = storage()
        executorStorage.sortQueueByPriority()
        scheduler.cancelByTag("user")
        withTimeout(5_000) { while (executorStorage.getActiveChainIds().any { executorStorage.chainExists(it) }) delay(20) }
        scheduler.close()
    }

    @Test
    fun theReplaceLog_doesNotGrowForever() = runBlocking {
        val storage = storage()
        val log = dir.path + "/transactions.jsonl"
        storage.enqueueChain("other") // Creates the directory.
        NSFileManager.defaultManager.createFileAtPath(log, null, null)
        truncate(log, 300L * 1024)
        storage.replaceChainAtomic("c", listOf(listOf(TaskRequest("W"))))
        assertTrue(NSFileManager.defaultManager.fileExistsAtPath("$log.1"))
        val size = NSFileManager.defaultManager.attributesOfItemAtPath(log, null)?.get("NSFileSize") as NSNumber
        assertTrue(size.longValue in 1L..2_000L, "$size")
    }

    @Test
    fun schedulerAndExecutor_useOneStorage() {
        val services = IosServiceRegistry(
            workerFactory = object : IosWorkerFactory {
                override fun createWorker(workerClassName: String) = null
            },
            config = KmpWorkManagerConfig(),
            additionalTaskIds = emptySet()
        )
        val scheduler = services.backgroundTaskScheduler as NativeTaskScheduler
        assertTrue(scheduler.fileStorage === services.chainExecutor.fileStorage)
        // Closing the executor must not take the storage from the scheduler.
        runBlocking { services.chainExecutor.close() }
        scheduler.flushPendingProgress()
    }

    /** For example before the first unlock after a restart. */
    @Test
    fun aQueueNotReadableYet_isNotFatal_andNotLost() = runBlocking {
        fiveItems()
        chmod(queuePath, 0u)
        val queue = queue()
        assertEquals(null, queue.dequeue())
        assertTrue(runCatching { queue.enqueue("new") }.isFailure)
        chmod(queuePath, 384u) // rw for the owner
        queue.enqueue("new")
        assertEquals((0..4).map { "item-$it" } + "new", queue.drain())
    }

    /** Only new work is refused when the queue or the disk is full. */
    @Test
    fun workInProgress_canAlwaysGoBack() = runBlocking {
        val storage = storage()
        storage.enqueueChain("running")
        assertEquals("running", storage.dequeueChain())
        repeat(1_000) { storage.enqueueChain("c$it") }
        assertTrue(runCatching { storage.enqueueChain("new") }.isFailure)
        storage.putBackChain("running")
        assertEquals(1_001, storage.getQueueSize())

        val full = AppendOnlyQueue(dir, isTestMode = true, minFreeDiskSpaceBytes = Long.MAX_VALUE / 2)
        assertTrue(runCatching { full.enqueue("new") }.isFailure)
        full.putBack("running")
    }

    @Test
    fun replacingAChain_queuesItOnce_andWithAFullQueueKeepsTheOldOne() = runBlocking {
        val storage = storage()
        enqueue(storage, "c", TaskPriority.LOW)
        repeat(3) { storage.replaceChainAtomic("c", listOf(listOf(TaskRequest("New")))) }
        assertEquals(1, storage.getQueueSize())
        assertEquals("New", storage.loadChainDefinition("c")!![0][0].workerClassName)

        enqueue(storage, "running", TaskPriority.LOW)
        storage.sortQueueByPriority()
        val taken = List(2) { storage.dequeueChain() }
        assertEquals(listOf<String?>("c", "running"), taken)
        repeat(1_000) { storage.enqueueChain("x$it") }
        assertTrue(runCatching { storage.replaceChainAtomic("running", listOf(listOf(TaskRequest("New")))) }.isFailure)
        assertEquals("W", storage.loadChainDefinition("running")!![0][0].workerClassName)
    }

    private suspend fun enqueue(storage: IosFileStorage, id: String, priority: TaskPriority) {
        storage.saveChainDefinition(id, listOf(listOf(TaskRequest("W", priority = priority))))
        storage.enqueueChain(id)
    }
}
