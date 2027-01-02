package dev.brewkits.kmpworkmanager.workers

import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.workers.builtins.HttpDownloadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpRequestWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpSyncWorker
import dev.brewkits.kmpworkmanager.workers.builtins.HttpUploadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.ParallelHttpDownloadWorker
import dev.brewkits.kmpworkmanager.workers.builtins.ParallelHttpUploadWorker
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** A failure message is logged and kept in the history, so it must not quote the configuration. */
class V360ConfigSecretTest {

    @Test
    fun aMalformedConfiguration_isNotQuotedInTheFailure() = runTest {
        val input = """{"headers":{"Authorization":"Bearer SECRET-7f3a"},"url":"""
        listOf(
            HttpRequestWorker(), HttpSyncWorker(), HttpUploadWorker(), HttpDownloadWorker(),
            ParallelHttpDownloadWorker(), ParallelHttpUploadWorker()
        ).forEach { worker ->
            val result = worker.doWork(input, WorkerEnvironment(null) { false })

            assertIs<WorkerResult.Failure>(result)
            assertFalse("SECRET-7f3a" in result.message, "${worker::class.simpleName}: ${result.message}")
        }
    }
}
