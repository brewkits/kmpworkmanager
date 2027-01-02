# Dynamic Task IDs on iOS

On iOS, every identifier that an app submits to `BGTaskScheduler` has to be listed in `Info.plist`. This library lets you
use any task ID at runtime, such as `"upload-$photoId"`. This page explains how, and what it costs.

## 1. The problem

- `BGTaskScheduler` refuses a request whose identifier is not in `BGTaskSchedulerPermittedIdentifiers`.
- It keeps one waiting request for each identifier. A second one replaces the first, so three photos under one
  identifier would leave only the last.

Android's WorkManager has neither limit: it takes any ID and keeps its own queue.

## 2. Setup

Add two identifiers, once, and register a handler for each (see
[Platform Setup](platform-setup.md)):

```xml
<key>BGTaskSchedulerPermittedIdentifiers</key>
<array>
    <string>kmp_master_dispatcher_task</string>
    <string>kmp_chain_executor_task</string>
</array>
```

- `kmp_master_dispatcher_task` runs single tasks whose ID is not in `Info.plist`.
- `kmp_chain_executor_task` runs task chains.

## 3. How it works

1. `scheduler.enqueue(id = "upload-42", ...)` looks for the ID in `Info.plist`.
2. If it is there, the task gets its own request to iOS. If not, the library saves the task to its own queue on disk and
   submits one request for `kmp_master_dispatcher_task`.
3. When iOS wakes the app, `DynamicTaskDispatcher` runs the waiting tasks one after the other, as long as the time lasts.
4. If tasks are left, it asks iOS for another run.

## 4. History

Before v2.4.3, a task ID was handed to iOS as it was, so it had to be in `Info.plist`, and apps had to build a queue of
their own. The dispatcher was added in v2.4.3.

## 5. Known Trade-off: One Request for All Dynamic Tasks

All dynamic tasks share one request, always a `BGProcessingTaskRequest`.

- **What the request asks for:** it requires a network only if **every** waiting task does, and external power only if
  every one requires charging. Otherwise the strictest task would hold back all others. Its earliest date is when the
  first task is due. A delay, a window, a period, the wait after a failed attempt and the wait for a constraint all
  count for that date.
- **What is checked when iOS wakes the app:** each task runs only if it is due and its constraints are met. Otherwise it
  stays in the queue, which does not cost it an attempt.
- **Only dynamic IDs are affected.** A task whose ID is in `Info.plist` has its own request: a
  `BGAppRefreshTaskRequest`, or a `BGProcessingTaskRequest` with `isHeavyTask = true`.

### Why not `BGAppRefreshTaskRequest` when the queue is all-light?

This was asked in [discussion #78](https://github.com/brewkits/kmpworkmanager/discussions/78). It is not safe with the
way the dispatcher works:

- An app refresh gets about 30 seconds, see [iOS Hard Limits](IOS_BGTASK_LIMITS.md#2-time-budget-exhaustion-0x8badf00d-sigkill).
- One task may take up to 25 seconds (`SingleTaskExecutor.DEFAULT_TIMEOUT_MS`). With the start of the app and the
  clean-up, that leaves no margin for one task, and none for a queue.

It would need a dispatcher that knows its budget and runs at most one short task, tested on a real device.
[Issue #79](https://github.com/brewkits/kmpworkmanager/issues/79) tracks this.

**If you need an app refresh request today**, give the task an identifier of its own in `Info.plist` and register
`handleSingleTask` for it.
