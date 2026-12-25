@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.background.domain.BackoffPolicy
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.SystemConstraint
import platform.Foundation.NSProcessInfo
import platform.Foundation.lowPowerModeEnabled
import platform.UIKit.UIDevice
import platform.UIKit.UIDeviceBatteryState

/**
 * Stamps the subset of [Constraints] that only the dispatch-time [StandaloneConstraintGuard]
 * can enforce (BGTaskScheduler has no OS-level flag for them) into a standalone task's
 * persisted metadata. Only written when non-default, matching the convention already used
 * for tags/deadlines in this metadata map — existing metadata files stay byte-identical for
 * callers that never touch these fields.
 */
internal fun MutableMap<String, String>.putStandaloneConstraintMetadata(constraints: Constraints) {
    if (constraints.requiresUnmeteredNetwork) {
        put(DynamicTaskDispatcher.META_REQUIRES_UNMETERED_NETWORK, "true")
    }
    if (SystemConstraint.REQUIRE_BATTERY_NOT_LOW in constraints.systemConstraints) {
        put(DynamicTaskDispatcher.META_REQUIRES_BATTERY_NOT_LOW, "true")
    }
    if (SystemConstraint.ALLOW_LOW_BATTERY in constraints.systemConstraints) {
        put(DynamicTaskDispatcher.META_ALLOW_LOW_BATTERY, "true")
    }
    if (constraints.backoffPolicy != BackoffPolicy.EXPONENTIAL) {
        put(DynamicTaskDispatcher.META_BACKOFF_POLICY, constraints.backoffPolicy.name)
    }
    if (constraints.backoffDelayMs != 30_000L) {
        put(DynamicTaskDispatcher.META_BACKOFF_DELAY_MS, "${constraints.backoffDelayMs}")
    }
}

/**
 * Rebuilds a [Constraints] instance from a standalone task's persisted metadata — the inverse
 * of [putStandaloneConstraintMetadata]. Used when a task must be re-submitted via
 * `scheduler.enqueue()` (the static-Info.plist-identifier retry path in
 * `IosBackgroundTaskHandler.handleOneTimeTaskResult`), so a retry doesn't silently drop
 * `requiresUnmeteredNetwork`/`systemConstraints`/backoff fields that a plain
 * `Constraints(requiresNetwork = ..., requiresCharging = ..., isHeavyTask = ...)` would.
 */
internal fun reconstructConstraintsFromMetadata(rawMeta: Map<String, String>): Constraints {
    val systemConstraints = buildSet {
        if (rawMeta[DynamicTaskDispatcher.META_REQUIRES_BATTERY_NOT_LOW] == "true") {
            add(SystemConstraint.REQUIRE_BATTERY_NOT_LOW)
        }
        if (rawMeta[DynamicTaskDispatcher.META_ALLOW_LOW_BATTERY] == "true") {
            add(SystemConstraint.ALLOW_LOW_BATTERY)
        }
    }
    val backoffPolicy = rawMeta[DynamicTaskDispatcher.META_BACKOFF_POLICY]
        ?.let { runCatching { BackoffPolicy.valueOf(it) }.getOrNull() }
        ?: BackoffPolicy.EXPONENTIAL
    val backoffDelayMs = rawMeta[DynamicTaskDispatcher.META_BACKOFF_DELAY_MS]?.toLongOrNull() ?: 30_000L

    return Constraints(
        requiresNetwork = rawMeta["requiresNetwork"] == "true",
        requiresUnmeteredNetwork = rawMeta[DynamicTaskDispatcher.META_REQUIRES_UNMETERED_NETWORK] == "true",
        requiresCharging = rawMeta["requiresCharging"] == "true",
        isHeavyTask = rawMeta["isHeavyTask"] == "true",
        backoffPolicy = backoffPolicy,
        backoffDelayMs = backoffDelayMs,
        systemConstraints = systemConstraints,
        // Without this, a dedicated-identifier task's custom maxRetries survives only its
        // FIRST retry: handleOneTimeTaskResult re-submits via scheduler.enqueue(reconstructed
        // constraints), which re-derives metadata from the Constraints it's given — dropping
        // back to the -1 default here would silently erase the caller's cap from the freshly
        // written metadata, reverting subsequent attempts to DEFAULT_ATTEMPT_CAP.
        maxRetries = rawMeta[DynamicTaskDispatcher.META_MAX_RETRIES]?.toIntOrNull() ?: -1
    )
}

/**
 * Checks the constraints of a task right before it runs, because `BGTaskScheduler` knows only network
 * and power, and only for the BGTask as a whole, not for the tasks run in it.
 */
internal object StandaloneConstraintGuard {

    /** For a standalone task, of which only the metadata survives a relaunch. */
    fun violationReason(
        rawMeta: Map<String, String>?,
        networkStateProvider: IosNetworkStateProvider,
        isNotCharging: () -> Boolean = ::defaultIsNotCharging,
        isLowPowerModeEnabled: () -> Boolean = { NSProcessInfo.processInfo().lowPowerModeEnabled }
    ): String? = rawMeta?.let {
        val constraints = reconstructConstraintsFromMetadata(it)
        violationReason(constraints, networkStateProvider, isNotCharging, isLowPowerModeEnabled)
    }

    /**
     * Why the task must not run yet, or `null` if every constraint is met.
     *
     * @param isNotCharging false if the app does not monitor the battery, because then nobody knows. It is
     *   not turned on here: that would race with the app's own use of `batteryMonitoringEnabled`.
     */
    fun violationReason(
        constraints: Constraints,
        networkStateProvider: IosNetworkStateProvider,
        isNotCharging: () -> Boolean = ::defaultIsNotCharging,
        isLowPowerModeEnabled: () -> Boolean = { NSProcessInfo.processInfo().lowPowerModeEnabled }
    ): String? {
        val needsBattery = SystemConstraint.REQUIRE_BATTERY_NOT_LOW in constraints.systemConstraints &&
            SystemConstraint.ALLOW_LOW_BATTERY !in constraints.systemConstraints
        val needsNetwork = constraints.requiresNetwork || constraints.requiresUnmeteredNetwork
        return when {
            needsNetwork && !networkStateProvider.isNetworkAvailable() -> "Requires network but there is none"
            constraints.requiresUnmeteredNetwork && networkStateProvider.isNetworkCellular() ->
                "Requires unmetered (Wi-Fi) network but cellular is active"
            constraints.requiresCharging && isNotCharging() ->
                "Requires charging but device is not connected to power"
            needsBattery && isLowPowerModeEnabled() -> "Requires battery not low, but Low Power Mode is enabled"
            else -> null
        }
    }

    private fun defaultIsNotCharging(): Boolean {
        val device = UIDevice.currentDevice
        if (!device.batteryMonitoringEnabled) return false
        val state = device.batteryState
        val isCharging = state != UIDeviceBatteryState.UIDeviceBatteryStateUnplugged &&
            state != UIDeviceBatteryState.UIDeviceBatteryStateUnknown
        return !isCharging
    }
}
