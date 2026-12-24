@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager.workers.builtins

import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import platform.Foundation.NSError
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLAuthenticationChallenge
import platform.Foundation.NSURLAuthenticationChallengeSenderProtocol
import platform.Foundation.NSURLAuthenticationMethodHTTPBasic
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLProtectionSpace
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionTaskStateCompleted
import platform.darwin.NSObject
import platform.posix.getenv
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** TLS pinning for background transfers: who decides a challenge, and what happens without pins. */
class V351BackgroundTrustGateTest {

    @AfterTest
    fun reset() {
        IosBackgroundUrlSessionManager.serverTrustGate = null
    }

    private class Gate(private val answer: Boolean) : IosServerTrustGate {
        val hosts = mutableListOf<String>()
        override fun isPinned(host: String) = true
        override fun allows(challenge: NSURLAuthenticationChallenge): Boolean {
            hosts += challenge.protectionSpace.host
            return answer
        }
    }

    private class Sender : NSObject(), NSURLAuthenticationChallengeSenderProtocol {
        override fun cancelAuthenticationChallenge(challenge: NSURLAuthenticationChallenge) = Unit
        override fun continueWithoutCredentialForAuthenticationChallenge(challenge: NSURLAuthenticationChallenge) = Unit
        override fun useCredential(credential: NSURLCredential, forAuthenticationChallenge: NSURLAuthenticationChallenge) =
            Unit
    }

    private fun challenge(method: String? = NSURLAuthenticationMethodServerTrust) = NSURLAuthenticationChallenge(
        protectionSpace = NSURLProtectionSpace(
            host = "api.example.com",
            port = 443,
            protocol = "https",
            realm = null,
            authenticationMethod = method
        ),
        proposedCredential = null,
        previousFailureCount = 0,
        failureResponse = null,
        error = null,
        sender = Sender()
    )

    @Test
    fun withAGate_theGateDecides_whateverTheTransferRecorded() {
        for (startedPinned in listOf(true, false)) {
            assertTrue(allowsBackgroundChallenge(challenge(), Gate(true), startedPinned))
            assertFalse(allowsBackgroundChallenge(challenge(), Gate(false), startedPinned))
        }
    }

    /** The cold-launch case: iOS relaunched the app and nobody configured the pins. */
    @Test
    fun withoutAGate_onlyTransfersStartedPinnedAreRejected() {
        assertFalse(allowsBackgroundChallenge(challenge(), gate = null, startedPinned = true))
        assertTrue(allowsBackgroundChallenge(challenge(), gate = null, startedPinned = false))
    }

    @Test
    fun otherChallengeTypes_neverReachTheGate() {
        val gate = Gate(false)
        assertTrue(allowsBackgroundChallenge(challenge(NSURLAuthenticationMethodHTTPBasic), gate, startedPinned = true))
        assertTrue(gate.hosts.isEmpty())
    }

    /** State written by 3.5.0 has no `pinned` field; its transfers must keep completing. */
    @Test
    fun entryFromAnOlderVersion_isNotPinned() {
        val old = """{"sessionIdentifier":"s","taskIdentifier":1,"savePath":"/f","workerName":"W","createdAtMs":1}"""
        assertFalse(Json.decodeFromString<BackgroundDownloadStateStore.Entry>(old).pinned)
    }

    /**
     * Proves URLSession really calls the delegate method — a wrong selector would compile and
     * simply never run. Uses a foreground session, since background ones need an app bundle.
     *
     * Needs the network and `trustd`, so run it in a booted simulator:
     * `SIMCTL_CHILD_KMP_RUN_NETWORK_TESTS=1 xcrun simctl spawn booted …/test.kexe
     * --ktest_filter='*V351BackgroundTrustGateTest*'`
     */
    @Test
    fun urlSessionConsultsTheGate() = runBlocking<Unit> {
        if (getenv("KMP_RUN_NETWORK_TESTS")?.toKString() != "1") {
            println("⏭️  NETWORK TEST SKIPPED: set KMP_RUN_NETWORK_TESTS=1 to run it")
            return@runBlocking
        }
        val rejecting = Gate(false)
        assertEquals(NSURLErrorCancelled, download(rejecting)?.code, "a rejected challenge must cancel the transfer")
        assertEquals(HOST, rejecting.hosts.first())

        val accepting = Gate(true)
        assertNull(download(accepting), "an accepted challenge must go on to normal validation")
        assertTrue(accepting.hosts.isNotEmpty())
    }

    private suspend fun download(gate: IosServerTrustGate): NSError? {
        IosBackgroundUrlSessionManager.serverTrustGate = gate
        val session = NSURLSession.sessionWithConfiguration(
            NSURLSessionConfiguration.ephemeralSessionConfiguration,
            IosBackgroundUrlSessionManagerDelegate(),
            NSOperationQueue()
        )
        val task = session.downloadTaskWithURL(NSURL(string = "https://$HOST/"))
        task.resume()
        withContext(Dispatchers.Default) {
            withTimeout(20_000) { while (task.state != NSURLSessionTaskStateCompleted) delay(50) }
        }
        return task.error.also { session.invalidateAndCancel() }
    }

    private companion object {
        const val HOST = "www.example.com"
    }
}
