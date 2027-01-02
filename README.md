<div align="center">

<a href="https://kmpworkmanager.brewkits.dev">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/hero-dark.svg" />
    <img src="assets/hero-light.svg" width="960" alt="KMP WorkManager: background scheduling and task chains for Kotlin Multiplatform" />
  </picture>
</a>

<p>
  <a href="https://central.sonatype.com/artifact/dev.brewkits/kmpworkmanager"><img src="https://img.shields.io/maven-central/v/dev.brewkits/kmpworkmanager?style=flat-square&color=4F46E5&label=Maven%20Central" alt="Maven Central" /></a>
  <a href="https://github.com/brewkits/kmpworkmanager/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/brewkits/kmpworkmanager/build.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.1%2B-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.1+" /></a>
  <a href="#requirements"><img src="https://img.shields.io/badge/Platforms-Android%20%7C%20iOS-1E293B?style=flat-square" alt="Platforms: Android and iOS" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-2563EB?style=flat-square" alt="Apache 2.0 License" /></a>
</p>

<p>
  <a href="https://kmpworkmanager.brewkits.dev"><b>Documentation</b></a>
  &nbsp;·&nbsp;
  <a href="https://kmpworkmanager.brewkits.dev/api/"><b>API Reference</b></a>
  &nbsp;·&nbsp;
  <a href="#installation"><b>Installation</b></a>
  &nbsp;·&nbsp;
  <a href="#usage"><b>Usage</b></a>
  &nbsp;·&nbsp;
  <a href="CHANGELOG.md"><b>Changelog</b></a>
</p>

</div>

KMP WorkManager schedules background work from shared Kotlin code. It uses Jetpack WorkManager on Android, and on iOS an engine of its own on top of `BGTaskScheduler` that stores tasks and chains on disk.

```kotlin
scheduler.beginWith(TaskRequest("DownloadWorker", inputJson = """{"url":"$fileUrl"}"""))
    .then(TaskRequest("TranscodeWorker", mergeOutputFromPreviousStep = true))
    .then(TaskRequest("UploadWorker", mergeOutputFromPreviousStep = true))
    .withId("transcode-pipeline", policy = ExistingPolicy.KEEP)
    .enqueue()
```

If the app is killed during the second step, the chain continues with the second step, not from the start.

<a href="https://kotlinlang.org/docs/multiplatform/compose-background-tasks.html">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/kotlin-docs-banner-dark.svg" />
    <img src="assets/kotlin-docs-banner-light.svg" width="960" alt="Featured in the official Kotlin Multiplatform documentation" />
  </picture>
</a>

## Features

- **One API for both platforms.** One-time, periodic, windowed and exact triggers, constraints, tags, deadlines and retries.
- **Task chains that resume.** Steps run in order or in parallel, and progress is saved after each step.
- **Any task id on iOS.** Two identifiers in `Info.plist` are enough for all tasks, including ids created at runtime.
- **Time-budget guard on iOS.** A chain run watches its time and aims to stop before iOS ends it. What is left runs at a later wake-up.
- **Observable.** Follow a task as a `Flow`, query by tag or state, read the execution history.
- **Generated worker factories.** Annotate a class with `@Worker`, and KSP does the rest. Optional.
- **Light core.** No Ktor and no DI framework. HTTP workers are a separate artifact.
- **Testable.** `FakeBackgroundTaskScheduler` replaces the real scheduler in unit tests.

> [!IMPORTANT]
> iOS decides when background work runs. It may take hours, and nothing runs after the user has force-quit the app, until it is opened again. No library can change that. Read [iOS Best Practices](docs/ios-best-practices.md) before you plan a feature around it.

## Installation

```kotlin
// build.gradle.kts of the shared module
plugins {
    id("com.google.devtools.ksp") // the version that matches your Kotlin version
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("dev.brewkits:kmpworkmanager:3.5.2")
            implementation("dev.brewkits:kmpworker-annotations:3.5.2")
        }
        commonTest.dependencies {
            implementation("dev.brewkits:kmpworker-testing:3.5.2")
        }
    }
}

dependencies {
    add("kspAndroid", "dev.brewkits:kmpworker-ksp:3.5.2")
    add("kspIosArm64", "dev.brewkits:kmpworker-ksp:3.5.2")
    add("kspIosSimulatorArm64", "dev.brewkits:kmpworker-ksp:3.5.2")
}
```

| Artifact | Purpose | Needed |
|---|---|---|
| `kmpworkmanager` | Scheduler, chains, ZIP worker, iOS background transfers | Required |
| `kmpworkmanager-http` | HTTP workers, based on Ktor 3 | Optional |
| `kmpworker-annotations`, `kmpworker-ksp` | `@Worker` and the generated factories | Optional, [write them yourself](docs/platform-setup.md#worker-factory-without-ksp) |
| `kmpworker-testing` | `FakeBackgroundTaskScheduler` | Optional |

### Requirements

| | Version |
|---|---|
| Kotlin | 2.1 or later |
| Android | 8.0 or later (`minSdk` 26), `compileSdk` 35 or later |
| iOS | 15.0 or later: `iosArm64`, `iosSimulatorArm64`, `iosX64` |

Your app uses Ktor 2? The core works with it, `kmpworkmanager-http` does not. See [Migration to v3.0.0](docs/MIGRATION_V3.0.0.md).

## Setup

### Android

```kotlin
class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        KmpWorkManager.initialize(context = this, workerFactory = AndroidWorkerFactoryGenerated())
    }
}
```

Heavy tasks and exact alarms need permissions, see [Platform Setup](docs/platform-setup.md#permissions).

### iOS

<details>
<summary><b>1.</b> Add two identifiers to <code>Info.plist</code></summary>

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

</details>

<details>
<summary><b>2.</b> Initialize the library in <code>iosMain/Setup.kt</code></summary>

```kotlin
import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.generated.IosWorkerFactoryGenerated

fun initKmpWorkManager() = KmpWorkManager.initialize(workerFactory = IosWorkerFactoryGenerated())

fun kmpScheduler() = KmpWorkManager.getInstance().backgroundTaskScheduler
fun kmpDispatcher() = KmpWorkManager.getInstance().dynamicTaskDispatcher
fun kmpChainExecutor() = KmpWorkManager.getInstance().chainExecutor
```

</details>

<details>
<summary><b>3.</b> Register both handlers in Swift, before the app has finished launching</summary>

```swift
import SwiftUI
import BackgroundTasks
import ComposeApp // the name of your shared framework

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

</details>

## Usage

### Write a worker

The work goes into `commonMain`, with a thin wrapper for each platform:

```kotlin
// commonMain
class SyncWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val count = syncWithServer() // your code
        return WorkerResult.Success("Synced $count items")
    }
}

// androidMain
@Worker(name = "SyncWorker")
class SyncWorkerAndroid : AndroidWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment) = SyncWorker().doWork(input, env)
}

// iosMain
@Worker(name = "SyncWorker")
class SyncWorkerIos : IosWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment) = SyncWorker().doWork(input, env)
}
```

`name` is stored with each task, so keep it when you rename the class. The imports are in the [Quick Start](docs/quickstart.md#create-a-worker).

### Schedule it

```kotlin
val scheduler = KmpWorkManager.getInstance().backgroundTaskScheduler // in androidMain or iosMain

scheduler.enqueue(
    id = "data-sync",
    trigger = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L),
    workerClassName = "SyncWorker",
    constraints = Constraints(requiresNetwork = true),
    policy = ExistingPolicy.KEEP,
    tags = setOf("sync")
)
```

`enqueue` returns a `ScheduleResult`. Anything but `ACCEPTED` means that the task was not scheduled.

### Observe and cancel

```kotlin
scheduler.observeTaskState("data-sync").collect { state -> println(state) }

val waiting = scheduler.queryTasks(tags = setOf("sync"), states = setOf(TaskState.Kind.ENQUEUED))

scheduler.cancelByTag("sync")
```

### Test

```kotlin
@Test
fun syncIsScheduled() = runTest {
    val scheduler = FakeBackgroundTaskScheduler()

    SyncRepository(scheduler).scheduleSync() // your code

    assertTrue(scheduler.hasEnqueued("SyncWorker"))
}
```

## Triggers

| Trigger | Android | iOS |
|---|---|---|
| `OneTime` | WorkManager | `BGTaskScheduler` |
| `Periodic`, 15 minutes or more | WorkManager | `BGTaskScheduler` |
| `Windowed` | WorkManager, skipped after the window | `BGTaskScheduler`, skipped after the window |
| `Exact` | `AlarmManager`, restored after a reboot | A notification by default. Code cannot run at an exact time, see [Exact Alarms](docs/iOS-EXACT-ALARM-GUIDE.md) |
| `ContentUri` | WorkManager | Not available |

[Constraints and Triggers](docs/constraints-triggers.md) has all options and the differences between the platforms.

## Built-in workers

| Worker | Artifact | Status |
|---|---|---|
| `FileCompressionWorker` | `kmpworkmanager` | Stable |
| `IosBackgroundDownloadWorker`, `IosBackgroundUploadWorker` | `kmpworkmanager`, iOS only | Experimental |
| `HttpRequestWorker`, `HttpSyncWorker` | `kmpworkmanager-http` | Stable |
| `HttpDownloadWorker`, `ParallelHttpDownloadWorker` | `kmpworkmanager-http` | Stable |
| `HttpUploadWorker` | `kmpworkmanager-http` | Experimental |
| `ParallelHttpUploadWorker` | `kmpworkmanager-http` | Stable |

The HTTP workers refuse private and cloud-metadata addresses, also after a redirect. They can sign requests with HMAC-SHA256, refresh a token after a 401, and pin TLS certificates. See the [Built-in Workers Guide](docs/BUILTIN_WORKERS_GUIDE.md) and the [Threat Model](docs/THREAT_MODEL.md).

## Architecture

<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/architecture-dark.svg" />
    <img src="assets/architecture-light.svg" width="960" alt="Architecture of KMP WorkManager" />
  </picture>
</div>

More in [Architecture](docs/ARCHITECTURE.md). **1,676 automated tests** cover both platforms, including 710 on the iOS Simulator. CI runs them on iOS 18.5 and 26.5 and on Android API 28, 30, 33 and 35. What is and is not measured is in [Test Coverage](docs/COVERAGE.md).

## Documentation

Everything is on **[kmpworkmanager.brewkits.dev](https://kmpworkmanager.brewkits.dev)**, with search and the [API reference](https://kmpworkmanager.brewkits.dev/api/).

| Topic | Guides |
|---|---|
| **Start** | [Quick Start](docs/quickstart.md) · [Platform Setup](docs/platform-setup.md) · [Examples](docs/examples.md) · [From Android to iOS](docs/ios-migration.md) |
| **Core** | [Task Chains](docs/task-chains.md) · [Constraints and Triggers](docs/constraints-triggers.md) · [API Overview](docs/api-reference.md) · [Built-in Workers](docs/BUILTIN_WORKERS_GUIDE.md) |
| **iOS** | [Best Practices](docs/ios-best-practices.md) · [Hard Limits](docs/IOS_BGTASK_LIMITS.md) · [Dynamic Tasks](docs/ios-dynamic-task-scheduling.md) · [Background URLSession](docs/IOS_BACKGROUND_URL_SESSION.md) · [App Groups](docs/IOS_APP_GROUP_STORAGE.md) · [Live Activities](docs/IOS_LIVE_ACTIVITIES.md) · [App Store Review](docs/APPLE_APP_STORE_REVIEW_GUIDELINES.md) |
| **Android** | [Foreground Service Types](docs/ANDROID_FGS_GUIDE.md) |
| **Operations** | [Troubleshooting](docs/TROUBLESHOOTING.md) · [Runbook](docs/SRE_RUNBOOK.md) · [Security](docs/SECURITY.md) · [Performance](docs/PERFORMANCE.md) |
| **Releases** | [Changelog](CHANGELOG.md) · [Release Notes](docs/release-notes) · [Migration to v3.5.0](docs/MIGRATION_V3.5.0.md) · [Roadmap](docs/ROADMAP.md) |

## Roadmap

**3.6.0, in progress:**

- `ExistingPolicy.APPEND` adds steps to a chain that is waiting or running, for queues such as an outbox.
- On iOS, each step of a chain gets a retry budget of its own, as on Android.

The [Roadmap](docs/ROADMAP.md) has the details, and what may come later.

## Who uses it

- [ListenBrainz](https://github.com/metabrainz/listenbrainz-mobile), the mobile app of the MetaBrainz Foundation
- [MoeList](https://github.com/axiel7/MoeListKMP), a client for MyAnimeList and AniList
- [Android254](https://github.com/android254/android254-app), the community app of Kotlin Kenya and DroidconKE
- [ReFra](https://github.com/IacobIonut01/ReFra), a media gallery for Android
- [LAM](https://brewkits.dev/lam/), a film camera for iOS and Android

Yours too? Open a pull request and add it.

## Contributing

Bug reports, ideas and pull requests are welcome. [CONTRIBUTING.md](CONTRIBUTING.md) explains the setup and the checks, and the [Code of Conduct](CODE_OF_CONDUCT.md) applies. Please report security problems [in private](SECURITY.md), not as an issue.

## License

```
Copyright 2026 Nguyễn Tuấn Việt

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```
