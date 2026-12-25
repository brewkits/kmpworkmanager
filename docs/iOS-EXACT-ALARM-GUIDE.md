# Exact Alarms on iOS

iOS has no way to run an app's code at a given time. It can only show a notification then. This page is about what
`TaskTrigger.Exact` does instead, and which option to choose.

| `ExactAlarmIOSBehavior` | At the given time | The worker runs |
|---|---|---|
| `SHOW_NOTIFICATION` (default) | A notification | When the app is open next, if you [ask for it](#run-the-worker-later) |
| `ATTEMPT_BACKGROUND_RUN` | Nothing visible | When iOS starts the app after that time. Minutes or hours later, or when the app is open next |
| `THROW_ERROR` | – | Never. `enqueue` throws `UnsupportedOperationException` |

On Android, the worker runs at that time, whatever you set here.

```kotlin
scheduler.enqueue(
    id = "meeting-42",
    trigger = TaskTrigger.Exact(atEpochMillis = meetingStart),
    workerClassName = "MeetingWorker",
    constraints = Constraints(exactAlarmIOSBehavior = ExactAlarmIOSBehavior.SHOW_NOTIFICATION)
)
```

## Which one?

- **The user should notice something:** `SHOW_NOTIFICATION`. It is on time, also in Low Power Mode and after the app
  was force-quit.
- **Work that can wait:** `ATTEMPT_BACKGROUND_RUN`. `TaskTrigger.OneTime` with a delay does the same on both
  platforms, and needs no permission on Android.
- **Work that has to happen at that time:** not possible on iOS. Let a server do it. `THROW_ERROR` makes sure that
  nobody schedules it by mistake.

Do not use it for alarm clocks or medication. A single notification is easy to miss, and Focus modes can hold it
back.

## The notification

The app has to ask for permission, best when the user sets the first reminder:

```swift
UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { granted, _ in }
```

Without it, nothing is shown, and `enqueue` still returns `ACCEPTED`.

The text is "Scheduled Task" and "Task '…' is ready to run". For your own, put these keys in your
`Localizable.strings`:

```
"kmp_exact_alarm_title" = "Reminder";
"kmp_exact_alarm_body" = "Your meeting starts now";
```

The text is the same for all alarms. If each one needs its own, create the notification yourself with
`UNUserNotificationCenter`.

## Run the worker later

Call this each time the app becomes active. It runs the workers of all alarms whose time has passed:

```kotlin
// iosMain/Setup.kt
private val alarmScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

fun runMissedAlarms() {
    val kmp = KmpWorkManager.getInstance()
    val scheduler = kmp.backgroundTaskScheduler as NativeTaskScheduler
    scheduler.checkAndExecuteMissedExactAlarms { workerClassName, inputJson ->
        alarmScope.launch { kmp.singleTaskExecutor.executeTask(workerClassName, inputJson) }
    }
}
```

```swift
struct RootView: View {
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        ContentView().onChange(of: scenePhase) { phase in
            if phase == .active { SetupKt.runMissedAlarms() }
        }
    }
}
```

This also covers a tap on the notification, as it opens the app. Each alarm is handed over once. If the worker fails, it
is not tried again.

See also [Hard Limits](IOS_BGTASK_LIMITS.md).
