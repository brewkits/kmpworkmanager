# Constraints and Triggers

A **trigger** says when a task is due, **constraints** say what has to be true before it runs.

- [Triggers](#triggers)
- [Constraints](#constraints)
- [Support by platform](#support-by-platform)

---

## Triggers

On iOS, a trigger is the earliest time. When the task really runs is up to iOS.

### OneTime

```kotlin
TaskTrigger.OneTime()                               // as soon as possible
TaskTrigger.OneTime(initialDelayMs = 60 * 60 * 1000) // in an hour
```

### Periodic

```kotlin
TaskTrigger.Periodic(intervalMs = 60 * 60 * 1000)                         // every hour, first run now
TaskTrigger.Periodic(intervalMs = 60 * 60 * 1000, runImmediately = false) // first run in an hour
TaskTrigger.Periodic(intervalMs = 60 * 60 * 1000, initialDelayMs = 5 * 60 * 1000)
```

- `intervalMs` is at least 15 minutes. Less throws an `IllegalArgumentException`.
- `runImmediately = false` cannot be combined with `initialDelayMs`.
- `flexMs` (Android) is the part at the end of each interval in which the task may run. An hour with 15 minutes of
  flex runs between minute 45 and 60. Between 5 minutes and the interval.
- iOS keeps to the original rhythm when a run comes late, and does not make up for missed runs.
- Use `ExistingPolicy.KEEP` if you enqueue the task each time the app starts. `REPLACE` starts the interval
  anew each time.

### Windowed

```kotlin
TaskTrigger.Windowed(earliest = tonightAt2, latest = tonightAt4) // epoch milliseconds
```

A task that has not started by `latest` is skipped. If `latest` has passed already, `enqueue` returns
`DEADLINE_ALREADY_PASSED`. On iOS, short windows are likely to be missed.

### Exact

```kotlin
TaskTrigger.Exact(atEpochMillis = tomorrowAt8)
```

**Android:** `AlarmManager` runs the worker at that time, also in Doze. The worker has 8 seconds.
`constraints`, `maxRetries` and `deadlineMs` have no effect. The app needs the
[permission](platform-setup.md#exact-alarms), otherwise `enqueue` returns `REJECTED_OS_POLICY`.

**iOS:** iOS cannot run code at a given time. By default, a notification is shown at that time and the worker runs
when the app is opened, if you call the [catch-up function](iOS-EXACT-ALARM-GUIDE.md#run-the-worker-later). Do
not build alarm clocks, medication reminders or trades on it.

### ContentUri

Android only. On iOS, `enqueue` returns `REJECTED_OS_POLICY`.

```kotlin
TaskTrigger.ContentUri(
    uriString = "content://media/external/images/media",
    triggerForDescendants = true // the default is false: only this exact URI
)
```

The task runs **once**, after the first change. To go on watching, enqueue it again. In the worker itself, use
another id for that: the old one is still running, so `REPLACE` would stop it and `KEEP` would do nothing.

Reading what has changed needs the usual permissions, for photos `READ_MEDIA_IMAGES` on Android 13+ and
`READ_EXTERNAL_STORAGE` before.

---

## Constraints

```kotlin
Constraints(
    requiresNetwork = true,
    systemConstraints = setOf(SystemConstraint.REQUIRE_BATTERY_NOT_LOW)
)
```

Every constraint makes it less likely that the task runs soon. While a task waits for one, that does not count as a
failed attempt.

### requiresNetwork, requiresUnmeteredNetwork

Any network, or Wi-Fi. `requiresUnmeteredNetwork` includes the first.

iOS cannot wait for Wi-Fi. The library checks when iOS starts the task, and tries again later on mobile data.

### requiresCharging

On iOS, tasks can only wait for power together:

- A task whose id is in `Info.plist` and that has `isHeavyTask = true` waits for power.
- The others wait if all tasks in the queue need power. Otherwise the library checks the battery before it runs the
  task. It can do so only if your app has switched monitoring on, and else runs the task without power:

```swift
UIDevice.current.isBatteryMonitoringEnabled = true
```

### systemConstraints

| | Android | iOS |
|---|---|---|
| `REQUIRE_BATTERY_NOT_LOW` | Waits while the battery is low | Waits while Low Power Mode is on |
| `ALLOW_LOW_BATTERY` | Cancels out `REQUIRE_BATTERY_NOT_LOW` | The same |
| `DEVICE_IDLE` | Waits until the device has not been used for a while | No effect |
| `ALLOW_LOW_STORAGE` | No effect, as this is the default | No effect |

`minBatteryLevelPercent` in `KmpWorkManagerConfig` applies on top of this: below 5 % and not charging, tasks
wait. On iOS, only chains do, and only with `isBatteryMonitoringEnabled`.

With `DEVICE_IDLE`, WorkManager allows no backoff settings, so `backoffPolicy` and `backoffDelayMs` have no effect.

### isHeavyTask

For work that takes long.

- **Android:** runs in a foreground service with a notification, and may take longer than 10 minutes. Needs
  [entries in the manifest](platform-setup.md#heavy-tasks).
- **iOS:** a task whose id is in `Info.plist` gets a `BGProcessingTask` instead of a `BGAppRefreshTask`. The limit
  of 25 seconds stays. Split long work, see [From Android to iOS](ios-migration.md#long-work).

### backoffPolicy, backoffDelayMs, maxRetries

```kotlin
Constraints(
    backoffPolicy = BackoffPolicy.EXPONENTIAL, // 30 s, 60 s, 120 s … LINEAR: 30 s, 60 s, 90 s …
    backoffDelayMs = 30_000,
    maxRetries = 5                             // at most 6 runs
)
```

- They apply when a worker returns `Failure(shouldRetry = true)` or `Retry`, throws or takes too long. A delay or a
  limit in `Retry` has priority.
- The delays are shortened at random, so that not all devices come back at the same moment after an outage.
- Android: at least 10 seconds, at most 5 hours. iOS: at most 1 hour, and with the default values, the task is
  tried again at the next chance that iOS gives.
- `maxRetries = -1`, the default: no limit on Android. On iOS 5 runs for a task, 3 failed runs for a chain.
- Periodic tasks ignore `maxRetries`. After a failure, the next interval is the next attempt.

### exactAlarmIOSBehavior

What `TaskTrigger.Exact` does on iOS, see [Exact alarms on iOS](iOS-EXACT-ALARM-GUIDE.md).

### No effect at present

`allowWhileIdle`, `qos` and `extras` can be set, but nothing reads them. For urgent work, use
[`TaskPriority`](api-reference.md#taskpriority) in a chain.

---

## Support by platform

| Trigger | Android | iOS |
|---|---|---|
| `OneTime` | ✅ | ✅ |
| `Periodic` | ✅ | ✅ without `flexMs` |
| `Windowed` | ✅ | ✅ |
| `Exact` | ✅ | ⚠️ notification |
| `ContentUri` | ✅ | ❌ |

| Constraint | Android | iOS |
|---|---|---|
| `requiresNetwork`, `requiresUnmeteredNetwork` | ✅ | ✅ |
| `requiresCharging` | ✅ | ⚠️ [see above](#requirescharging) |
| `REQUIRE_BATTERY_NOT_LOW` | ✅ | ✅ Low Power Mode |
| `DEVICE_IDLE` | ✅ | ❌ |
| `isHeavyTask` | ✅ | ⚠️ only for ids in `Info.plist` |
| `backoffPolicy`, `backoffDelayMs`, `maxRetries` | ✅ | ✅ |
| `exactAlarmIOSBehavior` | – | ✅ |

Older versions had the triggers `BatteryLow`, `BatteryOkay`, `StorageLow` and `DeviceIdle`. Use
`systemConstraints` instead.
