package dev.brewkits.kmpworkmanager.persistence

import java.io.File
import java.io.RandomAccessFile

/** Adds a line. If the app died while writing the last one, that one is lost, but not this one as well. */
internal fun File.appendLine(line: String) {
    RandomAccessFile(this, "rw").use { file ->
        val size = file.length()
        if (size > 0) file.seek(size - 1)
        val isTorn = size > 0 && file.read() != '\n'.code
        file.seek(size)
        file.write((if (isTorn) "\n$line\n" else "$line\n").toByteArray())
    }
}
