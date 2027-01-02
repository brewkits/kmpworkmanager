@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager.workers.builtins

import kotlinx.coroutines.test.runTest
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class V353BackgroundSessionTest {

    private val sessionId = "v353-${NSUUID().UUIDString}"

    @AfterTest
    fun cleanup() = runTest { BackgroundDownloadStateStore.remove(sessionId, 1) }

    private suspend fun configuration(isDiscretionary: Boolean?) =
        IosBackgroundUrlSessionManager.sessionConfiguration(sessionId, null, isDiscretionary)

    private suspend fun storeTransfer(discretionary: Boolean) = BackgroundDownloadStateStore.put(
        BackgroundDownloadStateStore.Entry(
            sessionIdentifier = sessionId,
            taskIdentifier = 1,
            savePath = "/tmp/file",
            workerName = "IosBackgroundDownloadWorker",
            createdAtMs = 1,
            discretionary = discretionary
        )
    )

    @Test
    fun theSessionIsDiscretionaryOnlyWhenAsked() = runTest {
        assertTrue(configuration(isDiscretionary = true).isDiscretionary())
        assertFalse(configuration(isDiscretionary = false).isDiscretionary())
        assertFalse(configuration(isDiscretionary = null).isDiscretionary())
    }

    @Test
    fun afterARelaunchTheSettingComesFromTheStoredTransfer() = runTest {
        storeTransfer(discretionary = true)
        BackgroundDownloadStateStore.invalidateInMemoryCacheForTest()
        assertTrue(configuration(isDiscretionary = null).isDiscretionary())
        assertFalse(configuration(isDiscretionary = false).isDiscretionary(), "the caller's value wins")
        storeTransfer(discretionary = false)
        assertFalse(configuration(isDiscretionary = null).isDiscretionary())
    }

    @Test
    fun theLogLeavesOutCredentialsInTheUrl() {
        assertEquals(
            "Background URLSession download queued: id=7 url=https://[REDACTED]@cdn.example.com/a.zip?[REDACTED] session=s",
            queuedMessage(
                "download", 7, "https://user:pass@cdn.example.com/a.zip?X-Amz-Signature=secret", "s"
            )
        )
    }
}
