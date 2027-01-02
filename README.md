<div align="center">

<a href="https://kmpworkmanager.brewkits.dev">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/hero-dark.svg" />
    <img src="assets/hero-light.svg" width="960" alt="KMP WorkManager — Unified background scheduling and crash-resilient task chains for Kotlin Multiplatform" />
  </picture>
</a>

<p>
  <a href="https://central.sonatype.com/artifact/dev.brewkits/kmpworkmanager"><img src="https://img.shields.io/maven-central/v/dev.brewkits/kmpworkmanager?style=flat-square&color=4F46E5&label=Maven%20Central" alt="Maven Central" /></a>
  <a href="https://kmpworkmanager.brewkits.dev"><img src="https://img.shields.io/badge/Docs-kmpworkmanager.brewkits.dev-7F52FF?style=flat-square" alt="Documentation" /></a>
  <a href="https://kmpworkmanager.brewkits.dev/api/"><img src="https://img.shields.io/badge/API-Dokka%20Reference-0F172A?style=flat-square" alt="Dokka API Reference" /></a>
  <a href="https://github.com/brewkits/kmpworkmanager/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/brewkits/kmpworkmanager/build.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
  <a href="https://github.com/brewkits/kmpworkmanager/security/code-scanning"><img src="https://img.shields.io/github/actions/workflow/status/brewkits/kmpworkmanager/codeql.yml?branch=main&style=flat-square&label=CodeQL" alt="CodeQL" /></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.1%2B-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.1+" /></a>
  <a href="https://kotlinlang.org/docs/multiplatform.html"><img src="https://img.shields.io/badge/Platforms-Android%20%7C%20iOS-1E293B?style=flat-square" alt="Platforms: Android | iOS" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-2563EB?style=flat-square" alt="Apache 2.0 License" /></a>
  <a href="https://github.com/terrakok/kmp-awesome"><img src="https://img.shields.io/badge/kmp--awesome-listed-EC4899?style=flat-square" alt="Mentioned in kmp-awesome" /></a>
</p>

<p>
  <a href="https://kmpworkmanager.brewkits.dev"><b>Documentation</b></a>
  &nbsp;·&nbsp;
  <a href="https://kmpworkmanager.brewkits.dev/api/"><b>API Reference</b></a>
  &nbsp;·&nbsp;
  <a href="#installation"><b>Installation</b></a>
  &nbsp;·&nbsp;
  <a href="#quick-start"><b>Quick Start</b></a>
  &nbsp;·&nbsp;
  <a href="#why-kmp-workmanager"><b>Architecture</b></a>
  &nbsp;·&nbsp;
  <a href="#built-in-workers--security"><b>Built-in Workers</b></a>
  &nbsp;·&nbsp;
  <a href="#testing"><b>Testing</b></a>
</p>

<a href="https://kotlinlang.org/docs/multiplatform/compose-background-tasks.html">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/kotlin-docs-banner-dark.svg" />
    <img src="assets/kotlin-docs-banner-light.svg" width="960" alt="Featured in the Official Kotlin Multiplatform Documentation — Background tasks" />
  </picture>
</a>

</div>

---

Most Kotlin Multiplatform background wrappers only cover the happy path. On iOS, `BGTaskScheduler` enforces opaque credit budgets, punishes apps that overrun their expiration window, requires static `Info.plist` identifiers, and offers zero built-in recovery for interrupted multi-step workflows.

**KMP WorkManager** bridges Android `WorkManager` (`2.10.5`) and a purpose-built iOS persistence & execution engine behind one shared Kotlin API — with **zero DI framework lock-in** and a **zero-Ktor core**:

```kotlin
// Multi-step workflow that survives process death on both Android and iOS.
// If step 47 of 100 is interrupted by iOS BGTask expiration, the next wake-up resumes at step 47.
scheduler.beginWith(TaskRequest("DownloadWorker", inputJson = """{"url":"$fileUrl"}"""))
    .then(TaskRequest("ValidateWorker", mergeOutputFromPreviousStep = true))
    .then(TaskRequest("TranscodeWorker", mergeOutputFromPreviousStep = true))
    .then(TaskRequest("UploadWorker", mergeOutputFromPreviousStep = true))
    .withId("transcode-pipeline", policy = ExistingPolicy.KEEP)
    .enqueue()
```

---

## Why KMP WorkManager?

<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/architecture-dark.svg" />
    <img src="assets/architecture-light.svg" width="960" alt="KMP WorkManager System Architecture" />
  </picture>
</div>

| Capability | Raw Native APIs | Typical KMP Wrappers | **KMP WorkManager (`v3.5.2`)** |
|---|---|---|---|
| **Dynamic Task IDs on iOS** | ❌ Every ID hardcoded in `Info.plist` | ❌ Manual `Info.plist` per task | ✅ **2-ID Master Dispatcher** routes unlimited runtime IDs |
| **Multi-Step Chain Recovery** | Android only (`WorkContinuation`) | ❌ Restarts from step 0 or unsupported | ✅ **Step-level persistence** + `OverwritingInputMerger` parity |
| **iOS Time-Budget Protection** | Manual `expirationHandler` | ❌ Easy to hit `0x8BADF00D` / budget penalty | ✅ **Adaptive guard** (`85%/70%`, `75%/50%` in Low Power Mode), then a stop within about 3 s when iOS ends the run |
| **Queue Integrity on Disk** | SQLite on Android; none on iOS | `NSUserDefaults` (O(N) RAM, corruptible) | ✅ **Append-only binary queue** on iOS with a **CRC32** per record; WorkManager's SQLite on Android |
| **Stale-Work Deadlines** | ❌ Runs late anyway | ❌ Unsupported | ✅ **`deadlineMs`** skips expired tasks without retry |
| **Network Dependency Footprint** | None | Often bundles a fixed Ktor version | ✅ **Zero-Ktor core**; opt into `kmpworkmanager-http` (Ktor `3.1.1`) only if needed |
| **Built-in HTTP Security** | DIY | DIY | ✅ **SSRF guard**, per-hop redirect check, **HMAC-SHA256**, **401 refresh**, **SPKI TLS pins** |
| **Compile-Time Registration & Tests** | Reflection on Android; manual on iOS | Manual string switches | ✅ **`@Worker` KSP codegen** (`Info.plist` check) + **`FakeBackgroundTaskScheduler`** |

---

## Installation

Add the core engine (and optional companion modules) to your shared module's `build.gradle.kts`:

```kotlin
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.google.devtools.ksp") // optional — generates ProGuard-safe worker factories
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("dev.brewkits:kmpworkmanager:3.5.2")          // Core engine (zero Ktor)
            implementation("dev.brewkits:kmpworker-annotations:3.5.2")   // @Worker annotation (optional, for KSP)

            // Optional — only if you use the built-in Ktor 3 HTTP workers (Http* / ParallelHttp*):
            implementation("dev.brewkits:kmpworkmanager-http:3.5.2")
        }
        commonTest.dependencies {
            implementation("dev.brewkits:kmpworker-testing:3.5.2")       // FakeBackgroundTaskScheduler
        }
    }
}

// Optional — KSP compile-time factory generation for Android & iOS targets:
dependencies {
    add("kspAndroid", "dev.brewkits:kmpworker-ksp:3.5.2")
    add("kspIosArm64", "dev.brewkits:kmpworker-ksp:3.5.2")
    add("kspIosSimulatorArm64", "dev.brewkits:kmpworker-ksp:3.5.2")
}
```

<details>
<summary><b>Still on Ktor 2?</b></summary>

`dev.brewkits:kmpworkmanager` (core) has **no Ktor dependency at all** and works alongside any networking stack, including Ktor 2. Only `dev.brewkits:kmpworkmanager-http` depends on **Ktor 3.1.x**. Because Ktor 2 and Ktor 3 share Maven coordinates and are binary-incompatible, do not add `kmpworkmanager-http:3.x` to a Ktor 2 app — either use the Ktor-free core with your own `Worker`, or pin `dev.brewkits:kmpworkmanager:2.5.1` until you migrate ([`docs/MIGRATION_V3.0.0.md`](docs/MIGRATION_V3.0.0.md)).

</details>

<details>
<summary><b>Android initialization</b></summary>

```kotlin
class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        KmpWorkManager.initialize(
            context = this,
            workerFactory = AndroidWorkerFactoryGenerated() // or your AndroidWorkerFactory
        )
    }
}
```

</details>

<details>
<summary><b>iOS initialization (2 Info.plist IDs, unlimited dynamic tasks)</b></summary>

**1. `Info.plist`** — register the two dispatcher identifiers once:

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

**2. Kotlin (`iosMain/Setup.kt`)**:

```kotlin
fun initKmpWorkManager() = KmpWorkManager.initialize(workerFactory = IosWorkerFactoryGenerated())

fun kmpScheduler() = KmpWorkManager.getInstance().backgroundTaskScheduler
fun kmpDispatcher() = KmpWorkManager.getInstance().dynamicTaskDispatcher
fun kmpChainExecutor() = KmpWorkManager.getInstance().chainExecutor
```

**3. Swift (`MyApp.swift`)** — register both handlers before app launch finishes:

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

> **Zero DI lock-in since v3.3.0.** Bind `KmpWorkManager.getInstance().backgroundTaskScheduler` in Koin, Hilt, or manual DI as you prefer — see [`docs/platform-setup.md`](docs/platform-setup.md).

</details>

---

## Quick Start

### 1. Define shared worker logic & `@Worker` wrappers

Write business logic once in `commonMain`, then annotate lightweight platform wrappers with an explicit `@Worker(name = "...")` key so R8/ProGuard renaming never breaks persisted tasks:

```kotlin
// commonMain
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class SyncWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val items = api.fetchPendingItems()
        database.upsert(items)
        return WorkerResult.Success(
            message = "Synced ${items.size} items",
            data = buildJsonObject { put("count", items.size) }
        )
    }
}
```

```kotlin
// androidMain
import dev.brewkits.kmpworkmanager.annotations.Worker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment

@Worker(name = "SyncWorker")
class SyncWorkerAndroid : AndroidWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment) =
        SyncWorker().doWork(input, env)
}

// iosMain
import dev.brewkits.kmpworkmanager.annotations.Worker
import dev.brewkits.kmpworkmanager.background.data.IosWorker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment

@Worker(name = "SyncWorker")
class SyncWorkerIos : IosWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment) =
        SyncWorker().doWork(input, env)
}
```

### 2. Schedule one-time, periodic, or deadline-guarded work

```kotlin
// One-time task with network constraint
scheduler.enqueue(
    id              = "nightly-sync",
    trigger         = TaskTrigger.OneTime(initialDelayMs = 0),
    workerClassName = "SyncWorker",
    constraints     = Constraints(requiresNetwork = true),
    tags            = setOf("user-123", "sync")
)

// Periodic task (minimum 15 minutes on both platforms; ExistingPolicy.UPDATE preserves timer)
scheduler.enqueue(
    id              = "heartbeat",
    trigger         = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L),
    workerClassName = "SyncWorker",
    policy          = ExistingPolicy.UPDATE
)

// Stale-work guard — skipped (never retried) if the OS wakes up after departureTimeMs
scheduler.enqueue(
    id              = "pre-flight-sync",
    trigger         = TaskTrigger.OneTime(),
    workerClassName = "SyncWorker",
    deadlineMs      = departureTimeMs
)
```

### 3. Observe live state, query batches & cancel by tag

```kotlin
// Reactive state stream (Enqueued -> Running -> Succeeded / Failed / Cancelled)
scheduler.observeTaskState("transcode-pipeline").collect { state ->
    println("Pipeline state: $state")
}

// WorkQuery-style intersection filter across tags, worker classes, and states
val activeUploads = scheduler.queryTasks(
    tags = setOf("user-123"),
    states = setOf(TaskState.Kind.ENQUEUED, TaskState.Kind.RUNNING)
)

// Cancel standalone tasks and chains sharing a business tag in one call
scheduler.cancelByTag("user-123")
```

---

## Triggers

| Trigger | Android | iOS | Notes |
|---|---|---|---|
| `OneTime(initialDelayMs)` | `WorkManager` | `BGTaskScheduler` | Minimum delay may be enforced by OS |
| `Periodic(intervalMs, flexMs)` | `WorkManager` | `BGTaskScheduler` | Min 15 min on both platforms |
| `Windowed(earliest, latest)` | `WorkManager` + `deadlineMs` | `BGTaskScheduler` + `deadlineMs` | Preferred over `Exact` on iOS; `latest` enforced as execution deadline |
| `Exact(atEpochMillis)` | `AlarmManager` (+ reboot/force-stop restore) | Best-effort notification / next-open | iOS cannot guarantee background code at an exact wall-clock second — see [`docs/iOS-EXACT-ALARM-GUIDE.md`](docs/iOS-EXACT-ALARM-GUIDE.md) |
| `ContentUri(uriString, ...)` | `WorkManager` ContentUriTrigger | `REJECTED_OS_POLICY` | Android only |

---

## Built-in Workers & Security

`FileCompressionWorker` and the iOS background `URLSession` workers ship in `dev.brewkits:kmpworkmanager`. The six Ktor 3 HTTP workers ship in `dev.brewkits:kmpworkmanager-http` (`HttpWorkerRegistry`) — see [`docs/BUILTIN_WORKERS_GUIDE.md`](docs/BUILTIN_WORKERS_GUIDE.md) for platform factory wiring.

| Worker | Artifact | Status | Capabilities |
|---|---|---|---|
| `FileCompressionWorker` | `kmpworkmanager` | Stable | Real PKZIP (`DEFLATE`) on Android (`java.util.zip`) & iOS (`platform.zlib`, zero external deps), exclude globs, compression levels. |
| `IosBackgroundDownloadWorker` | `kmpworkmanager` (`iosMain`) | Experimental | `URLSessionConfiguration.background` download surviving app termination, App Group state, TLS pinning support. |
| `IosBackgroundUploadWorker` | `kmpworkmanager` (`iosMain`) | Experimental | File-backed `URLSessionConfiguration.background` upload counterpart (`uploadTaskWithRequest(_:fromFile:)`). |
| `HttpRequestWorker` | `kmpworkmanager-http` | Stable | One-shot `GET`/`POST`/`PUT`/`DELETE`/`PATCH` (`<= 64 KB` response drain), SSRF guard, HMAC-SHA256, 401 refresh. |
| `HttpDownloadWorker` | `kmpworkmanager-http` | Stable | Resumable HTTP `Range` + `If-Range` (`<savePath>.partial`), SHA-256/512/1/MD5 verify, `DuplicatePolicy`, bandwidth cap (`<= 50 MB`). |
| `ParallelHttpDownloadWorker` | `kmpworkmanager-http` | Stable | `1..16` concurrent `Range` chunks with `.partN` resume, automatic sequential fallback, shared bandwidth throttle (`<= 50 MB`). |
| `HttpUploadWorker` | `kmpworkmanager-http` | Experimental | Streaming `64 KB` multipart upload (`<= 10 MB`), header/URL HMAC signing, 401 refresh, bandwidth throttle. |
| `ParallelHttpUploadWorker` | `kmpworkmanager-http` | Stable | Concurrent multi-file POSTs (`maxConcurrent` `1..16`), per-file transient retry (`5xx`/`408`/`425`/`429`), `fileResults` breakdown. |
| `HttpSyncWorker` | `kmpworkmanager-http` | Stable | JSON push/trigger sync (`GET`/`POST`/`PUT`/`PATCH`) with exact wire-text HMAC-SHA256 signing & 401 token refresh (`2xx` status verification). |

### Built-in SSRF, Auth & TLS Hardening

- **Pre-dispatch & per-hop redirect SSRF validation (`SecurityValidator`)**: Blocks cloud metadata (`169.254.169.254`, `fd00:ec2::254`, `100.100.100.200`, `metadata.google.internal`), loopback/unspecified (`localhost`, `127.0.0.0/8`, `0.0.0.0/8`, `::1`, `::`), RFC 1918 (`10/8`, `172.16/12`, `192.168/16`), CGNAT/Tailscale (`100.64.0.0/10`), IPv6 ULA/link-local (`fc00::/7`, `fe80::/10`), IPv4-mapped IPv6, decimal/octal/hex IP encodings, and multi-`@` RFC 3986 `UserInfo` tricks. Cross-origin redirects strip sensitive headers automatically. *(DNS rebinding requires TLS pinning or an egress proxy — see [`docs/THREAT_MODEL.md`](docs/THREAT_MODEL.md).)*
- **Authentication & SPKI TLS Pinning**: Every HTTP worker accepts `HmacSigningConfig` and `TokenRefreshConfig` (mutex-deduplicated across parallel chunks). Opt-in SPKI SHA-256 pinning via `HttpClientProvider.configurePinning(...)` covers OkHttp, Darwin `NSURLSession`, and iOS background `URLSession` transfers.

---

## Testing

**1,676 automated tests across 8 source sets** (zero `@Ignore`d suites; Kover line-coverage floors enforced in CI on JVM/Android, plus dedicated Kotlin/Native simulator suites for iOS persistence, CRC32 corruption recovery, and 100-step mid-chain kill/resume — see [`docs/COVERAGE.md`](docs/COVERAGE.md)):

| Source set | Tests | Environment |
|---|---:|---|
| `kmpworker` `commonTest` | 490 | All platforms |
| `kmpworker` `iosTest` | 710 | iOS Simulator (`iOS 18.5` & `iOS 26.5` in CI) |
| `kmpworker` `androidUnitTest` | 213 | JVM (Robolectric) |
| `kmpworker` `androidInstrumentedTest` | 76 *(67 assertions + 9 OEM diagnostics)* | Android Emulator (API 28, 30, 33, 35) & Firebase Test Lab |
| `kmpworker-http` `commonTest` + `iosTest` | 144 *(129 + 15)* | All platforms + iOS Simulator |
| `kmpworker-ksp` `test` | 30 | JVM (`kotlin-compile-testing`) |
| `kmpworker-testing` `commonTest` | 13 | All platforms |

Unit-test your own ViewModels and use cases without touching real `WorkManager` or `BGTaskScheduler`:

```kotlin
// commonTest
val fakeScheduler = FakeBackgroundTaskScheduler()
myViewModel.scheduleSync(fakeScheduler)

assertEquals(1, fakeScheduler.enqueuedTasks.size)
assertEquals("SyncWorker", fakeScheduler.enqueuedTasks.first().workerClassName)
```

---

## Used By

Open-source and production apps running on KMP WorkManager:

- **[ListenBrainz](https://github.com/metabrainz/listenbrainz-mobile)** — official mobile app by the MetaBrainz Foundation
- **[MoeList](https://github.com/axiel7/MoeListKMP)** — cross-platform MyAnimeList & AniList client
- **[Android254](https://github.com/android254/android254-app)** — official Kotlin Kenya / DroidconKE community app
- **[ReFra](https://github.com/IacobIonut01/ReFra)** — media gallery app for Android
- **[LAM](https://brewkits.dev/lam/)** — cross-platform GPU analog film & cinema camera for iOS and Android

*Shipping with KMP WorkManager? Open a PR to add your project here.*

---

## Documentation

Browse the searchable documentation portal and Dokka API reference at **[kmpworkmanager.brewkits.dev](https://kmpworkmanager.brewkits.dev)**, or jump directly to a guide:

| Getting Started & Core | iOS Deep Dives & App Store | Workers, Android & Security | Operations, QA & Upgrades |
|---|---|---|---|
| [Quick Start](docs/quickstart.md) | [iOS Best Practices](docs/ios-best-practices.md) | [Built-in Workers Guide](docs/BUILTIN_WORKERS_GUIDE.md) | [SRE Troubleshooting Runbook](docs/SRE_RUNBOOK.md) |
| [Platform Setup](docs/platform-setup.md) | [iOS BGTask Hard Limits](docs/IOS_BGTASK_LIMITS.md) | [Android FGS Type Guide](docs/ANDROID_FGS_GUIDE.md) | [Troubleshooting FAQ](docs/TROUBLESHOOTING.md) |
| [API Reference](docs/api-reference.md) | [App Store §2.5.4 Compliance](docs/APPLE_APP_STORE_REVIEW_GUIDELINES.md) | [Security Guide](docs/SECURITY.md) | [Test Coverage](docs/COVERAGE.md) |
| [Task Chains](docs/task-chains.md) | [iOS Background URLSession](docs/IOS_BACKGROUND_URL_SESSION.md) | [Threat Model](docs/THREAT_MODEL.md) | [Roadmap](docs/ROADMAP.md) |
| [Constraints & Triggers](docs/constraints-triggers.md) | [iOS App Group Storage](docs/IOS_APP_GROUP_STORAGE.md) | [System Architecture](docs/ARCHITECTURE.md) | [Changelog](CHANGELOG.md) |
| [Code Examples](docs/examples.md) | [iOS Live Activities](docs/IOS_LIVE_ACTIVITIES.md) · [Exact Alarms](docs/iOS-EXACT-ALARM-GUIDE.md) · [From Android to iOS](docs/ios-migration.md) | [Performance Notes](docs/PERFORMANCE.md) | [Upgrade Guides (`v2.4` → `v3.5`)](docs/MIGRATION_V3.5.0.md) · [Release Notes](docs/release-notes) |

---

## Requirements & Contributing

- **Targets:** Kotlin `2.1.0+` · Android `8.0+` (`minSdk 26`, `compileSdk 35+`) · iOS `15.0+` (`iosArm64`, `iosSimulatorArm64`, `iosX64`) · Gradle `8.10+` / `9.0`
- **Verify before opening a PR** (see [CONTRIBUTING.md](CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)):

```bash
./gradlew detekt apiCheck :kmpworker-ksp:test \
  :kmpworker:testDebugUnitTest :kmpworker-http:testDebugUnitTest :kmpworker-testing:testDebugUnitTest \
  :kmpworker:iosSimulatorArm64Test :kmpworker-http:iosSimulatorArm64Test :kmpworker-testing:iosSimulatorArm64Test
```

---

## License

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).

<div align="center">

**[Documentation](https://kmpworkmanager.brewkits.dev)** &nbsp;·&nbsp; **[API Reference](https://kmpworkmanager.brewkits.dev/api/)** &nbsp;·&nbsp; **[BrewKits](https://brewkits.dev)** &nbsp;·&nbsp; **[Maven Central](https://central.sonatype.com/artifact/dev.brewkits/kmpworkmanager)** &nbsp;·&nbsp; **[klibs.io](https://klibs.io/project/brewkits/kmpworkmanager)** &nbsp;·&nbsp; **[Issues](https://github.com/brewkits/kmpworkmanager/issues)**

</div>
