package dev.brewkits.kmpworkmanager.workers.builtins

import dev.brewkits.kmpworkmanager.utils.messageWithoutInput
import dev.brewkits.kmpworkmanager.KmpWorkManagerRuntime
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.workers.config.FileCompressionConfig

/**
 * Built-in worker for compressing files and directories into ZIP archives.
 *
 * Features:
 * - Recursive directory compression
 * - Three compression levels: low (fast), medium (balanced), high (best compression)
 * - Exclude patterns support (*.tmp, .DS_Store, etc.)
 * - Optional deletion of original files after compression
 * - Compression statistics logging
 *
 * **Platform Support:**
 * - Android: Uses java.util.zip.ZipOutputStream
 * - iOS: Uses platform ZIP APIs
 *
 * **Configuration Example:**
 * ```json
 * {
 *   "inputPath": "/path/to/file/or/directory",
 *   "outputPath": "/path/to/output.zip",
 *   "compressionLevel": "medium",
 *   "excludePatterns": ["*.tmp", ".DS_Store", "*.log"],
 *   "deleteOriginal": false
 * }
 * ```
 */
class FileCompressionWorker : Worker {

    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        Logger.i("FileCompressionWorker", "Starting file compression worker...")

        if (input == null) {
            Logger.e("FileCompressionWorker", "Input configuration is null")
            return WorkerResult.Failure("Input configuration is null")
        }

        return try {
            val config = KmpWorkManagerRuntime.json.decodeFromString<FileCompressionConfig>(input)
            Logger.i("FileCompressionWorker", "Compressing ${config.inputPath} to ${config.outputPath}")

            platformCompress(config)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Compression failures here are typically I/O (disk full, permission)
            // and transient — see HttpUploadWorker for the v2.5 chain-semantics rationale.
            Logger.e("FileCompressionWorker", "Failed to compress file: ${e.messageWithoutInput()}")
            val reason = e.message?.substringBefore("JSON input:")?.trim()
            WorkerResult.Failure("Compression failed: $reason", shouldRetry = true)
        }
    }
}

/**
 * Platform-specific compression function.
 * Must be implemented in androidMain and iosMain source sets.
 *
 * Returns WorkerResult with compression statistics
 *
 * @param config Compression configuration
 * @return WorkerResult with compression details (original size, compressed size, compression ratio)
 */
internal expect suspend fun platformCompress(config: FileCompressionConfig): WorkerResult

/** Whether [name] matches one of the glob [patterns]: `*` is any text, `?` any one character. Ignores case. */
internal fun isExcluded(name: String, patterns: List<String>?): Boolean = patterns.orEmpty().any { pattern ->
    val regex = pattern.map { if (it == '*') ".*" else if (it == '?') "." else Regex.escape(it.toString()) }
    Regex(regex.joinToString(""), RegexOption.IGNORE_CASE).matches(name)
}

/** The archive is written here and moved to its final name only once it is complete. */
internal fun partialArchivePath(outputPath: String): String = "$outputPath.partial"

/**
 * Why this pair of absolute, symlink-free paths would lose data, or `null` if it is safe: the archive
 * would replace its own input, or be deleted together with the folder it was written into.
 */
internal fun unsafeCompressionPaths(input: String, output: String, deleteOriginal: Boolean): String? = when {
    input == output -> "Output path is the input itself: $output"
    deleteOriginal && output.startsWith("$input/") ->
        "deleteOriginal would delete the archive, because it is written inside the input folder: $output"
    else -> null
}
