@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.DynamicTaskDispatcher
import dev.brewkits.kmpworkmanager.background.data.decodeFromPathComponent
import dev.brewkits.kmpworkmanager.workers.builtins.BackgroundDownloadStateStore
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.stringWithContentsOfFile

/**
 * Lets a Widget or Share Extension see what the main app has scheduled, when the app was
 * initialized with the same `appGroupIdentifier`.
 *
 * Strictly read-only: it never creates, repairs or deletes a file, so it is safe to use while
 * the app is running. Each call reads the disk again and returns a snapshot.
 *
 * ```swift
 * let reader = IosSharedTaskReader.companion.open(appGroupIdentifier: "group.com.example.myapp")
 * let uploads = reader?.pendingTransfers().filter { $0.isUpload } ?? []
 * ```
 */
public class IosSharedTaskReader internal constructor(private val container: NSURL) {

    /** Single tasks (not chains) that are scheduled, waiting to retry, or running. */
    public fun scheduledTasks(): List<IosScheduledTask> =
        readTasks("metadata/tasks", isPeriodic = false) + readTasks("metadata/periodic", isPeriodic = true)

    /** Background `URLSession` downloads and uploads whose completion has not been handled yet. */
    public fun pendingTransfers(): List<IosPendingTransfer> =
        BackgroundDownloadStateStore.readFromContainer(container).map {
            val isUpload = it.transferType == BackgroundDownloadStateStore.TransferType.UPLOAD
            IosPendingTransfer(
                workerName = it.workerName,
                isUpload = isUpload,
                filePath = if (isUpload) it.sourcePath ?: it.savePath else it.savePath,
                startedAtMs = it.createdAtMs
            )
        }

    private fun readTasks(directory: String, isPeriodic: Boolean): List<IosScheduledTask> {
        val path = container.path?.let { "$it/$directory" } ?: return emptyList()
        val files = NSFileManager.defaultManager.contentsOfDirectoryAtPath(path, null).orEmpty()
        return files.mapNotNull { file ->
            val name = (file as? String)?.takeIf { it.endsWith(".json") } ?: return@mapNotNull null
            val metadata = readMetadata("$path/$name") ?: return@mapNotNull null
            IosScheduledTask(
                id = name.removeSuffix(".json").decodeFromPathComponent(),
                workerClassName = metadata["workerClassName"] ?: return@mapNotNull null,
                isPeriodic = isPeriodic,
                inputJson = metadata["inputJson"]?.takeIf { it.isNotEmpty() },
                tags = metadata[DynamicTaskDispatcher.META_TAGS]?.split(',')?.toSet().orEmpty(),
                deadlineMs = metadata[DynamicTaskDispatcher.META_DEADLINE_MS]?.toLongOrNull()
            )
        }
    }

    /** `null` for a file that vanished or cannot be decoded; repairing it is the app's job. */
    private fun readMetadata(path: String): Map<String, String>? {
        val text = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null) ?: return null
        return try {
            Json.decodeFromString<Map<String, String>>(text)
        } catch (_: SerializationException) {
            null
        }
    }

    public companion object {
        /** `null` when the calling target has no entitlement for [appGroupIdentifier]. */
        public fun open(appGroupIdentifier: String): IosSharedTaskReader? =
            NSFileManager.defaultManager
                .containerURLForSecurityApplicationGroupIdentifier(appGroupIdentifier)
                ?.let(::IosSharedTaskReader)
    }
}

/** A task found by [IosSharedTaskReader.scheduledTasks]. */
public class IosScheduledTask internal constructor(
    public val id: String,
    public val workerClassName: String,
    public val isPeriodic: Boolean,
    public val inputJson: String?,
    public val tags: Set<String>,
    public val deadlineMs: Long?
)

/** A transfer found by [IosSharedTaskReader.pendingTransfers]. */
public class IosPendingTransfer internal constructor(
    public val workerName: String,
    public val isUpload: Boolean,
    /** Destination of a download, or the file being uploaded. */
    public val filePath: String,
    public val startedAtMs: Long
)
