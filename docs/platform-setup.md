# Platform Setup

What an app needs beyond the [Quick Start](quickstart.md).

- [Android](#android)
- [iOS](#ios)
- [Testing](#testing)

---

## Android

### Permissions

The library declares `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED` and `SCHEDULE_EXACT_ALARM`. Add only
what you use:

| You use | Add to your manifest |
|---|---|
| Heavy tasks | `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, and the service below |
| Notifications of heavy tasks, Android 13+ | `POST_NOTIFICATIONS`, and ask the user |
| Network | `INTERNET` |

If you do not use exact alarms, you can remove their permission:

```xml
<uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" tools:node="remove" />
```

### WorkManager

WorkManager comes with the library. By default, it initializes itself before your `Application`, and the
library then finds your worker factory on its own. To let `KmpWorkManager.initialize` configure WorkManager,
switch the automatic initialization off:

```xml
<provider
    android:name="androidx.startup.InitializationProvider"
    android:authorities="${applicationId}.androidx-startup"
    android:exported="false"
    tools:node="merge">
    <meta-data
        android:name="androidx.work.WorkManagerInitializer"
        android:value="androidx.startup"
        tools:node="remove" />
</provider>
```

If your app has its own WorkManager configuration, add `KmpWorkerFactory` to your
`DelegatingWorkerFactory`.

### R8 and ProGuard

No rules needed, the library brings its own. Give each worker an explicit `name` in `@Worker`.

### Heavy tasks

WorkManager stops a normal task after 10 minutes. `Constraints(isHeavyTask = true)` runs it in a foreground
service with a notification:

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />

<application>
    <service
        android:name="androidx.work.impl.foreground.SystemForegroundService"
        android:foregroundServiceType="dataSync"
        tools:node="merge" />
</application>
```

- Since Android 12, a foreground service usually cannot start while the app is in the background. A one-time task
  is then tried again later, a periodic task runs without the service. Best schedule heavy tasks while the app is
  open.
- Set the title of the notification with `KmpWorkManagerConfig(androidForegroundNotificationTitle = "…")`.
- For other types than `dataSync`, see the [foreground service guide](ANDROID_FGS_GUIDE.md).

### Exact alarms

On Android 12+, the user can take the permission away, and new installations on Android 14+ do not have it.
Without it, `enqueue` returns `ScheduleResult.REJECTED_OS_POLICY`.

```kotlin
val alarmManager = context.getSystemService(AlarmManager::class.java)
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
}
```

The library declares its receivers itself. Alarms are set again after a reboot, after an app update, and when
the user grants the permission again. Alarms that came due while the device was off are not made up for. For
a receiver of your own, see [examples](examples.md#exact-alarms-android).

### Expedited work

Steps of a chain with `TaskPriority.HIGH` or `CRITICAL` are expedited, unless they are heavy or wait for
charging, Wi-Fi, the battery or an idle device. `enqueue` has no priority.

---

## iOS

> iOS decides when a task runs, gives it seconds to a few minutes, and runs nothing after the user has
> force-quit the app. See [iOS Best Practices](ios-best-practices.md) and
> [Hard Limits](IOS_BGTASK_LIMITS.md).

### Xcode project

- Target → Signing & Capabilities → **Background Modes**: *Background fetch* and *Background processing*.
  For silent pushes also *Remote notifications*.
- `Info.plist`: the two identifiers from the [Quick Start](quickstart.md#1-infoplist).
- Apps built with the iOS 27 SDK have to use scenes. A SwiftUI `App` does. With an app delegate, add a
  `UIApplicationSceneManifest` and create the window in a scene delegate, like `iosApp/` in this repository.
  iOS starts the app without a scene to run a task, so do not set up anything there that a task needs.

### With an app delegate

`SetupKt` is the Kotlin file from the [Quick Start](quickstart.md#2-a-kotlin-file-for-swift).

```swift
@main
struct MyApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) var appDelegate

    var body: some Scene {
        WindowGroup { ContentView() }
    }
}

class AppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
    ) -> Bool {
        SetupKt.initKmpWorkManager()
        registerBackgroundTasks() // before this method returns
        return true
    }

    private func registerBackgroundTasks() {
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: "kmp_master_dispatcher_task", using: nil
        ) { task in
            IosBackgroundTaskHandler.shared.handleMasterDispatcherTask(
                task: task,
                dispatcher: SetupKt.kmpDispatcher(),
                scheduler: SetupKt.kmpScheduler()
            )
        }
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: "kmp_chain_executor_task", using: nil
        ) { task in
            IosBackgroundTaskHandler.shared.handleChainExecutorTask(
                task: task,
                chainExecutor: SetupKt.kmpChainExecutor()
            )
        }
    }
}
```

### Tasks with an identifier of their own

Tasks usually share `kmp_master_dispatcher_task`. A task whose id is in `Info.plist` gets a request of its
own instead: a `BGAppRefreshTask`, or a `BGProcessingTask` with `isHeavyTask = true`. It needs its own handler:

```swift
BGTaskScheduler.shared.register(forTaskWithIdentifier: "periodic-sync", using: nil) { task in
    IosBackgroundTaskHandler.shared.handleSingleTask(
        task: task,
        scheduler: SetupKt.kmpScheduler(),
        executor: SetupKt.kmpSingleTaskExecutor()
    )
}
```

```kotlin
// iosMain/Setup.kt
fun kmpSingleTaskExecutor() = KmpWorkManager.getInstance().singleTaskExecutor
```

If a worker declares the identifier, `@Worker(name = "SyncWorker", bgTaskId = "periodic-sync")`, then
`initialize` fails at once when it is missing in `Info.plist`.

### Time limits

| | Limit of the library | What iOS gives |
|---|---|---|
| One task | 25 s | `BGAppRefreshTask` about 30 s, `BGProcessingTask` usually minutes |
| One task of a chain | 120 s | `BGProcessingTask` usually minutes |
| One run of the chain executor | about 4 minutes, up to 3 chains | The same |

iOS can end a run earlier than any of these limits. A task that takes longer than its limit counts as a failed attempt. A chain that does not finish goes on in the next run,
from the step it had reached. `isHeavyTask` does not raise these limits.

### Schedule from Swift

Kotlin's default arguments are not available in Swift, so pass all of them:

```swift
func application(
    _ application: UIApplication,
    didReceiveRemoteNotification userInfo: [AnyHashable: Any],
    fetchCompletionHandler completionHandler: @escaping (UIBackgroundFetchResult) -> Void
) {
    Task {
        do {
            let result = try await SetupKt.kmpScheduler().enqueue(
                id: "push-sync",
                trigger: TaskTriggerHelperKt.createTaskTriggerOneTime(initialDelayMs: 0),
                workerClassName: "SyncWorker",
                constraints: TaskTriggerHelperKt.createConstraints(),
                inputJson: nil,
                policy: .replace,
                tags: [],
                deadlineMs: nil
            )
            completionHandler(result == .accepted ? .newData : .failed)
        } catch {
            completionHandler(.failed)
        }
    }
}
```

### Transfers that outlive the app

`IosBackgroundDownloadWorker` and `IosBackgroundUploadWorker` hand a transfer to the system. They need a hook
in the app delegate, see [Background URLSession](IOS_BACKGROUND_URL_SESSION.md).

### Worker factory without KSP

```kotlin
class MyWorkerFactory : IosWorkerFactory { // on Android: AndroidWorkerFactory, AndroidWorker
    override fun createWorker(workerClassName: String): IosWorker? = when (workerClassName) {
        "SyncWorker" -> SyncWorkerIos()
        else -> null
    }
}
```

---

## Testing

### Testing on Android

```bash
adb logcat -s KMP_WorkManager

# What WorkManager has stored: writes a report to logcat, tag WM-DiagnosticsWrkr
adb shell am broadcast -a "androidx.work.diagnostics.REQUEST_DIAGNOSTICS" -p YOUR.PACKAGE.NAME

# Doze
adb shell dumpsys battery unplug
adb shell dumpsys deviceidle force-idle
adb shell dumpsys deviceidle unforce && adb shell dumpsys battery reset

# Exact alarms
adb shell dumpsys alarm | grep YOUR.PACKAGE.NAME
```

### Testing on iOS

The simulator has no `BGTaskScheduler`. The library runs tasks after a delay there, while the app is open.
That tests your workers, not the scheduling.

On a **device**, run the app from Xcode, schedule a task, pause, and start it from the debugger:

```
e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchForTaskWithIdentifier:@"kmp_master_dispatcher_task"]
```

Use `kmp_chain_executor_task` for chains. To test what happens when the time is up, call
`_simulateExpirationForTaskWithIdentifier:` while it runs. A task that is not due yet stays in the queue. Tasks
are not started while the app is in the foreground, except this way.

---

Something does not work: [Troubleshooting](TROUBLESHOOTING.md).
