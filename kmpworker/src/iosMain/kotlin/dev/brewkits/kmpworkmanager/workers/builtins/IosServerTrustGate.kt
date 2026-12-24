package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import platform.Foundation.NSURLAuthenticationChallenge
import platform.Foundation.NSURLAuthenticationMethodServerTrust

/**
 * An extra check on the server's certificate for background `URLSession` transfers, applied
 * **before** the system's own validation and never instead of it.
 *
 * `kmpworkmanager-http` installs one when the host calls `HttpClientProvider.configurePinning`,
 * so most apps never touch this. It exists as an interface because background transfers live in
 * this module, which cannot depend on the HTTP module where pinning is implemented.
 */
public interface IosServerTrustGate {
    /** Whether [host] has pins. Recorded with each transfer — see [IosBackgroundUrlSessionManager.serverTrustGate]. */
    public fun isPinned(host: String): Boolean

    /**
     * Whether a server-trust [challenge] may go on to the system's validation. Called on the
     * session's delegate queue; must not block for long.
     */
    public fun allows(challenge: NSURLAuthenticationChallenge): Boolean
}

/**
 * Decides one challenge for a background transfer. `true` means "let the system handle it",
 * which still includes full chain validation.
 *
 * @param startedPinned Whether the transfer was enqueued while its host was pinned.
 */
internal fun allowsBackgroundChallenge(
    challenge: NSURLAuthenticationChallenge,
    gate: IosServerTrustGate?,
    startedPinned: Boolean
): Boolean {
    val space = challenge.protectionSpace
    // Basic, Digest, client certificates: unchanged system behaviour.
    if (space.authenticationMethod != NSURLAuthenticationMethodServerTrust) return true
    if (gate != null) return gate.allows(challenge)
    if (!startedPinned) return true

    // iOS relaunched the app for this transfer and the host has not configured its pins yet.
    // Continuing would silently drop the protection the transfer was started with.
    Logger.e(
        LogTags.WORKER,
        "Rejecting the connection to '${space.host}': this transfer was started with TLS pinning, " +
            "but no pins are configured in this process. Call HttpClientProvider.configurePinning() " +
            "at app launch, before IosBackgroundUrlSessionManager.handleBackgroundEvents()."
    )
    return false
}
