# iOS Best Practices

Background work on iOS is a favor, not a right. This page is about designing for that. The reasons are in
[Hard Limits](IOS_BGTASK_LIMITS.md), the setup is in [Platform Setup](platform-setup.md#ios).

- [What to expect](#what-to-expect)
- [Keep tasks short](#keep-tasks-short)
- [Expect to be interrupted](#expect-to-be-interrupted)
- [Do not rely on it](#do-not-rely-on-it)
- [Start fast](#start-fast)
- [Test on a device](#test-on-a-device)
- [Checklist](#checklist)

---

## What to expect

- iOS decides when a task runs, based on how often the app is used, the battery, the time of day and more. "Every
  15 minutes" may turn out to be every 4 hours. For an app that is rarely opened, it may be never.
- In Low Power Mode, and with Background App Refresh switched off, tasks do not run.
- After the user has force-quit the app by swiping it away, nothing runs until they open it again. Tasks that were
  scheduled are kept and go on from there.

Good uses: refresh content, upload what is left over, clean up. Bad uses: anything with a fixed time, anything the
user waits for, anything that must not be lost.

## Keep tasks short

A task has 25 seconds, a task of a chain 120, and iOS can stop either earlier. Aim for 20 seconds or less, as old
devices and slow networks need more time than yours.

```kotlin
// ❌ 75 seconds: never finishes, and starts from the beginning each time
class SyncAllWorker : IosWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        syncUsers()
        syncPosts()
        syncImages()
        return WorkerResult.Success()
    }
}

// ✅ Goes on where it stopped
scheduler
    .beginWith(TaskRequest("SyncUsersWorker"))
    .then(TaskRequest("SyncPostsWorker"))
    .then(TaskRequest("SyncImagesWorker"))
    .withId("sync-all", policy = ExistingPolicy.KEEP)
    .enqueue()
```

A chain saves its position after each step, so its total length does not matter much. The length of a single step does.
For work with an unknown number of parts, see [From Android to iOS](ios-migration.md#long-work).

Large files belong to the system: `IosBackgroundDownloadWorker` and `IosBackgroundUploadWorker` go on while the app is
suspended, see [Background URLSession](IOS_BACKGROUND_URL_SESSION.md).

## Expect to be interrupted

iOS can end a task at any moment, and the app may be killed while a worker runs. The task then runs again.

- **Make it safe to run twice.** Send an id with each upload so that the server can recognize it. For a task of a
  chain where that is impossible, set `isIdempotent = false`.
- **Save progress as you go**, not at the end.
- **Change data in one transaction**, and write files to a temporary name first.
- **Delete the source last**, after the server has confirmed.
- **Do not catch `CancellationException`.** Clean up in `finally`, and quickly.

```kotlin
class UploadWorker(private val api: Api, private val drafts: DraftStore) : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        for (draft in drafts.pending()) {
            api.upload(draft, idempotencyKey = draft.id)
            drafts.remove(draft)
        }
        return WorkerResult.Success()
    }
}
```

## Do not rely on it

- Do the important part while the app is open. For a few more seconds after the user leaves the app, there is
  `UIApplication.beginBackgroundTask`.
- When the app starts, check what is still to be done.
- For fixed times, use a notification. For fresh data at the right moment, use a push.
- Tell the user when data was last updated, and give them a button to do it now.

## Start fast

When iOS starts the app for a task, the clock is running while your app initializes.

- Create workers with what they need and nothing else. Leave analytics, themes and the like until there is a UI.
- No network calls during initialization.
- Register the handlers before `didFinishLaunching` returns. iOS ends the app if a handler is missing.

## Test on a device

The simulator has no `BGTaskScheduler`. [Platform Setup](platform-setup.md#testing-on-ios) shows how to start a task
from the debugger on a device. Worth trying:

- the task on a slow network (Settings → Developer → Network Link Conditioner)
- the time running out in the middle: `_simulateExpirationForTaskWithIdentifier:`
- the app being killed while a task runs, then opened again
- Low Power Mode

Then look at `scheduler.getExecutionHistory()`: what ran, for how long, and why it failed. Log it from real devices
too, as that is the only way to know how often iOS runs your tasks.

## Checklist

- [ ] Every task finishes in well under 20 seconds
- [ ] Running a task twice does no harm
- [ ] The app works if a task never runs
- [ ] What is left over is found again when the app starts
- [ ] `CancellationException` is not caught
- [ ] If you use `requiresCharging`, the app sets `isBatteryMonitoringEnabled`, see
      [Constraints](constraints-triggers.md#requirescharging)
- [ ] Tested on a device
