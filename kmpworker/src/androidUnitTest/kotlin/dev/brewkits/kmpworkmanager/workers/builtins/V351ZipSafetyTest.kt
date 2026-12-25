package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.workers.config.FileCompressionConfig
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A failed or badly configured compression must not cost the user their files. */
class V351ZipSafetyTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun compress(input: File, output: File, delete: Boolean = false) = runBlocking {
        platformCompress(FileCompressionConfig(input.path, output.path, deleteOriginal = delete))
    }

    private fun photos() = temp.newFolder("photos").also { File(it, "a.jpg").writeText("a") }

    @Test
    fun ifSomethingCannotBeRead_theInputAndTheOldArchiveStay() {
        val photos = photos()
        val out = File(temp.root, "out.zip")
        assertIs<WorkerResult.Success>(compress(photos, out))
        val old = out.readBytes()
        File(photos, "locked").apply { mkdir(); setReadable(false) }

        assertIs<WorkerResult.Failure>(compress(photos, out, delete = true))

        assertTrue(File(photos, "a.jpg").exists())
        assertContentEquals(old, out.readBytes())
        assertEquals(setOf("out.zip", "photos"), temp.root.list()!!.toSet())
    }

    @Test
    fun anArchiveInsideItsOwnInput() {
        val photos = photos()
        val out = File(photos, "out.zip")
        assertIs<WorkerResult.Failure>(compress(photos, out, delete = true))
        assertTrue(File(photos, "a.jpg").exists())

        repeat(2) { assertIs<WorkerResult.Success>(compress(photos, out)) }
        assertEquals(listOf("photos/a.jpg"), ZipFile(out).use { zip -> zip.entries().toList().map { it.name } })

        assertIs<WorkerResult.Failure>(compress(out, out))
    }

    @Test
    fun excludePatterns_matchAnywhereInTheName() {
        assertTrue(isExcluded("my-cache-1.db", listOf("*cache*")))
        assertTrue(isExcluded("a+b.TMP", listOf("?+b.tmp")))
        assertTrue(!isExcluded("atmp", listOf("*.tmp")))
        assertTrue(!isExcluded("a", null))
    }
}
