package dev.brewkits.kmpworkmanager.workers

import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.workers.builtins.FileCompressionWorker
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs

class V354CompressionConfigSecretTest {

    @Test
    fun aMalformedConfiguration_isNotQuotedInTheFailure() = runTest {
        val result = FileCompressionWorker()
            .doWork("""{"inputPath":"/x/SECRET-7f3a","outputPath":""", WorkerEnvironment(null) { false })

        assertIs<WorkerResult.Failure>(result)
        assertFalse("SECRET-7f3a" in result.message, result.message)
    }
}
