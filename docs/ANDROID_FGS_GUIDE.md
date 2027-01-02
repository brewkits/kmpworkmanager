# Android Foreground Service Type Guide

Android 14 (API 34) makes the `foregroundServiceType` mandatory for every
foreground service. Android 15 (API 35) introduces a new type
`mediaProcessing` specifically for image/video transcoding workloads. If your
worker uses a type that the manifest does not declare, or whose permission is missing, the start fails at
runtime with an exception such as `SecurityException` — no build-time warning. The library then tries a one-time task again, up to
`maxRetries`, and runs a periodic task without the foreground service.

This guide pins down the right type per camera-app workload, plus the manifest
snippets you need to paste into the host app.

> **Note:** `KmpWorkManager` adheres to a strict "Opt-In Permissions" rule. We do not automatically declare `FOREGROUND_SERVICE*` permissions in the library manifest. You **must** manually declare these permissions and the `<service>` tag in your app's `AndroidManifest.xml` if you use `KmpHeavyWorker` to avoid Play Store review rejections for apps that don't need them.

## Pick the right type

| Workload | Type constant | Min API | Manifest permission |
|---|---|---|---|
| HTTP upload / download / sync | `FGS_DATA_SYNC` (default) | 29 | `FOREGROUND_SERVICE_DATA_SYNC` (API 34+) |
| Image / video transcoding | `FGS_MEDIA_PROCESSING` | 35 | `FOREGROUND_SERVICE_MEDIA_PROCESSING` |
| Audio / video playback | `FGS_MEDIA_PLAYBACK` | 29 | `FOREGROUND_SERVICE_MEDIA_PLAYBACK` |
| Camera capture session | `FGS_CAMERA` | 29 | `FOREGROUND_SERVICE_CAMERA` |
| GPS / geofence | `FGS_LOCATION` | 29 | `FOREGROUND_SERVICE_LOCATION` |
| Bluetooth peripheral | `FGS_CONNECTED_DEVICE` | 29 | `FOREGROUND_SERVICE_CONNECTED_DEVICE` |

Wrong-type symptoms in production:

- Android 14+ device, `dataSync` declared but `mediaProjection` actually used →
  `SecurityException: Starting FGS with type mediaProjection ... requires permissions`.
- Android 15+ device, image compression with `dataSync` → still runs, but the type does not describe the work, and
  Google Play asks you to declare what each type is used for. Use `mediaProcessing`.
- `dataSync` on a 6+ hour upload — Android 15 limits `dataSync` to 6 hours of
  cumulative runtime per 24h window. Heavy nightly sync workloads hit this.

## 1. Override `foregroundServiceType` in your subclass

`KmpHeavyWorker.foregroundServiceType` defaults to `FGS_DATA_SYNC`. Override it:

```kotlin
// Image / video compression worker
class TranscodeWorker(
    appContext: Context,
    params: WorkerParameters,
    factory: AndroidWorkerFactory,
) : KmpHeavyWorker(appContext, params, factory) {

    override val foregroundServiceType: Int
        get() = if (Build.VERSION.SDK_INT >= 35) {
            FGS_MEDIA_PROCESSING
        } else {
            FGS_DATA_SYNC  // pre-Android-15 fallback
        }
}
```

The guard against `Build.VERSION.SDK_INT >= 35` is required —
`FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` is API 35+; declaring it on older
devices is a no-op at best, a crash at worst.

The library always creates `KmpHeavyWorker`, so tell WorkManager to use your class instead. Put your factory before
`KmpWorkerFactory`, and call this before `KmpWorkManager.initialize`:

```kotlin
class TranscodeFactory(private val workers: AndroidWorkerFactory) : androidx.work.WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters
    ): ListenableWorker? =
        if (workerClassName == KmpHeavyWorker::class.java.name) {
            TranscodeWorker(appContext, workerParameters, workers)
        } else {
            null
        }
}

val workers = AndroidWorkerFactoryGenerated()
val factory = DelegatingWorkerFactory()
factory.addFactory(TranscodeFactory(workers))
factory.addFactory(KmpWorkerFactory(workers))
WorkManager.initialize(context, Configuration.Builder().setWorkerFactory(factory).build())
KmpWorkManager.initialize(context, workers)
```

WorkManager's own initialization has to be [switched off](platform-setup.md#workmanager) for this. Your class now runs
all heavy tasks. If they need different types, look at `inputData.getString("workerClassName")` in
`foregroundServiceType`.

## 2. Host app manifest snippets

### `mediaProcessing` (Android 15+ transcoding)

```xml
<manifest ...>
    <!-- Android 14+ -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <!-- Android 15+: required when FGS type is mediaProcessing -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING" />

    <application>
        <!-- WorkManager's foreground service. Type MUST match what your worker passes
             to ForegroundInfo. Manifest type can be multi-valued ("dataSync|mediaProcessing"). -->
        <service
            android:name="androidx.work.impl.foreground.SystemForegroundService"
            android:foregroundServiceType="dataSync|mediaProcessing"
            tools:node="merge" />
    </application>
</manifest>
```

### `camera` (capture session continuing in background)

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CAMERA" />
<uses-permission android:name="android.permission.CAMERA" />  <!-- runtime-requested -->

<service
    android:name="androidx.work.impl.foreground.SystemForegroundService"
    android:foregroundServiceType="dataSync|camera"
    tools:node="merge" />
```

### `location` (geofence trigger / GPS upload)

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />

<service
    android:name="androidx.work.impl.foreground.SystemForegroundService"
    android:foregroundServiceType="dataSync|location"
    tools:node="merge" />
```

## 3. Runtime permission check (recommended)

Some FGS types require a runtime permission grant on top of the manifest entry.
For example, `FGS_CAMERA` does nothing without `CAMERA`. Verify before scheduling:

```kotlin
if (Build.VERSION.SDK_INT >= 34 && ActivityCompat.checkSelfPermission(
        context, Manifest.permission.CAMERA
    ) != PackageManager.PERMISSION_GRANTED) {
    // Don't schedule — system would kill the service immediately.
    return
}
scheduler.enqueue(
    id = "capture",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "CaptureWorker",
    constraints = Constraints(isHeavyTask = true)
)
```

## 4. Android 15: 6 hours a day

For apps that target Android 15, all `dataSync` services of an app together may run 6 hours in 24 hours. The same goes
for `mediaProcessing`, counted separately. The time starts anew when the user brings the app to the foreground.

- When the time is up, WorkManager stops the service and the task: your worker is cancelled, and the task is tried again
  later. That does not count for `maxRetries`. Up to 3.5.0, which came with WorkManager 2.9, **the app crashed**.
- Until then, a heavy task cannot start its service when the app is in the background. Such an attempt does count, so a
  low `maxRetries` may be used up before the time starts anew.

It is better not to get there: split long work into several tasks.

## 5. Manifest type bitmask

`android:foregroundServiceType` accepts a `|`-separated list. Declare every type
that any of your workers might use:

```xml
android:foregroundServiceType="dataSync|mediaProcessing|camera|connectedDevice"
```

The type passed to `ForegroundInfo` has to be among those in the manifest, or the
start fails. Declare only types that your workers use: from Android 14, each one needs
its permission, and Google Play asks what it is for.

## 6. Testing

There is no Robolectric stub for the type check — it's a system-level guard.
Integration testing approach:

1. Connect a real Android 14+ device.
2. `adb shell cmd appops set <pkg> START_FOREGROUND deny` to simulate a denied FGS.
3. `adb shell dumpsys activity processes <pkg>` after scheduling — check the
   `foregroundServiceType` field on the running service.
4. For Android 15 6-hour cap testing: `adb shell am compat enable FGS_INTRODUCE_TIME_LIMITS <pkg>`,
   then `adb shell device_config put activity_manager data_sync_fgs_timeout_duration 60000` (1 minute).

## See also

- [Android docs — Foreground service types](https://developer.android.com/about/versions/14/changes/fgs-types-required)
- [Android docs — Foreground service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout)
- `KmpHeavyWorker.foregroundServiceType` KDoc — overrideable in subclasses
