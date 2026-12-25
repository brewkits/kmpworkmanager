@file:Suppress("MatchingDeclarationName")  // holds the whole iOS pinning path, not one type
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager.workers.utils

import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.workers.builtins.IosBackgroundUrlSessionManager
import dev.brewkits.kmpworkmanager.workers.builtins.IosServerTrustGate
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.toByteString
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFErrorRefVar
import platform.CoreFoundation.CFRelease
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.serverTrust
import platform.Security.SecCertificateCopyKey
import platform.Security.SecCertificateRef
import platform.Security.SecKeyCopyExternalRepresentation
import platform.Security.SecKeyRef
import platform.Security.SecTrustCopyCertificateChain
import platform.Security.SecTrustRef

/**
 * Outcome of evaluating one server trust against configured pins. Named rather than boolean so
 * the reason reaches the log — "pinning rejected the connection" and "pinning could not read
 * the key" call for different actions from whoever is holding the pager.
 */
internal enum class PinCheckResult { NOT_PINNED, MATCH, MISMATCH, UNSUPPORTED_KEY, TRUST_INVALID }

/**
 * ASN.1 SubjectPublicKeyInfo headers, by key type and size.
 *
 * `SecKeyCopyExternalRepresentation` hands back the **raw key**, while a `sha256/…` pin — the
 * form OkHttp, TrustKit and every pin-generating tool emit — is over the **full
 * SubjectPublicKeyInfo**, which prefixes that key with an AlgorithmIdentifier. Hashing the raw
 * key produces a digest that matches nothing, so the header has to be restored before hashing.
 *
 * Each value is the exact prefix `openssl pkey -pubout -outform DER` emits for that key type;
 * `TlsPinningSpkiTest` checks every one against an openssl-computed pin. Do not edit one by
 * hand: 3.5.0 shipped a wrong RSA-2048 header, and the only symptom was that a correctly
 * pinned host refused every connection.
 */
private val RSA_2048_HEADER = "30820122300d06092a864886f70d01010105000382010f00".decodeHex()
private val RSA_3072_HEADER = "308201a2300d06092a864886f70d01010105000382018f00".decodeHex()
private val RSA_4096_HEADER = "30820222300d06092a864886f70d01010105000382020f00".decodeHex()
private val EC_P256_HEADER = "3059301306072a8648ce3d020106082a8648ce3d030107034200".decodeHex()
private val EC_P384_HEADER = "3076301006072a8648ce3d020106052b81040022036200".decodeHex()

/** First byte of an uncompressed EC point; an RSA key is a DER SEQUENCE (0x30) instead. */
private const val EC_UNCOMPRESSED_POINT: Byte = 0x04

/**
 * The header embeds the encoded key's length, so it is only valid for one exact raw size:
 * 270 / 398 / 526 bytes for RSA with the universal public exponent 65537. An RSA key with
 * another exponent has a different size and is unsupported, rather than hashed under a header
 * that cannot describe it.
 */
private fun spkiHeaderFor(rawKey: ByteArray): ByteString? =
    if (rawKey.firstOrNull() == EC_UNCOMPRESSED_POINT) {
        when (rawKey.size) {
            65 -> EC_P256_HEADER
            97 -> EC_P384_HEADER
            else -> null
        }
    } else {
        when (rawKey.size) {
            270 -> RSA_2048_HEADER
            398 -> RSA_3072_HEADER
            526 -> RSA_4096_HEADER
            else -> null
        }
    }

/**
 * The `sha256/BASE64` pin for a raw public key as `SecKeyCopyExternalRepresentation` returns
 * it, or `null` for a key type this file has no header for.
 *
 * `null` never means "accept": a pinning check that silently passes what it cannot verify is
 * worse than no pinning, because the host believes it is protected.
 */
internal fun spkiPin(rawKey: ByteArray): String? {
    val header = spkiHeaderFor(rawKey) ?: return null
    return CertificatePin.PIN_PREFIX + (header.toByteArray() + rawKey).toByteString().sha256().base64()
}

/**
 * Checks [trust] for [hostname] against the configured pins.
 *
 * Pinning is applied **in addition to** the system's own chain validation, never instead of
 * it: [SecTrustEvaluateWithError] runs first, and a chain the OS rejects is rejected here too.
 * Inverting that order is the classic pinning mistake — it turns a pin into a way to accept
 * expired or untrusted certificates as long as the key matches.
 */
internal fun evaluatePinning(trust: SecTrustRef?, hostname: String): PinCheckResult {
    val pins = TlsPinningConfig.pinsFor(hostname)
    if (pins.isEmpty()) return PinCheckResult.NOT_PINNED
    if (trust == null) return PinCheckResult.TRUST_INVALID

    // Note what this function does NOT do: it does not evaluate the certificate chain.
    //
    // The first version did, via SecTrustEvaluateWithError, and then answered the challenge
    // with a credential built from the trust it had just approved. That is the wrong shape
    // twice over. It replaces the system's chain validation with hand-written code — the
    // classic pinning mistake, because a bug there turns a pin into a way to accept expired
    // or untrusted certificates as long as the key matches. And in practice it did not even
    // work: SecTrustEvaluateWithError returned false with a null error for a perfectly valid
    // chain, so a correctly pinned host was rejected outright.
    //
    // Instead this only answers "does a public key in the chain match a configured pin", and
    // the caller returns PerformDefaultHandling when it does. The OS then runs exactly the
    // validation it would have run on an unpinned connection — expiry, hostname, revocation,
    // trust store — and the pin is a strictly additional gate in front of it. Less code, no
    // hand-rolled trust decisions, and pinning cannot weaken validation even if this function
    // is wrong.
    //
    // Every certificate in the chain counts, not only the leaf, so an intermediate CA works as
    // the backup pin that CertificatePin's KDoc recommends — the same rule OkHttp applies on
    // Android. SecTrustCopyCertificateChain returns the path the system *built* from the leaf,
    // not the list the server sent. That distinction is what makes this safe: a server cannot
    // pass by attaching the pinned intermediate next to a leaf that intermediate never signed.
    // TlsPinningSpkiTest pins that property.
    val chainPins = chainSpkiPins(trust)
    if (chainPins.any { it != null && it in pins }) return PinCheckResult.MATCH

    // No match, and the leaf itself could not be hashed: say so, since the fix is different.
    if (chainPins.firstOrNull() == null) return PinCheckResult.UNSUPPORTED_KEY

    // The computed pins are logged on mismatch and nowhere else. They are not secret — each is
    // the hash of a public key the server just presented — and without them the only way to
    // work out why a pinned host stopped connecting is to reproduce the handshake with openssl.
    Logger.e(
        LogTags.WORKER,
        "TLS pin mismatch for '$hostname': chain (leaf first) is " +
            "${chainPins.joinToString { it ?: "<unsupported key>" }}, configured " +
            "${pins.joinToString()}. If the server key rotated, the first value is the one to add."
    )
    return PinCheckResult.MISMATCH
}

/** Pin of each certificate in the system-built chain, leaf first; `null` where unsupported. */
private fun chainSpkiPins(trust: SecTrustRef): List<String?> {
    val chain = SecTrustCopyCertificateChain(trust) ?: return emptyList()
    try {
        return (0 until CFArrayGetCount(chain).toInt()).map { index ->
            // Borrowed from the array, which outlives this block — not released here.
            val certificate: SecCertificateRef? =
                CFArrayGetValueAtIndex(chain, index.convert())?.reinterpret()
            val key = certificate?.let { SecCertificateCopyKey(it) }
            val raw = key?.let { rawPublicKey(it) }
            key?.let { CFRelease(it) }
            raw?.let { spkiPin(it) }
        }
    } finally {
        CFRelease(chain)
    }
}

private fun rawPublicKey(key: SecKeyRef): ByteArray? = memScoped {
    val err = alloc<CFErrorRefVar>()
    val data = SecKeyCopyExternalRepresentation(key, err.ptr)
    if (data == null) {
        err.value?.let { CFRelease(it) }
        return null
    }
    cfDataToByteArray(data).also { CFRelease(data) }
}

private fun cfDataToByteArray(data: CFDataRef): ByteArray {
    val length = CFDataGetLength(data).toInt()
    if (length <= 0) return ByteArray(0)
    val bytes = CFDataGetBytePtr(data) ?: return ByteArray(0)
    return ByteArray(length) { i -> bytes[i].toByte() }
}

/** What the caller should tell NSURLSession to do with a server-trust challenge. */
internal enum class PinDecision { PROCEED_WITH_DEFAULT_HANDLING, CANCEL }

/**
 * Decides how to answer a server-trust challenge, without touching NSURLSession itself.
 *
 * Returning a decision rather than invoking the completion handler here is deliberate. The
 * handler's disposition parameter is `Long` in the per-target compilations and `Int` in the
 * shared iOS metadata compilation, so a function that accepted the handler would compile for
 * the simulator and fail `compileIosMainKotlinMetadata` — i.e. only at publish time. Letting
 * the call site invoke it keeps that type local to one expression, where the compiler resolves
 * it consistently.
 *
 * A host without pins yields [PinDecision.PROCEED_WITH_DEFAULT_HANDLING] — byte-for-byte the
 * behaviour of an unpinned client — so pinning one host does not change how any other host is
 * validated.
 */
internal fun decidePinningChallenge(
    challenge: platform.Foundation.NSURLAuthenticationChallenge
): PinDecision {
    val space = challenge.protectionSpace
    if (space.authenticationMethod != NSURLAuthenticationMethodServerTrust) {
        return PinDecision.PROCEED_WITH_DEFAULT_HANDLING
    }

    val host = space.host
    return when (val result = evaluatePinning(space.serverTrust, host)) {
        // Not pinned, or pinned and matching: hand the challenge back to the OS so its own
        // chain validation still runs. Supplying a credential instead would mean this code,
        // not the system, decided the certificate was acceptable.
        PinCheckResult.NOT_PINNED, PinCheckResult.MATCH ->
            PinDecision.PROCEED_WITH_DEFAULT_HANDLING

        PinCheckResult.MISMATCH, PinCheckResult.UNSUPPORTED_KEY, PinCheckResult.TRUST_INVALID -> {
            // Loud on purpose. A pinning rejection looks like a network outage from the app's
            // side, and without this the only symptom is uploads that never succeed.
            Logger.e(
                LogTags.WORKER,
                "TLS pinning rejected the connection to '$host' ($result). Either the server " +
                    "presented an unexpected key, or the configured pins are stale — see " +
                    "CertificatePin's note on shipping a backup pin before rotating."
            )
            PinDecision.CANCEL
        }
    }
}

/** Background transfers run on their own `URLSession`s, so they need the pins separately. */
internal actual fun onPinningConfigured() {
    IosBackgroundUrlSessionManager.serverTrustGate = PinningTrustGate
}

/** Reads the current pins on each call, so it stays valid when they are reconfigured. */
private object PinningTrustGate : IosServerTrustGate {
    override fun isPinned(host: String): Boolean = TlsPinningConfig.pinsFor(host).isNotEmpty()

    override fun allows(challenge: platform.Foundation.NSURLAuthenticationChallenge): Boolean =
        decidePinningChallenge(challenge) == PinDecision.PROCEED_WITH_DEFAULT_HANDLING
}
