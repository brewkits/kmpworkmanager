# API Reference

The public API of `kmpworkmanager`. For the reasons behind it, see the guides:
[Constraints and Triggers](constraints-triggers.md), [Task Chains](task-chains.md),
[Built-in Workers](BUILTIN_WORKERS_GUIDE.md).

- [KmpWorkManager](#kmpworkmanager)
- [BackgroundTaskScheduler](#backgroundtaskscheduler)
- [Workers](#workers)
- [TaskTrigger](#tasktrigger)
- [Constraints](#constraints)
- [Task chains](#task-chains)
- [Task state](#task-state)
- [Events and progress](#events-and-progress)
- [Execution history](#execution-history)
- [TelemetryHook](#telemetryhook)
- [WorkerDiagnostics](#workerdiagnostics)
- [Logger](#logger)
- [Android](#android)
- [iOS](#ios)

---

## KmpWorkManager

```kotlin
// Android
KmpWorkManager.initialize(
    context: Context,
    workerFactory: WorkerFactory, // an AndroidWorkerFactory
    config: KmpWorkManagerConfig = KmpWorkManagerConfig()
)

// iOS
KmpWorkManager.initialize(
    workerFactory: WorkerFactory, // an IosWorkerFactory
    config: KmpWorkManagerConfig = KmpWorkManagerConfig(),
    iosTaskIds: Set<String> = emptySet(),   // more ids than Info.plist lists
    appGroupIdentifier: String? = null      // see IOS_APP_GROUP_STORAGE.md
)
```

Call it once, when the app starts. Later calls are ignored. `isInitialized()` tells whether it was called,
`shutdown()` releases the library and is meant for tests.

`KmpWorkManager.getInstance()` has:

| | Android | iOS |
|---|---|---|
| `backgroundTaskScheduler`, `eventStore` | ✅ | ✅ |
| `workerFactory` | ✅ | – |
| `getExecutionHistory()`, `clearExecutionHistory()` | ✅ | ✅ |
| `singleTaskExecutor`, `chainExecutor`, `dynamicTaskDispatcher` | – | ✅ for `IosBackgroundTaskHandler` |

### KmpWorkManagerConfig

| Property | Default | |
|---|---|---|
| `logLevel` | `INFO` | See [Logger](#logger) |
| `customLogger` | `null` | Gets every log line instead of the console |
| `telemetryHook` | `null` | See [TelemetryHook](#telemetryhook) |
| `minBatteryLevelPercent` | `5` | Below this level and not charging, tasks wait. `0` switches it off. On iOS, for chains, and only if the app has set `UIDevice.isBatteryMonitoringEnabled` |
| `minFreeDiskSpaceBytes` | 50 MB | iOS: below this, new chains and tasks are refused |
| `androidForegroundNotificationTitle` | `null` | Title of the notification of heavy tasks |

---

## BackgroundTaskScheduler

```kotlin
suspend fun enqueue(
    id: String,
    trigger: TaskTrigger,
    workerClassName: String,
    constraints: Constraints = Constraints(),
    inputJson: String? = null,
    policy: ExistingPolicy = ExistingPolicy.REPLACE,
    tags: Set<String> = emptySet(),
    deadlineMs: Long? = null
): ScheduleResult

fun cancel(id: String)
fun cancelAll()
fun cancelByTag(tag: String)
fun cancelByWorkerClass(workerClassName: String)

fun beginWith(task: TaskRequest): TaskChain
fun beginWith(tasks: List<TaskRequest>): TaskChain
suspend fun enqueueChain(chain: TaskChain, id: String? = null, policy: ExistingPolicy = ExistingPolicy.REPLACE)

fun observeTaskState(id: String): Flow<TaskState>
suspend fun queryTasks(
    tags: Set<String> = emptySet(),
    workerClassNames: Set<String> = emptySet(),
    states: Set<TaskState.Kind> = emptySet()
): List<QueriedTask>

suspend fun getExecutionHistory(limit: Int = 100): List<ExecutionRecord>
suspend fun clearExecutionHistory()
fun flushPendingProgress()
```

**`enqueue`**

- `id`: one id is one task or chain. What happens if it exists already is up to `policy`.
- `workerClassName`: the name your factory knows, usually the `name` in `@Worker`.
- `inputJson`: any string. Pass ids and paths rather than content. On Android, input of more than 8 KB is kept
  in a file. For periodic tasks, that much is refused.
- `tags`: labels for `cancelByTag` and `queryTasks`. Not blank, no commas, up to 100 characters.
- `deadlineMs`: a time in epoch milliseconds. A task that has not started by then is skipped. Ignored for
  periodic tasks, and for exact alarms on Android.

**Canceling** also stops tasks and chains that are running. A chain is cancelled as a whole if one of its tasks
matches.

There are shorter forms without input: `enqueueOneTime(id, workerClassName, initialDelayMs)` and
`enqueuePeriodic(id, workerClassName, intervalMs)`, which uses `KEEP`.

### ScheduleResult

| | |
|---|---|
| `ACCEPTED` | Scheduled, or kept as it was with `KEEP` |
| `REJECTED_OS_POLICY` | Not possible: no permission for exact alarms, a trigger the platform does not have, input that is too large, a request that iOS refused. On iOS, a refused request is made again at the next launch |
| `DEADLINE_ALREADY_PASSED` | The window of `Windowed` is over |
| `THROTTLED` | Not used at present |

### ExistingPolicy

| | |
|---|---|
| `KEEP` | The new request is ignored while the old one is waiting or running |
| `REPLACE` | The old one is cancelled |
| `UPDATE` | For periodic tasks: new constraints and input, but the next run stays when it was. Otherwise like `REPLACE` |

---

## Workers

```kotlin
interface Worker {
    suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult
    fun close() {} // called after each run
}

interface WorkerFactory {
    fun createWorker(workerClassName: String): Worker? // null: unknown name
}
```

On Android, factories implement `AndroidWorkerFactory` and return an `AndroidWorker`. On iOS, it is
`IosWorkerFactory` and `IosWorker`. [KSP](../kmpworker-ksp/README.md) generates both from `@Worker`.

### WorkerEnvironment

- `progressListener?.onProgressUpdate(WorkerProgress(progress = 40, message = "…"))` reports progress.
- `isCancelled()` for loops that do not suspend. Suspending code is cancelled by itself.

### WorkerResult

```kotlin
WorkerResult.Success(message: String? = null, data: JsonObject? = null)
WorkerResult.Failure(message: String, shouldRetry: Boolean = false)
WorkerResult.Retry(reason: String, delayMs: Long? = null, attemptCap: Int? = null)
```

- `Success.data` goes to the [event](#events-and-progress), and to the next step of a chain that
  [asks for it](task-chains.md#pass-data-between-steps).
- `Failure` is final, unless `shouldRetry` is set.
- `Retry` tries again, at the earliest after `delayMs`. `attemptCap` limits the number of runs, counting the
  first, and has to be 2 or more. It has priority over `Constraints.maxRetries`.
- An exception and a timeout count like `Failure(shouldRetry = true)`.

```kotlin
class UploadWorker(private val api: Api) : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val path = input ?: return WorkerResult.Failure("No file given")
        return try {
            val id = api.upload(path)
            WorkerResult.Success("Uploaded", buildJsonObject { put("id", id) })
        } catch (e: IOException) {
            WorkerResult.Retry("Network: ${e.message}", attemptCap = 5)
        }
    }
}
```

`CancellationException` must not be caught. A `catch (e: Exception)` does that.

---

## TaskTrigger

```kotlin
TaskTrigger.OneTime(initialDelayMs: Long = 0)
TaskTrigger.Periodic(
    intervalMs: Long,               // 15 minutes or more, else IllegalArgumentException
    flexMs: Long? = null,           // Android
    initialDelayMs: Long = 0,
    runImmediately: Boolean = true  // false: the first run is one interval from now. Not with initialDelayMs
)
TaskTrigger.Windowed(earliest: Long, latest: Long) // epoch milliseconds
TaskTrigger.Exact(atEpochMillis: Long)
TaskTrigger.ContentUri(uriString: String, triggerForDescendants: Boolean = false) // Android
```

Details and platform differences: [Triggers](constraints-triggers.md#triggers).

---

## Constraints

```kotlin
Constraints(
    requiresNetwork: Boolean = false,
    requiresUnmeteredNetwork: Boolean = false,
    requiresCharging: Boolean = false,
    systemConstraints: Set<SystemConstraint> = emptySet(),
    isHeavyTask: Boolean = false,
    backoffPolicy: BackoffPolicy = BackoffPolicy.EXPONENTIAL,
    backoffDelayMs: Long = 30_000,
    maxRetries: Int = -1,
    exactAlarmIOSBehavior: ExactAlarmIOSBehavior = ExactAlarmIOSBehavior.SHOW_NOTIFICATION,
    allowWhileIdle: Boolean = false,       // no effect at present
    qos: Qos = Qos.Background,             // no effect at present
    extras: Map<String, String> = emptyMap() // no effect at present
)
```

Details and platform differences: [Constraints](constraints-triggers.md#constraints).

---

## Task chains

```kotlin
class TaskChain {
    fun then(task: TaskRequest): TaskChain
    fun then(tasks: List<TaskRequest>): TaskChain // in parallel
    fun withId(id: String, policy: ExistingPolicy = ExistingPolicy.REPLACE): TaskChain
    suspend fun enqueue(id: String? = null, policy: ExistingPolicy? = null)
}

TaskRequest(
    workerClassName: String,
    inputJson: String? = null,
    constraints: Constraints? = null,
    priority: TaskPriority = TaskPriority.NORMAL,
    isIdempotent: Boolean = true,
    tags: Set<String> = emptySet(),
    deadlineMs: Long? = null,
    mergeOutputFromPreviousStep: Boolean = false
)
```

See [Task Chains](task-chains.md).

### TaskPriority

`LOW`, `NORMAL`, `HIGH`, `CRITICAL`, for tasks of a chain.

- **Android:** `HIGH` and `CRITICAL` are expedited work, unless the task is heavy or waits for charging, Wi-Fi,
  the battery or an idle device. `LOW` is the same as `NORMAL`.
- **iOS:** the queue is sorted by it before each run.

`TaskRequest.withProfile(TaskQoSProfile)` sets priority and constraints for common cases:
`MEDIA_UPLOAD_OVER_WIFI`, `META_SYNC_BACKGROUND`, `CRITICAL_DEFERRED`.

---

## Task state

`observeTaskState(id)` and `queryTasks(…)` use:

```kotlin
sealed class TaskState {
    object Enqueued; object Running; object Cancelled
    data class Succeeded(val message: String?)
    data class Failed(val message: String?)
    object Unknown // never scheduled, or forgotten by now
}
data class QueriedTask(val id: String, val state: TaskState)
```

`queryTasks`: a task has to match all parameters, and one value of each. An empty set matches everything. On iOS,
`tags` and `workerClassNames` find only tasks that are waiting or running, as nothing else is kept of a finished one.

```kotlin
val waitingUploads = scheduler.queryTasks(
    workerClassNames = setOf("UploadWorker"),
    states = setOf(TaskState.Kind.ENQUEUED)
)
```

On iOS, there is no way to ask the system what is running. `Running` is concluded from the library's own files and
can be wrong for a moment. Cancelling deletes those files, so a cancelled task is usually `Unknown` there, not `Cancelled`.

---

## Events and progress

### TaskEventBus

```kotlin
data class TaskCompletionEvent(
    val taskName: String, // the worker's name
    val success: Boolean,
    val message: String,
    val outputData: JsonObject? = null
)

TaskEventBus.events: SharedFlow<TaskCompletionEvent>
```

The library emits an event when a task has ended, so workers need not do that. New collectors get the last
event. If a collector is slow, old events are dropped after 32.

Events are also stored, for the time when the app was not open:

```kotlin
val eventStore = KmpWorkManager.getInstance().eventStore
eventStore.getUnconsumedEvents().forEach { stored ->
    show(stored.event)
    eventStore.markEventConsumed(stored.id)
}
```

### TaskProgressBus

```kotlin
data class TaskProgressEvent(val taskId: String, val taskName: String, val progress: WorkerProgress)
data class WorkerProgress(
    val progress: Int, // 0..100
    val message: String? = null,
    val currentStep: Int? = null,
    val totalSteps: Int? = null
)

TaskProgressBus.events: SharedFlow<TaskProgressEvent>
```

At most 10 events per second for each task.

---

## Execution history

`getExecutionHistory()` returns what has run, newest first. The last 500 records are kept.

```kotlin
data class ExecutionRecord(
    val id: String,
    val chainId: String,         // for a single task, the id of the task
    val status: ExecutionStatus, // SUCCESS, FAILURE, ABANDONED, SKIPPED, TIMEOUT
    val startedAtMs: Long,
    val endedAtMs: Long,
    val durationMs: Long,
    val totalSteps: Int,
    val completedSteps: Int,
    val failedStep: Int?,
    val errorMessage: String?,
    val retryCount: Int,
    val platform: String,
    val workerClassNames: List<String>
)
```

`ABANDONED` means that there will be no further attempt, `SKIPPED` that it did not run, for example because of
its deadline. On iOS, a single task or a step of a chain that misses its deadline leaves no such record, only a
`TaskCompletionEvent`.

---

## TelemetryHook

For Sentry, Crashlytics and the like. Override what you need. The methods are called on background threads and
must return quickly.

```kotlin
KmpWorkManagerConfig(
    telemetryHook = object : TelemetryHook {
        override fun onTaskFailed(event: TelemetryHook.TaskFailedEvent) {
            crashReporter.log("${event.taskName}: ${event.error}")
        }
    }
)
```

| Method | Event has |
|---|---|
| `onTaskScheduled` | `taskId`, `taskName`, `triggerType`, `initialDelayMs`, `platform` |
| `onTaskStarted` | `taskName`, `chainId`, `stepIndex`, `platform`, `startedAtMs` |
| `onTaskCompleted` | `taskName`, `chainId`, `stepIndex`, `platform`, `success`, `durationMs`, `errorMessage` |
| `onTaskFailed` | `taskName`, `chainId`, `stepIndex`, `platform`, `error`, `durationMs`, `retryCount` |
| `onChainCompleted` | `chainId`, `totalSteps`, `platform`, `durationMs` |
| `onChainFailed` | `chainId`, `failedStep`, `platform`, `error`, `retryCount`, `willRetry` |
| `onChainSkipped` | `chainId`, `platform`, `reason` |

- After a failure, `onTaskCompleted` with `success = false` and then `onTaskFailed` are called. If the worker
  returned `Retry`, only `onTaskFailed` is.
- The three `onChain…` methods are called **on iOS only**. On Android, WorkManager runs each task of a chain as
  work of its own. Use the task events there: they carry `chainId` and `stepIndex`.

---

## WorkerDiagnostics

For a debug screen or a support report. On Android, create an `AndroidWorkerDiagnostics(context)`. On iOS,
there is no public implementation at present.

```kotlin
interface WorkerDiagnostics {
    suspend fun getSchedulerStatus(): SchedulerStatus     // number of waiting tasks
    suspend fun getSystemHealth(): SystemHealthReport     // battery, network, storage, Doze
    suspend fun getTaskStatus(id: String): TaskStatusDetail?
}
```

---

## Logger

```kotlin
KmpWorkManagerConfig(
    logLevel = Logger.Level.DEBUG_LEVEL, // VERBOSE, DEBUG_LEVEL, INFO, WARN, ERROR
    customLogger = object : CustomLogger {
        override fun log(level: Logger.Level, tag: String, message: String, throwable: Throwable?) {
            myLog(tag, message, throwable)
        }
    }
)
```

---

## Android

- `NativeTaskScheduler(context)`: the scheduler. Subclass it to return your own `getAlarmReceiverClass()`.
- `BaseAlarmReceiver`: for your own receiver of exact alarms, see [examples](examples.md#exact-alarms-android).
- `KmpWorkerFactory`: add it to your `DelegatingWorkerFactory` if your app configures WorkManager itself.
- `KmpHeavyWorker`: subclass it for another foreground service type, see
  [the guide](ANDROID_FGS_GUIDE.md).

---

## iOS

`IosBackgroundTaskHandler` has a method for each kind of `BGTask`. Each takes care of the time limit, of
rescheduling, and of `setTaskCompleted`.

```kotlin
fun handleMasterDispatcherTask(task: BGTask, dispatcher: DynamicTaskDispatcher, scheduler: BackgroundTaskScheduler)
fun handleChainExecutorTask(task: BGTask, chainExecutor: ChainExecutor)
fun handleSingleTask(task: BGTask, scheduler: BackgroundTaskScheduler, executor: SingleTaskExecutor)
```

See [Platform Setup](platform-setup.md#ios) for how to register them.

- `IosBackgroundUrlSessionManager.handleBackgroundEvents(sessionIdentifier, completionHandler)`: see
  [Background URLSession](IOS_BACKGROUND_URL_SESSION.md).
- `IosSharedTaskReader.open(appGroupIdentifier)`: reads scheduled tasks from a widget or extension, see
  [App Group storage](IOS_APP_GROUP_STORAGE.md).
- `IosLiveActivityBridge`: see [Live Activities](IOS_LIVE_ACTIVITIES.md).
- For Swift: `createTaskTriggerOneTime`, `createTaskTriggerPeriodic`, both also with seconds, and
  `createConstraints`, all in `TaskTriggerHelperKt`.
