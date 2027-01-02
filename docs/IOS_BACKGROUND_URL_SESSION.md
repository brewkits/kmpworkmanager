# iOS Background URL Session integration (v2.5+)

This guide explains how to wire `IosBackgroundDownloadWorker` into an iOS host app so
downloads survive the system **terminating your app** — not just suspending it. The library cannot do
this by itself because iOS only delivers relaunch events to the app's `AppDelegate`.

## Why a background URL session

`BGTaskScheduler` (the default path used by every other worker in this library) gives
you about 30 s (`BGAppRefreshTask`) or some minutes (`BGProcessingTask`) per wake. That is fine for an API call, a small thumbnail,
or a metadata sync. It is **not** fine for a 500 MB raw photo or a multi-minute video
on cellular.

`URLSessionConfiguration.background(withIdentifier:)` is a separate iOS subsystem
managed by a daemon that survives:
- App suspension (locking the device, switching apps).
- The system terminating your app, for example to free memory.
- App crashes — the daemon is not in your process.
- OS reboots, in some cases — the OS resumes the task after the user logs back in.

It does **not** survive a force-quit. If the user swipes the app away in the switcher, iOS cancels
its background transfers and does not relaunch it
([Apple's documentation](https://developer.apple.com/documentation/foundation/urlsessionconfiguration/background(withidentifier:))).
Enqueue unfinished transfers again at the next launch.

When the download finishes, iOS relaunches the app long enough to deliver completion
events to a delegate. The library exposes
[`IosBackgroundUrlSessionManager`](../kmpworker/src/iosMain/kotlin/dev/brewkits/kmpworkmanager/workers/builtins/IosBackgroundUrlSessionManager.kt)
to handle that lifecycle.

## Setup

### 1. AppDelegate must forward background events to the library

Add the following method (or merge into your existing one):

```swift
// AppDelegate.swift
import KMPWorkManager // your generated framework name

@UIApplicationMain
class AppDelegate: UIResponder, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        handleEventsForBackgroundURLSession identifier: String,
        completionHandler: @escaping () -> Void
    ) {
        // The library captures `completionHandler` and invokes it once iOS reports all
        // pending events for `identifier` have been delivered. Do NOT call it yourself.
        IosBackgroundUrlSessionManager.shared.handleBackgroundEvents(
            sessionIdentifier: identifier,
            completionHandler: completionHandler
        )
    }
}
```

Without this, the library does not reconnect to the session when iOS relaunches your app in the background. The
result then arrives only when a later transfer uses the same `sessionIdentifier`.

### 2. Enqueue with `IosBackgroundDownloadWorker`

From Kotlin (Compose-Multiplatform sample):

```kotlin
val config = IosBackgroundDownloadConfig(
    url = "https://cdn.example.com/raw/IMG_9999.dng",
    savePath = "$documents/IMG_9999.dng",
    sessionIdentifier = "com.example.cameraapp.bg.raw-import",
    allowsCellularAccess = false,   // wait for Wi-Fi
    headers = mapOf("Authorization" to "Bearer $token")
)
scheduler.beginWith(
    TaskRequest(
        workerClassName = "IosBackgroundDownloadWorker",
        inputJson = json.encodeToString(config)
    )
).enqueue(id = "raw-${photo.id}")
```

Your `IosWorkerFactory` has to create the worker. `HttpWorkerRegistry` and `BuiltinWorkerRegistry` do
not, because it exists on iOS only. It is a `Worker`, so wrap it in an `IosWorker`, as the demo's
`WorkerAdapter` does:

```kotlin
"IosBackgroundDownloadWorker" -> object : IosWorker {
    private val worker = IosBackgroundDownloadWorker()
    override suspend fun doWork(input: String?, env: WorkerEnvironment) = worker.doWork(input, env)
    override fun close() = worker.close()
}
```

`sessionIdentifier` should be a stable reverse-DNS string. Reusing the same identifier
across app launches lets iOS reconnect to the existing session and deliver any pending
events that fired while the app was dead.

### 3. Listen on `TaskEventBus` for completion

Unlike `HttpDownloadWorker`, the worker itself does **not** wait for the bytes to land.
It returns `Success` as soon as the OS accepts the request. To know when the file
actually appears on disk, listen for a second event with the same `taskName`. The first one only says that the
transfer was queued, so leave it out:

```kotlin
TaskEventBus.events
    .filter { it.taskName == "IosBackgroundDownloadWorker" }
    .filterNot { it.message.startsWith("Background download queued") }
    .collect { event ->
        if (event.success) { // the server answered 2xx; before 3.5.2 any answer counted
            // event.message is "Background download saved to <savePath>"
        } else {
            // Reschedule, surface to the user, etc.
        }
    }
```

For an upload, the messages are `Background upload queued …` and `Background upload completed`. The event carries no
task ID, and only a successful download names its file. If several transfers can run at once, check the files
themselves.

## Uploads (v3.4.0+)

`IosBackgroundUploadWorker` is the upload counterpart — same daemon-managed lifecycle,
same `AppDelegate` hook, same async-completion-via-`TaskEventBus` contract as the
download worker above.

```kotlin
val config = IosBackgroundUploadConfig(
    url = "https://api.example.com/uploads",
    filePath = "$documents/report.pdf",
    sessionIdentifier = "com.example.app.bg.reports",
    httpMethod = "POST",
    allowsCellularAccess = true
)
scheduler.beginWith(
    TaskRequest(
        workerClassName = "IosBackgroundUploadWorker",
        inputJson = json.encodeToString(config)
    )
).enqueue(id = "upload-${report.id}")
```

**Source must be a file on disk.** Background `NSURLSessionUploadTask` requires
`uploadTaskWithRequest(_:fromFile:)` — in-memory (`fromData:`) request bodies are not
supported for background sessions at all, so there is no data-based alternative. Write
your payload to disk first if it doesn't already live there, and don't delete that file
until you observe completion on `TaskEventBus` — the daemon reads directly from the path
you gave it, for as long as the transfer is in flight.

Uploads share the same `sessionIdentifier` conventions and the same
`sharedContainerIdentifier` App Group option as downloads (see below) — one background
session identifier can multiplex both directions safely.

## App Group sharing (v3.4.0+)

Both `IosBackgroundDownloadConfig` and `IosBackgroundUploadConfig` accept a
`sharedContainerIdentifier` (an App Group id, `group.<bundleId>...`). Setting it
configures the underlying `NSURLSessionConfiguration` so a Share/Widget Extension in the
same App Group can also observe or initiate transfers on that session. It takes effect when the session is created,
so use the same value for every transfer of one `sessionIdentifier`.

**It does not share the library's record of those transfers.** That follows
`KmpWorkManager.initialize(appGroupIdentifier = ...)` instead (v3.5.2+): with it set, the state
file moves into the App Group container, including entries for transfers already in flight, and
later launches find it there even before `initialize` runs. Without it, the file stays in the
main app's Application Support directory. See
[`docs/IOS_APP_GROUP_STORAGE.md`](./IOS_APP_GROUP_STORAGE.md).

## TLS pinning (v3.5.2+)

Pins set with `HttpClientProvider.configurePinning()` (from `kmpworkmanager-http`) also apply to
background downloads and uploads. A pinned transfer whose server presents an unexpected key is
cancelled and reported as a failure on `TaskEventBus`.

Configure the pins on **every launch, before `handleBackgroundEvents`**. iOS can relaunch your
app only to continue a transfer, and pins are not persisted. A transfer that was started while its
host was pinned fails in that case instead of continuing unpinned; the log names the missing call.

Without `kmpworkmanager-http`, implement `IosServerTrustGate` and assign it to
`IosBackgroundUrlSessionManager.serverTrustGate`.

## Limits and gotchas

| Behaviour | Notes |
|---|---|
| Single delegate queue per session | Two transfers with the same `sessionIdentifier` share one serial queue for their callbacks. |
| Discretionary downloads | With `isDiscretionary = true`, iOS may wait for a good moment, such as Wi-Fi and charging. It applies to the whole session and is fixed when the session is created, so give these downloads their own `sessionIdentifier`. iOS may also treat a transfer that was started in the background as discretionary. Up to 3.5.2, the setting had no effect. |
| Logging | URLs are logged without the query string and `user:password@`. Up to 3.5.2, the full URL was logged at `INFO`. For presigned URLs with those versions, set `logLevel` to `WARN`. |
| Redirects | The URL is checked before the transfer starts. iOS follows redirects of background sessions without asking, so their targets are not checked. |
| Per-task timeout | The library forwards `timeoutMs` to `NSURLRequest.setTimeoutInterval`. The daemon retries on its own, so a transfer can take longer in total. |
| File destination | Completed downloads land at the configured `savePath`. An existing file is replaced in one step, and only after a 2xx answer. |
| Authentication challenges | TLS pins set with `HttpClientProvider.configurePinning()` apply (v3.5.2+) — see [TLS pinning](#tls-pinning-v352). Every other challenge gets the system's default handling, so Basic / Digest credentials still have to go in `headers`. |

## Operational checklist

- [ ] `application(_:handleEventsForBackgroundURLSession:completionHandler:)` is implemented.
- [ ] Each distinct background workload has its own `sessionIdentifier` (don't reuse one
      identifier for unrelated downloads — completion events get mingled).
- [ ] Consumer subscribes to `TaskEventBus` early in the launch sequence — events fired
      during a relaunch arrive before the rest of the UI is mounted.
- [ ] Optionally call `IosBackgroundUrlSessionManager.shared.sweepStaleStateOnLaunch()` (`suspend`, so
      `await` it in a `Task`) from `didFinishLaunchingWithOptions` so abandoned state entries (downloads iOS gave up
      on after more than 7 days) are cleaned out. Without this, the state file grows
      slowly but unboundedly across years of installs.

## How cold-launch survival actually works (v2.5+)

A common assumption is that the URL session manager keeps an in-memory map of
`taskIdentifier → savePath`. **That assumption is wrong on iOS** — when iOS
terminates the app and later relaunches it to deliver a completion event, the
in-memory map is empty. Before v2.5.0 this exact bug caused completed downloads
to be silently orphaned in `NSTemporaryDirectory`.

v2.5.0 backs the mapping with a JSON file at
`<AppSupport>/dev.brewkits.kmpworkmanager/bg_url_session_state.json`, or in the App Group
container if `appGroupIdentifier` is set. The flow:

```
Time t=0    enqueueDownload() called
            ↓
            BackgroundDownloadStateStore.put(entry)   ← persisted FIRST
            ↓
            task.resume()                              ← daemon takes over

Time t=N    iOS terminates the app (e.g. to free memory)
            ↓
            App process dies; in-memory maps wiped
            ↓
            Download keeps going inside nsurlsessiond (system daemon)

Time t=N+M  Download finishes
            ↓
            iOS cold-launches the app
            ↓
            AppDelegate forwards handleEventsForBackgroundURLSession
            ↓
            Session re-registered; delegate fires didFinishDownloadingToURL
            ↓
            getSync() reads the JSON file (cache was empty)
            ↓
            File moved synchronously to savePath
            ↓
            TaskCompletionEvent emitted
            ↓
            Entry removed from store
```

The synchronous disk read (`getSync`) is critical — iOS deletes the temporary
download file the moment the delegate method returns, so the move must finish
before the function exits. The store uses atomic writes (`writeToURL(atomically: true)`),
so a power loss mid-write keeps the previous version of the JSON file rather
than leaving a half-written one.

If the JSON file gets wiped between enqueue and completion (user reinstalls
the app), the library logs a warning and the
file is intentionally orphaned — that's the price of self-healing rather than
crashing on missing state.

## Status

`IosBackgroundDownloadWorker` and `IosBackgroundUploadWorker` are experimental. Downloads, uploads
and TLS pinning are covered; see [ROADMAP.md](./ROADMAP.md) for what is not.
