package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

/** `maxRetries = Int.MAX_VALUE` used to overflow into a negative cap and fail on the first run. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V351UnlimitedRetryTest {

    @Test
    fun unlimitedRetries_keepRetrying() {
        for (outcome in listOf(WorkerResult.Retry("later"), WorkerResult.Failure("boom", shouldRetry = true))) {
            for (attempt in listOf(0, 1, 1_000)) {
                assertTrue(run(outcome, attempt) is Result.Retry, "$outcome at attempt $attempt")
            }
        }
    }

    private fun run(outcome: WorkerResult, attempt: Int): Result {
        RetryCapTestWorker.factoryHolder = object : AndroidWorkerFactory {
            override fun createWorker(workerClassName: String) = object : AndroidWorker {
                override suspend fun doWork(input: String?, env: WorkerEnvironment) = outcome
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val input = Data.Builder()
            .putString("workerClassName", "W")
            .putInt(NativeTaskScheduler.KEY_MAX_RETRIES, Int.MAX_VALUE)
            .build()
        val worker = TestListenableWorkerBuilder<RetryCapTestWorker>(context)
            .setInputData(input).setRunAttemptCount(attempt).build()
        return runBlocking { worker.doWork() }
    }
}
