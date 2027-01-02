# Migration Guide: v2.3.9 to v2.4.0

Version 2.4.0 introduces a simplified iOS background task integration path and important stability fixes for Android 12+.

## Key Changes

- **Simplified iOS Integration**: A new Kotlin-native `IosBackgroundTaskHandler` replaces the need for manual Swift boilerplate.
- **Android Exact Alarm Fallback**: Automatic registration of a default alarm receiver.
- **Android 12-16 Compatibility**: Fixed expedited work constraints and periodic task payload limits.

---

## iOS Migration (Highly Recommended)

In previous versions, you had to copy ~150 lines of Swift code to your `AppDelegate` to handle background tasks. In v2.4.0, this logic is moved into the library.

### 1. Update `AppDelegate.swift` or `iOSApp.swift`

**Before (v2.3.9):**
You had manual `handleAppRefreshTask`, `handleProcessingTask`, and `handleChainExecutorTask` methods in Swift.

**After (v2.4.0):**
Remove all the boilerplate methods and use the consolidated handler:

```swift
import ComposeApp // Library is exported via ComposeApp

// Inside your task registration block
BGTaskScheduler.shared.register(forTaskWithIdentifier: "your-task-id", using: nil) { task in
    IosBackgroundTaskHandler.shared.handleSingleTask(
        task: task,
        scheduler: koin.getScheduler(),
        executor: koin.getExecutor()
    )
}

// For the chain executor (REQUIRED if using Task Chains)
BGTaskScheduler.shared.register(forTaskWithIdentifier: "kmp_chain_executor_task", using: nil) { task in
    IosBackgroundTaskHandler.shared.handleChainExecutorTask(
        task: task,
        chainExecutor: koin.getChainExecutor()
    )
}
```

### 2. Framework name
In Swift, import the framework that your own shared module builds, for example `import ComposeApp`. It has to export
or wrap the library.

---

## Unified Background Engine

The library and sample app now use a single consolidated background engine. This resolves Swift namespace collisions and ensures that the sample app always reflects the actual behavior of the library.

### Performance Improvements
- **Metadata Storage**: Moved from `UserDefaults` to files (`IosFileStorage`).
- **Time-Slicing**: Improved logic allows tasks to execute even when the remaining background window is small, maximizing the use of OS-provided budget.
- **Simulator Support**: On the simulator, which has no `BGTaskScheduler`, tasks run after a delay inside the app instead.

---

## Android Migration

### 1. Exact Alarms
If you use `TaskTrigger.Exact`, you no longer need to provide a custom `AlarmReceiver` subclass unless you have specific custom logic. The library now provides a `DefaultAlarmReceiver`.

### 2. Expedited Tasks
The library now automatically handles constraint compatibility for expedited tasks. A one-time task without a delay is expedited if its constraints allow it. With others, such as `requiresCharging`, it runs as a standard task instead of crashing.

---

## Documentation Updates

All official guides have been updated to reflect the v2.4.0 API. Please refer to:
- [Quick Start Guide](quickstart.md)
- [Platform Setup Guide](platform-setup.md)
