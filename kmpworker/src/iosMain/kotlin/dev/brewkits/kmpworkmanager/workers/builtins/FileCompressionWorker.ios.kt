@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.AppDispatchers
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.workers.config.CompressionLevel
import dev.brewkits.kmpworkmanager.workers.config.FileCompressionConfig
import dev.brewkits.kmpworkmanager.workers.utils.SecurityValidator
import kotlinx.cinterop.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.Foundation.NSFileManager
import platform.posix.*
import platform.zlib.*

/**
 * iOS implementation of file compression using native zlib (system library).
 *
 * **Status: REAL ZIP implementation via `platform.zlib`.**
 * Uses Apple's system `/usr/lib/libz.dylib` (always present on iOS) to produce
 * a standards-compliant PKZIP archive — readable by macOS Finder, Windows Explorer,
 * `unzip` CLI, and any other standard ZIP reader. No external Swift packages or
 * cinterop stubs required; `platform.zlib` is bundled with the Kotlin/Native iOS SDK.
 *
 * **PKZIP Structure (DEFLATE):**
 * ```
 * [Local File Header 0x04034b50] [Compressed Data] ...
 * [Central Directory Entry 0x02014b50] ...
 * [End of Central Directory Record 0x06054b50]
 * ```
 *
 * **Memory Footprint:** O(1) RAM. The input file is streamed in 64 KiB chunks through
 * `deflate()` directly to the output file — no full-file buffers in memory.
 *
 * **Compression Level Mapping:**
 * - `LOW`    → `Z_BEST_SPEED` (1)
 * - `MEDIUM` → `Z_DEFAULT_COMPRESSION` (6)
 * - `HIGH`   → `Z_BEST_COMPRESSION` (9)
 *
 * **Fallback (`allowIosUncompressedFallback`):** This flag is kept for backward API
 * compatibility but is no longer needed — the worker now always produces a real ZIP
 * archive. Setting it to `true` on v3.2.0+ has no effect beyond a log warning.
 */
@OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)
internal actual suspend fun platformCompress(config: FileCompressionConfig): WorkerResult {
    val fileManager = NSFileManager.defaultManager

    // Validate BOTH paths (unlike Android's platformCompress, this file previously validated
    // neither). Both paths can come from a chain step's merged input (ChainInputMerger lets
    // an earlier, less-trusted step's output overwrite same-named fields when
    // mergeOutputFromPreviousStep = true), so skipping validation here left inputPath
    // (used for deleteOriginal's recursive delete) and outputPath both open to path
    // traversal / writing-outside-intended-directory regardless of where the string
    // actually originated from.
    if (!SecurityValidator.validateFilePath(config.inputPath)) {
        return WorkerResult.Failure("Invalid input path: ${config.inputPath}")
    }
    if (!SecurityValidator.validateFilePath(config.outputPath)) {
        return WorkerResult.Failure("Invalid output path: ${config.outputPath}")
    }

    if (!fileManager.fileExistsAtPath(config.inputPath)) {
        return WorkerResult.Failure("Input file does not exist: ${config.inputPath}")
    }

    if (config.allowIosUncompressedFallback) {
        Logger.w(
            "FileCompressionWorker",
            "allowIosUncompressedFallback is set but no longer needed — " +
                "iOS now produces a real PKZIP archive via platform.zlib."
        )
    }

    fileManager.createDirectoryAtPath(
        config.outputPath.substringBeforeLast('/'),
        withIntermediateDirectories = true,
        attributes = null,
        error = null
    )
    val unsafe = unsafeCompressionPaths(resolved(config.inputPath), resolved(config.outputPath), config.deleteOriginal)
    if (unsafe != null) return WorkerResult.Failure(unsafe)

    return withContext(AppDispatchers.IO) {
        try {
            val partial = partialArchivePath(config.outputPath)
            val sizes = try {
                writeArchive(config, partial, checkActive = { ensureActive() }).also {
                    // Atomic, and only now: an earlier archive stays until the new one is complete.
                    if (rename(partial, config.outputPath) != 0) fail("Cannot write ${config.outputPath}")
                }
            } finally {
                remove(partial) // Already renamed, unless something went wrong.
            }

            if (config.deleteOriginal) {
                if (fileManager.removeItemAtPath(config.inputPath, null)) {
                    Logger.i("FileCompressionWorker", "Deleted original: ${config.inputPath}")
                } else {
                    Logger.w("FileCompressionWorker", "Failed to delete original: ${config.inputPath}")
                }
            }

            val ratio = if (sizes.original > 0) (sizes.compressed * 100.0 / sizes.original).toInt() else 0
            WorkerResult.Success(
                message = "Compressed ${SecurityValidator.formatByteSize(sizes.original)} → " +
                    "${SecurityValidator.formatByteSize(sizes.compressed)} ($ratio% of original). " +
                    "Output: ${config.outputPath}",
                data = buildJsonObject {
                    put("originalSize", sizes.original)
                    put("compressedSize", sizes.compressed)
                    put("compressionRatio", ratio)
                    put("outputPath", config.outputPath)
                    put("deletedOriginal", config.deleteOriginal)
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: ZipException) {
            Logger.e("FileCompressionWorker", "ZIP compression failed: ${e.message}")
            WorkerResult.Failure("ZIP compression failed: ${e.message}")
        } catch (e: Exception) {
            Logger.e("FileCompressionWorker", "Compression error", e)
            WorkerResult.Failure("Compression failed: ${e.message}")
        }
    }
}

/** Thrown when the archive cannot be written. */
private class ZipException(msg: String) : Exception(msg)

private fun fail(message: String): Nothing = throw ZipException(message)

private class ArchiveSizes(val original: Long, val compressed: Long)

/** The absolute path without symlinks; [path] itself need not exist, but its folder must. */
private fun resolved(path: String): String = memScoped {
    val buffer = allocArray<ByteVar>(PATH_MAX)
    realpath(path, buffer)?.toKString()
        ?: realpath(path.substringBeforeLast('/').ifEmpty { "/" }, buffer)?.let {
            it.toKString().trimEnd('/') + "/" + path.substringAfterLast('/')
        }
        ?: path
}

private fun writeArchive(config: FileCompressionConfig, target: String, checkActive: () -> Unit): ArchiveSizes {
    val file = fopen(target, "wb") ?: fail("Cannot open output file: $target")
    var open = true
    try {
        val writer = ZipWriter(file, config.level, checkActive)
        val archive = setOf(resolved(config.outputPath), resolved(target))
        val name = config.inputPath.trimEnd('/').substringAfterLast('/')
        if (isDirectory(config.inputPath)) {
            addFolder(writer, config.inputPath.trimEnd('/'), name) {
                isExcluded(it.substringAfterLast('/'), config.excludePatterns) || resolved(it) in archive
            }
        } else {
            if (isExcluded(name, config.excludePatterns)) fail("File '$name' is excluded by a pattern")
            writer.addFile(config.inputPath, name)
        }
        val size = writer.finish()
        open = false
        // fclose writes what is still buffered, so a full disk can show only here.
        if (fclose(file) != 0) fail("Cannot finish the archive, errno $errno")
        return ArchiveSizes(writer.originalSize, size)
    } finally {
        if (open) fclose(file)
    }
}

private fun isDirectory(path: String): Boolean = memScoped {
    val isDir = alloc<BooleanVar>()
    NSFileManager.defaultManager.fileExistsAtPath(path, isDir.ptr) && isDir.value
}

/** Same entry names as on Android: relative to the folder's parent, so they start with the folder's own name. */
private fun addFolder(writer: ZipWriter, path: String, entryName: String, skip: (String) -> Boolean) {
    val children = NSFileManager.defaultManager.contentsOfDirectoryAtPath(path, null)
        ?: fail("Cannot read folder $path")
    for (child in children.map { it as String }.sorted()) {
        val childPath = "$path/$child"
        when {
            skip(childPath) -> Logger.d("FileCompressionWorker", "Excluded: $entryName/$child")
            isDirectory(childPath) -> addFolder(writer, childPath, "$entryName/$child", skip)
            else -> writer.addFile(childPath, "$entryName/$child")
        }
    }
}

/**
 * Writes a PKZIP archive to [file], one 64 KiB chunk at a time:
 *
 * ```
 * local header, name, DEFLATE data   (for each file)
 * central directory record, name     (for each file)
 * end of central directory
 * ```
 *
 * Every write is checked: on a full disk `fwrite` fails without any exception, and the caller would
 * go on to delete the input. No ZIP64, so what does not fit in the 32-bit fields is refused.
 */
private class ZipWriter(
    private val file: CPointer<FILE>,
    level: CompressionLevel,
    private val checkActive: () -> Unit
) {
    private class Entry(
        val name: ByteArray,
        val time: UInt,
        val crc: UInt,
        val compressed: Long,
        val size: Long,
        val offset: Long
    )

    private val zlibLevel = when (level) {
        CompressionLevel.LOW -> Z_BEST_SPEED
        CompressionLevel.MEDIUM -> Z_DEFAULT_COMPRESSION
        CompressionLevel.HIGH -> Z_BEST_COMPRESSION
    }
    private val entries = mutableListOf<Entry>()
    private var position = 0L

    var originalSize = 0L
        private set

    fun addFile(path: String, entryName: String) {
        val name = entryName.encodeToByteArray()
        if (name.size > MAX_16 || entries.size == MAX_16) fail("Too many files, or name too long: $path")
        val input = fopen(path, "rb") ?: fail("Cannot open input file: $path")
        try {
            val start = position
            val time = dosTime(path)
            write(LittleEndian(LOCAL_HEADER_SIZE).int(0x04034b50u).header(time, 0u, 0L, 0L, name.size).bytes)
            write(name)

            var crc = 0u
            var size = 0L
            val dataStart = position
            deflate(input, path) { chunk, length ->
                crc = crc32(crc.convert(), chunk.reinterpret(), length.convert()).convert()
                size += length
            }
            val entry = Entry(name, time, crc, position - dataStart, size, start)
            if (position > MAX_32 || size > MAX_32) fail("Files over 4 GB are not supported: $path")

            // CRC and sizes are known only now: put them into the local header.
            if (fseek(file, start + CRC_OFFSET, SEEK_SET) != 0) fail("Seek failed, errno $errno")
            write(LittleEndian(12).int(crc).int(entry.compressed.toUInt()).int(size.toUInt()).bytes)
            position -= 12
            if (fseek(file, 0, SEEK_END) != 0) fail("Seek failed, errno $errno")

            entries += entry
            originalSize += size
        } finally {
            fclose(input)
        }
    }

    /** Returns the size of the archive. */
    fun finish(): Long {
        val directory = position
        for (e in entries) {
            write(
                LittleEndian(CENTRAL_RECORD_SIZE).int(0x02014b50u).short(VERSION)
                    .header(e.time, e.crc, e.compressed, e.size, e.name.size)
                    .short(0).short(0).short(0).int(0u) // comment, disk, attributes
                    .int(e.offset.toUInt()).bytes
            )
            write(e.name)
        }
        if (position > MAX_32) fail("Archives over 4 GB are not supported")
        write(
            LittleEndian(END_RECORD_SIZE).int(0x06054b50u).short(0).short(0)
                .short(entries.size).short(entries.size)
                .int((position - directory).toUInt()).int(directory.toUInt()).short(0).bytes
        )
        return position
    }

    /** The fields that the local header and the central directory have in common. */
    private fun LittleEndian.header(time: UInt, crc: UInt, compressed: Long, size: Long, nameLength: Int) =
        short(VERSION).short(UTF8_NAME).short(Z_DEFLATED).int(time)
            .int(crc).int(compressed.toUInt()).int(size.toUInt()).short(nameLength).short(0)

    private fun deflate(input: CPointer<FILE>, path: String, onRead: (CPointer<ByteVar>, Int) -> Unit) = memScoped {
        val stream = alloc<z_stream>()
        stream.zalloc = null
        stream.zfree = null
        stream.opaque = null
        // -15: raw DEFLATE without a zlib wrapper, as ZIP needs it.
        val init = deflateInit2(stream.ptr, zlibLevel, Z_DEFLATED, -15, MAX_MEM_LEVEL, Z_DEFAULT_STRATEGY)
        if (init != Z_OK) fail("deflateInit2 failed: $init")
        try {
            val inBuffer = allocArray<ByteVar>(CHUNK)
            val outBuffer = allocArray<ByteVar>(CHUNK)
            var flush = Z_NO_FLUSH
            while (flush != Z_FINISH) {
                checkActive()
                val length = fread(inBuffer, 1u, CHUNK.convert(), input).toInt()
                if (ferror(input) != 0) fail("Cannot read $path, errno $errno")
                if (length > 0) onRead(inBuffer, length)
                flush = if (feof(input) != 0) Z_FINISH else Z_NO_FLUSH
                stream.avail_in = length.convert()
                stream.next_in = inBuffer.reinterpret()
                do {
                    stream.avail_out = CHUNK.convert()
                    stream.next_out = outBuffer.reinterpret()
                    if (deflate(stream.ptr, flush) == Z_STREAM_ERROR) fail("deflate failed")
                    write(outBuffer, CHUNK - stream.avail_out.toInt())
                } while (stream.avail_out == 0u)
            }
        } finally {
            deflateEnd(stream.ptr)
        }
    }

    private fun write(bytes: ByteArray) = bytes.usePinned { write(it.addressOf(0), bytes.size) }

    private fun write(from: CPointer<ByteVar>, length: Int) {
        if (fwrite(from, 1u, length.convert(), file).toInt() != length) {
            fail("Cannot write the archive, errno $errno")
        }
        position += length
    }

    /** MS-DOS date and time of the last change: two-second steps, 1980 at the earliest. */
    private fun dosTime(path: String): UInt = memScoped {
        val info = alloc<stat>()
        val local = alloc<tm>()
        if (stat(path, info.ptr) != 0) return@memScoped DOS_EPOCH
        val changed = alloc<time_tVar>().apply { value = info.st_mtimespec.tv_sec }
        if (localtime_r(changed.ptr, local.ptr) == null || local.tm_year < 80) return@memScoped DOS_EPOCH
        val date = ((local.tm_year - 80) shl 9) or ((local.tm_mon + 1) shl 5) or local.tm_mday
        val time = (local.tm_hour shl 11) or (local.tm_min shl 5) or (local.tm_sec / 2)
        (date.toUInt() shl 16) or time.toUInt()
    }

    private companion object {
        const val CHUNK = 65536
        const val MAX_16 = 0xFFFF
        const val MAX_32 = 0xFFFFFFFFL
        const val LOCAL_HEADER_SIZE = 30
        const val CENTRAL_RECORD_SIZE = 46
        const val END_RECORD_SIZE = 22
        const val CRC_OFFSET = 14L
        const val VERSION = 20
        const val UTF8_NAME = 1 shl 11
        const val DOS_EPOCH = 0x00210000u // 1 January 1980
    }
}

private class LittleEndian(size: Int) {
    val bytes = ByteArray(size)
    private var next = 0

    fun short(value: Int) = put(value.toUInt(), 2)
    fun int(value: UInt) = put(value, 4)

    private fun put(value: UInt, count: Int) = apply {
        repeat(count) { bytes[next++] = (value shr (8 * it)).toByte() }
    }
}
