package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Deleting the large inputs of one chain must not touch those of another. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V360OverflowIsolationAndroidTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        OverflowFileRegistry.resetMigrationStateForTesting()
        OverflowFileRegistry.deleteAll(context)
    }

    private fun store(key: String): File {
        val file = File(OverflowFileRegistry.write(context, key, "{}"))
        OverflowFileRegistry.register(context, key, file.absolutePath)
        return file
    }

    @Test
    fun cancellingAChain_keepsTheFilesOfChainsWhoseIdStartsWithItsIdAndAHash() {
        val own = store(OverflowFileRegistry.chainStepKey("outbox", 0, 0, "1a2b3c4d"))
        val ownFromBefore360 = store(OverflowFileRegistry.chainStepKey("outbox", 1, 0))
        val other = store(OverflowFileRegistry.chainStepKey("outbox#1", 0, 0, "5e6f7a8b"))
        val otherFromBefore360 = store(OverflowFileRegistry.chainStepKey("outbox#2", 0, 0))

        OverflowFileRegistry.consumeAndDeleteForChain(context, "outbox")

        assertFalse(own.exists())
        assertFalse(ownFromBefore360.exists())
        assertTrue(other.exists(), "the file of chain outbox#1 was deleted")
        assertTrue(otherFromBefore360.exists(), "the file of chain outbox#2 was deleted")
    }
}
