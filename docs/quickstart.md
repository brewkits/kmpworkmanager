# Quick Start

From zero to a task that runs in the background on Android and iOS.

- [Installation](#installation)
- [Create a worker](#create-a-worker)
- [Android setup](#android-setup)
- [iOS setup](#ios-setup)
- [Schedule a task](#schedule-a-task)
- [Common issues](#common-issues)

---

## Installation

The latest version is on [Maven Central](https://central.sonatype.com/artifact/dev.brewkits/kmpworkmanager).

```kotlin
// build.gradle.kts of the shared module
plugins {
    id("com.google.devtools.ksp") // the version that matches your Kotlin version
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("dev.brewkits:kmpworkmanager:<version>")
            implementation("dev.brewkits:kmpworker-annotations:<version>")
            // Only for the built-in HTTP workers. Brings Ktor 3.
            implementation("dev.brewkits:kmpworkmanager-http:<version>")
        }
    }
}

dependencies {
    // Generates the worker factories. One line for each target.
    add("kspAndroid", "dev.brewkits:kmpworker-ksp:<version>")
    add("kspIosArm64", "dev.brewkits:kmpworker-ksp:<version>")
    add("kspIosSimulatorArm64", "dev.brewkits:kmpworker-ksp:<version>")
}
```

KSP is optional. Without it, write the factories yourself, see
[Platform Setup](platform-setup.md#worker-factory-without-ksp).

---

## Create a worker

Write the work once, in `commonMain`:

```kotlin
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult

class SyncWorker : Worker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult {
        val count = syncWithServer()
        return WorkerResult.Success("Synced $count items")
    }
}
```

An exception counts as a failed attempt, and the task is tried again. If you catch exceptions yourself,
let `CancellationException` through: it is how a task is stopped.

Then add a wrapper for each platform:

```kotlin
// androidMain
import dev.brewkits.kmpworkmanager.annotations.Worker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker

@Worker(name = "SyncWorker")
class SyncWorkerAndroid : AndroidWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment) = SyncWorker().doWork(input, env)
}
```

```kotlin
// iosMain
import dev.brewkits.kmpworkmanager.annotations.Worker
import dev.brewkits.kmpworkmanager.background.data.IosWorker

@Worker(name = "SyncWorker")
class SyncWorkerIos : IosWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment) = SyncWorker().doWork(input, env)
}
```

`name` is what you pass to `enqueue` as `workerClassName`. It is stored with the task, so keep it when
you rename the class. From these classes, KSP generates `AndroidWorkerFactoryGenerated` and
`IosWorkerFactoryGenerated` in the package `dev.brewkits.kmpworkmanager.generated`.

---

## Android setup

Initialize the library in your `Application`:

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        KmpWorkManager.initialize(context = this, workerFactory = AndroidWorkerFactoryGenerated())
    }
}
```

```xml
<application android:name=".MyApp">
```

That is all for normal tasks. Heavy tasks and exact alarms need permissions, see
[Platform Setup](platform-setup.md#permissions).

---

## iOS setup

### 1. `Info.plist`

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

The first identifier runs your tasks, whatever ids they have. The second runs chains.

### 2. A Kotlin file for Swift

```kotlin
// iosMain/Setup.kt
fun initKmpWorkManager() = KmpWorkManager.initialize(workerFactory = IosWorkerFactoryGenerated())

fun kmpScheduler() = KmpWorkManager.getInstance().backgroundTaskScheduler
fun kmpDispatcher() = KmpWorkManager.getInstance().dynamicTaskDispatcher
fun kmpChainExecutor() = KmpWorkManager.getInstance().chainExecutor
```

### 3. Handlers

Both handlers have to be registered before the app has finished launching.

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

---

## Schedule a task

```kotlin
val scheduler = KmpWorkManager.getInstance().backgroundTaskScheduler

val result = scheduler.enqueue(
    id = "data-sync",
    trigger = TaskTrigger.Periodic(intervalMs = 15 * 60 * 1000L),
    workerClassName = "SyncWorker",
    constraints = Constraints(requiresNetwork = true),
    policy = ExistingPolicy.KEEP
)
if (result != ScheduleResult.ACCEPTED) {
    println("Not scheduled: $result")
}
```

`getInstance()` exists on Android and iOS, not in `commonMain`. Hand the `BackgroundTaskScheduler` to your
shared code, with a constructor parameter or your DI framework.

Once, and only on Wi-Fi:

```kotlin
scheduler.enqueue(
    id = "file-upload",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "UploadWorker",
    constraints = Constraints(requiresUnmeteredNetwork = true)
)
```

> On iOS, the system decides when a task runs. It may take hours, and tasks do not run after the user has
> force-quit the app. Read [iOS Best Practices](ios-best-practices.md) before you plan a feature around it.

---

## Common issues

**Android, a task does not run.** Check the result of `enqueue`, then the constraints. `initialize` has to
be called in `Application.onCreate`, not in an activity.

**iOS, a task does not run.** Check that both identifiers are in `Info.plist` and both handlers are
registered. Do not wait for iOS while you test: start the task from the debugger, on a device, see
[Platform Setup](platform-setup.md#testing-on-ios).

**"Worker not found".** The `name` in `@Worker` and the `workerClassName` in `enqueue` differ.

More in [Troubleshooting](TROUBLESHOOTING.md) and the [runbook](SRE_RUNBOOK.md).

---

## Next steps

- [Constraints and Triggers](constraints-triggers.md): when a task runs
- [Task Chains](task-chains.md): several tasks in order or in parallel
- [Built-in Workers](BUILTIN_WORKERS_GUIDE.md): HTTP, uploads, downloads, ZIP
- [Platform Setup](platform-setup.md): permissions, heavy tasks, exact alarms, testing
- [API Reference](api-reference.md)
