# Runbook: "my task is not running"

Start with step 1 and stop at the first match. Written against v3.5.1. Setup problems are in
[TROUBLESHOOTING.md](./TROUBLESHOOTING.md); this page is for a task that worked before, or works on
some devices.

## Collect this first

| What | How |
|---|---|
| What `enqueue` returned | `ScheduleResult`. Log it in production: it is the only sign of a rejected request |
| Current state | `scheduler.observeTaskState(id).first()`, or `scheduler.queryTasks()` for all |
| Past runs | `scheduler.getExecutionHistory()` — `status`, `errorMessage`, `retryCount` |
| Logs | Android: `adb logcat -s KMP_WorkManager`. iOS: the device log in Console.app |

The library logs from `INFO` up by default (`KmpWorkManagerConfig.logLevel`). To get these logs off
a user's device, set `KmpWorkManagerConfig.customLogger`.

## 1. What did `enqueue` return?

| Result | Meaning | Next |
|---|---|---|
| `ACCEPTED` | The OS has the request. It is **not** a promise to run | Step 2 |
| `REJECTED_OS_POLICY` | Not scheduled | iOS: [rejected](#ios-the-request-was-rejected). Android: [exact alarms](#android-exact-alarm-refused), or the log line starting `Rejecting` |
| `DEADLINE_ALREADY_PASSED` | A `Windowed` trigger whose `latest` is in the past | Check the clock or time zone used to compute it |
| It threw, or was never called | — | Fix that first |

## 2. What is its state?

| `TaskState` | Meaning | Next |
|---|---|---|
| `Unknown` | No record of this id | [No record](#no-record-of-the-task) |
| `Enqueued` | Waiting for the OS, a constraint or a retry | Step 3 |
| `Running` | It is running. On iOS this is an estimate | If it never ends, look for `timed out` |
| `Succeeded` | It ran | The problem is in the worker or in what you expected from it |
| `Failed` | It ran and will not be retried | `errorMessage` in the history |
| `Cancelled` | Something cancelled it, or it was skipped because its deadline had passed | Look for `cancel`, `cancelByTag`, `cancelAll`, `ExistingPolicy.REPLACE`, or `SKIPPED` in the history and log |

## 3. It is waiting. For what?

### Both platforms

| Check | Sign |
|---|---|
| A constraint is not met | iOS: `deferred — <reason>`. Android: `Constraints:` in the output of `adb shell dumpsys jobscheduler <package>` |
| It is backing off after a failure | The history has a `FAILURE` for this task |
| A `Wi-Fi only` task on mobile data | iOS cannot wait for Wi-Fi, so it looks again about every 15 minutes, when it gets to run at all |
| `KEEP` left an older request in place | iOS: `already exists, KEEP policy - skipping` |

### iOS

1. **Was the app force-quit?** Swiping the app away stops all its background tasks until the user
   opens it again. Nothing is logged, and the library cannot detect it.
2. **Has iOS simply not run it?** It decides from battery, usage and earlier behaviour, and an app
   that is rarely opened may get no time for days. Logs show `ACCEPTED` and then nothing. See
   [IOS_BGTASK_LIMITS.md](./IOS_BGTASK_LIMITS.md).
3. **Is it only waiting on your desk?** Force a run on a device, paused in the debugger:

   ```
   e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchForTaskWithIdentifier:@"kmp_master_dispatcher_task"]
   ```

   If it runs, registration and worker are fine and the cause is 1 or 2. Use
   `kmp_chain_executor_task` for a chain, and the task's own id if it is listed in `Info.plist`.
4. **Is time running out?** `BGTask expired` or `Insufficient time remaining` mean the work does
   not fit in the time iOS gives. Split it into chain steps: a chain continues where it stopped.

### Android

1. **Was the app force-stopped?** All its work stops until the user opens it again. Some
   manufacturers do this when the app is swiped away.
2. **Is the app restricted?** `adb shell am get-standby-bucket <package>`: `40` (rare) and `45`
   (restricted) get very little background time.
3. **Is it only waiting on your desk?** Find the job id with
   `adb shell dumpsys jobscheduler <package>`, then
   `adb shell cmd jobscheduler run -f <package> <job id>`.

## iOS: the request was rejected

| Log | Cause | Fix |
|---|---|---|
| `Low Power Mode is active` | The library does not submit requests in Low Power Mode | Schedule again when it ends, or at the next launch |
| `not in Info.plist BGTaskSchedulerPermittedIdentifiers` | The id is missing from `Info.plist` | Add it; see [platform-setup.md](./platform-setup.md) |
| `Failed to submit …: …` | iOS refused. The text after the colon is iOS's reason | Often: background refresh is off for the app, or too many requests are pending |
| `Migration did not complete within 5s` | Old data was still being migrated | Try again |

## Android: exact alarm refused

`SCHEDULE_EXACT_ALARM permission not granted` — the user can withdraw it at any time, and new
installs on Android 14+ do not have it by default. Withdrawing it also deletes alarms already set.
Check `AlarmManager.canScheduleExactAlarms()` at launch and schedule again once it is granted. If a
few minutes do not matter, use a `OneTime` trigger, which needs no permission.

## Android: a heavy task keeps retrying and never starts

`Foreground service start denied` or `Foreground service start not allowed` — these are retried,
since the cause may be temporary, up to `maxRetries`. Without `maxRetries` that has no end.

- On **every** attempt: the manifest lacks the `foregroundServiceType` or its
  `FOREGROUND_SERVICE_<TYPE>` permission. Android 14+ enforces this, so older devices work and
  newer ones do not. See [ANDROID_FGS_GUIDE.md](./ANDROID_FGS_GUIDE.md).
- **Sometimes**: the app was in the background, where Android does not allow the start.

## No record of the task

| Cause | Sign |
|---|---|
| It finished long ago and its history was pruned | — |
| It was enqueued under another id, or the app's data was cleared | — |
| iOS: it waited more than 7 days | `No metadata found for task` or `No metadata found for dynamic task`. Task data untouched for 7 days is deleted, **even if the task is still scheduled**. Enqueue long-lived tasks again at every launch |

## It starts and fails at once

| Log | Cause |
|---|---|
| Android `Worker not found`, iOS `Could not create worker` | The factory does not know the name: the class was renamed or obfuscated. Set `@Worker(name = …)`, and `aliases` for old names |
| Android `Overflow input file missing` | Large input is kept in `cacheDir`, which the system may clear, and which the library clears of files older than 24 hours **even if the task is still waiting**. For work that may wait longer, store the data yourself and pass its path |
| iOS `this transfer was started with TLS pinning` | Pins were not configured before `handleBackgroundEvents` |
| iOS `exhausted retry budget`, Android `retry cap reached` | It failed as often as allowed. iOS allows 5 runs unless `maxRetries` says otherwise |

## Alerts worth having

- Any `ScheduleResult` other than `ACCEPTED`, by OS version.
- Time since the last `SUCCESS` for each important task, **reported at app launch**. A task that
  never runs sends nothing, so an alert that waits for a message from it cannot fire.
- `ABANDONED` in the execution history: work that was given up.
