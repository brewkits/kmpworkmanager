package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.IosWorker
import dev.brewkits.kmpworkmanager.background.data.IosWorkerFactory
import dev.brewkits.kmpworkmanager.background.data.SingleTaskExecutor
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.persistence.EventStoreConfig
import dev.brewkits.kmpworkmanager.persistence.IosEventStore
import dev.brewkits.kmpworkmanager.persistence.appendLine
import dev.brewkits.kmpworkmanager.persistence.readLines
import dev.brewkits.kmpworkmanager.persistence.replaceLines
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath
import okio.use
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The files with the events and the history, and which telemetry a task without a chain sends. */
class V352EventStoresIosTest {
    private val file = "${NSTemporaryDirectory()}/${NSUUID().UUIDString}.jsonl"

    @AfterTest
    fun cleanUp() {
        FileSystem.SYSTEM.delete(file.toPath())
        KmpWorkManagerRuntime.telemetryHook = null
    }

    @Test
    fun aLineTornByAnAppKill_doesNotTakeTheNextOneWithIt() {
        appendLine(file, "first")
        FileSystem.SYSTEM.appendingSink(file.toPath()).use { it.write(okio.Buffer().writeUtf8("to"), 2) }
        appendLine(file, "third")
        appendLine(file, "fourth")
        assertEquals(listOf("first", "to", "third", "fourth"), readLines(file))
    }

    @Test
    fun anUnreadableFile_isNoEmptyFile() {
        assertFailsWith<IOException> { readLines(NSTemporaryDirectory()) }
    }

    @Test
    fun replacing_leavesNothingElseBehind() {
        replaceLines(file, listOf("a", "b"))
        replaceLines(file, listOf("c"))
        assertEquals(listOf("c"), readLines(file))
        assertEquals(false, FileSystem.SYSTEM.exists("$file.tmp".toPath()))
        replaceLines(file, emptyList())
        assertEquals(emptyList(), readLines(file))
    }

    /** One byte that is no UTF-8 made the whole file unreadable, and the next change deleted all events. */
    @Test
    fun damagedBytes_costOneEvent_notAll() = runBlocking {
        val store = IosEventStore(EventStoreConfig(autoCleanup = false))
        store.clearAll()
        try {
            val first = store.saveEvent(TaskCompletionEvent("First", true, "ok"))
            val events = "${NSHomeDirectory()}/Library/Application Support/dev.brewkits.kmpworkmanager/events/events.jsonl"
            FileSystem.SYSTEM.appendingSink(events.toPath()).use { it.write(okio.Buffer().writeByte(0xFF), 1) }
            store.saveEvent(TaskCompletionEvent("Second", true, "ok"))

            store.markEventConsumed(first)
            assertEquals(listOf("Second"), store.getUnconsumedEvents().map { it.event.taskName })
        } finally {
            store.clearAll()
        }
    }

    @Test
    fun telemetry_seesTasksWithoutAChain() = runBlocking {
        val calls = mutableListOf<String>()
        KmpWorkManagerRuntime.telemetryHook = object : TelemetryHook {
            override fun onTaskStarted(event: TelemetryHook.TaskStartedEvent) {
                calls += "started ${event.taskName}"
            }

            override fun onTaskCompleted(event: TelemetryHook.TaskCompletedEvent) {
                calls += "completed ${event.success} ${event.errorMessage}"
            }

            override fun onTaskFailed(event: TelemetryHook.TaskFailedEvent) {
                calls += "failed ${event.error} ${event.retryCount}"
            }
        }
        suspend fun run(worker: String, result: WorkerResult): List<String> {
            calls.clear()
            val executor = SingleTaskExecutor(object : IosWorkerFactory {
                override fun createWorker(workerClassName: String) = if (workerClassName == "Unknown") null else {
                    object : IosWorker {
                        override suspend fun doWork(input: String?, env: WorkerEnvironment) = result
                    }
                }
            })
            executor.execute(worker, null, 1_000, "id", retryCount = 2)
            return calls.toList()
        }
        assertEquals(listOf("started W", "completed true null"), run("W", WorkerResult.Success()))
        assertEquals(listOf("started W", "completed false x", "failed x 2"), run("W", WorkerResult.Failure("x")))
        assertEquals(listOf("started W", "failed retry requested: x 2"), run("W", WorkerResult.Retry("x")))
        assertEquals(
            listOf("completed false Worker not found: Unknown", "failed Worker not found: Unknown 2"),
            run("Unknown", WorkerResult.Success())
        )
    }
}
