package dev.brewkits.kmpworkmanager.background.data

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The chains running in this process, whichever [ChainExecutor] runs them, so that
 * [NativeTaskScheduler] can stop one that is replaced or cancelled.
 */
internal object ChainJobRegistry {
    private class Entry(val job: Job, var isTakenOver: Boolean = false)

    private val mutex = Mutex()
    private val running = mutableMapOf<String, Entry>()

    /** Stops an earlier run of the same chain first: two at a time would both do the same steps. */
    suspend fun register(chainId: String, job: Job) {
        while (true) {
            val earlier = mutex.withLock {
                val entry = running[chainId]
                if (entry == null || entry.job === job) running[chainId] = Entry(job) else entry.isTakenOver = true
                entry?.job?.takeIf { it !== job }
            } ?: return
            earlier.cancelAndJoin()
            mutex.withLock { if (running[chainId]?.job === earlier) running.remove(chainId) }
        }
    }

    /** Returns whether [cancel] or a later run stopped this one, which then decides what becomes of the chain. */
    suspend fun unregister(chainId: String, job: Job): Boolean = mutex.withLock {
        val entry = running[chainId]?.takeIf { it.job === job } ?: return@withLock false
        running.remove(chainId)
        entry.isTakenOver
    }

    /**
     * Stops the chain and waits until it has, because the caller writes the same files next. The chain
     * does not go back to the queue by itself.
     */
    suspend fun cancel(chainId: String) {
        val job = mutex.withLock { running[chainId]?.also { it.isTakenOver = true }?.job }
        job?.cancelAndJoin()
    }

    /** True if the chain is being executed right now, as opposed to waiting in the queue. */
    suspend fun isActive(chainId: String): Boolean = mutex.withLock { running[chainId]?.job?.isActive == true }
}
