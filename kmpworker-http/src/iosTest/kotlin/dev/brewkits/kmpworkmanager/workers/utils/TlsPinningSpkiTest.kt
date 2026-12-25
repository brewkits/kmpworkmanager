@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager.workers.utils

import dev.brewkits.kmpworkmanager.workers.builtins.IosBackgroundUrlSessionManager
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import okio.ByteString.Companion.decodeBase64
import platform.CoreFoundation.CFArrayAppendValue
import platform.CoreFoundation.CFArrayCreateMutable
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFMutableArrayRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFTypeArrayCallBacks
import platform.Security.SecCertificateCreateWithData
import platform.Security.SecPolicyCreateBasicX509
import platform.Security.SecTrustCopyCertificateChain
import platform.Security.SecTrustCreateWithCertificates
import platform.Security.SecTrustRef
import platform.Security.SecTrustRefVar
import platform.Security.SecTrustSetAnchorCertificates
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Checks the hand-computed SubjectPublicKeyInfo pin against values produced by `openssl`,
 * offline, for every key type the implementation supports.
 *
 * 3.5.0 shipped a wrong RSA-2048 header because the only check was a live handshake against
 * one server, which happens to use EC P-256. Each key type needs its own vector.
 *
 * Expected pins come from `openssl pkey -in KEY -pubout -outform DER | openssl dgst -sha256
 * -binary | base64`. The keys are throwaway, generated for this file.
 *
 * The chain tests need `trustd`, which Kotlin's `simctl spawn --standalone` runner does not
 * start: there, every chain comes back as the leaf alone. They skip themselves in that case.
 * To run them for real, spawn the same binary in a booted simulator:
 *
 * ```
 * xcrun simctl spawn booted \
 *   $PWD/kmpworker-http/build/bin/iosSimulatorArm64/debugTest/test.kexe \
 *   --ktest_filter='*TlsPinningSpkiTest*'
 * ```
 */
class TlsPinningSpkiTest {

    @AfterTest
    fun reset() = TlsPinningConfig.set(emptyList())

    // ---- raw key -> pin ---------------------------------------------------------------

    @Test
    fun rsa2048_pinMatchesOpenssl() = assertPin(
        expected = "sha256/3O30eEZUVlDX220TcZp/aUHDSt2Rd21D9/BHbHq63+w=",
        rawKeyBase64 = "MIIBCgKCAQEAtQ2QqfOPvdQsDX6z7+5XJQNnNIRhjQ8Sd0joQjSNfu2s8mCzyeWw0Wyark/ASg2Fi5YMu9B4" +
            "KUF9Jsx4C/dUcmIICBFS7X0AdRC3kSC9n/C9U6/LHNGYphjezpS5lu+sWJ1+BsXsabZqa0K3SCpmSXXmHz95" +
            "qDjLM63STH4JVS7CvuBOTkhkw+soycN2rLqQVoi7+wKwArkY3/L0DGp+yFPxSESTsrWIoIVfaFA5/Io5QW/x" +
            "ghAkM8uXaOzgAqM2UPiiCYG7N5uKc16eNU0nxq530gqe+Zcgq58NPOLbQONzEuSd4dhmfuwSHCoXBUBEAKgQ" +
            "YGkd6+Onkei2LGXDewIDAQAB"
    )

    @Test
    fun rsa3072_pinMatchesOpenssl() = assertPin(
        expected = "sha256/76aj267tgrDU5CbW0afczb6E+ypJ41ts5LJZ7I+VfsE=",
        rawKeyBase64 = "MIIBigKCAYEAjifFGFXxhON9FZIOjzlal8ah+sZWWk0UboyptdfZ+8FesSSlvOX91IbYubvOoRjv8oasUbwm" +
            "fKSQUxR2vpnoxV0ORIRSc6welbAm40JBNQ6uhdJJHm7PpZ7eseijD7eVYDRIAk+ZtvbI9TBny6+PWci3Phda" +
            "m8k7rMgqJjH477PmSrrMJzNJS6VSVpzzjmRMbZ+yeGaTwpEaHX9omf3tqcyg2X0t2GB+4EoM2hU51vFB7BL8" +
            "h76SqzjTp4eqGegLez1hxeuzVRsug0UT7REo4WNbH/tv7PP9TrrgvBeRMJhB7W2cjQ30H1a4uRHdByXmTYU0" +
            "mRV1tsHB9vBWDIwprqn8zpN77KLbzCmTfuA9pNdF4jmji6H2Sc4jEF6osUS6nJmdJeAUygs4OWD6/GgKIIXi" +
            "ZJKHOey6mgxcXvKVRyVUVeWBeRmcFv2XljRr/0mILVN8jkdNP7iXrChTJchyJhfjyytQYC8kqOEqYUAdUgyO" +
            "UGtxVJcKncY9HV+URWYpAgMBAAE="
    )

    @Test
    fun rsa4096_pinMatchesOpenssl() = assertPin(
        expected = "sha256/SwqNCA6iF2TgXuWBZn3r4MzrWU8q7wLKD9BLddqILEI=",
        rawKeyBase64 = "MIICCgKCAgEAqckz2uHFUobhWEH15saT/QjI/UaCg2e21b+AC00l4yhTVN7n/iCAt/MeShzDIncUz9PheqnI" +
            "+Z0qCyjnh0iRQ1eGpHzcgi6K7I1hTGCbTyEye+B3Bdv5X1vgf7Ri+XUkr9r4kf2D7SEYnMrJOi2ipVH/JbZc" +
            "YSkdUDD9+3MSXalIlmxuXasLPSfH3wv119HxKWXaYTQlT2649+R4j/whQVo8IE6qIQYpji0HMBOuIkEFPz5V" +
            "Yi7KpLlv6FdwGTOB3/UXwfvFy7JU1GaTkt3qmbDKn51ToTPC/3+tfuLIK2dueK+4eKypDP+8fQTAR025W/OF" +
            "Gw8T2/ExDuEAGdMEbx5zzLApa9qNcX3nlBdF5puC6Zqarnu5/SQTZ2dO3coBJApW3qcaHTAjQtXC+Mht5GtC" +
            "kM1aIBcBcgD0fN7SUIt4ggNqiJlVHbWkKLnmxY90MQ3Bpy+xj0MMVKTD+gQ4KbAk43D6VO+2yf5b+l4Q+vr8" +
            "Vkjl8lAreMvdYIFfNjKJbAJ8Cjjx08ry6cuCLRM1Tt2ZTSMISpXGjlgMHj0kY6nzCtXMYZo6rBfBjZFl93PF" +
            "l7xF+j7pVDQtgLfwnp8WJb27qqSWBIwfa0yDHXbrZBtGRB+iJ37cqMGx6wCq/MmsfKZUOmVwvm8heLrZRApB" +
            "NQqhINQRHDmV04O9VBTyxx0CAwEAAQ=="
    )

    @Test
    fun ecP256_pinMatchesOpenssl() = assertPin(
        expected = "sha256/ZOVgItZYhJYw3HyKI9ChfLE2dbgH/0uwoy76WCdxAnI=",
        rawKeyBase64 = "BDPcQmyrMjko4oO+IyTOcLV/sGCol+dI6eJN0Dxwf5R7jmrC09t4+b1oIQIcIEGvqZc4d01sPT6mybOU7MzW" +
            "SxM="
    )

    @Test
    fun ecP384_pinMatchesOpenssl() = assertPin(
        expected = "sha256/x/D6SCLk0/SIjIPES03PCUUATtiiatRE2uxThWrVQlg=",
        rawKeyBase64 = "BCMbzEp3MwTkN/ogMVyO6jihLrfUSxYWExmMVTtT/MivrxF0X4PFGtYlfGNR+SVVcbRxJ1psPPQqY7LNsY43" +
            "ZdYOpqhmzuQZJUFxxe+3FvOBeKNoJ+RGeqLtWinOuAzUPg=="
    )

    @Test
    fun unknownKeyShapesHaveNoPin() {
        assertNull(spkiPin(ByteArray(0)))
        assertNull(spkiPin(ByteArray(133) { 0x04 }), "EC P-521 is not supported")
        // One byte off a supported size: the header's embedded length would be wrong.
        assertNull(spkiPin(ByteArray(269) { 0x30 }))
        assertNull(spkiPin(ByteArray(271) { 0x30 }))
    }

    // ---- pin against a real SecTrust ----------------------------------------------------

    @Test
    fun rsa2048LeafPin_matches() {
        assertEquals(PinCheckResult.MATCH, evaluate(listOf(LEAF, INTERMEDIATE), LEAF_PIN))
    }

    /** The backup-pin advice in [CertificatePin]'s KDoc has to work on iOS too. */
    @Test
    fun issuingIntermediatePin_matches() {
        if (skipWithoutTrustDaemon()) return
        assertEquals(PinCheckResult.MATCH, evaluate(listOf(LEAF, INTERMEDIATE), INTERMEDIATE_PIN))
    }

    /**
     * A server controls which certificates it sends. Attaching the pinned CA next to a leaf
     * that CA did not sign must not satisfy the pin.
     */
    @Test
    fun pinnedCaThatDidNotSignTheLeaf_isRejected() {
        if (skipWithoutTrustDaemon()) return
        assertEquals(
            PinCheckResult.MISMATCH,
            evaluate(listOf(LEAF, INTERMEDIATE, UNRELATED_CA), UNRELATED_CA_PIN)
        )
        assertEquals(PinCheckResult.MISMATCH, evaluate(listOf(LEAF, UNRELATED_CA), UNRELATED_CA_PIN))
    }

    @Test
    fun wrongPin_isRejected() {
        assertEquals(
            PinCheckResult.MISMATCH,
            evaluate(listOf(LEAF, INTERMEDIATE), "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
        )
    }

    @Test
    fun hostWithoutPins_isNotPinned() {
        assertEquals(PinCheckResult.NOT_PINNED, evaluatePinning(null, HOST))
    }

    // ---- background transfers ----------------------------------------------------------

    /** Background sessions live in another module; configurePinning has to reach them. */
    @Test
    fun configurePinning_coversBackgroundSessions() {
        try {
            HttpClientProvider.configurePinning(listOf(CertificatePin(HOST, listOf(LEAF_PIN))))
            val gate = assertNotNull(IosBackgroundUrlSessionManager.serverTrustGate)
            assertTrue(gate.isPinned(HOST))
            assertFalse(gate.isPinned("other.test"))

            HttpClientProvider.configurePinning(emptyList())
            assertFalse(gate.isPinned(HOST), "removing pins must reach a gate that is already installed")
        } finally {
            IosBackgroundUrlSessionManager.serverTrustGate = null
        }
    }

    private fun assertPin(expected: String, rawKeyBase64: String) =
        assertEquals(expected, spkiPin(assertNotNull(rawKeyBase64.decodeBase64()).toByteArray()))

    private fun evaluate(chainBase64: List<String>, pin: String): PinCheckResult {
        TlsPinningConfig.set(listOf(CertificatePin(HOST, listOf(pin))))
        return withTrust(chainBase64) { evaluatePinning(it, HOST) }
    }

    private fun skipWithoutTrustDaemon(): Boolean {
        val chainLength = withTrust(listOf(LEAF, INTERMEDIATE)) { trust ->
            val chain = SecTrustCopyCertificateChain(trust)
            CFArrayGetCount(chain).toInt().also { CFRelease(chain) }
        }
        if (chainLength > 1) return false
        println("⏭️  CHAIN TEST SKIPPED: no trustd in this simulator session — see the class KDoc")
        return true
    }

    private fun <T> withTrust(chainBase64: List<String>, block: (SecTrustRef?) -> T): T = memScoped {
        val certificates = certificateArray(chainBase64)
        val anchors = certificateArray(listOf(ROOT))
        val policy = SecPolicyCreateBasicX509()
        val trust = alloc<SecTrustRefVar>()
        try {
            assertEquals(0, SecTrustCreateWithCertificates(certificates, policy, trust.ptr))
            // Makes the test root trusted, as a public root would be.
            SecTrustSetAnchorCertificates(trust.value, anchors)
            block(trust.value)
        } finally {
            trust.value?.let { CFRelease(it) }
            CFRelease(policy)
            CFRelease(anchors)
            CFRelease(certificates)
        }
    }

    private fun certificateArray(encodedCertificates: List<String>): CFMutableArrayRef? {
        val array = CFArrayCreateMutable(null, 0, kCFTypeArrayCallBacks.ptr)
        encodedCertificates.forEach { encoded ->
            val der = assertNotNull(encoded.decodeBase64()).toByteArray()
            val data = der.usePinned { CFDataCreate(null, it.addressOf(0).reinterpret(), der.size.convert()) }
            val certificate = assertNotNull(SecCertificateCreateWithData(null, data), "fixture must parse")
            CFArrayAppendValue(array, certificate)
            CFRelease(certificate)
            CFRelease(data)
        }
        return array
    }

    private companion object {
        const val HOST = "pinned.test"
        const val LEAF_PIN = "sha256/3O30eEZUVlDX220TcZp/aUHDSt2Rd21D9/BHbHq63+w="
        const val INTERMEDIATE_PIN = "sha256/76aj267tgrDU5CbW0afczb6E+ypJ41ts5LJZ7I+VfsE="
        const val UNRELATED_CA_PIN = "sha256/ZOVgItZYhJYw3HyKI9ChfLE2dbgH/0uwoy76WCdxAnI="

        // LEAF (RSA-2048) is signed by INTERMEDIATE (RSA-3072); UNRELATED_CA (EC P-256) shares
        // their root but signed neither. DER, base64. Valid for 100 years.

        val LEAF = "MIIDwzCCAiugAwIBAgIUQkJhfDowW0zAvakERlerSi1pExYwDQYJKoZIhvcNAQELBQAwIDEeMBwGA1UEAwwV" +
            "UGluIFRlc3QgSW50ZXJtZWRpYXRlMCAXDTI2MTIyNDIzMjQwMloYDzIxMjYxMTMwMjMyNDAyWjAWMRQwEgYD" +
            "VQQDDAtwaW5uZWQudGVzdDCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBALUNkKnzj73ULA1+s+/u" +
            "VyUDZzSEYY0PEndI6EI0jX7trPJgs8nlsNFsmq5PwEoNhYuWDLvQeClBfSbMeAv3VHJiCAgRUu19AHUQt5Eg" +
            "vZ/wvVOvyxzRmKYY3s6UuZbvrFidfgbF7Gm2amtCt0gqZkl15h8/eag4yzOt0kx+CVUuwr7gTk5IZMPrKMnD" +
            "dqy6kFaIu/sCsAK5GN/y9AxqfshT8UhEk7K1iKCFX2hQOfyKOUFv8YIQJDPLl2js4AKjNlD4ogmBuzebinNe" +
            "njVNJ8aud9IKnvmXIKufDTzi20DjcxLkneHYZn7sEhwqFwVARACoEGBpHevjp5Hotixlw3sCAwEAAaN9MHsw" +
            "DAYDVR0TAQH/BAIwADAWBgNVHREEDzANggtwaW5uZWQudGVzdDATBgNVHSUEDDAKBggrBgEFBQcDATAdBgNV" +
            "HQ4EFgQUNXNlT18DGBLg7mlXd6sMndmCthAwHwYDVR0jBBgwFoAUQKIpehPvnG0VcH39rMhu2cV+6e8wDQYJ" +
            "KoZIhvcNAQELBQADggGBADVos628kPjF+qLDuA7OJhYlscAHYILAiVn3TOn5w5H0yFnkgiqmqRu6kig9Yrk9" +
            "cunxaaiyV+kDRwtHMkKKdP1Eh7mod2BaKDOCEEnwHir7QX/TvtfiPbsYVNPfqYf8GQyZ97YxFIhlHmAwJDMO" +
            "zpWEqY7yMpnXPugwkdRdX72LgcLZfvPsiSB+oHufcmnWRVH07pBaj8kwCgEO2AHOLddK7c6/viHPXRb+kQHm" +
            "ipny59VEtuIEmY/livxIKwlQL9enuJ6EI+FeLqagcq8RuAVTNScVD6FijmIB4VdpnYYepyWfN3csxr9wgmRl" +
            "LUz79PzIBfpQ84/EBEsXo7bwILJKIZFWqFL/ShZlApY/igADxSAT2CXL6TsNN2Euyor/rePzceKA8yZkaqip" +
            "W/Vg7DChpZDc6eCvMoem451/gBkDbgwc+j5YWDwufZ77bb5d6NoK9d+1+qIZFnKlw0LeHg+YTDd/YY5DieWX" +
            "KphQjSql39Cd6JO2rFaAf0BcPFruEw=="

        val ROOT = "MIIDEzCCAfugAwIBAgIULEjPKsrM6J7hSueNVSmoNLeYjZowDQYJKoZIhvcNAQELBQAwGDEWMBQGA1UEAwwN" +
            "UGluIFRlc3QgUm9vdDAgFw0yNjEyMjQyMzI0MDFaGA8yMTI2MTEzMDIzMjQwMVowGDEWMBQGA1UEAwwNUGlu" +
            "IFRlc3QgUm9vdDCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBAJi/Z09UT3S1EerMcF7aF+7FWJyo" +
            "RWKsIpDv4o19+92YR9L993v8L75Pj7naxvrTVwodtLIqCaXcss+MRtzk1oGTiu2XSreGvmAWyQ+ZcC7BBsgl" +
            "Xei9nsqw9MNdunAMw2wp63gCe84/nMtQIgPFRTKUulPAGppkiRJob0nYJ6qM3lWgk2Nasrc3+JX4/80aHoFC" +
            "aZ2pv6Pbq8RXyV7ZggCMcNqSqIpjsD4yEamCm6o92vbSIu7k4WaQni8jVSn0QAW3XVYKyrnLryUOn/Nvj3qS" +
            "UZ+G7DAvk51z0eSRvhpucdeo9/H3rdMuL+Jy3SjgEjI2DagYY8cv40q0zEaqaNMCAwEAAaNTMFEwHQYDVR0O" +
            "BBYEFI11SDlp6uhLn7vLRc7ZcATD5XIjMB8GA1UdIwQYMBaAFI11SDlp6uhLn7vLRc7ZcATD5XIjMA8GA1Ud" +
            "EwEB/wQFMAMBAf8wDQYJKoZIhvcNAQELBQADggEBACLpL7DFMsNwUKFlWCBqTj3auMDdtptwK9bCnsKvudP1" +
            "2RRjY9R/KXostOfcQyfVG2/eKUgHsp3sEgwLh9tJIawehxof+Ki24IT5jrOHOtXZ0XSHFB4oUUfXY3QSKc4x" +
            "uQDacanwvuB+WOby9zMmXdKGRJU+dHrjf277wyeD+31mlLRX/xefpP2EC4COoLQ2frBWh2dnxONl3j8ilFj3" +
            "XFnhwkscc7feQ1n+eJTQNVL82iq9/HAON4WS+fR0ShknCzE7/QV1IH0DIdTZU16tDi6HMIc8hqhRiYSGz5vg" +
            "1Zg7pyK6Dj3YcmxTYYHFUjiBR6TAvGm8fUovXyBKYXWAP0M="

        val INTERMEDIATE = "MIIDqzCCApOgAwIBAgIUFyamKiTMTqJFdAsIB/LuGnKFQSUwDQYJKoZIhvcNAQELBQAwGDEWMBQGA1UEAwwN" +
            "UGluIFRlc3QgUm9vdDAgFw0yNjEyMjQyMzI0MDFaGA8yMTI2MTEzMDIzMjQwMVowIDEeMBwGA1UEAwwVUGlu" +
            "IFRlc3QgSW50ZXJtZWRpYXRlMIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAjifFGFXxhON9FZIO" +
            "jzlal8ah+sZWWk0UboyptdfZ+8FesSSlvOX91IbYubvOoRjv8oasUbwmfKSQUxR2vpnoxV0ORIRSc6welbAm" +
            "40JBNQ6uhdJJHm7PpZ7eseijD7eVYDRIAk+ZtvbI9TBny6+PWci3Phdam8k7rMgqJjH477PmSrrMJzNJS6VS" +
            "VpzzjmRMbZ+yeGaTwpEaHX9omf3tqcyg2X0t2GB+4EoM2hU51vFB7BL8h76SqzjTp4eqGegLez1hxeuzVRsu" +
            "g0UT7REo4WNbH/tv7PP9TrrgvBeRMJhB7W2cjQ30H1a4uRHdByXmTYU0mRV1tsHB9vBWDIwprqn8zpN77KLb" +
            "zCmTfuA9pNdF4jmji6H2Sc4jEF6osUS6nJmdJeAUygs4OWD6/GgKIIXiZJKHOey6mgxcXvKVRyVUVeWBeRmc" +
            "Fv2XljRr/0mILVN8jkdNP7iXrChTJchyJhfjyytQYC8kqOEqYUAdUgyOUGtxVJcKncY9HV+URWYpAgMBAAGj" +
            "YzBhMA8GA1UdEwEB/wQFMAMBAf8wDgYDVR0PAQH/BAQDAgIEMB0GA1UdDgQWBBRAoil6E++cbRVwff2syG7Z" +
            "xX7p7zAfBgNVHSMEGDAWgBSNdUg5aeroS5+7y0XO2XAEw+VyIzANBgkqhkiG9w0BAQsFAAOCAQEAB2l5Jjco" +
            "VBIPmkS6ltmM54uhZucfbBLrnyu8NavpDYuboY3vTzcXD6lvx9BSZG7cUlbW2l101OR6DePeOdUqPDOGlBVX" +
            "8WwdNXEEXIQ7OWgurjZ0NFLGVNmwfAeN5WsjYGLforiTOx0elXgY2QbCVQ+5lUG8MfO4BHGkDT+jBwVwi03R" +
            "3tkE+AUu+3UlqGuyTmAQd4LgHtoWCsvV8ttXJtRAoSpAI4aT/CMD2EEEYyAWgzUCHtFl3x/JCg5EG5Xn51Ro" +
            "BOyLaYYAJ/O6FPVySID43b49RIlKz3hm1aXVFen+vg/VZBC5gkzq9vTeRbY2NXlatYlgl3mIPInL7DAexg=="

        val UNRELATED_CA = "MIICYTCCAUmgAwIBAgIUFyamKiTMTqJFdAsIB/LuGnKFQSYwDQYJKoZIhvcNAQELBQAwGDEWMBQGA1UEAwwN" +
            "UGluIFRlc3QgUm9vdDAgFw0yNjEyMjQyMzI0MDJaGA8yMTI2MTEzMDIzMjQwMlowITEfMB0GA1UEAwwWVW5y" +
            "ZWxhdGVkIEludGVybWVkaWF0ZTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABDPcQmyrMjko4oO+IyTOcLV/" +
            "sGCol+dI6eJN0Dxwf5R7jmrC09t4+b1oIQIcIEGvqZc4d01sPT6mybOU7MzWSxOjYzBhMA8GA1UdEwEB/wQF" +
            "MAMBAf8wDgYDVR0PAQH/BAQDAgIEMB0GA1UdDgQWBBROg+c1kFeJBhlnec4MxN7G5rqZxzAfBgNVHSMEGDAW" +
            "gBSNdUg5aeroS5+7y0XO2XAEw+VyIzANBgkqhkiG9w0BAQsFAAOCAQEAWsbjekR02P2TtBTDM6XNUiZsHeE3" +
            "yWBhMtzK8/X80N43P1SFlc1hlGPL/9lPDa3l6u4ElhKqOn7mRXDnHesQ+YjeXV3+MZw8dQu823orRvhHxXVD" +
            "6aPP4j4+YWvQ2ODj6N2yEOeJIzCfeszEKTS9xOW7fhkUgVifuq2wIFwsw9xGp57zyJu9z5jag79GN6PjKhwJ" +
            "//UqmDdL/3+T8Fx7SctxqgBen/QNrtBL3o/VI9u6Yx7O6y+NUgrvtub07J/HJNhPWDbvmojm5G8GGWPas/Oz" +
            "/banqmF2lZUXzYDL1VymH+C5ieOR17EHg0YlyDZC4EpYcWxtWBR7NMuSDleK3Q=="
    }
}
