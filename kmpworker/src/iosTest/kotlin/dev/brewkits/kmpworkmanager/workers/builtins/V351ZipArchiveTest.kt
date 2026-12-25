@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.workers.config.FileCompressionConfig
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.posix.SEEK_END
import platform.posix.chmod
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.fwrite
import platform.posix.rewind
import platform.posix.symlink
import platform.zlib.Z_FINISH
import platform.zlib.Z_STREAM_END
import platform.zlib.crc32
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2
import platform.zlib.z_stream
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Archives written on iOS must open, hold every byte, and never cost the user their input. */
class V351ZipArchiveTest {
    private val files = NSFileManager.defaultManager
    private val dir = (NSTemporaryDirectory().trimEnd('/') + "/zip-" + NSUUID().UUIDString)
        .also { files.createDirectoryAtPath(it, true, null, null) }
    private val out = "$dir/out.zip"

    @AfterTest
    fun cleanUp() {
        files.removeItemAtPath(dir, null)
    }

    private fun write(path: String, bytes: ByteArray): ByteArray {
        val full = "$dir/$path"
        files.createDirectoryAtPath(full.substringBeforeLast('/'), true, null, null)
        val file = fopen(full, "wb")!!
        if (bytes.isNotEmpty()) bytes.usePinned { fwrite(it.addressOf(0), 1u, bytes.size.convert(), file) }
        fclose(file)
        return bytes
    }

    private fun read(path: String): ByteArray {
        val file = fopen(path, "rb")!!
        fseek(file, 0, SEEK_END)
        val bytes = ByteArray(ftell(file).toInt())
        rewind(file)
        bytes.usePinned { fread(it.addressOf(0), 1u, bytes.size.convert(), file) }
        fclose(file)
        return bytes
    }

    private fun compress(
        input: String,
        output: String = out,
        exclude: List<String>? = null,
        delete: Boolean = false
    ) = runBlocking {
        platformCompress(FileCompressionConfig("$dir/$input", output, excludePatterns = exclude, deleteOriginal = delete))
    }

    private fun ByteArray.number(at: Int, size: Int) =
        (0 until size).sumOf { (this[at + it].toLong() and 0xFF) shl (8 * it) }.toInt()

    /** Reads both directories of the archive, as strict readers do, and checks that they agree. */
    private fun extract(path: String = out): Map<String, ByteArray> {
        val zip = read(path)
        val end = zip.size - 22
        assertEquals(0x06054b50, zip.number(end, 4))
        val result = mutableMapOf<String, ByteArray>()
        var at = zip.number(end + 16, 4)
        repeat(zip.number(end + 10, 2)) {
            assertEquals(0x02014b50, zip.number(at, 4))
            val nameLength = zip.number(at + 28, 2)
            val name = zip.decodeToString(at + 46, at + 46 + nameLength)
            val local = zip.number(at + 42, 4)
            assertEquals(0x04034b50, zip.number(local, 4))
            // Flags, method, time, CRC, both sizes, name length, extra length.
            assertContentEquals(zip.copyOfRange(at + 8, at + 32), zip.copyOfRange(local + 6, local + 30), name)
            assertEquals(name, zip.decodeToString(local + 30, local + 30 + nameLength))
            val data = local + 30 + nameLength
            val bytes = inflated(zip.copyOfRange(data, data + zip.number(at + 20, 4)), zip.number(at + 24, 4))
            val crc = if (bytes.isEmpty()) 0u else bytes.usePinned {
                crc32(0u, it.addressOf(0).reinterpret<UByteVar>(), bytes.size.convert()).toUInt()
            }
            assertEquals(zip.number(at + 16, 4).toUInt(), crc, name)
            result[name] = bytes
            at += 46 + nameLength
        }
        assertEquals(end, at)
        return result
    }

    private fun inflated(data: ByteArray, size: Int): ByteArray = memScoped {
        val stream = alloc<z_stream>()
        inflateInit2(stream.ptr, -15)
        val bytes = ByteArray(size + 1)
        data.usePinned { from ->
            bytes.usePinned { to ->
                stream.next_in = from.addressOf(0).reinterpret()
                stream.avail_in = data.size.convert()
                stream.next_out = to.addressOf(0).reinterpret()
                stream.avail_out = bytes.size.convert()
                assertEquals(Z_STREAM_END, inflate(stream.ptr, Z_FINISH))
            }
        }
        assertEquals(size, stream.total_out.toInt())
        inflateEnd(stream.ptr)
        bytes.copyOf(size)
    }

    /** The name decides where a misplaced header patch lands, so use one shorter and one longer than 12 bytes. */
    @Test
    fun aSingleFile_comesBackUnchanged() {
        for (name in listOf("a.txt", "a-much-longer-name.txt", "ảnh chụp.jpg", "empty")) {
            val bytes = write(name, if (name == "empty") ByteArray(0) else Random(1).nextBytes(200_000))
            assertIs<WorkerResult.Success>(compress(name))
            assertContentEquals(bytes, extract().getValue(name))
        }
    }

    @Test
    fun aFolder_isArchivedWithEverythingInIt_andOnlyThenDeleted() {
        val a = write("photos/a.jpg", Random(2).nextBytes(70_000))
        val b = write("photos/2026/12/b.jpg", Random(3).nextBytes(10))
        write("photos/2026/skip.tmp", ByteArray(5))
        write("photos/cache/c.jpg", ByteArray(5))

        assertIs<WorkerResult.Success>(compress("photos", exclude = listOf("*.TMP", "cac?e"), delete = true))

        val entries = extract()
        assertEquals(setOf("photos/a.jpg", "photos/2026/12/b.jpg"), entries.keys)
        assertContentEquals(a, entries["photos/a.jpg"])
        assertContentEquals(b, entries["photos/2026/12/b.jpg"])
        assertTrue(!files.fileExistsAtPath("$dir/photos"))
    }

    @Test
    fun ifSomethingCannotBeRead_theInputAndTheOldArchiveStay() {
        write("old", byteArrayOf(1))
        assertIs<WorkerResult.Success>(compress("old"))
        val old = read(out)
        write("photos/a.jpg", ByteArray(9))
        write("photos/locked.jpg", ByteArray(9))
        chmod("$dir/photos/locked.jpg", 0u)

        assertIs<WorkerResult.Failure>(compress("photos", delete = true))

        assertTrue(files.fileExistsAtPath("$dir/photos/a.jpg"))
        assertContentEquals(old, read(out))
        assertEquals(setOf("old", "out.zip", "photos"), files.contentsOfDirectoryAtPath(dir, null)!!.toSet())
    }

    @Test
    fun cancelling_leavesTheInputAndNoPartialArchive() = runBlocking {
        repeat(40) { write("photos/$it.bin", Random(it).nextBytes(200_000)) }
        var outcome: Result<WorkerResult>? = null
        val job: Job = launch {
            outcome = runCatching {
                platformCompress(FileCompressionConfig("$dir/photos", out, deleteOriginal = true))
            }
        }
        while (!files.fileExistsAtPath("$out.partial")) yield()
        job.cancelAndJoin()

        assertIs<CancellationException>(outcome?.exceptionOrNull())
        assertEquals(listOf<Any?>("photos"), files.contentsOfDirectoryAtPath(dir, null))
        assertEquals(40, files.contentsOfDirectoryAtPath("$dir/photos", null)!!.size)
    }

    @Test
    fun anArchiveInsideItsOwnInput() {
        write("photos/a.jpg", ByteArray(9))
        // Would delete the archive along with the folder. Also when a symlink hides that.
        symlink("$dir/photos", "$dir/link")
        for (output in listOf("$dir/photos/out.zip", "$dir/link/out.zip")) {
            assertIs<WorkerResult.Failure>(compress("photos", output, delete = true))
        }
        assertTrue(files.fileExistsAtPath("$dir/photos/a.jpg"))

        // Twice: the archive must not swallow the one before it.
        repeat(2) { assertIs<WorkerResult.Success>(compress("photos", "$dir/photos/out.zip")) }
        assertEquals(setOf("photos/a.jpg"), extract("$dir/photos/out.zip").keys)

        write("x.zip", ByteArray(3))
        assertIs<WorkerResult.Failure>(compress("x.zip", "$dir/x.zip"))
        assertEquals(3, read("$dir/x.zip").size)
    }
}
