package dev.brewkits.kmpworkmanager.sample.background

import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.TaskEventBus
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.sample.utils.LogTags
import dev.brewkits.kmpworkmanager.sample.utils.Logger
import kotlinx.coroutines.delay

/** Sends one item of the demo outbox. Slow enough to append another one while it runs. */
class OutboxWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        Logger.i(LogTags.WORKER, "Outbox: sending $input")
        delay(1_500)
        TaskEventBus.emit(TaskCompletionEvent(taskName = "Outbox", success = true, message = "Sent $input"))
        return WorkerResult.Success(message = "Sent $input")
    }
}

/** Fails the first time it sees an input, and succeeds on the retry. */
class FlakyOnceWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val step = input.orEmpty()
        if (failed.add(step)) {
            Logger.w(LogTags.WORKER, "Flaky: $step fails, to be retried")
            return WorkerResult.Failure("$step failed once", shouldRetry = true)
        }
        TaskEventBus.emit(TaskCompletionEvent(taskName = "Flaky", success = true, message = "$step passed on retry"))
        return WorkerResult.Success()
    }

    private companion object {
        // The steps of a chain run one after another, so nothing writes this at the same time.
        val failed = mutableSetOf<String>()
    }
}
