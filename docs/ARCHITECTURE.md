# 🏗️ KMP WorkManager Architecture

This document provides a technical deep dive into the design and implementation of KMP WorkManager. It explains how we bridge the gap between Android's process-based backgrounding and iOS's task-based opportunistic scheduling.

## 📐 High-Level Architecture

KMP WorkManager is built on a layered architecture that prioritizes **Clean Boundaries** and **Platform Integrity**.

```mermaid
graph TD
    UserApp[User Application] --> CommonAPI[Common API: BackgroundTaskScheduler]
    CommonAPI --> AndroidEngine[Android Engine: WorkManager + AlarmManager]
    CommonAPI --> IOSEngine[iOS Engine: BGTaskScheduler + custom Executor]
    
    subgraph "iOS Execution Engine"
        IOSEngine --> MasterDispatcher[Master Dispatcher]
        MasterDispatcher --> BinaryQueue[Binary Append-Only Queue]
        BinaryQueue --> ChainExecutor[Chain Executor]
        BinaryQueue --> SingleExecutor[Single Task Executor]
    end
    
    subgraph "Reliability Layer"
        BinaryQueue --> Okio[Okio Streaming O:1 RAM]
        BinaryQueue --> CRC32[CRC32 Integrity Check]
    end
```

---

## 🧵 Concurrency & Threading Model

Background work is inherently concurrent. We follow a strict threading policy to ensure zero hangs on the Main thread.

### 1. Threading Policy
- **Android**: All scheduling calls (`enqueue`) are dispatched to `Dispatchers.Default`. The actual work runs on WorkManager's worker pool.
- **iOS**: 
    - **Scheduling**: Offloaded to `IosDispatchers.IO`. 
    - **Execution**: Workers run within a `Managed Scope`. If the OS expiration handler fires, we use an `AtomicInt` flag and `Job.cancel()` to ensure a sub-second graceful shutdown.

### 2. Thread Safety
- **Queue:** one lock per directory, shared by all instances in the process, protects each `AppendOnlyQueue`.
- **Progress:** chain progress has a lock of its own, so a worker can save its progress while the queue is in use.
- **Chains:** `ChainJobRegistry` knows which chains are running, so that replacing or cancelling a chain waits until its
  old run has ended.

---

## 🍎 iOS Execution Engine: The "Master Dispatcher" Pattern

iOS's `BGTaskScheduler` normally requires every task ID to be hardcoded in `Info.plist`. To support **Dynamic Task IDs**, we developed a dispatcher of our own.

### 1. The Append-Only Binary Queue
- **Integrity**: Every record is prefixed with a CRC32 checksum.
- **Resilience**: A write cut short by a kill is dropped, and a damaged record costs only itself; the records after it stay. Reordering writes a new file and swaps it in, so a crash leaves the old or the new queue, never part of one.
- **Memory**: Only the position of each record is kept in RAM, not its content.

---

## 🛡️ Failure Recovery Matrix (Resilience)

| Event | System Behavior | Recovery Action |
| :--- | :--- | :--- |
| **Process Death** | Immediate kill by OS. | Current step status is saved. Next wake-up resumes from exactly that step. |
| **Queue Corruption**| A record does not match its CRC32. | That record is skipped, all others stay. |
| **Disk Full** | `IOException` on write. | Scheduling returns `REJECTED_OS_POLICY`. An unfinished write is dropped at the next start. |
| **iOS Expiration** | System calls `expirationHandler`. | `ChainExecutor` stops current worker, flushes all pending progress, and puts the chain back into the queue for the next run. |

---

## 🤖 Android Subsystem: WorkManager Integration

### 1. Immediate Execution Logic
Android's `PeriodicWorkRequest` has a minimum interval of 15 minutes. To support "immediate" first-runs, we dynamically calculate the `flexMs` and `initialDelay` to satisfy WorkManager's internal scheduling window while ensuring the task starts as soon as possible.

---

## 📡 Observability & Telemetry

- **EventBus**: Powered by `SharedFlow` (replay=1, buffer=32, oldest dropped). Decoupled UI monitoring.
- **Telemetry Hook**: Pluggable interface for production monitoring (Sentry, Crashlytics). It reports tasks on both platforms, and whole chains on iOS. Internal errors go to the log, not to this hook.

---

**Last Updated:** December 2026
**Version:** 3.5.2
