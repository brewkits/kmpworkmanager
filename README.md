<div align="center">

<img src="assets/logo.svg" height="120" alt="KMP WorkManager" />

# KMP WorkManager

**Background task scheduling for Kotlin Multiplatform — including the parts iOS makes hard.**

*Unified Android `WorkManager` & iOS `BGTaskScheduler` · Step-persisted task chains · Zero-Ktor core · Optional Ktor 3 HTTP workers*

[![Maven Central](https://img.shields.io/maven-central/v/dev.brewkits/kmpworkmanager?style=flat-square&color=4F46E5&label=Maven%20Central)](https://central.sonatype.com/artifact/dev.brewkits/kmpworkmanager)
[![CI](https://img.shields.io/github/actions/workflow/status/brewkits/kmpworkmanager/build.yml?branch=main&style=flat-square&label=CI)](https://github.com/brewkits/kmpworkmanager/actions/workflows/build.yml)
[![CodeQL](https://img.shields.io/github/actions/workflow/status/brewkits/kmpworkmanager/codeql.yml?branch=main&style=flat-square&label=CodeQL)](https://github.com/brewkits/kmpworkmanager/security/code-scanning)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1%2B-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Platforms](https://img.shields.io/badge/Platforms-Android%20%7C%20iOS-1F2937?style=flat-square)](https://kotlinlang.org/docs/multiplatform.html)
[![License](https://img.shields.io/badge/License-Apache%202.0-2563EB?style=flat-square)](LICENSE)
[![Mentioned in kmp-awesome](https://img.shields.io/badge/Mentioned%20in-kmp--awesome-FC60A8?style=flat-square)](https://github.com/terrakok/kmp-awesome)

**Featured in the official Kotlin Multiplatform docs:** [Background tasks](https://kotlinlang.org/docs/multiplatform/compose-background-tasks.html)

[Installation](#installation) &nbsp;·&nbsp; [Quick Start](#quick-start) &nbsp;·&nbsp; [Why KMP WorkManager?](#why-kmp-workmanager) &nbsp;·&nbsp; [Built-in Workers](#built-in-workers) &nbsp;·&nbsp; [Security](#security) &nbsp;·&nbsp; [Testing](#testing) &nbsp;·&nbsp; [Documentation](#documentation)

</div>

---

Most Kotlin Multiplatform wrappers only cover the happy path — on iOS, `BGTaskScheduler` enforces strict time budgets, punishes overruns, and offers no built-in recovery for interrupted chains. **KMP WorkManager** brings reliable Android `WorkManager` (`2.10.5`) and iOS `BGTaskScheduler` scheduling into one shared API:

```kotlin
// Multi-step workflow that survives process death.
// If step 47 of 100 is interrupted on iOS, the next BGTask resumes at step 47.
scheduler.beginWith(TaskRequest("DownloadWorker", inputJson = """{"url":"$fileUrl"}"""))
    .then(TaskRequest("ValidateWorker", mergeOutputFromPreviousStep = true))
    .then(TaskRequest("TranscodeWorker", mergeOutputFromPreviousStep = true))
    .then(TaskRequest("UploadWorker", mergeOutputFromPreviousStep = true))
    .withId("transcode-pipeline", policy = ExistingPolicy.KEEP)
    .enqueue()
```

### Highlights

- **Zero-Ktor core engine** — `dev.brewkits:kmpworkmanager` has zero Ktor dependency; opt into `kmpworkmanager-http` only when you need built-in Ktor 3 HTTP workers (resumable/parallel downloads, multipart/parallel uploads, HMAC-SHA256 signing, 401 token refresh).
- **Step-level crash resilience** — task chains persist progress on both platforms, verify queue integrity with CRC32, and support `mergeOutputFromPreviousStep = true` for passing data between steps without an external store.
- **Built for iOS constraints** — adaptive `BGTaskScheduler` time-budget enforcement (reserves 15–30% safety margin), `deadlineMs` enforcement for stale tasks, and `IosBackgroundDownloadWorker` / `IosBackgroundUploadWorker` via `URLSessionConfiguration.background`.
- **Boilerplate-free KSP codegen** — `@Worker(name = "...")` generates Android & iOS factories so ProGuard/R8 renaming never breaks lookup.
- **SSRF-hardened & group-friendly** — built-in HTTP workers block cloud metadata & private IP ranges; cancel mixed groups via `cancelByTag(...)` or `cancelByWorkerClass(...)`.
- **Production-tested** — **1,673 tests across 8 source sets**, plus `kmpworker-testing` with a fake scheduler for fast unit tests.

---

## Installation

```kotlin
// build.gradle.kts
commonMain.dependencies {
    implementation("dev.brewkits:kmpworkmanager:3.5.2")          // core engine (no Ktor)
    // Optional — only if you use the built-in HTTP workers (Http*/ParallelHttp*).
    implementation("dev.brewkits:kmpworkmanager-http:3.5.2")     // Ktor 3 HTTP workers
}
```

> **Ktor 3 required only for `kmpworkmanager-http` (since v3.0.0).** The core artifact no
> longer depends on Ktor at all. The HTTP workers live in `kmpworkmanager-http`, which needs
> **Ktor 3.1.x**. Because Ktor 2 and Ktor 3 share the same Maven coordinates and are
> binary-incompatible, an app still on Ktor 2 cannot mix them — if your project is not yet on
> Ktor 3, **pin `dev.brewkits:kmpworkmanager:2.5.1`** until you migrate. See
> [`docs/MIGRATION_V3.0.0.md`](docs/MIGRATION_V3.0.0.md).

<details>
<summary><b>Android setup</b></summary>

```kotlin
class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        KmpWorkManager.initialize(
            context = this,
            workerFactory = AppWorkerFactory() // Must implement AndroidWorkerFactory
        )
    }
}
```

</details>

<details>
<summary><b>iOS setup</b></summary>

**1. `Info.plist`**. The first identifier runs tasks, whatever ids they have. The second runs chains:

```xml
<key>BGTaskSchedulerPermittedIdentifiers</key>
<array>
    <string>kmp_master_dispatcher_task</string>
    <string>kmp_chain_executor_task</string>
</array>
<key>UIBackgroundModes</key>
<array>
    <string>processing</string>
    <string>fetch</string>
</array>
```

**2. Kotlin**, in `iosMain`:

```kotlin
// Setup.kt
fun initKmpWorkManager() = KmpWorkManager.initialize(workerFactory = IosWorkerFactoryGenerated())

fun kmpScheduler() = KmpWorkManager.getInstance().backgroundTaskScheduler
fun kmpDispatcher() = KmpWorkManager.getInstance().dynamicTaskDispatcher
fun kmpChainExecutor() = KmpWorkManager.getInstance().chainExecutor
```

**3. Swift**. Register both handlers before the app has finished launching:

```swift
@main
struct MyApp: App {
    init() {
        SetupKt.initKmpWorkManager()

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

    var body: some Scene {
        WindowGroup { ContentView() }
    }
}
```

> **No DI framework required since v3.3.0.** If your app uses Koin or Hilt, bind
> `KmpWorkManager.getInstance()` from your own module — see
> [`docs/MIGRATION_V3.3.0.md`](docs/MIGRATION_V3.3.0.md).

Full setup: [docs/platform-setup.md](docs/platform-setup.md)

</details>

---

## Quick start

### Schedule a task

```kotlin
// One-time — runs as soon as constraints are met
scheduler.enqueue(
    id              = "nightly-sync",
    trigger         = TaskTrigger.OneTime(initialDelayMs = 0),
    workerClassName = "SyncWorker",
    constraints     = Constraints(requiresNetwork = true)
)

// Periodic — every 15 minutes
scheduler.enqueue(
    id              = "heartbeat",
    trigger         = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L),
    workerClassName = "SyncWorker"
)
```

### Define a worker

You can implement background logic in your `commonMain` code, but KMP WorkManager expects platform-specific factory registration. We recommend using `kmpworker-ksp` to auto-generate this boilerplate.

```kotlin
// commonMain — shared logic
class SyncWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val items = api.fetchPendingItems()
        database.upsert(items)
        return WorkerResult.Success("Synced ${items.size} items")
    }
}
```

```kotlin
// androidMain
import dev.brewkits.kmpworkmanager.annotations.Worker

@Worker(name = "SyncWorker")
class SyncWorkerAndroid : AndroidWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment) =
        SyncWorker().doWork(input, env)
}

// iosMain
import dev.brewkits.kmpworkmanager.annotations.Worker

@Worker(name = "SyncWorker")
class SyncWorkerIos : IosWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment) =
        SyncWorker().doWork(input, env)
}
```

The `name` argument **must match** the `workerClassName` you pass to `scheduler.enqueue(...)` (`"SyncWorker"` above). Set it explicitly so ProGuard/R8 rename of the wrapper class doesn't break factory lookup.

*Note: Use `AndroidWorkerFactoryGenerated()` and `IosWorkerFactoryGenerated()` in your DI/Initialization if you use KSP. Otherwise, manually implement `AndroidWorkerFactory` and `IosWorkerFactory`.*

### Chain tasks

```kotlin
// Multi-step workflows that survive process death.
// If step 47 of 100 was running when iOS killed the app —
// the next BGTask invocation resumes at step 47, not step 0.
scheduler.beginWith(TaskRequest("DownloadWorker", inputJson = """{"url":"$fileUrl"}"""))
    .then(TaskRequest("ValidateWorker"))
    .then(TaskRequest("TranscodeWorker"))
    .then(TaskRequest("UploadWorker", inputJson = """{"bucket":"processed"}"""))
    .withId("transcode-pipeline", policy = ExistingPolicy.KEEP)
    .enqueue()
```

### Pass data between chain steps

Set `mergeOutputFromPreviousStep = true` and a step receives the previous step's
`WorkerResult.Success.data` merged into its own `inputJson` — no external store needed.
On a key collision the previous step's value wins, matching WorkManager's default
`OverwritingInputMerger`. Both platforms behave identically.

```kotlin
scheduler.beginWith(TaskRequest("DownloadWorker", inputJson = """{"url":"$fileUrl"}"""))
    // DownloadWorker returns Success(data = {"filePath": "/tmp/x.zip"})
    .then(TaskRequest("ValidateWorker", mergeOutputFromPreviousStep = true))  // sees filePath
    // Sees what ValidateWorker returns, so that has to pass filePath on.
    .then(TaskRequest("UploadWorker", mergeOutputFromPreviousStep = true))
    .enqueue()
```

### Cancel a group of tasks

Tags are business-context labels, independent of worker class — one call cancels a mixed
set of workers. Works for standalone tasks and chain steps alike.

```kotlin
scheduler.enqueue(
    id = "sync-profile",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "SyncWorker",
    tags = setOf("user-123"),
)
scheduler.beginWith(TaskRequest("UploadWorker", tags = setOf("user-123"))).enqueue()

// Cancels both, whatever worker they use:
scheduler.cancelByTag("user-123")

// Or cancel every task of one worker type:
scheduler.cancelByWorkerClass("SyncWorker")
```

### Skip work that has gone stale

`deadlineMs` marks the point after which running the task is worse than not running it.
A task that has not started by then is skipped (recorded as `ExecutionStatus.SKIPPED`)
and never retried — retrying cannot un-miss a deadline. A skipped step does not abort the
rest of its chain.

```kotlin
scheduler.enqueue(
    id = "pre-flight-sync",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "SyncWorker",
    deadlineMs = departureTimeMs,  // pointless to sync after the flight leaves
)
```

This is what finally makes `TaskTrigger.Windowed(earliest, latest)` enforceable on iOS:
`latest` is now honoured as a deadline at execution time, where BGTaskScheduler itself
offers no ceiling.

---

## Used by

Open-source apps that depend on KMP WorkManager:

- [ReFra](https://github.com/IacobIonut01/ReFra) — media gallery app for Android
- [ListenBrainz](https://github.com/metabrainz/listenbrainz-mobile) — official ListenBrainz mobile apps by MetaBrainz
- [MoeList](https://github.com/axiel7/MoeListKMP) — unofficial MyAnimeList client
- [Android254](https://github.com/android254/android254-app) — Kotlin Kenya community app

Using KMP WorkManager in your app? Open a PR to add it here.

---

## Why KMP WorkManager?

Most KMP libraries wrap the happy path — iOS BGTaskScheduler is not just "a different API."
It has a credit system that punishes apps overrunning their time budget, an opaque scheduling policy,
and no recovery mechanism for incomplete work. Getting it wrong means your tasks silently stop running.

| | Android | iOS |
|---|---------|-----|
| Scheduling | Deterministic via WorkManager | Opportunistic — OS decides when |
| Exact timing | ✅ AlarmManager | ⚠️ Best-effort |
| Chain recovery | ✅ WorkContinuation | ✅ Step-level persistence |
| Time budget enforcement | — | ✅ Adaptive (reserves 15–30% safety margin, up to 50% in Low Power Mode) |
| Queue integrity | ✅ | ✅ CRC32-verified binary format |
| Thread-safe expiry | ✅ | ✅ AtomicInt shutdown flag |

---

## Triggers

| Trigger | Android | iOS | Notes |
|---------|---------|-----|-------|
| `OneTime(initialDelayMs)` | WorkManager | BGTaskScheduler | Minimum delay may be enforced by OS |
| `Periodic(intervalMs)` | WorkManager | BGTaskScheduler | Min 15 min on both platforms |
| `Exact(atEpochMillis)` | AlarmManager | Best-effort | iOS: shows a notification by default — worker code runs when the app is opened next, if the app asks for it. Not a substitute for Android's real exact alarm; see `docs/iOS-EXACT-ALARM-GUIDE.md` |
| `Windowed(earliest, latest)` | WorkManager with delay | BGTaskScheduler | Preferred over Exact on iOS |
| `ContentUri(uriString)` | WorkManager ContentUriTrigger | — | Android only |

---

## What's new

- **3.5.2** (includes 3.5.1, which was not published on its own): many fixes for tasks and chains that were lost, ran
  twice, or did not run; request signing and token refresh on every HTTP worker; TLS pinning for background
  transfers on iOS. The library now uses WorkManager 2.10.5,
  so Android apps need `compileSdk` 35 or later. Their `targetSdk` can stay as it is.
- **3.5.0:** `kmpworker-testing` with a fake scheduler for your unit tests.
- **3.4.0:** tags and group cancellation, `deadlineMs`, data between the steps of a chain, `ExistingPolicy.UPDATE`,
  `observeTaskState` and `queryTasks`, bandwidth limits, background uploads on iOS.
- **3.2.0, breaking:** apps with heavy tasks have to declare the foreground service permissions themselves, see the
  [migration guide](docs/MIGRATION_V3.2.0.md).

Details are in the [release notes](docs/release-notes) and the [changelog](CHANGELOG.md).

## Previous releases

See the [changelog](CHANGELOG.md) for the full history, and the per-version upgrade guides:
[v3.5.0](docs/MIGRATION_V3.5.0.md) · [v3.3.0](docs/MIGRATION_V3.3.0.md) · [v3.2.0](docs/MIGRATION_V3.2.0.md) · [v3.1.0](docs/MIGRATION_V3.1.0.md) · [v3.0.0](docs/MIGRATION_V3.0.0.md) · [v2.5.0](docs/MIGRATION_V2.5.0.md) · [v2.4.0](docs/MIGRATION_V2.4.0.md).

---

## Built-in workers

| Worker | Status | Notes |
|--------|--------|-------|
| `HttpRequestWorker` | Stable | One-shot HTTP with configurable method, headers, body. SSRF-validated. |
| `HttpDownloadWorker` | Stable (v2.5+) | Resumable download via HTTP `Range`. `<savePath>.partial` survives process kill; a process kill resumes from last byte. Supports SHA-256/SHA-1/SHA-512/MD5 checksum verification and `DuplicatePolicy` (overwrite / skip / rename). |
| `ParallelHttpDownloadWorker` | Stable | Splits a single file into N (1..16, default 4) HTTP `Range` chunks downloaded concurrently with per-chunk `.partN` resume. Automatic sequential fallback when the server does not advertise `Accept-Ranges: bytes`. Same checksum verification surface as `HttpDownloadWorker`. |
| `HttpUploadWorker` | ⚠️ Experimental | Streaming multipart upload. No resumable / chunked upload yet (see `ParallelHttpUploadWorker` for multi-file uploads). |
| `ParallelHttpUploadWorker` | Stable | One POST per file with per-host `maxConcurrent` limit (1..16, default 3) and per-file retry on 5xx, 408, 425, 429 / network errors (`maxRetries` 0..5). Per-file outcomes exposed via `WorkerResult.Success.data.fileResults`. |
| `IosBackgroundDownloadWorker` | iOS-only, experimental (v2.5+) | Hands the download to `URLSessionConfiguration.background` so the transfer survives the system terminating the app. Host AppDelegate must wire `application(_:handleEventsForBackgroundURLSession:completionHandler:)` — see [docs/IOS_BACKGROUND_URL_SESSION.md](docs/IOS_BACKGROUND_URL_SESSION.md). |
| `IosBackgroundUploadWorker` | iOS-only, experimental (v3.4+) | Upload counterpart to `IosBackgroundDownloadWorker` — same background-daemon lifecycle and AppDelegate hook. Source must be a file on disk (`uploadTaskWithRequest(_:fromFile:)`; background sessions don't support in-memory bodies). |
| `HttpSyncWorker` | Stable | Fetch-and-persist data sync. |
| `FileCompressionWorker` | ✅ Stable | Produces a real PKZIP archive (DEFLATE) on both Android and iOS. Android uses `java.util.zip`; iOS uses native `platform.zlib` (system library, no external deps). Supports low/medium/high compression levels, exclude patterns, and optional delete-original. The `allowIosUncompressedFallback` flag is **deprecated** (ignored) since v3.2.0 — iOS now always produces a valid ZIP. |

All `Http…` workers take an optional `HmacSigningConfig` (HMAC-SHA256 request signing, GitHub-webhook-style
prefix) and `TokenRefreshConfig` (refresh and retry once on `401`). Before 3.5.2 only `HttpRequestWorker`
did. File uploads cannot sign the body.

> **Camera / media-app advisory.** For burst upload (50 photos at once), use
> `ParallelHttpUploadWorker` instead of one chain step per file. For RAW / video
> downloads over cellular, prefer `IosBackgroundDownloadWorker` on iOS so the
> transfer survives the system terminating the app (not a swipe-to-quit by the user). Uploads cannot be
> resumed, so pin large ones to Wi-Fi (`Constraints(requiresUnmeteredNetwork = true)`).

---

## Security

**SSRF protection** — all built-in worker HTTP calls are validated before dispatch. Blocked:

```
169.254.169.254   AWS/GCP/Azure IMDS
fd00:ec2::254     AWS EC2 (IPv6)
100.100.100.200   Alibaba Cloud metadata
localhost, 0.0.0.0/8, [::1], 10.x, 172.16–31.x, 192.168.x
100.64.0.0/10     CGNAT (Tailscale, carrier-grade NAT)
fc00::/7, fe80::/10
```

RFC 3986 UserInfo bypass and multi-`@` authority attacks are both handled. DNS rebinding is a known limitation — use certificate pinning or an egress proxy for high-trust environments.

**Input size** — WorkManager allows 10 KB of input. On Android, the library keeps larger input in a file. For periodic
tasks, it is refused (`REJECTED_OS_POLICY`).

---

## Testing

```
1,673 tests across 8 source sets
```

| Source set | Tests | Runs on |
|---|---:|---|
| `kmpworker` commonTest | 490 | all platforms |
| `kmpworker` iosTest | 707 | iOS simulator |
| `kmpworker` androidUnitTest | 213 | JVM (Robolectric) |
| `kmpworker` androidInstrumentedTest | 76 (9 are diagnostics — see below) | device / emulator |
| `kmpworker-http` commonTest | 129 | all platforms |
| `kmpworker-http` iosTest | 15 | iOS simulator (3 of them opt-in, network) |
| `kmpworker-ksp` test | 30 | JVM |
| `kmpworker-testing` commonTest | 13 | all platforms |

> **Nine of the 76 instrumented tests are diagnostics, not verification.**
> `ChineseROMCompatibilityTest` inspects the device it runs on — manufacturer,
> battery-optimisation state, whether an OEM settings Intent resolves — and prints what it
> finds. It contains no assertions and cannot fail. Run it to learn about a device before
> shipping to that market; do not read it as coverage. The class KDoc says the same.

> Every test in the table runs. Nothing is `@Ignore`d: as of v3.5.0 the KSP compile-testing
> suite (23 tests that had been skipped since it was written) executes, and the two
> load-sensitive iOS stress tests are behind an opt-in flag that reports itself when it skips
> rather than disappearing — `KMP_RUN_STRESS_TESTS=1 ./gradlew :kmpworker:iosSimulatorArm64Test`.

> **On coverage numbers:** `koverVerify` gates the JVM/Android side only — Kover cannot
> instrument Kotlin/Native, so the iOS half of the library has no line-coverage figure
> despite carrying the most tests. See [`docs/COVERAGE.md`](docs/COVERAGE.md) for what is
> and is not measured.

- `QA_PersistenceResilienceTest` — 100-step chain killed at step 50, resumes at exactly step 50
- `V236ChainExecutorTest` — time budget, shutdown propagation, batch loop correctness
- `IosExecutionHistoryStoreTest` — save/get/clear, auto-pruning, all status variants
- `AppendOnlyQueueTest` — CRC32 corruption detection, recovery after a cut-off write, concurrent access
- `SecurityValidatorTest` — SSRF, IPv6 compressed loopback, multi-`@` UserInfo bypass

### Testing your own code

Unit-test code that calls `BackgroundTaskScheduler` without touching real WorkManager or
BGTaskScheduler by depending on `kmpworker-testing` and using `FakeBackgroundTaskScheduler`:

> **Ships starting with 3.5.0.** `kmpworker-testing` is new since the 3.4.1 release — it
> is not published under 3.4.1 or any earlier version.

```kotlin
commonTest.dependencies {
    implementation("dev.brewkits:kmpworker-testing:3.5.2")
}
```

```kotlin
val fakeScheduler = FakeBackgroundTaskScheduler()

myViewModel.scheduleSync(fakeScheduler)

assertEquals(1, fakeScheduler.enqueuedTasks.size)
assertEquals("SyncWorker", fakeScheduler.enqueuedTasks.first().workerClassName)
assertTrue(fakeScheduler.cancelledIds.isEmpty())
```

---

## Documentation

| | |
|---|---|
| [Quick Start](docs/quickstart.md) | Running in 5 minutes |
| [Platform Setup](docs/platform-setup.md) | Android & iOS configuration |
| [API Reference](docs/api-reference.md) | Full public API |
| [Task Chains](docs/task-chains.md) | Chain API and recovery semantics |
| [Built-in Workers](docs/BUILTIN_WORKERS_GUIDE.md) | Worker reference and input schema |
| [Constraints & Triggers](docs/constraints-triggers.md) | All scheduling options |
| [Examples](docs/examples.md) | Snippets for common cases |
| [iOS Best Practices](docs/ios-best-practices.md) | BGTask gotchas and recommendations |
| [From Android to iOS](docs/ios-migration.md) | What changes if you know WorkManager |
| [iOS BGTask Hard Limits](docs/IOS_BGTASK_LIMITS.md) | Opportunistic scheduling, time budget, headless DI |
| [iOS Exact Alarm Guide](docs/iOS-EXACT-ALARM-GUIDE.md) | What `TaskTrigger.Exact` actually does on iOS, and what not to use it for |
| [App Store Review Compliance](docs/APPLE_APP_STORE_REVIEW_GUIDELINES.md) | §2.5.4 — what gets rejected and how to ship safely |
| [Android FGS Type Guide](docs/ANDROID_FGS_GUIDE.md) | `mediaProcessing` / `camera` / `dataSync` setup |
| [iOS Background URLSession](docs/IOS_BACKGROUND_URL_SESSION.md) | Surviving app termination during long downloads/uploads |
| [iOS App Group Storage](docs/IOS_APP_GROUP_STORAGE.md) | Sharing task storage with a Widget/Share Extension |
| [iOS Live Activities](docs/IOS_LIVE_ACTIVITIES.md) | Dynamic Island & Lock Screen progress via `IosLiveActivityBridge` |
| [Troubleshooting](docs/TROUBLESHOOTING.md) | Common issues |
| [Runbook](docs/SRE_RUNBOOK.md) | A task is not running: what to check, in order |
| [Threat model](docs/THREAT_MODEL.md) | What the library defends against, and what it does not |
| [CHANGELOG](CHANGELOG.md) | Release history |

**Migration:** [v3.4.x → v3.5.0](docs/MIGRATION_V3.5.0.md) · [v3.2.x → v3.3.0](docs/MIGRATION_V3.3.0.md) · [v3.1.x → v3.2.0](docs/MIGRATION_V3.2.0.md) · [v2.5.x → v3.0.0](docs/MIGRATION_V3.0.0.md)

---

## Requirements

| | |
|---|---|
| Kotlin | 2.1.0+ |
| Android | 8.0+ (API 26), `compileSdk` 35+ |
| iOS | 15.0+ |
| Gradle | 8.0+ |

---

## Contributing

```bash
./gradlew :kmpworker:iosSimulatorArm64Test :kmpworker:testDebugUnitTest   # must pass before opening a PR
```

Commit messages follow [Conventional Commits](https://www.conventionalcommits.org/).

---

## License

Apache 2.0. See [LICENSE](LICENSE).

---

<div align="center">

**[BrewKits](https://brewkits.dev)** &nbsp;·&nbsp; [Library Page](https://brewkits.dev/libraries/kmpworkmanager) &nbsp;·&nbsp; [Maven Central](https://central.sonatype.com/artifact/dev.brewkits/kmpworkmanager) &nbsp;·&nbsp; [Changelog](CHANGELOG.md) &nbsp;·&nbsp; [Issues](https://github.com/brewkits/kmpworkmanager/issues)

</div>
