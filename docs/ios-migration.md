# From Android to iOS

For developers who know WorkManager and now add iOS. The API is the same, the promises are not.

## What is different

| | Android | iOS |
|---|---|---|
| When a task runs | Soon after its constraints are met | When iOS decides. Minutes, hours, or not at all for apps that are rarely opened |
| How long | 10 minutes, longer with `isHeavyTask` | 25 seconds for a task, 120 for a task of a chain. iOS can stop either earlier |
| After a swipe from the recent apps | Goes on, on most devices | Nothing runs until the user opens the app |
| After "Force stop" in the settings | Nothing runs until the user opens the app. Alarms still to come are set again then | – |
| Exact time | `AlarmManager` runs the worker | A notification. The worker does not run by itself |

| Constraint | Android | iOS |
|---|---|---|
| `requiresNetwork`, `requiresUnmeteredNetwork` | ✅ | ✅ |
| `requiresCharging` | ✅ | ⚠️ see [Constraints](constraints-triggers.md#requirescharging) |
| `REQUIRE_BATTERY_NOT_LOW` | ✅ | ✅ waits while Low Power Mode is on |
| `DEVICE_IDLE` | ✅ | ❌ ignored |

| Trigger | Android | iOS |
|---|---|---|
| `OneTime`, `Periodic`, `Windowed` | ✅ | ✅ not before the given time, but maybe much later |
| `Exact` | ✅ | ⚠️ [notification by default](iOS-EXACT-ALARM-GUIDE.md) |
| `ContentUri` | ✅ | ❌ `REJECTED_OS_POLICY` |

## Long work

Split it into chunks that each finish in about 20 seconds. The library allows a task of a chain 120 seconds, but iOS can
stop it earlier. A chain remembers which step it had reached:

```kotlin
val steps = pages.map { TaskRequest("SyncPageWorker", inputJson = """{"page":$it}""") }
steps.drop(1).fold(scheduler.beginWith(steps.first())) { chain, step -> chain.then(step) }
    .withId("full-sync", policy = ExistingPolicy.KEEP)
    .enqueue()
```

If the number of chunks is not known, let the worker save its position and ask for another run:

```kotlin
class ImportWorker(private val store: ImportStore) : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        withTimeoutOrNull(15_000) {
            while (store.hasNext()) store.importNext() // saves its position
        }
        return if (store.hasNext()) WorkerResult.Retry("More to import", attemptCap = 100) else WorkerResult.Success()
    }
}
```

Large files: `IosBackgroundDownloadWorker` and `IosBackgroundUploadWorker` hand the transfer to the system. It
goes on while the app is suspended or was terminated by the system, see
[Background URLSession](IOS_BACKGROUND_URL_SESSION.md).

## Work that must happen

Do not leave it to a background task alone, on either platform:

- Do it while the app is open. Use the background task for what is left.
- Check when the app starts whether something is still to be done.
- For a fixed time, or for users who rarely open the app: let your server do it, or send a push.

```kotlin
// At every start of the app
scheduler.enqueue(
    id = "upload-drafts",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "UploadDraftsWorker",
    constraints = Constraints(requiresNetwork = true),
    policy = ExistingPolicy.KEEP
)
```

## Tell the user what happened

The library stores an event for each finished task. Read what came in while the app was closed, and say that you
have seen it:

```kotlin
val eventStore = KmpWorkManager.getInstance().eventStore
eventStore.getUnconsumedEvents().forEach { stored ->
    show(stored.event.taskName, stored.event.success, stored.event.message)
    eventStore.markEventConsumed(stored.id)
}

// While the app is open:
TaskEventBus.events.collect { event -> show(event.taskName, event.success, event.message) }
```

## Checklist

- [ ] Each task finishes in under 20 seconds, on an old device and a slow network
- [ ] Running a task twice does no harm
- [ ] The app works if a task never runs
- [ ] `CancellationException` is not caught
- [ ] Tested on a device, see [Platform Setup](platform-setup.md#testing-on-ios)

More: [iOS Best Practices](ios-best-practices.md), [Hard Limits](IOS_BGTASK_LIMITS.md).
