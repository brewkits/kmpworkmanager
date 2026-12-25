package dev.brewkits.kmpworkmanager.background.domain

import kotlin.concurrent.AtomicInt
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Network.nw_path_get_status
import platform.Network.nw_path_is_expensive
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfied
import platform.darwin.dispatch_get_global_queue
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT

/**
 * Real network reachability for iOS, backed by `NWPathMonitor` (Network.framework, iOS 12+).
 *
 * Replaces the previous hardcoded `checkNetworkReachability() = true` placeholder
 * (issue #40). A single process-wide monitor runs on a background GCD queue and updates
 * [snapshot] whenever the OS reports a path change; [isReachable] reads that snapshot —
 * a non-blocking O(1) call suitable for the synchronous diagnostics path.
 *
 * Self-contained: no Swift bridge required. Until the monitor delivers its first update,
 * [isReachable] returns `true` (conservative — matches the old placeholder's optimism so
 * a not-yet-warmed monitor never spuriously reports "offline").
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosNetworkReachability {

    // 1 = reachable, 0 = not reachable. Seeded to 1 (see KDoc).
    private val reachable = AtomicInt(1)

    // 1 = cellular or a personal hotspot. 0 until known, so that work is not held back for nothing.
    private val metered = AtomicInt(0)

    private val monitor by lazy {
        nw_path_monitor_create().also { m ->
            nw_path_monitor_set_update_handler(m) { path ->
                val satisfied = nw_path_get_status(path) == nw_path_status_satisfied
                reachable.value = if (satisfied) 1 else 0
                metered.value = if (satisfied && nw_path_is_expensive(path)) 1 else 0
            }
            nw_path_monitor_set_queue(m, dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u))
            nw_path_monitor_start(m)
        }
    }

    /**
     * Starts watching the network. Called when the library starts, because the first answer takes a
     * moment. Not in tests: the update handler outlives them, which Kotlin/Native reports as a crash of
     * the whole test process.
     */
    fun start() {
        if (!dev.brewkits.kmpworkmanager.utils.IosTestEnvironment.isTestEnvironment) monitor
    }

    fun isReachable(): Boolean {
        start()
        return reachable.value == 1
    }

    /** Whether the connection costs money: cellular, or the personal hotspot of another device. */
    fun isMetered(): Boolean {
        start()
        return metered.value == 1
    }
}
