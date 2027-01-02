# iOS Background Tasks: Hard Limits

> **TL;DR.** iOS decides **if and when** a background task runs, gives it **little time**, and starts your app **without
> UI**. No library, including this one, can change that. Plan your feature around these limits.

Each section states a limit, how to design around it, and what the library does.

---

## 1. Scheduling is opportunistic ("the BGTask black box")

`earliestBeginDate` is the earliest moment, not an appointment. iOS chooses the time itself, and the task may run hours
later or not at all. Apple does not publish the rules. What is known to matter:

- How the user uses the app. Apps that are rarely opened get fewer runs.
- Battery, charging and Low Power Mode, which pauses Background App Refresh.
- Whether the user has turned off Background App Refresh, for all apps or for yours.
- For a `BGProcessingTaskRequest`, whether it requires a network or external power.
- Whether the user force-quit the app. iOS then does not start it in the background until it is opened again.

### Do NOT use BGTask for

- 🚫 **Alarms and reminders.** Use a local notification with `UNUserNotificationCenter`.
- 🚫 **Real-time sync**, such as chat messages. Use push notifications. Silent ones
  (`content-available: 1`) are not guaranteed to arrive either.
- 🚫 **Anything the user expects at a certain time.**

### DO use BGTask for

- ✅ Backup that may happen "overnight or whenever".
- ✅ Fetching content for the next time the user opens the app.
- ✅ Clean-up of caches and logs.
- ✅ Sending telemetry in batches.

### What the library does

- ✅ Keeps scheduled tasks on disk, so that they survive the end of the app and a reboot.
- ✅ Asks iOS again after a run if work is left. At the next launch, it asks again for tasks that iOS no longer knows.
- ❌ It cannot make iOS wake the app at a certain time.

---

## 2. Time budget exhaustion (`0x8badf00d` SIGKILL)

| Kind of wake | Time |
|---|---|
| `BGAppRefreshTask` | About 30 seconds |
| `BGProcessingTask` | Usually some minutes. iOS can end it at any moment |
| Silent push | About 30 seconds |

When the time is over, iOS calls the task's `expirationHandler`. If the app does not complete the task soon after that,
iOS kills it. The crash log then shows `0x8badf00d`. A file that was being written may be incomplete.

### Design rules

1. **Keep each step of a chain short,** 5 seconds or so. The library stops a task of a chain after 120 seconds, but iOS
   can end the run long before that. A chain continues after the last finished step, so many short steps lose less than
   a few long ones.
2. **Suspend, never block.** Do not use `runBlocking` in a worker, and give network calls a timeout.
3. **Set `isHeavyTask = true` for a task with its own identifier that needs more than some seconds.** It then gets a
   `BGProcessingTaskRequest`. Chains and dynamic tasks always do.
4. **Use `IosBackgroundTaskHandler` for the BGTask.** It sets the `expirationHandler` and completes the task. If you
   write your own handler, do both yourself.

### What the library does

- ✅ Saves the progress of a chain after every step.
- ✅ On expiration, stops the work and completes the task when the work has ended, or after 3 seconds at the latest.
- ✅ Limits a task to 25 seconds, or 120 seconds in a chain. A run of chains uses at most 85 % of its 5 minutes, and less
  in Low Power Mode.
- ❌ It cannot stop a worker that blocks its thread instead of suspending.

### Diagnosing `0x8badf00d`

Open the crash log in Xcode's Organizer or under Devices and Simulators, and look at the stack of the main thread and of
your worker:

- Network code: a request without a timeout.
- `dispatch_semaphore_wait` or `runBlocking`: a blocked thread. Suspend instead.
- Your own `expirationHandler`: it does too much.

---

## 3. Headless DI cold-start

For a background task, iOS may have to start your app first. `didFinishLaunchingWithOptions` runs as usual, but there is
no visible UI. Everything you do there delays the work, and it is easy to spend seconds on setup that only the UI needs.

### Design rules

1. **Register the BGTask handlers before `didFinishLaunchingWithOptions` returns.** Apple requires this.
2. **Create the rest only when it is needed**: analytics, themes, database migrations. Work for the UI belongs in
   `applicationDidBecomeActive` or the scene.
3. **No network calls during setup.**
4. **Measure the launch on a real, old device,** for example with `os_signpost`. The simulator is much faster.

`application.applicationState == .background` tells you at launch that there is no UI yet.

### What the library does

- ✅ Has no DI framework, and creates its parts when they are first used.
- ✅ `KmpWorkManager.initialize()` can be called more than once; later calls are ignored.
- ❌ It cannot make the setup of your own app faster.

---

## 4. ZIP codec absence (solved)

Kotlin/Native has no ZIP codec. Since v3.2.0, `FileCompressionWorker` uses the system's zlib on iOS and writes real
ZIP archives, so there is nothing to do.

---

## 5. Exact alarms on iOS need a user action to "catch up"

**The reality.** Unlike Android's `AlarmManager.setExactAndAllowWhileIdle` (which the
OS fires even when the app is fully closed), **iOS has no equivalent primitive**.
The closest iOS offers are:

- `UNUserNotificationCenter` local notifications — fire on time but only show a
  banner; do not run your code unless the user taps the notification.
- `BGTaskScheduler` — opportunistic, no guaranteed timing (see §1).

`NativeTaskScheduler.checkAndExecuteMissedExactAlarms()` is the library's
"catch-up" pattern: when the user opens the app via `applicationDidBecomeActive`,
the library scans persisted exact-alarm metadata and hands those that should have
fired by now to your code, see [Exact Alarms on iOS](iOS-EXACT-ALARM-GUIDE.md#run-the-worker-later). If the user never opens the app, **the task waits indefinitely**.

### DO NOT use exact alarms on iOS for

- 🚫 **Alarm clocks / wake-up apps** — the user expects sound at 7 AM whether or
  not they've opened your app this week.
- 🚫 **Medication / prescription reminders** — same reason.
- 🚫 **Trading / financial transaction triggers** — "execute at 3 PM" cannot be
  guaranteed by an iOS client. Use a server-side scheduler.
- 🚫 **Time-locked content unlock / expiring invitations** — anything where
  missing the time window has irreversible cost.

### What exact alarms ARE good for on iOS

- ✅ "Sync drafts when the app opens after 2 AM" — opportunistic work the user
  is expected to open the app for anyway.
- ✅ "Show a 'long time no see' nudge the next time the user opens the app and
  it's been > 7 days."
- ✅ Best-effort triggers where missing one occurrence is fine and the next user
  visit will catch up.

### Library guarantees

`KmpWorkManager` on iOS:

- ✅ Persists exact-alarm metadata so `checkAndExecuteMissedExactAlarms()` can
  catch up on next launch.
- ✅ With `ATTEMPT_BACKGROUND_RUN`, asks `BGTaskScheduler` as well, so a lucky wake
  may run the worker without a foreground visit.
- ❌ Cannot wake the app at an exact time without a user-initiated action or
  silent push. **Nothing on iOS can.**

---

## 6. Dynamic-task master dispatcher is always a `BGProcessingTask`, never a `BGAppRefreshTask`

### What's actually happening

Dynamic task IDs (not declared in `Info.plist`) are queued internally and
woken via the single static `kmp_master_dispatcher_task` identifier. That
dispatcher is **always** submitted as a `BGProcessingTaskRequest`. Whether it
requires a network or external power is derived from the pending queue (`true`
only when *every* pending task requires it), but the
request *type* itself never becomes the cheaper, more favorably-scheduled
`BGAppRefreshTaskRequest`, even when every pending task is light. That's
deliberate: `BGAppRefreshTask`'s hard ~30s ceiling (no extension API) leaves
no safe margin for the batch executor's per-task timeout (25s) plus wake and
completion overhead — see
[docs/ios-dynamic-task-scheduling.md § 5](ios-dynamic-task-scheduling.md#why-not-bgapprefreshtaskrequest-when-the-queue-is-all-light)
for the full reasoning.

### Library guarantees

- ✅ A task scheduled with a **static ID** declared in `Info.plist` correctly
  becomes a `BGAppRefreshTaskRequest` when `Constraints.isHeavyTask = false`.
- ✅ `requiresNetworkConnectivity` on the dynamic-task master dispatcher is
  `true` when every pending dynamic task requires network, `false` otherwise
  — so an all-network-dependent queue no longer wakes opportunistically
  offline just to fail every task and re-queue them.
- ❌ Dynamic task IDs never get a `BGAppRefreshTaskRequest`, even when every
  pending task is light — the master dispatcher's request *type* is fixed.

### Workaround

Declare a dedicated static ID for lightweight, network-bound work instead of
relying on the dynamic-task path — that's the only way to get an actual
`BGAppRefreshTaskRequest` today. See
[docs/ios-dynamic-task-scheduling.md § 5](ios-dynamic-task-scheduling.md#5-known-trade-off-one-request-for-all-dynamic-tasks)
for the full explanation and the tracked follow-up
([#79](https://github.com/brewkits/kmpworkmanager/issues/79)).

---

## 7. `BGTaskScheduler` does not exist on the Simulator

### What's actually happening

The class is present and every selector responds, so nothing tells you it is off.
Submission is what fails. Attached to the demo app running on an iOS 26.5
simulator:

```
(lldb) expr -l objc -O -- id $r = (id)[[NSClassFromString(@"BGAppRefreshTaskRequest") alloc]
                                        initWithIdentifier:@"demo-quick-sync"]
(lldb) expr -l objc -O -- NSError *$e = nil;
       (BOOL)[(id)[NSClassFromString(@"BGTaskScheduler") sharedScheduler]
              submitTaskRequest:$r error:&$e]
<nil>
(lldb) expr -l objc -O -- (id)[$e localizedDescription]
The operation couldn't be completed. (BGTaskSchedulerErrorDomain error 1.)
```

`BGTaskSchedulerErrorDomain` error 1 is `BGTaskSchedulerErrorCodeUnavailable`.
`dasd` does not run in the simulator, so there is nothing to submit a request to.

The private debugging selector does not rescue it. Both
`_simulateLaunchForTaskWithIdentifier:` and `_simulateExpirationForTaskWithIdentifier:`
answer `respondsToSelector:` with `YES` on the simulator, and calling the first one
returns without error and **without invoking the registered handler** — there is no
pending request for it to launch. The app had all 42 identifiers registered at the
time (`iOS BGTask: Registration completed. Total registered: 42`), so registration is
not the missing piece.

### And the debugger is the only door on older hardware

`_simulateLaunchForTaskWithIdentifier:` needs a debugger that can execute code inside the
target process. That is not a given on older devices. On an iPhone 6s Plus running iOS 15.8.8,
driven by the Xcode 26 lldb, the app launches and runs fine but expression evaluation is
one-way:

```
(lldb) expr -l objc -- (int)(21*2)
(int) $0 = 42                                   <- pure IR, no code run in the target

(lldb) expr -l objc -O -- (id)NSClassFromString(@"BGTaskScheduler")
warning: could not execute support code to read Objective-C class data in the process.
error: Can't evaluate the expression without a running target due to:
       Interpreter doesn't handle one of the expression's opcodes
```

Anything lldb can constant-fold works; anything needing an Objective-C message send in the
target does not. `process interrupt` reports "Process is not running" while `continue`
reports "process already running" in the same session, which is the same interop breakage
seen from another angle. It is the toolchain, not the app: this is the same Xcode-lldb /
iOS-15.8 mismatch that produces an `EXC_BREAKPOINT` in `dyld` with no application frames.

So on a device this old the private API is out of reach too. Use an iOS 17+ device, where the
whole thing works: on an iPhone 14 Pro Max running iOS 26.6.1, launched with
`xcrun devicectl device process launch --console` and attached with

```
(lldb) device select <device-uuid>
(lldb) device process attach -p <pid>
(lldb) expr -l objc -O -- (void)[(id)[NSClassFromString(@"BGTaskScheduler") sharedScheduler] \
                                  _simulateLaunchForTaskWithIdentifier:@"your-task-id"]
```

iOS invokes the registered handler immediately and the task runs to completion. Note that
`device process attach` is asynchronous — an expression evaluated too early fails with *the
process must be stopped because the expression might require allocating memory*. Wait for the
process state to reach `stopped` before evaluating anything.

### What this means for you

- **You cannot test background execution on the simulator.** Not with a private API,
  not by backgrounding the app, not by waiting. The subsystem is absent.
- This library detects the simulator and falls back to a coroutine `delay()` so the
  demo remains usable, and logs a WARN saying exactly that. The fallback is a
  development convenience — it is wall-clock-free and freezes when the app is
  backgrounded, so it proves nothing about production timing.
- `_simulateLaunchForTaskWithIdentifier:` **does** work on a real device, but only
  from a debugger attached to the process. Xcode's own "Simulate Background Fetch"
  menu item is the same call.

### How to design around it

Verify scheduling and execution on hardware, and treat the simulator as covering the
code paths either side of `BGTaskScheduler` rather than the scheduler itself. The
suite follows that split: `IosScheduleToExecutionRoundTripTest` pins the join between
what `enqueue` writes and what the dispatcher reads, which is the part that can be
tested without the OS in the loop.

---

## Summary table

| Limit | Hard ceiling | Library can mitigate? | Workaround |
|---|---|---|---|
| Opportunistic scheduling | OS decides, not us | No | Don't use BGTask for alarms / realtime; use `UNUserNotification` / silent push |
| Time budget | About 30 s App Refresh, some minutes Processing | Partial (saved steps, `expirationHandler`) | Short steps; `isHeavyTask` for a longer task with its own identifier |
| Headless DI cold-start | Setup uses up the time for the work | No | Create what only the UI needs later; measure on real devices |
| Exact alarms need user action | iOS has no "wake at time T and run code" primitive | Partial (catch-up on app open) | Use `UNUserNotification` for user-visible alarms; server-side scheduler for SLA-critical timing |
| Master dispatcher never becomes `BGAppRefreshTask` | Always `BGProcessingTaskRequest` — 25s per-task timeout leaves no margin under App Refresh's 30s ceiling | No (not safe with current batch executor; network flag alone is fixed) | Use a dedicated static `Info.plist` ID for light tasks |
| No `BGTaskScheduler` on the Simulator | `submitTaskRequest` returns `BGTaskSchedulerErrorCodeUnavailable` (error 1) | Partial (falls back to `delay()`, logs a WARN) | Verify background execution on hardware; the simulator covers only the code either side of the scheduler |

---

## When in doubt

> "If your feature breaks when iOS decides not to wake the app, your feature
> should not have been a BGTask in the first place."

For deterministic schedules — alarms, exam reminders, prayer-time
notifications, scheduled-message delivery — use `UNUserNotificationCenter`.
The notification fires at the scheduled time without your app running at all;
iOS handles it. When the user taps the notification, your app opens and you
can do real work then.

Use BGTask for *opportunistic, best-effort* work where "eventually" is good
enough.
