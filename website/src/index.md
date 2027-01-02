---
layout: home
title: KMP WorkManager
titleTemplate: Resilient Background Scheduling for Kotlin Multiplatform

hero:
  name: "KMP WorkManager"
  text: "Background execution — including the parts iOS makes hard."
  tagline: "Unified Android WorkManager 2.10.5 & iOS BGTaskScheduler engine with CRC32 step-persisted task chains, adaptive time-budget guards, KSP codegen, and a zero-Ktor core."
  image:
    src: /assets/logo.svg
    alt: KMP WorkManager
  actions:
    - theme: brand
      text: Get Started →
      link: /guide/quickstart
    - theme: alt
      text: Dokka API Reference
      link: /api/index.html
      target: _self
    - theme: alt
      text: View on GitHub
      link: https://github.com/brewkits/kmpworkmanager

features:
  - icon: 🔗
    title: Step-Persisted Task Chains
    details: Multi-step chains persist execution progress on both platforms with CRC32 binary queue verification and OverwritingInputMerger data passing. Interrupted at step 47 on iOS? The next BGTask resumes at step 47.
    link: /guide/task-chains
    linkText: Task Chains Guide
  - icon: ⏱️
    title: Adaptive iOS Time-Budget Guard
    details: Prevents 0x8BADF00D watchdog kills and BGTask credit throttling by reserving adaptive cleanup buffers (85%/70% normal, 75%/50% in Low Power Mode) with sub-second AtomicInt shutdown.
    link: /guide/IOS_BGTASK_LIMITS
    linkText: iOS Hard Limits
  - icon: 🧭
    title: 2-ID Dynamic Task Dispatcher
    details: Register just two identifiers in Info.plist once (kmp_master_dispatcher_task & kmp_chain_executor_task) and schedule unlimited dynamic runtime task IDs, tags, and deadlines.
    link: /guide/ios-dynamic-task-scheduling
    linkText: Dynamic Dispatcher
  - icon: 🧩
    title: Zero-Ktor Core & Zero DI Lock-In
    details: dev.brewkits:kmpworkmanager carries zero Ktor and zero Koin/Hilt dependencies. Opt into kmpworkmanager-http (Ktor 3.1.1) only when you want built-in HTTP/Range/Multipart workers.
    link: /guide/BUILTIN_WORKERS_GUIDE
    linkText: 9 Built-in Workers
  - icon: 🛡️
    title: SSRF, HMAC-SHA256 & SPKI Pinning
    details: Built-in network workers block private CIDRs, CGNAT, and cloud IMDS on every redirect hop, sign requests with HMAC-SHA256, deduplicate 401 token refreshes, and verify SPKI SHA-256 pins.
    link: /guide/THREAT_MODEL
    linkText: Threat Model
  - icon: 🧪
    title: 1,673 Automated Tests + Test Kit
    details: Verified across 8 source sets (including 707 iOS Simulator tests and Android API 28–35 emulators), plus dev.brewkits:kmpworker-testing with FakeBackgroundTaskScheduler for instant unit tests.
    link: /guide/COVERAGE
    linkText: Coverage Report
---

<div class="vp-doc home-showcase">

<div class="kotlin-endorsement">
  <a href="https://kotlinlang.org/docs/multiplatform/compose-background-tasks.html" target="_blank" rel="noopener">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="/assets/kotlin-docs-banner-dark.svg" />
      <img src="/assets/kotlin-docs-banner-light.svg" alt="Featured in the Official Kotlin Multiplatform Documentation" />
    </picture>
  </a>
</div>

## System Architecture

<div class="arch-figure">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="/assets/architecture-dark.svg" />
    <img src="/assets/architecture-light.svg" alt="KMP WorkManager Architecture" />
  </picture>
</div>

## Write Once in `commonMain`, Survive Process Death Everywhere

::: code-group

```kotlin [Shared Pipeline (commonMain)]
// Multi-step workflow that survives process death on Android & iOS.
scheduler.beginWith(TaskRequest("DownloadWorker", inputJson = """{"url":"$fileUrl"}"""))
    .then(TaskRequest("ValidateWorker", mergeOutputFromPreviousStep = true))
    .then(TaskRequest("TranscodeWorker", mergeOutputFromPreviousStep = true))
    .then(TaskRequest("UploadWorker", mergeOutputFromPreviousStep = true, tags = setOf("user-123")))
    .withId("transcode-pipeline", policy = ExistingPolicy.KEEP)
    .enqueue()

// Observe live state across platforms
scheduler.observeTaskState("transcode-pipeline").collect { state ->
    println("Pipeline state: $state")
}
```

```kotlin [build.gradle.kts]
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("dev.brewkits:kmpworkmanager:3.5.2")          // Core engine (zero Ktor)
            implementation("dev.brewkits:kmpworker-annotations:3.5.2")   // @Worker annotation
            implementation("dev.brewkits:kmpworkmanager-http:3.5.2")     // Optional: Ktor 3 HTTP workers
        }
        commonTest.dependencies {
            implementation("dev.brewkits:kmpworker-testing:3.5.2")       // FakeBackgroundTaskScheduler
        }
    }
}

dependencies {
    add("kspAndroid", "dev.brewkits:kmpworker-ksp:3.5.2")
    add("kspIosArm64", "dev.brewkits:kmpworker-ksp:3.5.2")
    add("kspIosSimulatorArm64", "dev.brewkits:kmpworker-ksp:3.5.2")
}
```

```kotlin [Unit Test (commonTest)]
val fakeScheduler = FakeBackgroundTaskScheduler()
myViewModel.scheduleSync(fakeScheduler)

assertEquals(1, fakeScheduler.enqueuedTasks.size)
assertEquals("SyncWorker", fakeScheduler.enqueuedTasks.first().workerClassName)
```

:::

## Trusted in Open Source & Production

Used by **[ListenBrainz](https://github.com/metabrainz/listenbrainz-mobile)** (MetaBrainz Foundation), **[MoeList](https://github.com/axiel7/MoeListKMP)**, **[Android254](https://github.com/android254/android254-app)** (Kotlin Kenya), **[ReFra](https://github.com/IacobIonut01/ReFra)**, and **[LAM Camera](https://brewkits.dev/lam/)**.

</div>
