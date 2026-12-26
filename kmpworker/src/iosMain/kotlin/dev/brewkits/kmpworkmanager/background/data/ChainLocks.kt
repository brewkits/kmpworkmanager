package dev.brewkits.kmpworkmanager.background.data

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.sync.Mutex

/**
 * One lock per chain, for all [IosFileStorage] instances of the process. Whoever changes what a chain
 * consists of, or ends it, holds it: otherwise steps appended while the chain ends would be lost.
 *
 * Nobody may wait for a run of the chain while holding it, because a run that is ending takes it.
 * Order: this lock, then the locks of the queue.
 */
internal object ChainLocks {
    // Never removed: whoever removes one cannot know that nobody is about to use it.
    private val locks = atomic(emptyMap<String, Mutex>())

    fun of(key: String): Mutex {
        locks.value[key]?.let { return it }
        val new = Mutex()
        locks.update { if (key in it) it else it + (key to new) }
        return locks.value.getValue(key)
    }
}
