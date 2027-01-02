@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.data.IosFileStorageConfig
import dev.brewkits.kmpworkmanager.background.data.createFileStorage
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.utils.CustomLogger
import dev.brewkits.kmpworkmanager.utils.Logger
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUUID
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse

/** A damaged file must not put its content into the log. */
class V354ParseErrorLogIosTest {
    private val dir = NSURL.fileURLWithPath(NSTemporaryDirectory() + "parse-log-" + NSUUID().UUIDString)
    private val storage = createFileStorage(IosFileStorageConfig(diskSpaceBufferBytes = 0L), dir)

    @AfterTest
    fun cleanUp() {
        Logger.setCustomLogger(null)
        runBlocking { storage.close() }
        NSFileManager.defaultManager.removeItemAtURL(dir, null)
    }

    @Test
    fun aDamagedChainDefinition_doesNotPutTaskInputInTheLog() = runBlocking {
        storage.saveChainDefinition("c", listOf(listOf(TaskRequest("A", inputJson = """{"token":"SECRET-7f3a"}"""))))
        val path = "${dir.path}/chains/c.json"
        val text = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)!!
        // Cut off after the input: the parser quotes what it was reading.
        @Suppress("CAST_NEVER_SUCCEEDS")
        (text.substring(0, text.indexOf("SECRET-7f3a") + 14) as NSString)
            .writeToFile(path, true, NSUTF8StringEncoding, null)
        val log = StringBuilder()
        Logger.setCustomLogger(object : CustomLogger {
            override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {
                log.appendLine(message).appendLine(throwable?.message)
            }
        })

        storage.loadChainDefinition("c")

        assertFalse("SECRET-7f3a" in log, "the log quotes the input of the task")
    }
}
