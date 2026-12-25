# Troubleshooting

Problems while you set things up. For a task that worked before, or works on some devices only, see the
[runbook](SRE_RUNBOOK.md).

First, look at the log and at what `enqueue` returned. The library logs from `INFO` up. For more, use
`KmpWorkManagerConfig(logLevel = Logger.Level.DEBUG_LEVEL)`.

- [Build](#build)
- [Any platform](#any-platform)
- [Android](#android)
- [iOS](#ios)
- [HTTP workers](#http-workers)
- [Getting help](#getting-help)

---

## Build

**`Could not find dev.brewkits:…`** – `mavenCentral()` is missing in `repositories`, or the version does not exist.
The names are `kmpworkmanager`, `kmpworkmanager-http`, `kmpworker-annotations`, `kmpworker-ksp` and
`kmpworker-testing`.

**`AndroidWorkerFactoryGenerated` or `IosWorkerFactoryGenerated` is unresolved** – KSP has to be added for each
target, `add("kspAndroid", …)`, `add("kspIosArm64", …)` and so on. The Android factory contains classes that
implement `AndroidWorker`, the iOS factory those that implement `IosWorker`, each with `@Worker`. The generated class is
in `dev.brewkits.kmpworkmanager.generated`, and can be used only in the source set of a platform, not in
`commonMain`.

**`ksp-… is too old for kotlin-…`** – the version of the KSP plugin has to match your Kotlin version.

**A name is not found after an update** – see the migration guides: [3.3.0](MIGRATION_V3.3.0.md) and
[3.0.0](MIGRATION_V3.0.0.md).

---

## Any platform

**"KmpWorkManager not initialized"** – `initialize` has to run before `getInstance()`. On Android, call it in
`Application.onCreate`, and check that the class is in the manifest. On iOS, call it first thing in the `init` of your
`App` or in `didFinishLaunching`.

**"Worker not found"** – the factory returned `null`. The `workerClassName` in `enqueue` has to be the `name` in
`@Worker`. After renaming a worker, keep the old name in `aliases`, as tasks that are waiting still use it.

**A task goes on after it was cancelled, or never ends** – a `catch (e: Exception)` in the worker also catches
`CancellationException`. Catch what you expect, or rethrow it first:

```kotlin
try {
    sync()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    return WorkerResult.Failure(e.message ?: "Unknown error")
}
```

**A periodic task runs too often or never** – it is scheduled with `REPLACE` each time the app starts. Use
`ExistingPolicy.KEEP`.

---

## Android

**A task does not run** – its constraints are not met. See what it waits for:

```bash
adb logcat -s KMP_WorkManager
adb shell dumpsys jobscheduler YOUR.PACKAGE.NAME
```

**`REJECTED_OS_POLICY` for an exact alarm** – the permission is missing. New installations on Android 14+ do not have
it, see [Exact alarms](platform-setup.md#exact-alarms).

**A heavy task does not start, `Foreground service start denied` or `not allowed` in the log** – the manifest lacks the
permissions or the service, see [Heavy tasks](platform-setup.md#heavy-tasks). If it happens now and then only, the
app was in the background.

---

## iOS

**Tasks never run** – check in this order:

1. `kmp_master_dispatcher_task` and `kmp_chain_executor_task` are in `BGTaskSchedulerPermittedIdentifiers`.
2. A handler is registered for each, before the app has finished launching.
3. The capability *Background Modes* has *Background processing* and *Background fetch*.
4. Background App Refresh is on, and Low Power Mode is off.
5. You are testing on a device, not on the simulator.
6. The task runs when you [start it from the debugger](platform-setup.md#testing-on-ios). Then all is well, and iOS has
   not found a good moment yet.

**Tasks run, chains do not, or the other way round** – one of the two identifiers or handlers is missing.

**The app crashes at launch, `…already been registered` or `…after application finished launching`** – each handler has
to be registered exactly once, and in time.

**`initialize` throws because of an identifier** – a worker has a `bgTaskId` in `@Worker` that is not in `Info.plist`.
Add it, or remove the `bgTaskId`.

**A task stops after 25 seconds** – that is the limit. See [Keep tasks short](ios-best-practices.md#keep-tasks-short).

---

## HTTP workers

**`Invalid or unsafe URL`** – the workers refuse `localhost`, private networks and anything but `http` and `https`, so
that a URL from outside cannot reach into your network. This cannot be switched off. For servers in a private network,
write a worker of your own.

**A file path is refused** – it contains `..`. Use the resolved absolute path.

**`body … exceeds`** – see the limits in [Built-in Workers](BUILTIN_WORKERS_GUIDE.md).

---

## Getting help

[Discussions](https://github.com/brewkits/kmpworkmanager/discussions) for questions,
[Issues](https://github.com/brewkits/kmpworkmanager/issues) for bugs. Please include the version of the library and the
OS, the log, and the call to `enqueue`.

Security problems: [report them privately](https://github.com/brewkits/kmpworkmanager/security/advisories/new).
