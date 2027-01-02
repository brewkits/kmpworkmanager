package dev.brewkits.kmpworkmanager.background.data

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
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
    private val locks = HashMap<String, Mutex>()
    private val guard = SynchronizedObject()

    fun of(key: String): Mutex = synchronized(guard) { locks.getOrPut(key) { Mutex() } }

    // Counts how often the chain was replaced, cancelled or started anew. A run that began before
    // that works on a chain that is gone, also if [ChainJobRegistry] could not stop it.
    private val generations = HashMap<String, Int>()

    fun generation(key: String): Int = synchronized(guard) { generations[key] ?: 0 }

    fun newGeneration(key: String) {
        synchronized(guard) { generations[key] = (generations[key] ?: 0) + 1 }
    }
}
