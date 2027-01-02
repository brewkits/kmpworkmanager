# 💡 KMP WorkManager Examples

Examples for common use cases. `15.minutes` and the like come from `kotlin.time.Duration.Companion`.

[📘 Back to README](../README.md)

---

## Table of Contents

1. [Periodic Tasks](#periodic-tasks)
2. [One-Time Tasks](#one-time-tasks)
3. [Exact Alarms (Android)](#exact-alarms-android)
4. [Heavy Tasks (Long-Running)](#heavy-tasks-long-running)
5. [Battery-Aware Tasks](#battery-aware-tasks)
6. [Network-Constrained Tasks](#network-constrained-tasks)
7. [Task Chains](#task-chains)
8. [Content Uri Triggers (Android)](#content-uri-triggers-android)
9. [Task Cancellation](#task-cancellation)
10. [Real-time Events](#real-time-events)

---

## Periodic Tasks

### Weather Sync Every 15 Minutes

```kotlin
scheduler.enqueue(
    id = "weather-sync",
    trigger = TaskTrigger.Periodic(intervalMs = 15.minutes.inWholeMilliseconds),
    workerClassName = "WeatherSyncWorker",
    constraints = Constraints(requiresNetwork = true)
)
```

### Stock Price Updates

```kotlin
scheduler.enqueue(
    id = "stock-updates",
    trigger = TaskTrigger.Periodic(intervalMs = 1.hours.inWholeMilliseconds),
    workerClassName = "StockPriceWorker",
    constraints = Constraints(
        requiresNetwork = true,
        requiresUnmeteredNetwork = false // Allow cellular
    )
)
```

### Background Database Cleanup

```kotlin
scheduler.enqueue(
    id = "db-cleanup",
    trigger = TaskTrigger.Periodic(intervalMs = 24.hours.inWholeMilliseconds),
    workerClassName = "DatabaseCleanupWorker",
    constraints = Constraints(
        systemConstraints = setOf(
            SystemConstraint.DEVICE_IDLE, // Run when device idle
            SystemConstraint.REQUIRE_BATTERY_NOT_LOW
        )
    )
)
```

---

## One-Time Tasks

### Delayed Notification

```kotlin
scheduler.enqueue(
    id = "welcome-notification",
    trigger = TaskTrigger.OneTime(initialDelayMs = 5.minutes.inWholeMilliseconds),
    workerClassName = "WelcomeNotificationWorker"
)
```

### Photo Upload with Retry

```kotlin
scheduler.enqueue(
    id = "photo-upload-${photoId}",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "PhotoUploadWorker",
    constraints = Constraints(
        requiresNetwork = true,
        requiresUnmeteredNetwork = true, // WiFi only
        backoffPolicy = BackoffPolicy.EXPONENTIAL,
        backoffDelayMs = 10_000 // 10s → 20s → 40s → 80s
    ),
    inputJson = """{"photoId": "$photoId"}"""
)
```

### App Initialization After Update

```kotlin
scheduler.enqueue(
    id = "post-update-init",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "PostUpdateInitWorker",
    policy = ExistingPolicy.REPLACE // Replace old tasks
)
```

---

## Exact Alarms (Android)

The library declares its receivers and the permission `SCHEDULE_EXACT_ALARM`, and sets the alarms again after a
reboot. Users can take the permission away, and new installations on Android 14+ do not have it. Without it, `enqueue` returns `ScheduleResult.REJECTED_OS_POLICY`. There is no automatic fallback; if
approximate timing will do, schedule a `TaskTrigger.OneTime` with a delay instead.

An exact alarm runs in a `BroadcastReceiver`, so its worker has only a few seconds. Constraints,
`maxRetries` and `deadlineMs` have no effect on it. For longer work, enqueue a `OneTime` task from the
alarm's worker.

### Your own receiver (optional)

Extend `BaseAlarmReceiver`, which takes care of the coroutine scope, the time limit and the clean-up:

```kotlin
class MyAlarmReceiver : BaseAlarmReceiver() {
    override suspend fun doAlarmWork(
        context: Context,
        taskId: String,
        workerClassName: String,
        inputJson: String?
    ) {
        showNotification(context, inputJson)
    }
}

class MyTaskScheduler(context: Context) : NativeTaskScheduler(context) {
    override fun getAlarmReceiverClass(): Class<out AlarmReceiver> = MyAlarmReceiver::class.java
}
```

Register it in your manifest, and use `MyTaskScheduler` where you schedule:

```xml
<receiver android:name=".MyAlarmReceiver" android:exported="false" />
```

### Schedule Exact Alarms

```kotlin
// Reminder in 1 hour
scheduler.enqueue(
    id = "reminder-${reminderId}",
    trigger = TaskTrigger.Exact(
        atEpochMillis = System.currentTimeMillis() + 1.hours.inWholeMilliseconds
    ),
    workerClassName = "ReminderWorker",
    inputJson = """{"reminderId": "$reminderId"}"""
)

// Daily alarm at 8:00 AM
val calendar = Calendar.getInstance().apply {
    set(Calendar.HOUR_OF_DAY, 8)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    if (timeInMillis <= System.currentTimeMillis()) {
        add(Calendar.DAY_OF_MONTH, 1) // Next day if already passed
    }
}

scheduler.enqueue(
    id = "daily-alarm",
    trigger = TaskTrigger.Exact(atEpochMillis = calendar.timeInMillis),
    workerClassName = "DailyAlarmWorker"
)
```

---

## Heavy Tasks (Long-Running)

On Android, `isHeavyTask = true` runs a task in a foreground service, so it may take longer than 10 minutes. On iOS, the
limit of 25 seconds stays, see [From Android to iOS](ios-migration.md#long-work).

### Video Processing

```kotlin
scheduler.enqueue(
    id = "video-process-${videoId}",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "VideoProcessingWorker",
    constraints = Constraints(
        isHeavyTask = true, // Uses KmpHeavyWorker (foreground service)
        systemConstraints = setOf(SystemConstraint.REQUIRE_BATTERY_NOT_LOW)
    ),
    inputJson = """{"videoId": "$videoId"}"""
)
```

### ML Model Training

```kotlin
scheduler.enqueue(
    id = "ml-training",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "MLTrainingWorker",
    constraints = Constraints(
        isHeavyTask = true,
        requiresUnmeteredNetwork = true // Download dataset
    )
)
```

### Large File Encryption

```kotlin
scheduler.enqueue(
    id = "file-encryption-${fileId}",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "FileEncryptionWorker",
    constraints = Constraints(
        isHeavyTask = true,
        systemConstraints = setOf(SystemConstraint.REQUIRE_BATTERY_NOT_LOW)
    ),
    inputJson = """{"fileId": "$fileId"}"""
)
```

**Requirements**:
- [Entries in the manifest](platform-setup.md#heavy-tasks)
- Shows persistent notification while running (Android requirement)
- Schedule them while the app is open. Since Android 12, a foreground service usually cannot start from the background,
  which is where a task that waits for power or an idle device would start

---

## Battery-Aware Tasks

### Run Only When Battery Healthy

```kotlin
scheduler.enqueue(
    id = "cache-rebuild",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "CacheRebuildWorker",
    constraints = Constraints(
        systemConstraints = setOf(
            SystemConstraint.REQUIRE_BATTERY_NOT_LOW
        )
    )
)
```

### Any Battery Level

This is the default, so there is nothing to set:

```kotlin
scheduler.enqueue(
    id = "emergency-sync",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "EmergencySyncWorker",
    constraints = Constraints(
        requiresNetwork = true
    )
)
```

### Charging Required

```kotlin
scheduler.enqueue(
    id = "full-backup",
    trigger = TaskTrigger.Periodic(intervalMs = 7.days.inWholeMilliseconds),
    workerClassName = "FullBackupWorker",
    constraints = Constraints(
        requiresCharging = true, // Must be plugged in
        requiresUnmeteredNetwork = true,
        systemConstraints = setOf(SystemConstraint.DEVICE_IDLE)
    )
)
```

---

## Network-Constrained Tasks

### WiFi Only Upload

```kotlin
scheduler.enqueue(
    id = "video-upload-${videoId}",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "VideoUploadWorker",
    constraints = Constraints(
        requiresNetwork = true,
        requiresUnmeteredNetwork = true // WiFi only, no cellular
    ),
    inputJson = """{"videoId": "$videoId"}"""
)
```

### Any Network Connection

```kotlin
scheduler.enqueue(
    id = "analytics-sync",
    trigger = TaskTrigger.Periodic(intervalMs = 6.hours.inWholeMilliseconds),
    workerClassName = "AnalyticsSyncWorker",
    constraints = Constraints(
        requiresNetwork = true,
        requiresUnmeteredNetwork = false // Allow cellular
    )
)
```

### Offline-First Processing

```kotlin
scheduler.enqueue(
    id = "image-compression",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "ImageCompressionWorker",
    constraints = Constraints(
        requiresNetwork = false // No network needed
    )
)
```

---

## Task Chains

Execute complex workflows with sequential and parallel tasks.

### Sequential: Download → Process → Upload

```kotlin
scheduler
    .beginWith(TaskRequest(
        workerClassName = "DownloadDataWorker",
        inputJson = """{"url": "https://api.example.com/data"}"""
    ))
    .then(TaskRequest(
        workerClassName = "ProcessDataWorker"
    ))
    .then(TaskRequest(
        workerClassName = "UploadResultWorker"
    ))
    .enqueue()
```

### Parallel: Multiple Syncs → Finalize

```kotlin
scheduler
    .beginWith(listOf(
        TaskRequest("SyncContactsWorker"),
        TaskRequest("SyncCalendarWorker"),
        TaskRequest("SyncNotesWorker")
    ))
    .then(TaskRequest("FinalizeWorker")) // Runs after ALL parallel tasks complete
    .enqueue()
```

### Complex Workflow

```kotlin
scheduler
    // Step 1: Parallel downloads
    .beginWith(listOf(
        TaskRequest("DownloadImagesWorker"),
        TaskRequest("DownloadVideosWorker"),
        TaskRequest("DownloadDocsWorker")
    ))
    // Step 2: Sequential processing
    .then(TaskRequest("ValidateDownloadsWorker"))
    .then(TaskRequest("CompressMediaWorker"))
    // Step 3: Parallel uploads
    .then(listOf(
        TaskRequest("UploadToCloudWorker"),
        TaskRequest("UploadToBackupWorker")
    ))
    // Step 4: Finalize
    .then(TaskRequest("CleanupWorker"))
    .enqueue()
```

---

## Content Uri Triggers (Android)

React to changes in the MediaStore. The task runs once. To go on watching, enqueue it again, see
[ContentUri](constraints-triggers.md#contenturi).

### Watch for New Photos

```kotlin
scheduler.enqueue(
    id = "photo-backup-watcher",
    trigger = TaskTrigger.ContentUri(
        uriString = "content://media/external/images/media",
        triggerForDescendants = true // Watch subdirectories
    ),
    workerClassName = "PhotoBackupWorker"
)
```

### Watch One Image

```kotlin
scheduler.enqueue(
    id = "image-watcher",
    trigger = TaskTrigger.ContentUri(
        uriString = "content://media/external/images/media/123",
        triggerForDescendants = false
    ),
    workerClassName = "ImageSyncWorker"
)
```

---

## Task Cancellation

### Cancel Specific Task

```kotlin
scheduler.cancel("task-id")
```

### Cancel All Tasks

```kotlin
scheduler.cancelAll()
```

### Replace Existing Task

```kotlin
scheduler.enqueue(
    id = "sync-task",
    trigger = TaskTrigger.Periodic(intervalMs = 30.minutes.inWholeMilliseconds),
    workerClassName = "SyncWorker",
    policy = ExistingPolicy.REPLACE // Replace old task with same ID
)
```

### Keep Existing Task

```kotlin
scheduler.enqueue(
    id = "important-task",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "ImportantWorker",
    policy = ExistingPolicy.KEEP // Keep old task if exists
)
```

---

## Real-time Events

The library emits an event when a task has ended:

```kotlin
class SyncViewModel : ViewModel() {
    val syncFailed = MutableStateFlow(false)

    init {
        viewModelScope.launch {
            TaskEventBus.events
                .filter { it.taskName == "SyncWorker" }
                .collect { syncFailed.value = !it.success }
        }
    }
}
```

For one task and its current state, use `scheduler.observeTaskState("sync-task")`.

---

## Tips

**One id per item.** With `id = "upload"`, the second photo replaces the first. Use `"upload-photo-$photoId"`.

**Few constraints.** A task that waits for power, Wi-Fi and an idle device at the same time may wait for days.

**Catch what you expect**, not `Exception`: that would also catch the cancellation of the task.

```kotlin
class PhotoUploadWorker(private val api: Api) : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult = try {
        api.upload(input)
        WorkerResult.Success()
    } catch (e: IOException) {
        WorkerResult.Retry(reason = "Network: ${e.message}")
    }
}
```

**On iOS**, a task has 25 seconds, and a task of a chain 120. iOS can stop either earlier. See [iOS Best Practices](ios-best-practices.md).

---

[Back to README](../README.md) • [API Reference](api-reference.md) • [Constraints and Triggers](constraints-triggers.md)
