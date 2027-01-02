# Task Chains

A chain runs tasks one after the other. A step can hold several tasks that run in parallel, and the next step
starts when all of them have succeeded.

- [Build a chain](#build-a-chain)
- [Pass data between steps](#pass-data-between-steps)
- [When a step fails](#when-a-step-fails)
- [Same id, existing chain](#same-id-existing-chain)
- [Cancel and observe](#cancel-and-observe)
- [Android and iOS](#android-and-ios)

---

## Build a chain

```kotlin
scheduler
    .beginWith(TaskRequest(workerClassName = "DownloadWorker"))
    .then(TaskRequest(workerClassName = "ProcessWorker"))
    .then(TaskRequest(workerClassName = "UploadWorker"))
    .withId("video-42")
    .enqueue()
```

With a parallel step:

```kotlin
scheduler
    .beginWith(
        listOf(
            TaskRequest(workerClassName = "SyncContactsWorker"),
            TaskRequest(workerClassName = "SyncCalendarWorker")
        )
    )
    .then(TaskRequest(workerClassName = "MergeWorker"))
    .withId("sync-all")
    .enqueue()
```

```
┌─ SyncContactsWorker ─┐
└─ SyncCalendarWorker ─┴→ MergeWorker
```

`enqueue()` suspends until the chain is stored. It returns nothing and throws if the chain cannot be stored.
Without an id, the chain gets a random one, and you cannot refer to it later.

### `TaskRequest`

| Parameter | Default | |
|---|---|---|
| `workerClassName` | | The name your factory knows |
| `inputJson` | `null` | Input for the worker |
| `constraints` | `null` | Conditions of this task only |
| `priority` | `NORMAL` | See [`TaskPriority`](api-reference.md#taskpriority) |
| `isIdempotent` | `true` | `false`: never run it a second time if it is unclear whether it had finished (iOS) |
| `tags` | none | For `cancelByTag` and `queryTasks` |
| `deadlineMs` | `null` | Skip the task if it has not started by then. The chain goes on |
| `mergeOutputFromPreviousStep` | `false` | See [below](#pass-data-between-steps) |

Set constraints where they are needed, not on every step:

```kotlin
scheduler
    .beginWith(TaskRequest("DownloadWorker", constraints = Constraints(requiresUnmeteredNetwork = true)))
    .then(TaskRequest("ProcessWorker"))
    .then(TaskRequest("UploadWorker", constraints = Constraints(requiresNetwork = true)))
    .withId("video-42")
    .enqueue()
```

---

## Pass data between steps

A worker returns data, and the next step asks for it:

```kotlin
class DownloadWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val path = download(input)
        return WorkerResult.Success(data = buildJsonObject { put("filePath", path) })
    }
}

scheduler
    .beginWith(TaskRequest("DownloadWorker", inputJson = """{"url":"$url"}"""))
    .then(TaskRequest("ProcessWorker", inputJson = """{"quality":80}""", mergeOutputFromPreviousStep = true))
    .withId("video-42")
    .enqueue()
// ProcessWorker gets {"quality":80,"filePath":"…"}
```

- If both have the same key, the value of the previous step is used.
- A step only sees the step right before it. Return a value again if a later step needs it.
- Pass paths and ids, not content. On Android, output of more than a few KB is dropped with a warning in the
  log, and the next step runs with its own input only.

---

## When a step fails

| The worker | What happens |
|---|---|
| returns `Failure(message)` | The chain ends. Later steps do not run |
| returns `Failure(message, shouldRetry = true)` or throws | The step is tried again, up to `maxRetries` |
| returns `Retry(reason, delayMs)` | The step is tried again, at the earliest after `delayMs` |

Steps that have finished are not repeated. `maxRetries` counts for each step. Without it, iOS gives up after 3
retries of a step and Android does not give up.

```kotlin
class DownloadWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult =
        try {
            download(input)
            WorkerResult.Success()
        } catch (e: IOException) {
            WorkerResult.Retry(reason = "Network: ${e.message}")
        }
}
```

Catch the exceptions you expect. A `catch (e: Exception)` also catches `CancellationException`, and the task
goes on after it was cancelled.

---

## Same id, existing chain

`withId(id, policy)` or `enqueue(id, policy)`:

- `REPLACE` (default): the old chain is cancelled, also while it runs.
- `KEEP`: the new one is ignored while the old one is waiting or running.
- `UPDATE`: like `REPLACE`.

- `APPEND`: the new steps run after all steps of the old chain (3.6.0).

### Append to a chain

For queues such as an outbox:

```kotlin
scheduler.beginWith(TaskRequest("UploadWorker", inputJson = item))
    .withId("outbox", ExistingPolicy.APPEND)
    .enqueue()
```

| The chain with this id | Result |
|---|---|
| does not exist, or has succeeded, failed or been cancelled | a new chain starts |
| is waiting or running | the steps run after all steps it has now |
| is quarantined (iOS) | `enqueueChain` throws `IllegalStateException` |

- A chain that fails takes the steps that still wait with it, appended ones included.
- Calling it twice adds the steps twice.
- It is for chains only: `enqueue()` returns `REJECTED_OS_POLICY`.
- **iOS:** steps that are done stay in the stored chain until it ends. A queue that never drains reaches the
  10 MB limit, and `enqueueChain` then throws.
- **Android:** history and telemetry count `stepIndex` and `totalSteps` within one call, not over the whole chain.
  A step appended to a chain that has succeeded still gets the output of its last step with
  `mergeOutputFromPreviousStep`; on iOS it does not. Appending to the id of a one-time task runs the steps after it,
  and to the id of a periodic task throws.

---

## Cancel and observe

```kotlin
scheduler.cancel("video-42")
scheduler.cancelByTag("user-123") // the whole chain, if one of its tasks has the tag

scheduler.observeTaskState("video-42").collect { state ->
    if (state is TaskState.Failed) println(state.message)
}
```

For progress inside a task, call `env.progressListener` in the worker and collect `TaskProgressBus.events`.

---

## Android and iOS

**Android** uses WorkManager's own chaining. Each step starts as soon as its constraints are met, and chains
survive a reboot.

**iOS** stores chains in files. When iOS runs `kmp_chain_executor_task`, the library works through the queue:

- Up to 3 chains and about 4 minutes in one run, 120 seconds for one task. iOS can end a run earlier. All tasks of a
  step run at the same time.
- Chains with a higher priority first.
- What was not finished goes on in the next run, from the step it had reached. That can be hours later.
- When the app was killed in the middle of a step, the step runs again. Workers therefore have to cope with
  running twice. Set `isIdempotent = false` for a task that must not. The chain is then stopped, because the task
  may have run already.

Many short steps are better than a few long ones: a step that takes longer than 120 seconds never
finishes, and iOS may stop a shorter one. Do not split a workflow into independent tasks to get around this, as they run in any order.
