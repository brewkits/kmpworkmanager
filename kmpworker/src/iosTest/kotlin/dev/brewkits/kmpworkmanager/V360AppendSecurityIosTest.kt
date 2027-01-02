@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.ChainExecutor
import dev.brewkits.kmpworkmanager.background.data.ChainProgress
import dev.brewkits.kmpworkmanager.background.data.ChainRun
import dev.brewkits.kmpworkmanager.background.data.IosFileStorage
import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.IosWorker
import dev.brewkits.kmpworkmanager.background.data.IosWorkerFactory
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.data.TaskAttempt
import dev.brewkits.kmpworkmanager.background.data.createFileStorage
import dev.brewkits.kmpworkmanager.background.domain.BGTaskType
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExecutionRecord
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.persistence.ExecutionHistoryStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import dev.brewkits.kmpworkmanager.utils.CustomLogger
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile
import kotlin.time.TimeSource
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What APPEND writes to disk and to the log. */
class V360AppendSecurityIosTest {
    private val dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + "V360AppendSecurityIosTest-" + NSUUID().UUIDString)
    private val storage = open()
    private val opened = mutableListOf(storage)
    private val scheduler = NativeTaskScheduler(fileStorage = storage)
    private val ran = mutableListOf<String>()

    @AfterTest
    fun cleanUp() {
        KmpWorkManagerRuntime.executionHistoryStore = null
        runBlocking {
            scheduler.close()
            opened.forEach { it.close() }
        }
        NSFileManager.defaultManager.removeItemAtURL(dir, null)
    }

    private fun open(): IosFileStorage = createFileStorage(IosFileStorageConfig(diskSpaceBufferBytes = 0L), dir)

    private fun executor(work: suspend (name: String) -> WorkerResult = { WorkerResult.Success() }) = ChainExecutor(
        object : IosWorkerFactory {
            override fun createWorker(workerClassName: String) = object : IosWorker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
                    ran += workerClassName
                    return work(workerClassName)
                }
            }
        },
        BGTaskType.PROCESSING, null, storage
    )

    private fun task(name: String, isIdempotent: Boolean = true, maxRetries: Int? = null) = TaskRequest(
        name,
        constraints = maxRetries?.let { Constraints(maxRetries = it, backoffDelayMs = 0) },
        isIdempotent = isIdempotent
    )

    private suspend fun append(name: String, id: String = "c", on: NativeTaskScheduler = scheduler) =
        on.beginWith(task(name)).withId(id, ExistingPolicy.APPEND).enqueue()

    private suspend fun stepsOf(id: String = "c") =
        storage.loadChainDefinition(id).orEmpty().map { step -> step.single().workerClassName }

    private suspend fun drain(executor: ChainExecutor) {
        while (storage.getQueueSize() > 0) executor.executeChainsInBatch()
    }


    private fun files(): List<String> {
        val all = NSFileManager.defaultManager.enumeratorAtPath(dir.path!!) ?: return emptyList()
        return generateSequence { all.nextObject() as? String }.map { "${dir.path}/$it" }.toList()
    }

    private fun read(path: String) = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)
    private fun write(path: String, text: String) {
        @Suppress("CAST_NEVER_SUCCEEDS")
        (text as NSString).writeToFile(path, true, NSUTF8StringEncoding, null)
    }

    @AfterTest
    fun restoreLogger() = Logger.setCustomLogger(null)

    @Test
    fun aDamagedDefinition_doesNotPutTaskInputInTheLog() = runBlocking {
        scheduler.beginWith(TaskRequest("A", inputJson = """{"token":"SECRET-7f3a"}"""))
            .withId("c", ExistingPolicy.APPEND).enqueue()
        val definition = files().single { it.endsWith("/chains/c.json") }
        // Cut off after the input: the parser quotes what it was reading.
        val text = read(definition)!!
        write(definition, text.substring(0, text.indexOf("SECRET-7f3a") + 14))
        val log = StringBuilder()
        Logger.setCustomLogger(object : CustomLogger {
            override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {
                log.appendLine(message).appendLine(throwable?.message).appendLine(throwable?.cause?.message)
            }
        })

        assertFailsWith<IllegalStateException> { append("B") }
        drain(executor())

        assertFalse("SECRET-7f3a" in log, "the log quotes the input of the task")
    }

    @Test
    fun idsThatLookLikePaths_stayInsideTheStorageDirectory() = runBlocking {
        val outside = dir.URLByDeletingLastPathComponent!!.path!!
        fun siblings() = NSFileManager.defaultManager.contentsOfDirectoryAtPath(outside, null).orEmpty().map { it.toString() }.toSet()
        val before = siblings()
        val ids = listOf("..", ".", "../escape", "../../escape", "a/b/c", "%2e%2e%2fescape", "%2F..%2Fescape")

        ids.forEachIndexed { index, id ->
            append("S$index", id)
            append("T$index", id)
        }
        assertTrue((siblings() - before).none { "escape" in it })
        drain(executor())

        assertEquals(ids.indices.flatMap { listOf("S$it", "T$it") }.sorted(), ran.sorted())
    }
}
