@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager.background.data

import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.crc32
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.posix.FILE
import platform.posix.SEEK_SET
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fileno
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.fsync
import platform.posix.ftruncate
import platform.posix.fwrite
import platform.posix.remove
import platform.posix.rename
import platform.posix.stat
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract

/** Not thrown any more: a damaged record costs only itself. */
@Deprecated("Never thrown. Will be removed in 4.0.")
class CorruptQueueException(message: String) : Exception(message)

/** The queue file cannot be read or written. Its content is unchanged. */
internal class QueueFileException(message: String) : Exception(message)

/**
 * The record file of an [AppendOnlyQueue], and nothing else: no locking, no head pointer.
 *
 * ```
 * "KMPQ" as an integer, version       4 + 4 bytes
 * length, text, CRC-32, '\n'          4 + length + 4 + 1 bytes, for each record
 * ```
 *
 * Integers are little-endian. POSIX calls rather than `NSFileHandle`, which reports a full disk as an
 * Objective-C exception, and Kotlin cannot catch those: the app would crash.
 *
 * Several instances and processes use the same file, so what this one remembers about it is checked
 * against the disk by [refresh], which the caller runs first, under its lock.
 */
@Suppress("TooManyFunctions") // One file format; a second class would only pass offsets back and forth.
internal class QueueFile(val path: String) {

    // What the last refresh() found. A new inode means that the file was replaced.
    private var inode = 0uL
    private val offsets = mutableListOf<Long>()
    private var end = HEADER_SIZE
    private var size = 0L

    /** Records in the file, including damaged ones that [read] returns `null` for. */
    val count: Int get() = offsets.size

    /** Bytes in the file. */
    val bytes: Long get() = size

    /** Finds the records written since the last call, or all of them if this is another file now. */
    fun refresh() {
        val (currentInode, currentSize) = status() ?: Pair(0uL, 0L)
        if (currentInode != inode || currentSize < end) {
            offsets.clear()
            end = HEADER_SIZE
            inode = currentInode
        }
        size = currentSize
        if (size > end) open("rb") { scan(it) }
    }

    fun read(index: Int): String? = open("rb") { file ->
        if (hasHeader(file)) recordAt(file, offsets[index])?.decodeToString() else null
    }

    fun readFrom(first: Int): List<String?> {
        if (first >= count) return emptyList()
        return open("rb") { file -> (first until count).map { recordAt(file, offsets[it])?.decodeToString() } }
    }

    fun append(text: String) {
        if (size < HEADER_SIZE || !open("rb") { hasHeader(it) }) {
            if (size > 0) Logger.e(LogTags.QUEUE, "Not a queue file, starting a new one: $path")
            return replaceWith(sequenceOf(text), beforeSwap = {})
        }
        val record = encode(text)
        open("r+b") { file ->
            // A write that was cut short, or damage that nothing readable follows.
            if (size > end) {
                Logger.w(LogTags.QUEUE, "Dropping ${size - end} unreadable bytes at the end of the queue")
                check(ftruncate(fileno(file), end) == 0, "truncate")
            }
            check(fseek(file, end, SEEK_SET) == 0, "seek")
            if (!write(file, record) || fflush(file) != 0) {
                val error = errno
                ftruncate(fileno(file), end)
                throw QueueFileException("Cannot append to $path, errno $error")
            }
        }
        offsets += end
        end += record.size
        size = end
    }

    /**
     * Swaps in a file with exactly [items]. Until the swap, a crash or a full disk leaves the old file
     * as it was. [beforeSwap] runs once the new file is safely on disk.
     */
    fun replaceWith(items: Sequence<String>, beforeSwap: () -> Unit) {
        val temporary = "$path.new"
        val file = fopen(temporary, "wb")
        check(file != null, "create $temporary for")
        var written = write(file, little(MAGIC) + little(VERSION))
        for (item in items) written = written && write(file, encode(item))
        written = written && fflush(file) == 0 && fsync(fileno(file)) == 0
        try {
            check(fclose(file) == 0 && written, "write $temporary for")
            beforeSwap()
            check(rename(temporary, path) == 0, "replace")
        } finally {
            remove(temporary) // Already renamed, unless something went wrong.
        }
        refresh()
    }

    /** Before version 2.3 the queue was a text file, one item per line. `null` if this is not one. */
    fun legacyLines(): Sequence<String>? {
        if ((status()?.second ?: 0L) == 0L || open("rb") { hasHeader(it) }) return null
        return sequence {
            val file = fopen(path, "rb") ?: throw QueueFileException("Cannot open $path, errno $errno")
            try {
                val chunk = ByteArray(CHUNK)
                var line = ByteArray(0)
                while (true) {
                    val length = chunk.usePinned { fread(it.addressOf(0), 1u, CHUNK.convert(), file) }.toInt()
                    if (length == 0) break
                    var start = 0
                    for (i in 0 until length) {
                        if (chunk[i] != NEWLINE) continue
                        yield((line + chunk.copyOfRange(start, i)).decodeToString().trim())
                        line = ByteArray(0)
                        start = i + 1
                    }
                    line += chunk.copyOfRange(start, length)
                }
                if (line.isNotEmpty()) yield(line.decodeToString().trim())
            } finally {
                fclose(file)
            }
        }.filter { it.isNotEmpty() }
    }

    private fun scan(file: CPointer<FILE>) {
        if (!hasHeader(file)) return
        while (true) {
            val next = recordEnd(file, end) ?: findRecordAfter(file, end) ?: return
            offsets += end
            end = next
        }
    }

    /** The end of the record at [offset] judging by its length and closing newline, not its checksum. */
    private fun recordEnd(file: CPointer<FILE>, offset: Long): Long? {
        val length = bytesAt(file, offset, LENGTH_SIZE)?.let { number(it, 0) } ?: return null
        val recordEnd = offset + length.toLong() + OVERHEAD
        val isWhole = length <= MAX_RECORD && recordEnd <= size && bytesAt(file, recordEnd - 1, 1)?.get(0) == NEWLINE
        return recordEnd.takeIf { isWhole }
    }

    /**
     * The length at [offset] is damaged, so it does not lead to the next record. Rather than lose all
     * that follow, look for the next bytes that are a record with a correct checksum.
     */
    private fun findRecordAfter(file: CPointer<FILE>, offset: Long): Long? {
        val rest = bytesAt(file, offset, minOf(size - offset, MAX_SEARCH).toInt()) ?: return null
        val found = (1..rest.size - OVERHEAD).firstOrNull { at ->
            val length = number(rest, at)
            length > 0u && length <= (rest.size - at - OVERHEAD).toUInt() &&
                rest[at + length.toInt() + OVERHEAD - 1] == NEWLINE &&
                recordAt(file, offset + at) != null
        } ?: return null
        Logger.e(LogTags.QUEUE, "Skipping $found damaged bytes at $offset in $path")
        return offset + found
    }

    /** `null` if the record is damaged. */
    private fun recordAt(file: CPointer<FILE>, offset: Long): ByteArray? {
        val length = bytesAt(file, offset, LENGTH_SIZE)?.let { number(it, 0) } ?: return null
        if (length > MAX_RECORD) return null
        val rest = bytesAt(file, offset + LENGTH_SIZE, length.toInt() + CRC_SIZE) ?: return null
        val text = rest.copyOf(length.toInt())
        return text.takeIf { it.crc32() == number(rest, length.toInt()) }
    }

    private fun encode(text: String): ByteArray {
        val bytes = text.encodeToByteArray()
        return little(bytes.size.toUInt()) + bytes + little(bytes.crc32()) + NEWLINE
    }

    private fun hasHeader(file: CPointer<FILE>) = bytesAt(file, 0, LENGTH_SIZE)?.let { number(it, 0) } == MAGIC

    private fun bytesAt(file: CPointer<FILE>, offset: Long, length: Int): ByteArray? {
        val bytes = ByteArray(length)
        if (fseek(file, offset, SEEK_SET) != 0) return null
        if (length == 0) return bytes
        val read = bytes.usePinned { fread(it.addressOf(0), 1u, length.convert(), file) }.toInt()
        return bytes.takeIf { read == length }
    }

    private fun write(file: CPointer<FILE>, bytes: ByteArray): Boolean =
        bytes.usePinned { fwrite(it.addressOf(0), 1u, bytes.size.convert(), file) }.toInt() == bytes.size

    private fun <T> open(mode: String, block: (CPointer<FILE>) -> T): T {
        val file = fopen(path, mode) ?: throw QueueFileException("Cannot open $path, errno $errno")
        return try {
            block(file)
        } finally {
            fclose(file)
        }
    }

    @OptIn(ExperimentalContracts::class)
    private fun check(ok: Boolean, action: String) {
        contract { returns() implies ok }
        if (!ok) throw QueueFileException("Cannot $action $path, errno $errno")
    }

    private fun status(): Pair<ULong, Long>? = memScoped {
        val info = alloc<stat>()
        if (stat(path, info.ptr) == 0) Pair(info.st_ino, info.st_size) else null
    }

    private fun little(value: UInt) = ByteArray(LENGTH_SIZE) { (value shr (8 * it)).toByte() }

    private fun number(bytes: ByteArray, at: Int): UInt =
        (0 until LENGTH_SIZE).fold(0u) { sum, i -> sum or (bytes[at + i].toUByte().toUInt() shl (8 * i)) }

    private companion object {
        const val MAGIC = 0x4B4D5051u
        const val VERSION = 1u
        const val HEADER_SIZE = 8L
        const val LENGTH_SIZE = 4
        const val CRC_SIZE = 4
        const val OVERHEAD = LENGTH_SIZE + CRC_SIZE + 1
        const val MAX_RECORD = 10_000_000u
        const val MAX_SEARCH = 20_000_000L
        const val CHUNK = 65536
        const val NEWLINE = '\n'.code.toByte()
    }
}
