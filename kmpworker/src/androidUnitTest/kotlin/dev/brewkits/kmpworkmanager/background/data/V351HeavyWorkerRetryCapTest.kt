package dev.brewkits.kmpworkmanager.background.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.google.common.util.concurrent.Futures
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

/** A foreground service that never starts used to retry forever, whatever `maxRetries` said. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V351HeavyWorkerRetryCapTest {

    @Test
    fun maxRetries_limitsRunsThatCannotStartTheService() {
        for (cause in listOf(SecurityException("no permission"), IllegalStateException("not allowed"))) {
            assertTrue(run(cause, maxRetries = 2, attempt = 1) is Result.Retry, "$cause")
            assertTrue(run(cause, maxRetries = 2, attempt = 2) is Result.Failure, "$cause")
            assertTrue(run(cause, maxRetries = 0, attempt = 0) is Result.Failure, "$cause")
            assertTrue(run(cause, maxRetries = null, attempt = 99) is Result.Retry, "$cause")
            assertTrue(run(cause, maxRetries = Int.MAX_VALUE, attempt = 99) is Result.Retry, "$cause")
        }
    }

    private fun run(cause: Exception, maxRetries: Int?, attempt: Int): Result {
        val input = Data.Builder().putString("workerClassName", "W")
        if (maxRetries != null) input.putInt(NativeTaskScheduler.KEY_MAX_RETRIES, maxRetries)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val worker = TestListenableWorkerBuilder<HeavyWorkerUnderTest>(context)
            .setInputData(input.build())
            .setRunAttemptCount(attempt)
            .setForegroundUpdater(ForegroundUpdater { _, _, _ -> Futures.immediateFailedFuture(cause) })
            .build()
        return runBlocking { worker.doWork() }
    }
}

class HeavyWorkerUnderTest(context: Context, params: WorkerParameters) :
    KmpHeavyWorker(context, params, object : AndroidWorkerFactory {
        override fun createWorker(workerClassName: String): AndroidWorker? = error("must not get this far")
    })
