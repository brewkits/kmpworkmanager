package dev.brewkits.kmpworkmanager.persistence

import dev.brewkits.kmpworkmanager.background.data.IosFileCoordinator
import okio.FileSystem
import okio.IOException
import dev.brewkits.kmpworkmanager.utils.LogTags
import dev.brewkits.kmpworkmanager.utils.Logger
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import platform.Foundation.NSURL

/**
 * Streams a JSONL file line-by-line using Okio.
 *
 * Peak RAM is minimal as Okio handles buffering and line detection internally.
 * This implementation is safe against multi-byte UTF-8 character corruption
 * on chunk boundaries, which was a risk with the manual NSInputStream approach.
 */
internal fun streamLinesFromPath(path: String, block: (String) -> Unit) {
    try {
        FileSystem.SYSTEM.source(path.toPath()).buffer().use { source ->
            while (true) {
                val line = source.readUtf8Line() ?: break
                if (line.isNotBlank()) block(line)
            }
        }
    } catch (e: IOException) {
        // Callers show nothing then. To write the lines back, use [readLines].
        Logger.w(LogTags.SCHEDULER, "Cannot read $path: ${e.message}")
    }
}

/**
 * Streams a JSONL file line-by-line inside an NSFileCoordinator read lock.
 */
internal fun streamLinesCoordinated(url: NSURL, block: (String) -> Unit) {
    IosFileCoordinator.coordinateSync(url, write = false) { safeUrl ->
        val path = safeUrl.path ?: return@coordinateSync
        streamLinesFromPath(path, block)
    }
}

/**
 * All lines of the file at [path], for a caller that writes them back.
 *
 * @throws IOException if the file cannot be read, while the device is locked for example. Taking that for an
 * empty file would delete what is in it.
 */
internal fun readLines(path: String): List<String> = FileSystem.SYSTEM.read(path.toPath()) {
    generateSequence { readUtf8Line() }.filter { it.isNotBlank() }.toList()
}

/** Adds a line. If the app died while writing the last one, that one is lost, but not this one as well. */
internal fun appendLine(path: String, line: String) {
    FileSystem.SYSTEM.openReadWrite(path.toPath()).use { file ->
        val size = file.size()
        val isTorn = size > 0 && ByteArray(1).also { file.read(size - 1, it, 0, 1) }[0] != '\n'.code.toByte()
        file.sink(size).buffer().use { it.writeUtf8(if (isTorn) "\n$line\n" else "$line\n") }
    }
}

/** Replaces the file in one step, so there is always either the old or the new content. */
internal fun replaceLines(path: String, lines: List<String>) {
    val temp = "$path.tmp".toPath()
    FileSystem.SYSTEM.write(temp) { lines.forEach { writeUtf8(it).writeUtf8("\n") } }
    FileSystem.SYSTEM.atomicMove(temp, path.toPath())
}
