package dev.brewkits.kmpworkmanager.sample.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.sample.background.WorkerTypes
import dev.brewkits.kmpworkmanager.workers.config.HttpRequestConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource

private const val OUTBOX_ID = "demo-outbox"
private const val PERF_TAG = "demo-perf"
private const val PERF_COUNT = 50

/** 3.6.0: appending to a chain, a retry budget per step, and checks for safety and speed. */
@Composable
internal fun Release360Demos(
    scheduler: BackgroundTaskScheduler,
    enabled: Boolean,
    run: (String, suspend () -> Unit) -> Unit,
    notify: suspend (String) -> Unit
) {
    suspend fun append(item: String) = scheduler
        .beginWith(TaskRequest(WorkerTypes.OUTBOX_WORKER, inputJson = item))
        .withId(OUTBOX_ID, ExistingPolicy.APPEND)
        .enqueue()

    // A new number for each item, also after the screen was left and opened again.
    fun newItem() = "item ${Random.nextInt(1_000, 10_000)}"

    DemoSection(title = "New in 3.6.0", icon = Icons.Default.NewReleases) {
        Text(
            "Chains run when the system lets them. On iOS that can take long while the app is open.",
            style = MaterialTheme.typography.bodySmall
        )
        DemoCard(
            title = "Outbox: Append One Item",
            description = "APPEND adds a step to the chain, also while it runs",
            icon = Icons.Default.Add,
            enabled = enabled,
            onClick = {
                run("Outbox append") {
                    val item = newItem()
                    append(item)
                    notify("$item waits in the outbox")
                }
            }
        )
        DemoCard(
            title = "Outbox: Burst of 10 Appends",
            description = "10 items in a row, none of them lost or sent out of order",
            icon = Icons.Default.Bolt,
            enabled = enabled,
            onClick = {
                run("Outbox burst") {
                    repeat(10) { append("burst ${it + 1}") }
                    notify("10 items wait in the outbox")
                }
            }
        )
        DemoCard(
            title = "Outbox: Cancel, Then Append",
            description = "Nothing of the cancelled chain comes back",
            icon = Icons.Default.DeleteSweep,
            enabled = enabled,
            onClick = {
                run("Outbox cancel") {
                    scheduler.cancel(OUTBOX_ID)
                    append("first after cancel")
                    notify("Outbox cancelled, one new item waits")
                }
            }
        )
        DemoCard(
            title = "Retry Budget per Step",
            description = "3 steps that each fail once, with maxRetries = 1",
            icon = Icons.Default.Replay,
            enabled = enabled,
            onClick = {
                run("Retry per step") {
                    val run = Random.nextInt(1_000, 10_000)
                    fun step(number: Int) = TaskRequest(
                        WorkerTypes.FLAKY_ONCE_WORKER,
                        inputJson = "run $run step $number",
                        constraints = Constraints(maxRetries = 1, backoffDelayMs = 10_000)
                    )
                    scheduler.beginWith(step(1)).then(step(2)).then(step(3))
                        .withId("demo-retry-per-step", ExistingPolicy.REPLACE)
                        .enqueue()
                    notify("Chain of 3 flaky steps scheduled")
                }
            }
        )
        DemoCard(
            title = "Security: Blocked Metadata URL",
            description = "The HTTP worker refuses the cloud metadata address; see History",
            icon = Icons.Default.Shield,
            enabled = enabled,
            onClick = {
                run("Blocked URL") {
                    val result = scheduler.enqueue(
                        id = "demo-blocked-url",
                        trigger = TaskTrigger.OneTime(),
                        workerClassName = WorkerTypes.HTTP_REQUEST_WORKER,
                        inputJson = Json.encodeToString(
                            HttpRequestConfig(url = "http://169.254.169.254/latest/meta-data/")
                        )
                    )
                    notify(
                        if (result == ScheduleResult.ACCEPTED) "Scheduled; the worker will refuse the URL"
                        else "Not scheduled: $result"
                    )
                }
            }
        )
        DemoCard(
            title = "Performance: Time $PERF_COUNT Enqueues",
            description = "Schedules $PERF_COUNT delayed tasks, shows the time, cancels them by tag",
            icon = Icons.Default.Speed,
            enabled = enabled,
            onClick = {
                run("Enqueue timing") {
                    val start = TimeSource.Monotonic.markNow()
                    var accepted = 0
                    repeat(PERF_COUNT) {
                        val result = scheduler.enqueue(
                            id = "demo-perf-$it",
                            trigger = TaskTrigger.OneTime(initialDelayMs = 1.hours.inWholeMilliseconds),
                            workerClassName = WorkerTypes.SYNC_WORKER,
                            tags = setOf(PERF_TAG)
                        )
                        if (result == ScheduleResult.ACCEPTED) accepted++
                    }
                    val elapsed = start.elapsedNow().inWholeMilliseconds
                    scheduler.cancelByTag(PERF_TAG)
                    notify("$accepted of $PERF_COUNT enqueued in $elapsed ms, then cancelled")
                }
            }
        )
    }
}
