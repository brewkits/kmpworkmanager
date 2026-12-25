@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSLock
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference

/**
 * First-in, first-out queue of strings on disk.
 *
 * ```
 * queue/
 * ├── queue.jsonl       # Records, only ever appended to or replaced as a whole. See [QueueFile]
 * ├── head_pointer.txt  # Index of the first record that was not taken yet
 * └── taken/            # An empty file for each item that someone works on. See [take]
 * ```
 *
 * Enqueue and dequeue cost the same however long the queue is: the positions of the records are kept in
 * memory, and only what was added since is read from disk. [compact] drops the records already taken.
 *
 * **Several users.** The scheduler and the executor each have an instance, and with an App Group an
 * extension has another in its own process. Every operation therefore holds a lock that all instances
 * in this process share, plus the file coordination lock between processes, always on the queue file,
 * and first checks what it remembers against the disk.
 *
 * **Losing nothing.** Where an operation needs two writes, a crash between them may make the queue
 * return an item again, never skip one. Its users cope with that: a finished chain or task has no
 * definition any more. A damaged record costs only that record.
 */
@Suppress("TooManyFunctions")
internal class AppendOnlyQueue(
    private val baseDirectoryURL: NSURL,
    private val compactionScope: CoroutineScope = CoroutineScope(SupervisorJob() + IosDispatchers.IO),
    private val isTestMode: Boolean = false,
    private val minFreeDiskSpaceBytes: Long = 50_000_000L,
    /** An item that is already waiting is not added a second time. */
    private val isUnique: Boolean = false
) {
    private val directory = baseDirectoryURL.path ?: error("Queue directory has no path")
    private val queueURL = NSURL.fileURLWithPath("$directory/queue.jsonl")
    private val headPath = "$directory/head_pointer.txt"
    private val takenDirectory = "$directory/taken"
    private val file = QueueFile("$directory/queue.jsonl")
    private val mutex = mutexFor(directory)
    private val isCompacting = AtomicInt(0)

    private var isSetUp = false

    init {
        // Not under the lock, because a constructor cannot suspend. Safe all the same: an instance that
        // is already working on this directory has been through here, which leaves nothing to do.
        setUpLock.lock()
        try {
            setUp()
        } catch (e: QueueFileException) {
            // Before the first unlock after a restart, for example. The next operation tries again.
            Logger.e(LogTags.QUEUE, "Queue not readable yet", e)
        } finally {
            setUpLock.unlock()
        }
    }

    private fun setUp() {
        createDirectory()
        val files = NSFileManager.defaultManager
        // Written by versions before 3.5.2 and never needed: positions are quick to find again.
        files.removeItemAtPath("$directory/queue.index", null)
        file.legacyLines()?.let { lines ->
            Logger.i(LogTags.QUEUE, "Converting the queue from the text format")
            file.replaceWith(lines.drop(readHead() ?: 0), beforeSwap = { writeHead(0) })
        }
        if (files.fileExistsAtPath(file.path) && !files.fileExistsAtPath(headPath)) writeHead(0)
        isSetUp = true
    }

    suspend fun enqueue(item: String) {
        locked(write = true) {
            checkDiskSpace(item.length.toLong())
            add(item)
        }
    }

    /** Like [enqueue] for an item that was already accepted once, so it is not refused when space is low. */
    suspend fun putBack(item: String) = withContext(NonCancellable) {
        locked(write = true) {
            add(item)
            forgetTaken(item)
        }
    }

    /** The work on an item from [take] is over. */
    suspend fun finish(item: String) = withContext(NonCancellable) { locked(write = true) { forgetTaken(item) } }

    /** Whether the item is waiting in the queue or somebody in this process works on it. */
    suspend fun isPending(item: String): Boolean =
        locked(write = false) { "$directory $item" in taken.value || item in file.readFrom(head()) }

    /**
     * Puts the items that a process had taken when it ended back at the front. Returns them.
     */
    suspend fun restoreTaken(): List<String> = locked(write = true) {
        val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(takenDirectory, null).orEmpty()
        val left = names.map { (it as String).removeSuffix(TAKEN_SUFFIX).decodeFromPathComponent() }
            .filter { "$directory $it" !in taken.value }
        if (left.isNotEmpty()) {
            val waiting = file.readFrom(head()).filterNotNull()
            val missing = left - waiting.toSet()
            if (missing.isNotEmpty()) replace(missing + waiting)
            left.forEach { forgetTaken(it) }
            missing
        } else {
            left
        }
    }

    /** Written before the head moves on, so that at every moment the item is in the queue or here. */
    private fun recordTaken(item: String) {
        val files = NSFileManager.defaultManager
        files.createDirectoryAtPath(takenDirectory, true, null, null)
        if (!files.createFileAtPath(takenPath(item), null, null)) {
            Logger.w(LogTags.QUEUE, "Cannot record that $item is taken. It is lost if the app is killed now.")
        }
        taken.update { it + "$directory $item" }
    }

    private fun forgetTaken(item: String) {
        NSFileManager.defaultManager.removeItemAtPath(takenPath(item), null)
        taken.update { it - "$directory $item" }
    }

    // With a suffix, because an id may be a name that the file system reserves, such as "..".
    private fun takenPath(item: String) = "$takenDirectory/${item.encodeAsPathComponent()}$TAKEN_SUFFIX"

    private fun add(item: String) {
        // Not the queue this head belongs to: the file was removed or replaced by something unreadable.
        if (file.count == 0) writeHead(0)
        if (isUnique && item in file.readFrom(head())) return
        file.append(item)
    }

    /**
     * The oldest item, or `null` if there is none or the queue cannot be read right now.
     *
     * Not cancellable: otherwise a caller cancelled at the wrong moment would get an exception instead
     * of the item, which is no longer in the queue by then.
     */
    suspend fun dequeue(): String? = next(keepRecord = false)

    /**
     * Like [dequeue], for work that must survive the end of the process. Until [finish] or [putBack] is
     * called for the item, a later process gets it back with [restoreTaken].
     */
    suspend fun take(): String? = next(keepRecord = true)

    private suspend fun next(keepRecord: Boolean): String? = try {
        withContext(NonCancellable) { locked(write = true) { removeFirst(keepRecord) } }
    } catch (e: QueueFileException) {
        Logger.e(LogTags.QUEUE, "Queue not readable, leaving it as it is", e)
        null
    }

    private fun removeFirst(keepRecord: Boolean): String? {
        val head = head()
        for (index in head until file.count) {
            val item = file.read(index)
            if (item == null) {
                Logger.e(LogTags.QUEUE, "Skipping damaged record $index")
                continue
            }
            if (keepRecord) recordTaken(item)
            writeHead(index + 1)
            if (shouldCompact(index + 1)) scheduleCompaction()
            return item
        }
        if (head < file.count) writeHead(file.count)
        return null
    }

    /** Items left, including damaged records. 0 if the queue cannot be read right now. */
    suspend fun getSize(): Int = try {
        locked(write = false) { file.count - head() }
    } catch (e: QueueFileException) {
        Logger.e(LogTags.QUEUE, "Queue not readable", e)
        0
    }

    /** The readable items, oldest first. Empty if the queue cannot be read right now. */
    suspend fun getAllItems(): List<String> = readAll().orEmpty().filterNotNull()

    /**
     * What is left in the queue, with `null` for each damaged record; or `null` if the queue cannot be
     * read. For callers that would delete what they do not find here.
     */
    suspend fun readAll(): List<String?>? = try {
        locked(write = false) { file.readFrom(head()) }
    } catch (e: QueueFileException) {
        Logger.e(LogTags.QUEUE, "Queue not readable", e)
        null
    }

    /**
     * Replaces the items by the result of [transform]. Nothing can be added or taken meanwhile, so what
     * is not in the result was left out on purpose.
     */
    suspend fun update(transform: (List<String>) -> List<String>) = locked(write = true) {
        val items = file.readFrom(head()).filterNotNull()
        val updated = transform(items)
        if (updated != items) replace(updated)
    }

    suspend fun resetQueue() = locked(write = true) { replace(emptyList()) }

    /** Stops the background compaction. */
    fun shutdown() = compactionScope.cancel()

    /**
     * The head goes back to 0 before the swap. A crash in between returns the items already taken
     * again; the other order would skip as many items of the new file as the old head says.
     */
    private fun replace(items: List<String>) {
        val head = readHead() ?: 0
        try {
            file.replaceWith(items.asSequence(), beforeSwap = { writeHead(0) })
        } catch (e: QueueFileException) {
            writeHead(head)
            throw e
        }
    }

    private fun shouldCompact(head: Int): Boolean {
        val done = head.toDouble() / file.count
        return head > MIN_COMPACTION && done >= COMPACTION_RATIO ||
            file.bytes > LARGE_FILE_BYTES && head > MIN_COMPACTION_LARGE && done >= COMPACTION_RATIO_LARGE
    }

    @Suppress("TooGenericExceptionCaught") // Compaction only saves space; the next one can try again.
    private fun scheduleCompaction() {
        if (!isCompacting.compareAndSet(0, 1)) return
        compactionScope.launch {
            try {
                locked(write = true) { replace(file.readFrom(head()).filterNotNull()) }
            } catch (e: Exception) {
                Logger.w(LogTags.QUEUE, "Queue compaction failed: ${e.message}")
            } finally {
                isCompacting.value = 0
            }
        }
    }

    private suspend fun <T> locked(write: Boolean, block: () -> T): T = withContext(Dispatchers.Default) {
        mutex.withLock {
            IosFileCoordinator.coordinate(queueURL, write, isTestMode) {
                if (!isSetUp) setUp()
                file.refresh()
                block()
            }
        }
    }

    /**
     * A head beyond the end belongs to an earlier file: before 3.5.2 a crash could leave one behind.
     * Starting over repeats items, keeping it would skip all of them.
     */
    private fun head(): Int {
        val head = readHead() ?: throw QueueFileException("Cannot read $headPath")
        return if (head in 0..file.count) head else 0
    }

    /** `null` if the file is there but cannot be read, for example before the first unlock after a restart. */
    private fun readHead(): Int? {
        if (!NSFileManager.defaultManager.fileExistsAtPath(headPath)) return 0
        val content = NSString.stringWithContentsOfFile(headPath, NSUTF8StringEncoding, null) ?: return null
        return content.trim().toIntOrNull() ?: 0
    }

    private fun writeHead(index: Int) {
        @Suppress("CAST_NEVER_SUCCEEDS")
        val content = index.toString() as NSString
        if (!content.writeToFile(headPath, atomically = !isTestMode, NSUTF8StringEncoding, null)) {
            throw QueueFileException("Cannot write $headPath")
        }
    }

    private fun createDirectory() {
        val files = NSFileManager.defaultManager
        if (files.fileExistsAtPath(directory)) return
        // Tasks run while the device is locked, so the files must be readable then.
        val protection = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication)
        val created = files.createDirectoryAtPath(directory, true, protection.takeIf { !isTestMode }, null) ||
            files.createDirectoryAtPath(directory, true, null, null)
        check(created) { "Cannot create the queue directory $directory" }
    }

    private fun checkDiskSpace(requiredBytes: Long) = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        val attributes = NSFileManager.defaultManager.attributesOfFileSystemForPath(directory, error.ptr)
        if (attributes == null) {
            Logger.w(LogTags.QUEUE, "Cannot read free disk space: ${error.value?.localizedDescription}")
            return@memScoped
        }
        val free = (attributes[NSFileSystemFreeSize] as? NSNumber)?.longValue ?: 0L
        val required = requiredBytes + minFreeDiskSpaceBytes
        if (free < required) {
            Logger.e(LogTags.QUEUE, "Insufficient disk space: $free bytes free, $required required")
            throw InsufficientDiskSpaceException(required, free)
        }
    }

    private companion object {
        /** What this process works on. An item in the directory but not here is from an earlier process. */
        val taken = atomic(emptySet<String>())

        const val TAKEN_SUFFIX = ".taken"

        /** Drop the records already taken once there are this many and they are most of the file. */
        const val MIN_COMPACTION = 100
        const val COMPACTION_RATIO = 0.8

        // Sooner if the file is large.
        const val LARGE_FILE_BYTES = 5L * 1024 * 1024
        const val MIN_COMPACTION_LARGE = 50
        const val COMPACTION_RATIO_LARGE = 0.2

        val setUpLock = NSLock()
        val mutexes = AtomicReference<Map<String, Mutex>>(emptyMap())

        /** One lock per directory, however many instances use it. */
        fun mutexFor(directory: String): Mutex {
            while (true) {
                val known = mutexes.value
                known[directory]?.let { return it }
                val mutex = Mutex()
                if (mutexes.compareAndSet(known, known + (directory to mutex))) return mutex
            }
        }
    }
}
