@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager.background.data.storage

import dev.brewkits.kmpworkmanager.background.data.AppendOnlyQueue
import dev.brewkits.kmpworkmanager.background.data.ChainTransaction
import dev.brewkits.kmpworkmanager.background.data.DynamicQueueConstraintSummary
import dev.brewkits.kmpworkmanager.background.data.DynamicTaskDispatcher
import dev.brewkits.kmpworkmanager.background.data.TaskRun
import dev.brewkits.kmpworkmanager.background.domain.TaskPriority
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.closeFile
import platform.Foundation.create
import platform.Foundation.fileHandleForWritingToURL
import platform.Foundation.seekToEndOfFile
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeData

/**
 * Owns the two append-only queues — the chain execution queue and the dynamic single-task
 * dispatch queue — together with their size accounting, the priority sort, and the atomic
 * chain REPLACE.
 *
 * Stage 3 of the SRP split (P1.1 — see `docs/internal/IOS_FILE_STORAGE_SPLIT.md`), and the
 * one the plan calls riskiest. `AppendOnlyQueue` is left exactly as it is; what moves here is
 * ownership of its lifecycle and of the mutexes and counters around it.
 *
 * **Why this class depends on three other stores.** `replaceChainAtomic` is not a queue
 * operation that happens to touch other data — it is a transaction across four of them
 * (marker, definition, progress, queue) that must hold `queueMutex` for its whole duration.
 * Leaving it on the façade would mean exporting `queueMutex` so the façade could hold it,
 * which puts one half of a locking invariant in one file and the other half somewhere else.
 * Keeping the transaction next to the lock it depends on is what lets the invariant below be
 * checked by reading a single file.
 *
 * @param io the shared file-I/O + coordination primitives.
 * @param backgroundScope the storage instance's scope; the queues' compaction runs on it.
 * @param isTestMode passed through to [AppendOnlyQueue].
 * @param queueDir resolves the chain queue's directory.
 * @param tasksQueueDir resolves the dynamic-task queue's directory.
 * @param transactionLogFile resolves the append-only REPLACE audit log.
 * @param maxQueueSize hard cap on either queue's depth.
 * @param definitions chain definitions + deleted markers, for the REPLACE transaction and
 * the priority sort.
 * @param progress chain progress, for the REPLACE transaction.
 * @param metadata task metadata, for the dynamic queue's constraint summary.
 */
// TooManyFunctions: 15 against a threshold of 11. Splitting further would separate
// replaceChainAtomic from the queueMutex it must hold for its whole duration, which is the
// one thing this class exists to keep together. The two queues could in principle become two
// classes, but they share the size-cap policy and the transaction touches both.
@Suppress("TooManyFunctions")
internal class ChainQueueRepository(
    private val io: StorageFileIo,
    private val backgroundScope: CoroutineScope,
    private val isTestMode: Boolean,
    private val queueDir: () -> NSURL,
    private val tasksQueueDir: () -> NSURL,
    private val transactionLogFile: () -> NSURL,
    private val maxQueueSize: Int,
    private val definitions: ChainDefinitionStore,
    private val progress: ChainProgressStore,
    private val metadata: TaskMetadataStore
) {

    /**
     * Test-only: optional delay (ms) inserted inside `enqueueChainInternal` while the
     * enqueue mutex is held, so a regression test can widen the check-then-act window
     * deterministically. Production code never reads or writes this field.
     */
    internal var testEnqueueInternalDelayMs: Long = 0L

    private val queue: AppendOnlyQueue by lazy {
        val dir = queueDir()
        io.ensureDirectoryExists(dir)
        AppendOnlyQueue(
            baseDirectoryURL = dir,
            compactionScope = backgroundScope,
            isTestMode = isTestMode
        )
    }

    private val tasksQueue: AppendOnlyQueue by lazy {
        val dir = tasksQueueDir()
        io.ensureDirectoryExists(dir)
        AppendOnlyQueue(
            baseDirectoryURL = dir,
            compactionScope = backgroundScope,
            isTestMode = isTestMode,
            // One task has one metadata file. A second entry would run a periodic task twice.
            isUnique = true
        )
    }

    // ==================== Lock-Ordering Invariant ====================
    // This class uses two coroutine mutexes for the chain queue and two for the task queue.
    // To prevent deadlock they must NEVER be acquired in conflicting orders. The only
    // permitted ordering is:
    //
    //   queueMutex  →  enqueueMutex     (replaceChainAtomic holds queueMutex, then
    //                                    acquires enqueueMutex around the
    //                                    enqueueChainInternal call so the
    //                                    check-then-act is atomic against
    //                                    concurrent enqueueChain callers)
    //
    // AppendOnlyQueue has one lock of its own, and this class's queueMutex wraps calls into
    // it, giving the outer ordering:
    //   ChainQueueRepository.queueMutex → AppendOnlyQueue.queueMutex
    //
    // ChainProgressStore's progressMutex is also in play, via replaceChainAtomic's call to
    // deleteChainProgress: the real ordering there is queueMutex → progressMutex.
    //
    // (This corrects the invariant as it was written in IosFileStorage, which claimed
    // progressMutex was "COMPLETELY INDEPENDENT" and that "no code path may hold both
    // progressMutex and queueMutex simultaneously". replaceChainAtomic has always held both.
    // The code is safe — nothing anywhere takes progressMutex before queueMutex, so no cycle
    // exists — but a rule that production code visibly violates teaches the next reader to
    // ignore the rule. The accurate statement is the ordering above.)
    //
    // IMPORTANT: any new code that acquires two of these mutexes must follow this order.
    // Acquiring in reverse order will cause a coroutine deadlock (all involved coroutines
    // suspend forever, no error is thrown, the BGTask is killed by iOS watchdog).
    // ===================================================================

    /** Protects coordinated queue operations (dequeue, replaceChainAtomic, etc.). */
    private val queueMutex = Mutex()

    /**
     * Dedicated mutex for enqueue operations to ensure atomic check-then-act
     * for the queue-size cap.
     *
     * `enqueueChain` has a check-then-act pattern: two concurrent callers could both
     * read counter = cap - 1, both pass the limit check, and both enqueue — resulting in
     * a queue over the cap. This mutex prevents that race.
     *
     * Separate from [queueMutex] to avoid deadlock: `replaceChainAtomic` holds queueMutex
     * and enqueues internally.
     */
    private val enqueueMutex = Mutex()

    // There is no tasksQueueMutex counterpart to queueMutex. One was declared alongside
    // these when the dynamic-task queue was added (ca9db14) and never acquired anywhere; it
    // sat unused in IosFileStorage until this move made detekt notice. Dropped rather than
    // carried: a mutex nobody takes is not protection, it is a claim of protection.
    private val enqueueTasksMutex = Mutex()

    /**
     * Enqueue a chain ID to the queue (thread-safe, atomic).
     *
     * Wrapped in enqueueMutex to make the check-then-act atomic.
     * Without the mutex, two concurrent callers could both read counter=999, both pass the
     * maxQueueSize check, and both enqueue — exceeding the limit by the number of
     * concurrent callers.
     *
     * Delegates to [enqueueChainInternal] which is also used by [replaceChainAtomic]
     * (under queueMutex) to avoid deadlock — enqueueMutex and queueMutex are always
     * acquired in the same order: queueMutex first, enqueueMutex second.
     */
    suspend fun enqueueChain(chainId: String) = enqueueMutex.withLock {
        enqueueChainInternal(chainId)
    }

    /**
     * Unlike [isChainPending] this looks at the queue only: a run that is ending still counts as pending,
     * and would not run what has just been appended.
     */
    suspend fun enqueueChainIfAbsent(chainId: String) = enqueueMutex.withLock {
        if (chainId !in queue.getAllItems()) enqueueChainInternal(chainId)
    }

    /**
     * Internal enqueue without enqueueMutex — called from replaceChainAtomic (under queueMutex).
     *
     * The limit is checked against the disk, because other instances and processes use the same queue.
     */
    private suspend fun enqueueChainInternal(chainId: String) {
        val currentSize = queue.getSize()

        if (currentSize >= maxQueueSize) {
            Logger.e(
                LogTags.CHAIN,
                "Queue size limit reached ($maxQueueSize). Cannot enqueue chain: $chainId"
            )
            error("Queue size limit exceeded")
        }

        // Test-only hook: widens the check-then-act window so a regression test
        // can deterministically race two enqueue paths. No-op in production.
        if (testEnqueueInternalDelayMs > 0L) {
            delay(testEnqueueInternalDelayMs)
        }

        queue.enqueue(chainId)

        Logger.v(LogTags.CHAIN, "Enqueued chain $chainId. Queue size (disk): $currentSize → ${currentSize + 1}")
    }

    /** Like [dequeueChain], for the executor: if the app is killed, [restoreInterruptedChains] puts it back. */
    suspend fun takeChain(): String? = queue.take()

    /** The chain from [takeChain] is finished, or somebody else takes care of it. */
    suspend fun finishChain(chainId: String) = queue.finish(chainId)

    /** Whether the chain is waiting in the queue or running in this process. */
    suspend fun isChainPending(chainId: String): Boolean = queue.isPending(chainId)

    /** Puts chains that were running when the app was killed back at the front of the queue. */
    suspend fun restoreInterruptedChains() {
        val restored = queue.restoreTaken()
        if (restored.isNotEmpty()) Logger.w(LogTags.CHAIN, "Resuming after the app was killed: $restored")
    }

    /** When and for what to wake up next for the chains in the queue. `null` if there are none. */
    suspend fun getNextChainWake(): ChainWake? {
        val now = (NSDate().timeIntervalSince1970 * 1000).toLong()
        var wake: ChainWake? = null
        for (chainId in queue.getAllItems()) {
            val saved = progress.loadChainProgress(chainId)
            // By the definition: the saved progress does not know of steps appended since.
            val steps = definitions.loadChainDefinition(chainId).orEmpty()
            val constraints = steps.withIndex().firstOrNull { saved?.isStepCompleted(it.index) != true }
                ?.value?.map { it.constraints }.orEmpty()
            val needsNetwork = constraints.any { it?.requiresNetwork == true || it?.requiresUnmeteredNetwork == true }
            val next = ChainWake(
                delayMs = ((saved?.retryAtMs ?: saved?.recheckAtMs ?: now) - now).coerceAtLeast(0),
                requiresNetwork = needsNetwork,
                requiresCharging = constraints.any { it?.requiresCharging == true }
            )
            wake = wake?.let {
                ChainWake(
                    minOf(it.delayMs, next.delayMs),
                    it.requiresNetwork && next.requiresNetwork,
                    it.requiresCharging && next.requiresCharging
                )
            } ?: next
            if (wake == ChainWake(0, requiresNetwork = false, requiresCharging = false)) return wake
        }
        return wake
    }

    /** Returns a chain that was taken with [takeChain]. Not subject to the limits for new ones. */
    suspend fun putBackChain(chainId: String) = queue.putBack(chainId)

    /** Returns a task that was taken with [takeTask]. Not subject to the limits for new ones. */
    suspend fun putBackTask(id: String) = tasksQueue.putBack(id)

    /** The first chain in the queue, now taken out of it, or `null` if there is none. */
    suspend fun dequeueChain(): String? = queue.dequeue().also { Logger.v(LogTags.CHAIN, "Dequeued chain: $it") }

    /**
     * Enqueue a task ID to the tasks queue (thread-safe, atomic).
     */
    suspend fun enqueueTask(id: String) = enqueueTasksMutex.withLock {
        val currentSize = tasksQueue.getSize()

        if (currentSize >= maxQueueSize) {
            Logger.e(
                LogTags.SCHEDULER,
                "Tasks queue size limit reached ($maxQueueSize). Cannot enqueue task: $id"
            )
            error("Tasks queue size limit exceeded")
        }

        tasksQueue.enqueue(id)

        Logger.v(LogTags.SCHEDULER, "Enqueued task $id. Tasks queue size (disk): $currentSize → ${currentSize + 1}")
    }

    /** The first task in the tasks queue, now taken out of it, or `null` if there is none. */
    suspend fun dequeueTask(): String? = tasksQueue.dequeue().also { Logger.v(LogTags.SCHEDULER, "Dequeued task: $it") }

    /** Like [dequeueTask], for the dispatcher: if the app is killed, [restoreInterruptedTasks] puts it back. */
    suspend fun takeTask(): String? = tasksQueue.take()

    /** The run of a task from [takeTask] is over. */
    suspend fun finishTask(id: String) = tasksQueue.finish(id)

    /** Whether the task is waiting in the queue or running in this process. */
    suspend fun isTaskPending(id: String): Boolean = tasksQueue.isPending(id)

    /** Puts tasks that were running when the app was killed back at the front of the queue. */
    suspend fun restoreInterruptedTasks() {
        val restored = tasksQueue.restoreTaken()
        if (restored.isNotEmpty()) Logger.w(LogTags.SCHEDULER, "Resuming after the app was killed: $restored")
    }

    /**
     * True if [id] is currently sitting in the dynamic-task queue (dequeued only right
     * before [DynamicTaskDispatcher] executes it, and re-enqueued on retry/backoff/
     * constraint deferral). Used by [NativeTaskScheduler.observeTaskState] to distinguish
     * "waiting for the master dispatcher to pick it up" from "already dequeued" for a
     * dynamic-queue task — the latter is the closest signal available to "likely executing"
     * that doesn't require a live registry (see that method's KDoc for the full caveat).
     *
     * O(N) on queue size (bounded by [maxQueueSize]), same cost class as
     * [getDynamicQueueConstraintSummary] — acceptable since this is a diagnostic/observability
     * read, not called from a hot path.
     */
    internal suspend fun isTaskInDynamicQueue(id: String): Boolean = tasksQueue.getAllItems().contains(id)

    /** Every task id waiting in the dynamic-task queue, or `null` if some could not be read. */
    internal suspend fun getQueuedTaskIds(): List<String>? =
        tasksQueue.readAll()?.let { items -> items.filterNotNull().takeIf { it.size == items.size } }

    /** Tasks waiting, from disk: other instances and processes use the same queue. */
    suspend fun getTasksQueueSize(): Int = tasksQueue.getSize()

    /**
     * Get current queue size — always reads from disk for correctness.
     *
     * Other IosFileStorage instances and processes use the same queue.
     */
    suspend fun getQueueSize(): Int = queue.getSize()

    /**
     * Aggregate light/network profile of every task currently sitting in the dynamic-task
     * queue. Lets the master dispatcher be scheduled with constraints that actually match
     * what's pending, instead of always requesting an unconstrained `BGProcessingTask`.
     * See docs/ios-dynamic-task-scheduling.md § 5.
     *
     * Always reads from disk (like [getQueueSize]) — the same multi-instance staleness
     * concern applies, and this is called once per master-dispatcher schedule decision,
     * not per task, so the extra I/O is acceptable.
     *
     * **Performance**: O(N) on queue size (bounded by [maxQueueSize]) — one metadata
     * read per pending task.
     */
    internal suspend fun getDynamicQueueConstraintSummary(): DynamicQueueConstraintSummary {
        // Without metadata the task was cancelled. There is nothing to wake up for.
        val tasks = tasksQueue.getAllItems().mapNotNull {
            metadata.loadTaskMetadata(it, periodic = true) ?: metadata.loadTaskMetadata(it, periodic = false)
        }
        val wakeTimes = tasks.map { TaskRun.wakeAtMs(it) }
        return DynamicQueueConstraintSummary(
            pendingCount = tasks.size,
            heavyCount = tasks.count { it["isHeavyTask"] == "true" },
            networkRequiredCount = tasks.count {
                it["requiresNetwork"] == "true" || it[DynamicTaskDispatcher.META_REQUIRES_UNMETERED_NETWORK] == "true"
            },
            chargingRequiredCount = tasks.count { it["requiresCharging"] == "true" },
            earliestBackoffFloorMs = if (null in wakeTimes) null else wakeTimes.filterNotNull().minOrNull()
        )
    }

    /**
     * Sort the execution queue by task priority (highest first).
     *
     * CRITICAL and HIGH priority chains then run before NORMAL and LOW ones within the same BGTask
     * window. A chain counts with its highest task; equal ones keep their order. An id that is queued
     * more than once, as after a REPLACE, keeps only its first place.
     *
     * Chains enqueued meanwhile stay in the queue: the order is applied to what it holds at that
     * moment, in one step. They count as NORMAL, because their definition was not looked at yet.
     *
     */
    suspend fun sortQueueByPriority() {
        val weights = queue.getAllItems().distinct().associateWith { chainId ->
            definitions.loadChainDefinition(chainId)?.flatten()?.maxOfOrNull { it.priority.weight }
        }
        queue.update { items ->
            items.distinct().sortedByDescending { weights[it] ?: TaskPriority.NORMAL.weight }
        }
    }

    /**
     * Replace chain atomically
     *
     * **Problem:** Old REPLACE implementation had TOCTOU race condition:
     * 1. Mark deleted
     * 2. Delete old files
     * 3. Save new definition
     * 4. Enqueue async ← **GAP** - another thread could enqueue duplicate
     *
     * **Solution:** Atomic transaction with queue mutex:
     * - All steps under single queueMutex.withLock
     * - Synchronous enqueue (no async gap)
     * - Transaction log for debugging
     *
     * @param chainId Chain ID to replace
     * @param newSteps New chain steps
     * @throws Exception if transaction fails (rollback automatic via mutex)
     */
    // TooGenericExceptionCaught, here and in logTransaction: verbatim moves whose findings
    // were baselined at the old location. Both are deliberate — the transaction logs whatever
    // went wrong and rethrows, and the audit log swallows everything because a failed audit
    // write must not fail the operation it was auditing.
    @Suppress("TooGenericExceptionCaught")
    suspend fun replaceChainAtomic(
        chainId: String,
        newSteps: List<List<TaskRequest>>
    ) = queueMutex.withLock {
        val txn = ChainTransaction(
            chainId = chainId,
            action = "REPLACE",
            timestamp = (NSDate().timeIntervalSince1970 * 1000).toLong(),
            succeeded = false
        )

        Logger.i(LogTags.CHAIN, "🔄 Atomic REPLACE transaction started for chain $chainId")

        try {
            // Before the old chain is touched: with a full queue it stays as it is.
            check(chainId in queue.getAllItems() || queue.getSize() < maxQueueSize) { "Queue size limit exceeded" }

            // Step 1: Mark as deleted (prevent concurrent execution)
            definitions.markChainAsDeleted(chainId)

            // Step 2: Delete old files
            definitions.deleteChainDefinition(chainId)
            progress.deleteChainProgress(chainId)

            // Step 3: Save new definition
            definitions.saveChainDefinition(chainId, newSteps)

            // Step 4: Enqueue under enqueueMutex INSIDE queueMutex (the documented
            // lock order: queueMutex first, enqueueMutex second — never the reverse).
            //
            // History: previously called `enqueueChainInternal(chainId)` directly,
            // bypassing enqueueMutex entirely. That left a window where a concurrent
            // [enqueueChain] caller (holding enqueueMutex but not queueMutex) and this
            // REPLACE could both read size = maxQueueSize - 1, both pass the limit
            // check, and both enqueue — exceeding the queue cap by 1+ per concurrent
            // caller. Cap drift causes downstream "Queue size limit exceeded" errors
            // that surface far from this site. The fix: acquire enqueueMutex here so
            // the check-then-act inside [enqueueChainInternal] is observed atomically.
            // Not needed if the old chain is still waiting: its place now stands for the new one.
            enqueueMutex.withLock {
                if (chainId !in queue.getAllItems()) enqueueChainInternal(chainId)
            }

            // Step 5: Log successful transaction
            val successTxn = txn.copy(succeeded = true)
            logTransaction(successTxn)

            Logger.i(LogTags.CHAIN, "✅ Atomic REPLACE transaction completed for chain $chainId")

        } catch (e: Exception) {
            // Log failed transaction
            val failedTxn = txn.copy(succeeded = false, error = e.message)
            logTransaction(failedTxn)

            Logger.e(LogTags.CHAIN, "❌ Atomic REPLACE transaction failed for chain $chainId", e)
            throw e
        }
    }

    /**
     * Log transaction for debugging.
     * Append-only log for auditing chain operations.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun logTransaction(txn: ChainTransaction) {
        try {
            val logFile = transactionLogFile()
            val json = Json.encodeToString(txn)
            val line = "$json\n"

            val path = logFile.path ?: return

            val attributes = io.fileManager.attributesOfItemAtPath(path, null)
            val size = (attributes?.get(NSFileSize) as? NSNumber)?.longValue ?: 0L
            if (size > MAX_TRANSACTION_LOG_BYTES) {
                io.fileManager.removeItemAtPath("$path.1", null)
                io.fileManager.moveItemAtPath(path, "$path.1", null)
            }

            // Create if doesn't exist (outside coordinated block for efficiency)
            if (!io.fileManager.fileExistsAtPath(path)) {
                io.fileManager.createFileAtPath(path, null, null)
            }

            io.coordinated(logFile, write = true) { safeUrl ->
                memScoped {
                    val errorPtr = alloc<ObjCObjectVar<NSError?>>()
                    val fileHandle = NSFileHandle.fileHandleForWritingToURL(safeUrl, errorPtr.ptr)

                    if (fileHandle == null) {
                        val error = errorPtr.value
                        Logger.w(
                            LogTags.CHAIN,
                            "Failed to open transaction log: ${error?.localizedDescription}"
                        )
                        return@coordinated  // Non-critical, skip logging
                    }

                    try {
                        fileHandle.seekToEndOfFile()
                        fileHandle.writeData(line.toNSData())
                    } finally {
                        try {
                            fileHandle.closeFile()
                        } catch (e: Exception) {
                            Logger.w(LogTags.CHAIN, "Error closing transaction log file handle", e)
                        }
                    }
                }
            }

            Logger.d(
                LogTags.CHAIN,
                "Transaction logged: ${txn.action} - " +
                    (if (txn.succeeded) "SUCCESS" else "FAILED")
            )
        } catch (e: Exception) {
            Logger.w(LogTags.CHAIN, "Failed to log transaction (non-critical)", e)
        }
    }

    /**
     * Returns all chain IDs currently active in the queue (not yet dequeued).
     *
     * Reads the live queue from disk. Used by stress tests to verify queue
     * integrity without relying on getQueueSize() which counts physical entries
     * including logically-deleted REPLACE residues.
     */
    suspend fun getActiveChainIds(): List<String> = queue.getAllItems()

    /**
     * Scans all chain IDs currently in the execution queue and returns those whose
     * definition contains at least one task matching [workerClassName] OR whose
     * [TaskRequest.tags] contains [tag].
     *
     * Either [workerClassName] or [tag] may be null — omitting both returns an empty list.
     *
     * **Performance:** O(N × S) where N = queue depth and S = average steps per chain.
     * This is a fire-and-forget maintenance path, not on the hot execution path.
     */
    suspend fun findChainIdsByWorkerOrTag(
        workerClassName: String? = null,
        tag: String? = null
    ): List<String> {
        if (workerClassName == null && tag == null) return emptyList()
        val allChainIds = queue.getAllItems()
        return allChainIds.filter { chainId ->
            val steps = definitions.loadChainDefinition(chainId) ?: return@filter false
            steps.flatten().any { task ->
                (workerClassName != null && task.workerClassName == workerClassName) ||
                (tag != null && tag in task.tags)
            }
        }
    }

    /** Converts a UTF-8 string to NSData using byte-array encoding (not char count). */
    private fun String.toNSData(): NSData {
        val bytes = this.encodeToByteArray()
        return bytes.usePinned { pinned ->
            NSData.create(
                bytes = pinned.addressOf(0),
                length = bytes.size.toULong()
            )
        }
    }

    private companion object {
        /** Keep the REPLACE log below about twice this size. */
        const val MAX_TRANSACTION_LOG_BYTES = 256L * 1024
    }
}

/**
 * What to ask iOS for so that at least one chain can run. The constraints are only those that all of
 * them have: a chain without them must not wait for them.
 */
internal data class ChainWake(val delayMs: Long, val requiresNetwork: Boolean, val requiresCharging: Boolean)
