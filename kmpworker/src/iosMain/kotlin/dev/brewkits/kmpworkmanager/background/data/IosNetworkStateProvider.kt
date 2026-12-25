package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.background.domain.IosNetworkReachability

/**
 * Provider interface for querying current network state on iOS.
 * Abstracted to decouple Native C-interop logic from Business Logic and to enable
 * mock testing.
 */
interface IosNetworkStateProvider {
    /**
     * Returns true if the device is currently using a cellular/mobile data connection.
     * Must return false on error or if indeterminate to avoid silently blocking legitimate work.
     */
    fun isNetworkCellular(): Boolean

    /** Returns true if there is a network connection, or if that is not known. */
    fun isNetworkAvailable(): Boolean = true
}

/** The state of the device, from `NWPathMonitor`. */
class DefaultIosNetworkStateProvider : IosNetworkStateProvider {

    /** Also true on a personal hotspot, which costs the same. */
    override fun isNetworkCellular(): Boolean = IosNetworkReachability.isMetered()

    override fun isNetworkAvailable(): Boolean = IosNetworkReachability.isReachable()
}
