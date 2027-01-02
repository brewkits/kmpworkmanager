# KMP WorkManager — Roadmap

Companion to `CHANGELOG.md` and the v2.4.3 architecture review. This is the
forward-looking commitment; the changelog is the rear-view mirror.

Status legend: ✅ done · 🚧 in progress · ⏳ planned · 💭 idea / unscheduled.

---

## v3.6.0 — append to a chain — 🚧 in progress

Written on the branch `release/3.6.0`, not merged and not released yet. Details can still change.

- 🚧 **`ExistingPolicy.APPEND`** — adds steps to the end of the chain with the same id, on Android and iOS, also while
  it runs. Made for queues such as an outbox:

  ```kotlin
  scheduler.beginWith(TaskRequest("UploadWorker", inputJson = item))
      .withId("outbox", ExistingPolicy.APPEND)
      .enqueue()
  ```

  - If there is no such chain, or it is over, a new one starts.
  - A chain that fails takes the steps that still wait with it, appended ones included.
  - For chains only: `enqueue()` will return `REJECTED_OS_POLICY`.
- 🚧 **iOS: a retry budget for each step of a chain**, as on Android. Today, `maxRetries` is one budget for the whole
  chain, so a chain with several steps will be able to try more often in total.

**For existing code:** a `when` over `ExistingPolicy` that names every entry will need a branch for `APPEND`.

---

## v3.5.4 — three fixes — ✅ released 2027-01-02

A replaced iOS chain is no longer lost, cancelling an Android chain no longer deletes another chain's large
input, and parse errors no longer quote task input or tokens. See the
[release notes](./release-notes/v3.5.4-RELEASE-NOTES.md).

## v3.5.3 — iOS background transfers — ✅ released 2027-01-02

`isDiscretionary` takes effect, and URLs are logged without their query string. See the
[release notes](./release-notes/v3.5.3-RELEASE-NOTES.md).

---

## v3.5.2 — reliability — ✅ released 2026-12-25

A review of the whole library, and fixes for what it found. The
[release notes](./release-notes/v3.5.2-RELEASE-NOTES.md) have the list. Left open on purpose:

- 💭 **`SCHEDULE_EXACT_ALARM` in the library's manifest** — every app gets it, whether it uses exact alarms or not.
  Removing it breaks those that do, so it goes into 4.0.
- 💭 **Alarms that came due while the device was off** are not made up for (Android).
- 💭 **Limits of 10 MB for uploads and 50 MB for downloads** are fixed.
- 💭 **`onChain…` telemetry on Android**, and a public `WorkerDiagnostics` on iOS.
- 💭 **`Constraints.allowWhileIdle`, `qos` and `extras`, `ScheduleResult.THROTTLED`** — unused. Implement or remove in 4.0.

---

## v3.5.1 — remaining open items — ✅ released as part of 3.5.2, not published on its own

- ✅ **iOS TLS pinning for RSA keys** — 3.5.0 prepended a wrong SubjectPublicKeyInfo header for
  RSA-2048 and had none for RSA-3072, so a correctly pinned host using either key refused every
  connection. It failed closed: nothing was wrongly accepted. All supported key types are now
  checked against openssl vectors (`TlsPinningSpkiTest`).
- ✅ **iOS backup pins** — a pin now matches any certificate in the chain the system built, as on
  Android, so pinning the intermediate CA works as the backup `CertificatePin` recommends.
- ✅ **HMAC signing and token refresh on every HTTP worker** — `HttpDownloadWorker`,
  `HttpUploadWorker`, `HttpSyncWorker`, `ParallelHttpDownloadWorker` and
  `ParallelHttpUploadWorker` take `hmacSigning` / `tokenRefresh`, as `HttpRequestWorker` already
  did. Each parallel-download chunk is signed on its own; the parallel workers refresh once for
  all their requests. Upload bodies are streamed, so `signBody = true` is rejected there.
- ✅ **TLS pinning for background `URLSession` transfers** — `configurePinning()` now covers them.
  A transfer started with pins is rejected if the relaunched app has not configured any.
- ✅ **Background-transfer state in the App Group container** — follows `appGroupIdentifier`, and
  moves entries for transfers already in flight.
- ✅ **`IosSharedTaskReader`** — read-only view of scheduled tasks and pending transfers for
  widgets and extensions. Replaces the documented `IosFileStorage(baseDirectory = …)`, whose
  constructor is now deprecated: it ran maintenance that deleted files in the shared container.
- ✅ **Threat model and runbook** — [`THREAT_MODEL.md`](./THREAT_MODEL.md), [`SRE_RUNBOOK.md`](./SRE_RUNBOOK.md).
- ✅ **`TaskQoSProfile`** — three ready-made `Constraints` + `TaskPriority` combinations.
- ✅ **iOS wake churn while a constraint is unmet** — see "Follow-up uncovered by the above"
  under v3.4.0.

---

## v3.5.0 — hardening — ✅ shipped (2026-09-10)

- ✅ **`IosFileStorage` split, stages 0b–4** — chain progress, task metadata, chain
  definitions, maintenance and the chain queue each live in their own store under
  `background/data/storage/`. `IosFileStorage` remains as a public façade; removing it is
  stage 5 and needs a major version. See the v2.6-deferred entry below.
- ✅ **Opt-in TLS certificate pinning** — `HttpClientProvider.configurePinning()`, Android and
  iOS, for the workers in `kmpworkmanager-http`. Background `URLSession` transfers followed in
  3.5.2.
- ✅ **Exact alarms appear in execution history** (Android) and **`kmpworker-testing`** is
  published as its own artifact.

Full list in [`CHANGELOG.md`](../CHANGELOG.md).

---

## v3.4.0 — Jetpack WorkManager parity — ✅ shipped

Four features native WorkManager users expect, implemented on **both** platforms:

- ✅ **Task tags + group cancellation** — `TaskRequest.tags`, `enqueue(tags = …)`,
  `cancelByTag()`, `cancelByWorkerClass()`. Covers standalone tasks and chain steps.
  On Android, exact alarms are covered since 3.5.2.
- ✅ **Per-task deadlines** — `TaskRequest.deadlineMs` / `enqueue(deadlineMs = …)`.
  A task past its deadline is skipped, not run, and never retried. Gives
  `TaskTrigger.Windowed.latest` real enforcement on iOS for the first time.
- ✅ **Chain InputMerger** — `TaskRequest.mergeOutputFromPreviousStep`. Overwriting-merge
  semantics matching WorkManager's `OverwritingInputMerger`, via one shared
  `ChainInputMerger` so the two engines cannot drift.
- ✅ **`ExistingPolicy.UPDATE`** — update a periodic task's constraints/input without
  resetting its interval timer.

Still open from the same parity analysis, in rough priority order:

- ✅ **`observeTaskState(id): Flow<TaskState>`** — shipped 2026-09-02, following exactly the
  phased shape the design investigation above recommended: Android fully live via
  `getWorkInfosForUniqueWorkFlow`, iOS's `Enqueued`/`Running`/terminal states from existing
  persisted signals (no new registry retrofitted into the four executors), `Running` on iOS
  documented as best-effort rather than guaranteed.

  **Android**: `NativeTaskScheduler.observeTaskState` wraps `getWorkInfosForUniqueWorkFlow(id)`
  directly — precise and live, the same durable tracking WorkManager itself uses.
  `WorkInfo.State` maps to `TaskState` via an exhaustive `when` (no `else`, so a future
  `androidx.work` state addition is a compile error here, not a silent gap):
  `ENQUEUED`/`BLOCKED` → `Enqueued`, `RUNNING` → `Running`, `SUCCEEDED`/`FAILED`/`CANCELLED` →
  their equivalents. Emits `Unknown` immediately for an `id` with no `WorkInfo` at all.

  **iOS**: `computeIosTaskState` (`IosTaskStateSupport.kt`) resolves a snapshot with this
  precedence: (1) chain namespace — `IosFileStorage`'s chain definition store + queue, plus
  `ChainJobRegistry.isActive` for the one precise "running right now" signal iOS has; (2)
  standalone task namespace — split by whether `id` has a dedicated Info.plist identifier
  (checked via `BGTaskScheduler`'s pending-requests list) or routes through the dynamic queue
  (checked via the new `IosFileStorage.isTaskInDynamicQueue`); (3) execution history as the
  final fallback once nothing is live/queued. `NativeTaskScheduler.observeTaskState` polls this
  snapshot every 2s (`OBSERVE_TASK_STATE_POLL_INTERVAL_MS`) since iOS has no OS-level push
  signal to react to instead, and completes the `Flow` once a terminal state is reached.
  **Known limitation, not a bug**: `cancel(id)` deletes task metadata outright without writing
  an execution-history record, so a cancelled task's state becomes indistinguishable from one
  that never existed (`Unknown`, not `Cancelled`) — this is the existing `cancel()` contract,
  documented rather than changed to avoid widening scope further.

  Covered by `computeIosTaskState`'s dedicated pure-function test suite
  (`V340ComputeIosTaskStateTest`, 16 cases covering precedence including the deliberate
  chain-vs-task id-collision rule and live-state-overrides-stale-history), an iOS integration
  test on the real `NativeTaskScheduler.observeTaskState` override (`V340ObserveTaskStateIosTest`),
  and an Android equivalent (`V340ObserveTaskStateAndroidTest`) covering both the state mapping
  and a real enqueue-then-observe round trip. Has a no-op default (`flowOf(TaskState.Unknown)`)
  on the interface for the same source-compatibility reason `cancelByTag`/`cancelByWorkerClass`
  already established.
- ✅ **`WorkQuery`-style batch query** — shipped 2026-09-02 as
  `BackgroundTaskScheduler.queryTasks(tags, workerClassNames, states): List<QueriedTask>`.
  Same AND-across-axes/OR-within-axis semantics as `androidx.work.WorkQuery` (checked against
  its actual source: it only supports ids/uniqueWorkNames/tags/states, no workerClassName axis
  natively — see below for how Android gets one anyway).

  **Android**: `workManager.getWorkInfosByTag(TAG_KMP_TASK)` in one call (every WorkRequest
  this library creates carries that tag), then all three filters applied in-memory against
  each `WorkInfo`'s own tag set — cheaper than round-tripping through `WorkQuery` per filter
  combination, and it's how `workerClassNames` becomes filterable at all: every WorkRequest
  already carries a `"worker-<name>"` tag (the same one `cancelByWorkerClass` uses), so
  filtering by tag-membership gives worker-class filtering for free. One catch found and
  fixed while building this: a chain step's own `"id-<uuid>"` tag is a random per-step UUID
  (see `createWorkRequest`), not the chain's caller-facing id, and `WorkInfo` exposes no other
  way to recover which chain a step belongs to (`chainId` lives only in `inputData`, which
  `WorkInfo` doesn't expose) — so a **new** `"chain-<chainId>"` tag was added alongside the
  existing ones purely so `queryTasks` can group a chain's steps back under its real id.

  **iOS**: `queryIosTasks` (`IosTaskStateSupport.kt`) enumerates every candidate id from all
  known sources — `listChainDefinitionIds()` (new: chain **definitions** on disk, broader than
  the execution queue alone, since a currently-executing chain has been dequeued but its
  definition still exists) + `getActiveChainIds()` + `listOneTimeTaskIdsDecoded()`/
  `listPeriodicTaskIds()` (new, decoded variants of the existing `listTaskIds()` — see below)
  + every id present in execution history (catches a terminal id with no live state left) —
  then runs each through `computeIosTaskState` for state (same logic `observeTaskState` uses)
  and a matching tag/workerClassName check against `loadChainDefinition`/`loadTaskMetadata`.
  **Known limitation, documented rather than solved**: once a chain/task reaches a terminal
  state its definition/metadata is deleted from disk (existing behavior, not new), so a
  terminal id survives only in `ExecutionRecord` — which carries neither tags nor worker class
  name — meaning a non-empty `tags`/`workerClassNames` filter can never match a terminal id,
  only a `states`-only filter (or no filter) can find it.

  **Found and fixed en route**: `listTaskIds()`'s existing filenames were never decoded via
  [`decodeFromPathComponent`] before being returned — harmless today only because
  `checkAndExecuteMissedExactAlarms` (its one caller) re-encodes via `loadTaskMetadata`, and
  encoding a value that's already encoding-safe is a no-op; a task id containing a literal `%`
  or `/` would have silently failed to resolve. Left `listTaskIds()`'s public contract
  unchanged (no behavior change for its existing caller) and added properly-decoding
  `listOneTimeTaskIdsDecoded()`/`listPeriodicTaskIds()` as new, separate internal functions for
  `queryTasks` to use instead of touching that caller's behavior in this change.

  Covered by `V340QueryTasksAndroidTest` (8 cases) and `V340QueryIosTasksTest` (11 cases,
  including the terminal-id-loses-filterability limitation and the executing-chain-still-has-
  a-definition case).
- 🚧 **`ExistingPolicy.APPEND`** — in progress for [3.6.0](#v360--append-to-a-chain---in-progress). These are the
  notes from before its design. Append steps to a chain that is already queued or
  running. Android maps to `ExistingWorkPolicy.APPEND`/`APPEND_OR_REPLACE` directly; iOS
  needs real design work, and **an earlier analysis of this got it wrong in a way worth
  recording**:

  > *Claim:* "`ChainExecutor` re-reads `loadChainDefinition()` fresh from disk before each
  > step, so appending to the end is race-free."
  >
  > *Reality (verified in code):* `executeChain` calls `loadChainDefinition` **once**
  > (~line 748) and then iterates the resulting in-memory list (~line 925) — both inside
  > the same function. Nothing re-reads the definition per step.

  The line numbers are from shortly before 3.4.0. Since 3.5.2 the code is in `ChainRun.kt`, and it still
  loads the definition once and deletes it when the chain ends.

  Consequences the design must handle, none of which the "just append" approach covers:
  - Appending to a **running** chain writes to disk that the in-flight executor never
    re-reads, so the new steps are silently dropped for that invocation.
  - `executeChain` **deletes the chain definition on completion** (~line 1153), so
    appending to a chain that just finished writes into a file about to vanish, or
    resurrects a deleted one, depending on timing.
  - `ChainProgress` records completed-step indices; appending must not renumber existing
    steps or a resumed chain will re-run or skip work.

  A workable shape is probably: re-read the definition at the top of each step iteration
  under the chain's existing lock, plus an explicit rule for "append to a chain that is
  finishing" (reject, or convert to a new chain). Not a small change — treat it as its own
  milestone, not a quick win. (The `when` over `ExistingPolicy` in iOS `enqueueChain` is
  deliberately exhaustive so adding this forces a decision there rather than silently
  falling through to the KEEP branch.)

  **Decision (2026-09-02), since revised: deliberately not implemented at that time.** Evaluated whether to
  build it after `observeTaskState`/`queryTasks` landed cleanly; concluded the risk/reward is
  unfavorable right now for two reasons. First, real-world need is narrow — `APPEND` covers a
  specific "queue onto an already-running sequential pipeline" pattern (outbox-style upload
  queues, sequential log shipping); `KEEP`/`REPLACE`/`UPDATE` (shipped v3.4.0) already cover
  the large majority of real usage, including everything in this repo's own demo app. Second,
  `ChainExecutor` has proven fragile under scrutiny this session alone — two subtle bugs
  surfaced from touching code merely *adjacent* to it (the constraint-deferral attempt-budget
  bug and the `windowLatest`/tags/deadline-loss-on-retry bug, both above). APPEND requires
  restructuring its core execution model (re-read-per-step instead of read-once) plus getting
  the finishing-chain race and progress-index renumbering right — exactly the kind of change
  likely to introduce a THIRD subtle bug in this file if rushed. Revisit as its own dedicated
  milestone with real design + review time, not as a same-session add-on.
- 💭 **`setNextScheduleTimeOverride()`** — **not feasible on iOS.** BGTaskScheduler offers
  no way to override a registered task's next run; only cancel + reschedule, which is
  what `cancel()` + `enqueue()` already do. Android-only, so it fails the
  "both platforms or it isn't parity" bar below.

**A second parity pass (2026-09-02) found 6 more real, verified-in-code gaps** — none of
these were previously documented as "impossible on iOS"/"impossible on Android", they were
just unwired. Landed in the "Ultra 1+2+3" pass:

- ✅ **`requiresUnmeteredNetwork` unchecked for standalone iOS tasks** — was enforced only
  inside `ChainExecutor.executeTask` (chain steps); `DynamicTaskDispatcher`/`SingleTaskExecutor`
  never checked it for a plain `enqueue()`. Fixed: `StandaloneConstraintGuard` checks
  `isNetworkCellular()` before dispatch in both `DynamicTaskDispatcher` and
  `IosBackgroundTaskHandler`, deferring — never abandoning — the task while the constraint
  stays unmet (see the "constraint deferral" note below for the follow-up this uncovered).
- ✅ **`requiresCharging` unchecked for dynamic-queue standalone iOS tasks** — was only honored
  for tasks with a static Info.plist identifier + `isHeavyTask=true`; the Master Dispatcher
  path hardcoded `requiresExternalPower = false`. Fixed at the OS level: when every task
  pending in the dynamic queue requires charging, `DynamicQueueConstraintSummary
  .allRequireCharging` holds `requiresExternalPower = true` on the Master Dispatcher's
  `BGProcessingTaskRequest` (mirroring the pre-existing `allRequireNetwork` pattern) — the OS
  itself won't wake the process until the device is plugged in, no host opt-in needed. The
  app-level fallback (`StandaloneConstraintGuard`'s `defaultIsNotCharging()`, for the case
  where charging tasks are mixed with non-charging ones in the same queue) still only fires if
  the host has opted in to `UIDevice.batteryMonitoringEnabled` — **still not done**: there is no
  unconditional replacement for that opt-in. Unlike `REQUIRE_BATTERY_NOT_LOW`, which reads Low
  Power Mode via `NSProcessInfo` (a genuinely global, always-available signal), Apple exposes
  charging *state* only via `UIDevice.batteryState`, which returns `.unknown` unless monitoring
  is enabled — there is no `NSProcessInfo`-equivalent for this. Toggling
  `batteryMonitoringEnabled` from inside the library was considered and rejected (see
  `ChainExecutor`'s battery-guard KDoc): it would race the host's own UI thread and could break
  the host's own battery-state observers.
- ✅ **`Constraints.backoffPolicy`/`backoffDelayMs` had zero effect on iOS** — a retry just
  waited for the next opportunistic BGTask wake, with no LINEAR/EXPONENTIAL delay computation.
  Fixed: `nextRetryEarliestMs` is computed and persisted, dispatch is skipped until it passes,
  and `rescheduleMasterDispatcher()` now requests the earliest of all pending tasks' backoff
  floors (instead of always "now") when every pending task is still backed off — otherwise the
  dispatcher would wake immediately, find nothing runnable, and re-request itself for the whole
  backoff window, burning BGTask quota.
- ✅ **`SystemConstraint.REQUIRE_BATTERY_NOT_LOW`/`ALLOW_LOW_BATTERY` unimplemented on iOS** —
  not structurally impossible (unlike `DEVICE_IDLE`/`ALLOW_LOW_STORAGE`, which genuinely have
  no iOS primitive). Fixed via `NSProcessInfo.processInfo().lowPowerModeEnabled` — a better
  parity match than the existing `KmpWorkManagerRuntime.minBatteryLevelPercent` global knob,
  since both this and Android's `setRequiresBatteryNotLow()` key off an OS-defined threshold
  rather than an app-configurable one. The two mechanisms are independent; this doesn't replace
  `minBatteryLevelPercent`.
- ✅ **`TaskPriority` was a documented no-op on Android** — the inverse-direction gap. KDoc
  (`TaskPriority.kt:16-17`) claimed `CRITICAL`/`HIGH` map to `setExpedited()`, but
  `androidMain/NativeTaskScheduler.kt` called `setExpedited()` unconditionally (subject only to
  delay/heavy/charging/unmetered checks), never reading `task.priority`. Fixed — narrows which
  tasks get expedited by default; see "Changed" under 3.4.0 in the CHANGELOG for the behavior
  change this is for existing callers.
- ✅ **`docs/constraints-triggers.md` referenced a pre-refactor `Constraints` shape** —
  `networkType`, `requiresBatteryNotLow`, `requiresStorageNotLow`, `requiresDeviceIdle`,
  `expedited`, `existingWorkPolicy` as a `Constraints` field — none of which exist in the
  current contract (superseded by `SystemConstraint`, `TaskRequest.priority`, and a separate
  `ExistingPolicy` param). First pass (2026-09-02, earlier) only fixed the Exact trigger
  section + the summary Platform Support Matrix, incorrectly marked ✅ here at the time —
  the per-field prose sections above that table (`### Network Constraints` through
  `### iOS Quality of Service`, roughly 450 lines) were still fully stale, plus the
  `existingWorkPolicy`/`APPEND` misinformation covered separately below. **Actually completed
  2026-09-02 (second pass)**, discovered while investigating whether `ExistingPolicy.APPEND`
  was worth implementing — the investigation surfaced this doc actively claiming `APPEND`
  already worked via a nonexistent `Constraints(existingWorkPolicy = ...)`, which led to
  auditing the rest of the file and finding it was far more extensively stale than the first
  pass's claim suggested. Also found and fixed the same pre-refactor patterns in
  `docs/api-reference.md` (its entire `Constraints`/`NetworkType`/`QualityOfService`/
  `ExistingWorkPolicy` reference sections), `docs/BUILTIN_WORKERS_GUIDE.md`,
  `docs/platform-setup.md`, `docs/task-chains.md` (9 occurrences), and `docs/ios-migration.md`.
  `docs/quickstart.md` had one occurrence, also fixed.
- ✅ **`docs/ios-best-practices.md` had the SAME pre-refactor-shape staleness** — its "Limited
  Constraints"/"Unsupported Constraints" code samples (§4 and "Pitfall #3") showed
  `requiresBatteryNotLow`/`requiresStorageNotLow` as direct `Constraints` fields and claimed
  `requiresCharging`/`REQUIRE_BATTERY_NOT_LOW` were unconditionally "ignored on iOS" — both
  false after the 2026-09-02 parity pass above. Corrected 2026-09-02, including the
  `BGProcessingTask` time-limit table row, which said "~60 seconds" against
  `docs/IOS_BGTASK_LIMITS.md`'s authoritative "several minutes (typically 1–10 min)".

**Follow-up uncovered by the above (2026-09-02):** a constraint deferral (unlike a backoff
floor) carries no `nextRetryEarliestMs`, so `rescheduleMasterDispatcher()` requests
`earliestBeginDate = now` for it — the dispatcher wakes immediately, finds the constraint still
unmet, defers again, and re-requests itself, repeating for as long as the constraint stays
unmet. This is strictly better than the pre-fix behavior (which "solved" the churn by deleting
the task after 5 wakes), but it does burn BGTask quota while it lasts.

- ✅ **`requiresCharging` half fixed**, as a side effect of `allRequireCharging` above: when
  every pending task requires charging, `requiresExternalPower = true` at the OS level means
  the process isn't woken at all until the device is plugged in — the wake-defer-rewake cycle
  described above simply can't happen for an all-charging queue. It can still happen for a
  **mixed** queue (some tasks need charging, others don't) — the OS-level flag can only be
  all-or-nothing across the whole shared Master Dispatcher request, so a charging-required task
  sharing a queue with a non-charging one still relies on the opt-in-gated app-level check and
  still churns while unmet.
- ✅ **Everything else mitigated in 3.5.2** — BGTaskScheduler has no Wi-Fi-only flag at any
  granularity, so periodic wakes are the only option for `requiresUnmeteredNetwork` and for
  mixed charging queues. The dispatcher now asks to be woken 15 minutes after a constraint
  deferral instead of immediately (sooner when a deadline is near). The wait does not gate
  execution: a wake caused by any other task still runs the deferred one if its constraint is
  met by then. No retry budget is spent.

---

## Next up (post-3.3.1) — the "irreplaceable, even for native-only teams" bar

**Theme:** every milestone through 3.3.1 below made the library more correct or
more DX-friendly for teams *already* using it across both platforms. These two
are chosen against a sharper bar: would a team building for **one platform
only** — no shared-code motive at all — still pick this library over the
platform's raw API? "Shared code" is worth nothing to that team, so the pitch
has to come from somewhere else.

- ✅ **Flutter parity Group 2 — token refresh on 401 + HMAC request signing**
  ([#81](https://github.com/brewkits/kmpworkmanager/issues/81)) — shipped (`218e245`), this entry was just
  stale. `HmacRequestSigning.kt`/`TokenRefresh.kt` in `kmpworker-http` implement both to spec
  (see the v2.6 #6 entry below for the original spec — both now ✅ there too), wired into
  `HttpRequestWorker`. Token refresh retries the original request **exactly once** on a 401 —
  a still-401 retry, a failed refresh call, or a refresh response missing the configured
  `tokenResponsePath` all pass through as the final result rather than looping. HMAC signing is
  a pure function (no Ktor dependency), applied last so it covers the final outgoing request
  after every other header/body mutation. Extended to the other HTTP workers in 3.5.2.
  Covered by `HttpRequestSigningAndTokenRefreshTest`,
  `HmacRequestSigningTest`, `TokenRefreshTest`.
- ✅ **Android FGS-type diagnosability** ([#82](https://github.com/brewkits/kmpworkmanager/issues/82)) —
  shipped (`f6cab53`), this entry was just stale. `KmpHeavyWorker.readManifestForegroundServiceType()`
  reads the actual merged manifest via `PackageManager.getServiceInfo()`, enriches the existing
  `SecurityException`/`IllegalStateException` diagnostic logs with the manifest's declared type
  bitmask, and proactively warns on API 29-33 (where a mismatch doesn't throw at all —
  `ForegroundServiceTypeException` is API 34+). Diagnostics-only, never fails a worker on its
  own. Covered by `KmpHeavyWorkerManifestDiagnosticsTest`.

Both selected over other v2.6/v3.0 candidates (per-task QoS profiles, threat
model docs, `ChainExecutor` state machine, `wasmJs` target) specifically
because those don't clear the bar above — a native-only team can build QoS
profiles or a state machine themselves without losing much, and docs alone
don't create lock-in.

---

## v2.5 — production hardening + Flutter parity (Group 1)

**Theme:** unblock production camera-app adoption. Everything in this milestone
is either (a) a correctness fix for a bug discovered in the v2.4.3 architecture
review, or (b) a Flutter-parity feature that camera workflows depend on. The
[Flutter `native_workmanager`](https://github.com/Brewkits/native_workmanager)
already has these features in production; KMP catches up here.

### P0 — shipped in 2.5

- ✅ `FileCompressionWorker` (iOS) — opt-in fallback, fail-fast default. The
  default behavior used to silently copy the file uncompressed. See
  `FileCompressionConfig.allowIosUncompressedFallback`.
- ✅ README built-in worker matrix — `HttpDownloadWorker` /
  `HttpUploadWorker` flagged as experimental; iOS `FileCompressionWorker`
  status documented honestly.
- ✅ `PendingIntent` request code unified on CRC32 (`PendingIntentCodes`) —
  `String.hashCode()` collisions on UUID-style IDs were splitting
  `FLAG_UPDATE_CURRENT` alarms across reboots. Adversarial test
  (`PendingIntentCodesAdversarialTest`) proves the collision exists for the
  canonical `"Aa"`/`"BB"` pair and that CRC32 distinguishes them.
- ✅ `BaseAlarmReceiver` migrated to a structured `SupervisorJob` + per-call
  scope + `withTimeout(workTimeoutMs)`. The previous `CoroutineScope(IO).launch`
  pattern leaked work past the BroadcastReceiver lifetime.

### P1 — landing in 2.5

**Correctness (architecture review fallout)**
- ✅ `WorkerResult.Retry(reason, delayMs, attemptCap)` — explicit retry signal
  alongside the legacy `Failure(shouldRetry = true)`. Android maps to
  `Result.retry()` with an attempt-cap ceiling; iOS captures into telemetry.
- ✅ `HttpDownloadWorker` resumable downloads via `<savePath>.partial` +
  HTTP `Range`. Camera-media downloads on cellular survive process kill / retry
  loops without restarting from byte 0.
- ✅ CI matrix — Android API 28/30/33/35 instrumented, iOS 16/17/18 simulator,
  Robolectric unit tests on Ubuntu, KSP processor tests isolated.
- ✅ Static analysis — CodeQL (`java-kotlin`) on every PR + weekly schedule;
  Dependabot grouping `kotlin-toolchain` / `ktor` / `coroutines` / `androidx` /
  `compose`, ignoring major bumps that need coordinated migration.
- ✅ Maven Central bundle — `generateFullMavenZip` produces a signed bundle
  (3 modules × 4 platforms × .asc/.md5/.sha1/.sha256/.sha512) ready for manual
  upload via the Sonatype Central Portal UI. Upload remains a maintainer-driven
  click; CI does not push automatically.
- ✅ SSRF blocklist — RFC 6598 CGNAT `100.64.0.0/10` (Tailscale + ISP CGNAT)
  and `0.0.0.0/8` ("this network") blocked. Tests pin the /10 boundary.

**Flutter parity — built-in workers (Group 1)**
- ✅ Checksum verification for `HttpDownloadWorker` — `expectedChecksum` +
  `ChecksumAlgorithm` (MD5 / SHA-1 / SHA-256 / SHA-512) on top of Okio's
  `HashingSource`. Mismatch deletes the partial and Fails (not Retry — the
  bytes on disk are demonstrably wrong, CDN cache pinning is the usual root cause).
- ✅ `DuplicatePolicy` enum on `HttpDownloadConfig` — `OVERWRITE` (default,
  preserves pre-v2.5 behaviour), `SKIP` (return Success without network call),
  `RENAME` (append `_1`, `_2`, … to the stem). Bounded at 10 000 suffix probes
  so a directory full of `photo_*.jpg` cannot hang the worker.
- ✅ `ParallelHttpDownloadWorker` — splits a file into N (1..16, default 4)
  HTTP `Range` chunks, downloads concurrently, persists `.partN` for per-chunk
  resume, merges into the final file. Automatic sequential fallback when the
  server returns no `Content-Length` or no `Accept-Ranges: bytes`. Per-chunk
  resume skips parts whose `.partN` matches the expected slice size exactly
  (proven by `parallel_resumesPreviousAttempt_whenPartFilesAreComplete`).
- ✅ `ParallelHttpUploadWorker` — one POST per file with `maxConcurrent`
  (1..16, default 3) per-host limit, `maxRetries` (0..5, default 1) on 5xx /
  network errors only (4xx is never retried), per-file `ParallelUploadFileResult`
  surfaced through `WorkerResult.Success.data.fileResults`.
- ✅ `IosBackgroundDownloadWorker` + `IosBackgroundUrlSessionManager` —
  experimental scaffold for downloads that survive **full app termination**
  via `URLSessionConfiguration.background`. Host integration required, see
  [`docs/IOS_BACKGROUND_URL_SESSION.md`](./IOS_BACKGROUND_URL_SESSION.md).
  The worker returns `Success` as soon as the OS accepts the request;
  completion is delivered later via `TaskEventBus`.

### P0.6 — second-pass QA double-check fixes (4 critical bugs)

A double-check audit after the initial QA review surfaced four more critical
bugs that the first pass missed. All four are real and verified against the
source; all are fixed in v2.5.0 before publish:

- ✅ **Queue full-reset on CRC corruption** (data loss, `AppendOnlyQueue.dequeue`).
  When `readSingleRecordWithValidation` set `corruptionOffset` precisely at the
  corrupt record, the `dequeue` else-branch unconditionally overwrote it to
  `0UL`, forcing `truncateAtCorruptionPoint` to wipe the entire queue. Fix:
  added `else if (isQueueCorrupt)` guard so the precise offset is preserved.
  Coverage: `AppendOnlyQueueCrcCorruptionTest`.
- ✅ **`BackgroundDownloadStateStore.getSync` cache stale-write race**. The
  pre-fix code `cache ?: readUnlocked().also { cache = it }` had a window where
  a concurrent `put`/`remove` could land between observing `cache == null` and
  the write-back; the write-back would then clobber the fresh cache with a
  stale disk snapshot — re-introducing the cold-launch orphan bug v2.5 was
  supposed to fix. Fix: compare-and-set publish (only-if-still-null). Coverage:
  `BackgroundDownloadStateStoreTest.getSync_doesNotClobberCacheFromConcurrentPut`.
- ✅ **`ChainExecutor` battery monitoring side-effect**. The chain executor
  unconditionally set `UIDevice.batteryMonitoringEnabled = true; …; = false`,
  clobbering any host-app prior state. Fix: capture
  `hostHadMonitoringEnabled` and only toggle if the host had it off.
- ✅ **`ParallelHttpDownloadWorker` retry storm on disk-full**. Pre-fix the
  merge-failure catch kept `.partN` files; on retry `downloadOneChunk` would
  skip the network (parts match expected sizes) and `mergeChunks` would fail
  again with the same error, looping forever until the user freed disk space.
  Fix: (a) merge-failure catch now purges `.partN` as well so retry must
  re-download, (b) outer Retry now carries `attemptCap = 4` to cap the loop
  at ~1 min regardless. Coverage:
  `ParallelHttpDownloadWorkerTest.parallel_mergeFailure_cleansUpAllParts_breaksRetryStorm`
  + `parallel_outerRetryHasAttemptCap_toBreakInfiniteLoop`.

### P0.5 — critical bug fix after QA/QC review (Senior Dev lens)

- ✅ `IosBackgroundUrlSessionManager` cold-launch survival. The pre-v2.5.0
  manager kept `savePaths`/`taskNames` only in process memory. When iOS killed
  the app and cold-launched it to deliver a `URLSession` delegate callback, the
  in-memory map was empty and the downloaded file was orphaned in
  `NSTemporaryDirectory` while no completion event was ever emitted.
  v2.5.0 backs the mapping with a JSON file in Application Support
  (`BackgroundDownloadStateStore`). The store keys by `(sessionIdentifier,
  taskIdentifier)` to disambiguate iOS's per-session task ID recycling.
  Synchronous disk read in the delegate ensures the file move completes before
  iOS reclaims the temp file. Atomic writes (`writeToURL(atomically=true)`)
  survive power loss. Adversarial coverage:
  `BackgroundDownloadStateStoreTest` proves: round-trip, simulated cold-launch
  via cache invalidation, `(session, task)` disambiguation, idempotent remove,
  stale-entry sweep.

### P1.6 — pulled in after QA/QC review (Senior Dev lens)

- ✅ File-size-based compaction trigger for `AppendOnlyQueue` — addresses the
  enqueue-heavy workload edge case where the ratio-based trigger (80 % processed)
  never fires. New trigger: file > 5 MB AND ≥ 20 % processed AND ≥ 50 processed
  items. Pinned by `QueueScaleStressTest.fileSizeCompaction_reclaimsSpaceAfterDequeue`.
- ✅ Backward-compatibility regression net — `BackwardCompatibilityTest` pins
  that v2.4.3-shaped `ChainProgress` JSON files load on v2.5.0 without data
  loss (additive `stepRetryCounts` defaults to `emptyMap()`), tolerates
  hypothetical v2.6+ unknown fields, and self-heals corrupt input rather than
  throwing.
- ✅ Scale stress test — `QueueScaleStressTest.enqueue_2k_dequeue_2k_correctnessAtScale`
  guards against accidental O(N²) regressions (would push runtime past 5 min
  ceiling) and complements the existing 200-op test in `AppendOnlyQueueTest`.
- ✅ `docs/APPLE_APP_STORE_REVIEW_GUIDELINES.md` — App Store §2.5.4 compliance
  guide for dynamic task dispatch under one `BGTaskScheduler` identifier.

### P1.5 — pulled into 2.5 after architecture re-review

- ✅ iOS chain retry semantics — `WorkerResult.Retry.delayMs` / `attemptCap`
  honored at the executor level. `ChainProgress.stepRetryCounts` tracks per-step
  attempts across BGTask invocations; `ChainExecutor.requestedNextBgTaskDelayMs`
  exposes the max delay hint so Swift hosts can re-arm `BGProcessingTaskRequest`
  with `earliestBeginDate = now + delayMs`. Adversarial coverage:
  `ChainProgressRetryTest` proves step counter is independent from chain-level
  `retryCount`.
- ✅ `KmpHeavyWorker.foregroundServiceType` is now overrideable. Camera-app
  transcoders can set `FGS_MEDIA_PROCESSING` (Android 15+) instead of inheriting
  the silently-wrong `dataSync` default that would trigger Play Store policy
  flags. Companion-object aliases (`FGS_DATA_SYNC`, `FGS_MEDIA_PROCESSING`,
  `FGS_CAMERA`, …) avoid forcing host code to import
  `android.content.pm.ServiceInfo`. Coverage: `KmpHeavyWorkerFgsTypeTest`.
  Manifest snippets per type: [`docs/ANDROID_FGS_GUIDE.md`](./ANDROID_FGS_GUIDE.md).

### Tracked but deferred to 2.6 (v2.5 stretch ↛ not shipped)

- 🚧 `IosFileStorage` SRP split — stages 0–4 ✅ shipped in 3.5.0; the constructor is deprecated
  since 3.5.2. **Left for 4.0**: take it out of the public API. It is a constructor parameter of
  the public `ChainExecutor`, `NativeTaskScheduler` and `DynamicTaskDispatcher`, so moving those
  onto the stores is breaking too. See `docs/internal/IOS_FILE_STORAGE_SPLIT.md`.
- ✅ `IosBackgroundUploadWorker` and `sharedContainerIdentifier` — shipped in 3.4.0.
- ✅ TLS pinning for background `URLSession` transfers — shipped in 3.5.2. Other challenge types
  keep the system's default handling.

---

## v2.5.1 — polish patch (P2/P3 follow-up to the 16-bug audit)

**Theme:** ship 2.5.0 as-is, then land these polish items as a patch once the
mainline release has been dogfooded for ~1–2 weeks. Neither is a correctness
blocker, but both are technically-improvable structural choices surfaced
during the late-cycle audit reviews.

### 1. Replace `elapsedMs < timeout` heuristic with `withTimeoutOrNull` — ✅ shipped in 3.3.0

- ✅ **What**: the BUG 10 / BUG 11 fixes used `elapsedNow().inWholeMilliseconds
  < chainTimeout` (resp. `taskTimeout`) inside `catch (TimeoutCancellationException)`
  to disambiguate inner-vs-outer cancellation. The heuristic was correct under
  normal load but could be defeated by CPU starvation / iOS process throttling
  that pauses the thread between the outer-TCE arrival and the inner catch's
  `.elapsedNow()` read — pushing `elapsed` past `chainTimeout` even when the
  outer scope was the actual canceller.
- ✅ **Fix**: `ChainExecutor.executeChain` and the task-level execution inside
  `executeStep` now wrap their inner blocks in `withTimeoutOrNull(chainTimeout)` /
  `withTimeoutOrNull(taskTimeout)` instead of `withTimeout(...)`. `null` return
  = inner timer fired (handled as chain/task timeout); a
  `TimeoutCancellationException` reaching the catch block can now only have
  come from an outer scope, since kotlinx.coroutines identity-checks the
  exception against the coroutine `withTimeoutOrNull` created internally
  before ever converting it to `null`. No timing heuristic left anywhere on
  this path.
- ✅ **Coverage**: `V250NestedTimeoutMisattributionTest` and
  `V250TaskTimeoutMisattributionTest` continue to pass unchanged (their
  docstrings now point at the new mechanism). `V330TimeoutIdentityDisambiguationTest`
  pins the underlying kotlinx.coroutines guarantee directly — the
  CPU-starvation-style race can't be reproduced cheaply as a test (it needs a
  real multi-second scheduling stall), so this proves the mechanism has no
  window for it instead of trying to reproduce the race itself.

### 2. File-backed `OverflowFileRegistry` for Android multi-process apps — ✅ shipped in 3.3.0

- ✅ **What**: `OverflowFileRegistry` (Android) stored `taskId → overflow
  path` mappings in a `SharedPreferences` (`MODE_PRIVATE`). On hosts with
  separate processes (`:background`, `:push`, …), each process holds its own
  in-RAM cache of the prefs file. A `register()` in process A and a
  `consumeAndDelete()` in process B could race: B's cached view doesn't see A's
  write → returns null → overflow file leaks in `cacheDir` until the 24h
  janitor sweeps it.
- ✅ **Fix**: replaced SharedPreferences with a file-backed registry under
  `cacheDir/overflow_registry/<encoded taskId>.path` — one file per entry,
  atomic temp-file-then-rename for writes, single `delete()` for consumption.
  Process-local caching is a non-issue because there is no cache — every read
  goes straight to the shared filesystem. Task ids are caller-supplied
  (`BackgroundTaskScheduler.enqueue(id: String, ...)`), so the filename is
  derived via an injective percent-encoding (not a hash — a collision there
  would silently merge two unrelated tasks' entries) that also blocks path
  traversal (`../../etc/passwd`-shaped ids can't escape the registry dir).
- ✅ **Migration**: zero-config. The first `register`/`consumeAndDelete` call
  in a process reads any legacy `SharedPreferences` entries once, writes them
  into the new file layout, and clears the prefs — idempotent and safe to run
  redundantly from multiple processes.
- ✅ **Coverage**: `OverflowFileRegistryTest` gained cases for legacy-prefs
  migration (including idempotent re-migration), collision-free encoding for
  similar-looking ids, and hostile/path-traversal ids being contained and
  still round-tripping correctly through the public API. The genuine
  multi-process race is not reproducible in-process (Robolectric can't spawn
  a second real process) — the fix removes the caching layer the race
  depended on entirely rather than attempting to reproduce it.

---

## v2.6 — DX & operability (P2 — "nice to have")

**Theme:** make the library easy to operate. The functionality already works;
v2.6 polishes the rough edges that surface during on-call.

### 1. Foreground service guidance (Android 14 / 15) — ✅ shipped in 2.5
- ✅ `docs/ANDROID_FGS_GUIDE.md` with manifest snippets per FGS type
  (`mediaProcessing`, `dataSync`, `connectedDevice`, …).
- ✅ Runtime permission table for `FOREGROUND_SERVICE_*` siblings introduced
  in API 34, including the Android 15 6-hour `dataSync` cap.
- ✅ `KmpHeavyWorker.foregroundServiceType` is overrideable via
  `protected open val`, with companion-object aliases (`FGS_DATA_SYNC`,
  `FGS_MEDIA_PROCESSING`, `FGS_CAMERA`, …). Coverage:
  `KmpHeavyWorkerFgsTypeTest`.
- ✅ Stretch: runtime check of the host manifest's `foregroundServiceType` — shipped via
  [#82](https://github.com/brewkits/kmpworkmanager/issues/82)
  (`KmpHeavyWorker.readManifestForegroundServiceType()`), as diagnostics only.

### 2. Threat model + SRE runbook — ✅ shipped in 3.5.2
- ✅ [`docs/THREAT_MODEL.md`](./THREAT_MODEL.md) — STRIDE tables for the scheduler, persistence and
  HTTP workers. Each row names the test behind it, or says there is none.
- ✅ [`docs/SRE_RUNBOOK.md`](./SRE_RUNBOOK.md) — "my task is not running", built on the messages
  the library really logs.
- ✅ Found while writing them, fixed in 3.5.2: clean-up deleted data of work still waiting (iOS task
  metadata after 7 days, Android overflow input after 24 hours).

### 3. iOS Live Activity helper — ✅ shipped in 3.2.0
- ✅ `IosLiveActivityBridge` (expect/actual) — lightweight Kotlin/Native bridge that subscribes
  to `TaskProgressBus` and delivers `WorkerProgress` events to Swift callbacks on the main
  thread. Swift host owns all `ActivityKit` types; no ActivityKit symbols leak into Kotlin.
  iOS actual uses `CoroutineScope(Dispatchers.Main + SupervisorJob)`; Android is a no-op stub.
  See [`docs/IOS_LIVE_ACTIVITIES.md`](./IOS_LIVE_ACTIVITIES.md) for full Swift integration guide.
- ⚠️ **Scope limit (verified in code)**: this only relays progress while the app process is
  alive — `TaskProgressBus` is an in-memory `SharedFlow`, not persisted. It cannot update a
  Live Activity after the app is killed. Real post-kill updates need `BGContinuedProcessingTask`
  (see v3.0 §1 below), which this library does not support yet — don't build against this
  bridge expecting it to survive
  process death.

### 3b. App Group storage — ✅ read-only sharing shipped in 3.4.0, live sync not started
- ✅ `KmpWorkManager.initialize(appGroupIdentifier = ...)` threads one shared `IosFileStorage`
  (rooted at the App Group container) through `ChainExecutor`/`DynamicTaskDispatcher`/
  `NativeTaskScheduler`. Fails fast with `IllegalArgumentException` on a missing/misconfigured
  entitlement rather than silently falling back to private storage. See
  [`docs/IOS_APP_GROUP_STORAGE.md`](./IOS_APP_GROUP_STORAGE.md).
- 🚫 **Still explicitly out of scope**: live cross-process state sharing / running the
  scheduler in more than one process against the same container. `ChainJobRegistry`
  (in-memory `Job` map), `IosFileStorage`'s progress-flush debounce buffer, and the dynamic
  queue's `AtomicInt` size counters are all single-process by construction — sharing the
  storage *location* (done above) does not make it safe to run the scheduler in two processes
  at once. Making that safe needs a Darwin-notification-driven cache-invalidation redesign
  across all three, which is its own milestone, not a bolt-on. Until then: **one process runs
  the scheduler; other processes (widgets/extensions) may only read** from the shared
  container; since 3.5.2 through `IosSharedTaskReader`.
- ✅ `BackgroundDownloadStateStore` (background-URLSession completion tracking) follows
  `appGroupIdentifier` since 3.5.2, including transfers in flight at the time of the move.

### 4. Per-task QoS profiles — ✅ shipped in 3.5.2
- ✅ `TaskQoSProfile` with `MEDIA_UPLOAD_OVER_WIFI`, `META_SYNC_BACKGROUND` and
  `CRITICAL_DEFERRED`. Each is a plain `Constraints` + `TaskPriority` pair, applied with
  `TaskRequest.withProfile()` or by passing `profile.constraints` to `enqueue`.
- "Retries forever" is `maxRetries = Int.MAX_VALUE`, because the `-1` default means 5 attempts on
  iOS. That value used to overflow and abandon the task after one run on both platforms; fixed.

### 5. DI-agnostic init — ✅ shipped in 3.3.0
Promoted out of v2.6 and rescoped after [discussion #66](https://github.com/brewkits/kmpworkmanager/discussions/66).
See [v3.3 — DI-agnostic init](#v33--di-agnostic-init-koin-removal---shipped-in-330) below.

### 6. Flutter parity — Group 2 built-in workers
- ✅ **HMAC-SHA256 request signing** (`request_signing.dart` parity) — shipped, see #81 above.
- ✅ **Token refresh on 401** (`token_refresh_config.dart` parity) — shipped, see #81 above.
- ✅ **Bandwidth throttling** — shipped 2026-09-02. `BandwidthThrottle` (`kmpworker-http`) is a
  shared token-bucket rate limiter: `consume(bytes)` sleeps just long enough to keep the
  average rate since construction at or below the configured cap, allowing brief bursts rather
  than chopping the stream into fixed slices. `maxBytesPerSecond: Long?` added to
  `HttpDownloadConfig`, `HttpUploadConfig`, `ParallelHttpDownloadConfig`, and
  `ParallelHttpUploadConfig` — the two parallel configs cap the **aggregate** rate across all
  chunks/files via ONE shared throttle instance (mutex-protected accounting, so concurrent
  writers can't each claim an independent budget). Covered by `BandwidthThrottleTest`
  (pure-algorithm, virtual-time) plus real-wall-clock-bound wiring tests on the download side
  (`HttpDownloadWorkerBandwidthThrottleTest`, the new case in `ParallelHttpDownloadWorkerTest`).
  **Known test-tooling gap, not a code gap**: the equivalent upload-side timing assertions
  don't work — `ktor-client-mock`'s `MockEngine` never invokes
  `OutgoingContent.WriteChannelContent.writeTo()` (and therefore never runs the throttle's
  `consume()` call) unless the mock handler reads `request.body`, which
  `ParallelHttpUploadWorkerTest`'s own pre-existing comment already flags as unreliable across
  K/N targets (`toByteArray()` unavailable). Upload wiring is the same one-line pattern already
  verified on the download side; the upload tests confirm config round-trip and that the
  worker still succeeds with the field set, not the timing itself.

### 7. iOS ZIP compression via zlib cinterop — ✅ shipped in 3.2.0
- ✅ `FileCompressionWorker.ios.kt` rewritten with a real PKZIP/DEFLATE writer backed by
  system `platform.zlib` — no external Swift packages. Streams input in 64 KiB chunks via
  `deflate()` for O(1) RAM footprint. Output passes PKZIP local-header magic (`0x04034b50`)
  and EOCD signature checks. `allowIosUncompressedFallback` deprecated and ignored.
  `FileCompressionWorker` is now **Stable on both platforms**.

---

## v3.3 — DI-agnostic init (Koin removal) — ✅ shipped in 3.3.0

**Theme:** a background-task library should not force a DI framework onto its
consumers. Raised by an outside library author in
[discussion #66](https://github.com/brewkits/kmpworkmanager/discussions/66); the
complaint is correct on the facts — `koin-core:4.0.0` ships at `runtime` scope in
the published `.pom`/`.module` for the root, `-android` and all three iOS variants,
so consumers who never touch Koin still carry it.

**Where the coupling actually is (audited at 3.2.0):**
- **Android** is already Koin-free at the API surface. `KmpWorkManager.initialize()`
  exposes no Koin types; behind it sits a *private* `koinApplication {}` (never
  `startKoin` / `GlobalContext`), covered by `KoinIsolationTest`. The Koin-exposing
  `kmpWorkerModule()` overload has been `@Deprecated` since 2.2.2.
- **iOS** is genuinely coupled. `kmpWorkerModule()` is the only documented iOS init
  path, and it is declared in commonMain as
  `expect fun kmpWorkerModule(...): org.koin.core.module.Module` — a public function
  returning a type from an `implementation`-scoped dependency, which forces consumers
  to declare koin-core themselves just to call it.
- The entire koin-core surface is 5 files: `KoinModule.kt`, `KoinModule.android.kt`,
  `KoinModule.ios.kt`, `KmpWorkManagerKoin.kt` (+ `KoinIsolationTest.kt`).
- `KoinModule.ios.kt` uses **no** DI-container feature — no scopes, qualifiers,
  `parametersOf`, or lazy graph. Everything meaningful (logger config,
  `KmpWorkManagerRuntime.configure`, the `IosWorkerFactory` type check, the Info.plist
  `BGTaskSchedulerPermittedIdentifiers` validation) runs at module-*construction* time,
  and all six wired classes are already public. Extraction is mechanical.

### Step 1 — patch (3.2.1) — ✅ done
- ✅ Dropped `koin-android`. No production code in `androidMain` imports
  `org.koin.android.*`; the dependency was only surviving because it transitively
  supplied `androidx.core` (`NotificationCompat` in `KmpWorker` / `KmpHeavyWorker`).
  `androidx.core:core-ktx` is now declared directly, and `koin-android` moved to the
  `androidInstrumentedTest` source set where `KoinIsolationTest` actually uses it.
  `kmpworkmanager-android`'s POM now carries only `koin-core-jvm`.

### Step 2 — minor (3.3.0) — ✅ done, the actual fix
Removal and cleanup land together. A 3.3.0 that only *deprecated* `kmpWorkerModule()`
would leave koin-core in core's POM — `kmpWorkerModule` is an `expect fun` declared in
core's commonMain whose iOS `actual` calls `module { }`, so core keeps
`implementation(koin-core)` for as long as that declaration lives there. Deprecation does
not remove a dependency, and the POM is the thing consumers are complaining about. So the
declaration goes in the same release.

- ✅ Replaced the internal private `koinApplication` with a plain internal
  `AndroidServiceRegistry` / `IosServiceRegistry`. Touches the 5 bindings, the 3 service-locator call sites
  (`BaseKmpWorker.kt:52`, `KmpWorker.kt:32`, `KmpHeavyWorker.kt:43`) and the
  `internal constructor(Koin)` of the public `KmpWorkManagerInstance`.
  The registry must reproduce **both** resolution modes the Koin module relies on:
  lazy singletons *and* eager ones — `IosEventStore`'s provider calls
  `TaskEventManager.initialize(store)` as a resolution side effect, and Android's
  `ExecutionHistoryStore` is deliberately `createdAtStart = true`. Getting this wrong
  silently shifts `TaskEventManager` init timing. The iOS path must also preserve the
  `migrationComplete` ordering: `enqueueChain` waits for it.
- ✅ Added a Koin-free `KmpWorkManager.initialize(workerFactory, config, iosTaskIds)` on
  iOS, mirroring the Android entry point.
- ✅ Deleted `kmpWorkerModule()` / `kmpWorkerCoreModule()` and the `KoinModule*.kt` files.
  **koin-core is gone from all five publications** — verified against the generated POMs.
- ✅ `docs/MIGRATION_V3.3.0.md` — the migration is ~4 lines in one file:
  ```kotlin
  // before
  startKoin { modules(kmpWorkerModule(workerFactory = MyWorkerFactory())) }
  // after
  KmpWorkManager.initialize(workerFactory = MyWorkerFactory())
  startKoin { modules(module { single { KmpWorkManager.getInstance().backgroundTaskScheduler } }) }
  ```
  Koin and Hilt users keep working via that snippet; it is documentation, not an artifact.
- ✅ Invariant tests `V330KoinFreeInitTest` (iOS) + `V330AndroidRegistryTest` (Robolectric)
  pin the wiring: singleton identity, eager store registration, and that
  `requireRegistry()` still throws `IllegalStateException` — the deprecated worker
  constructors catch exactly that type to rethrow their actionable message.
- ✅ `KoinIsolationTest` retired along with its premise, and the `koin-android` test
  dependency with it.
- ✅ Docs sweep: `README.md` (iOS setup, the primary offender), `KmpWorkManagerConfig.kt`
  KDoc, `quickstart.md`, `platform-setup.md`, `examples.md`, `api-reference.md`,
  `kmpworker-ksp/README.md`, and the `composeApp` iOS sample.

**Deliberately not doing:** a `kmpworkmanager-koin` bridge artifact, or a
`KmpWorkManagerHiltModule`. Both were on the earlier version of this plan. Once
`initialize()` exists, wrapping it in a Koin module or a Hilt `@Provides` is a
three-line snippet in the consumer's own code; publishing a module × 4 targets × GPG
signing × manual Central upload to save those three lines is a permanent maintenance
cost for a one-time convenience.

**Why a minor and not a major:** deleting a public API is a breaking change by strict
semver, but this project has never held that line — v2.2.2, a *patch*, shipped "now
requires WorkerFactory parameter" with `docs/MIGRATION_V2.2.2.md`. A major bump for a
single dependency removal is a signal out of proportion to the work, and it would push
the fix consumers are asking for further away for no benefit.

---

## v3.3.1 — senior mobile QA/QC review pass — ✅ shipped

**Theme:** a full-library review (correctness, architecture, test-coverage gaps,
iOS/Android lifecycle & threading pitfalls) turned up six findings on top of
[issue #71](https://github.com/brewkits/kmpworkmanager/issues/71) (iOS single tasks not
persisting event/history, filed during 3.3.0 verification). None are regressions —
either narrow-trigger latent gaps or, in one case, code written for 3.3.0 that hadn't
reached Maven Central yet when the bug was found.

- ✅ **iOS: `SingleTaskExecutor` didn't persist events/history for non-chained tasks**
  (#71). Routed through `TaskEventManager.emit()` + `ExecutionHistoryStore.save()`,
  mirroring `ChainExecutor`/`BaseKmpWorker`. `V331SingleTaskPersistenceTest`.
- ✅ **iOS: `SingleTaskExecutor` used wall-clock for `ExecutionRecord.durationMs`** — the
  same NTP-drift risk `ChainExecutor` already guards against, found in the fix above
  before it shipped. Switched to `TimeSource.Monotonic`, matching `ChainExecutor`'s split.
- ✅ **KSP: colliding `@Worker` name/alias silently overwrote one worker in the generated
  factory** — no compile error, no warning. `WorkerProcessor` now `logger.error()`s.
  `WorkerProcessorDuplicateKeyTest` calls the validation directly, since
  `WorkerProcessorTest`'s entire 21-test compile-testing harness was `@Ignore`d at the time
  (kctfork 0.6.0 never invoked the processor for in-memory sources). Those tests run since 3.5.0.
- ✅ **iOS: task/chain ids used unsanitized as filenames** at 13 `IosFileStorage` call
  sites — `safeAppend` guards only NPE, not traversal. Fixed via
  `String.encodeAsPathComponent()`, deliberately narrow (only `/`, bare `.`/`..`, and `%`
  for injectivity) so ordinary ids keep their exact pre-fix on-disk filename.
  `V331PathTraversalTest` covers both the pure encoder and the real `IosFileStorage` API.
- ✅ **`kmpworkmanager-http`: `User-Agent` hardcoded `"KmpWorkManager/2.3.4"`**, 13
  releases stale. `:kmpworker-http` now generates `LIBRARY_VERSION` from `VERSION_NAME`
  on every build.
- ✅ **`kmpworkmanager-http`: SSRF-aware redirect-following interceptor duplicated
  verbatim** between the Android and iOS `HttpClientProvider`s. Extracted to
  `HttpClient.installSecureRedirectFollowing()` in commonMain — one copy of
  security-critical logic instead of two that could silently drift apart.

**Verification:** 887 iOS + 503 Android + 29 KSP + 38×2 `kmpworker-http` tests, 0
failures across all of #71/finding-1/finding-2/finding-3/findings-4-5's PRs
(#72, #73, #74).

---

## v3.0 — long-term (P3)

**Theme:** the library's foundation can be sturdier. These are non-trivial
projects and warrant a major-version bump. None are scheduled — call this a
"directional roadmap."

### 1. iOS 26 — `BGContinuedProcessingTask` support

> **Status: ⏳ Planned — needs a Kotlin upgrade here, and an iOS 26+ device to verify.**
> The API is in the public iOS SDK, and Kotlin/Native binds it from 2.3.20 at the latest
> (checked 2026-12-25 with `klib dump-metadata`: absent in 2.1.21, present in 2.3.20, 2.4.20
> and 2.5.0). This project builds with 2.1.21.

`BGContinuedProcessingTask` (new in `BackgroundTasks` framework, iOS 26) is the premier
background API for **user-initiated, long-running jobs** — file exports, video transcoding,
bulk photo upload — that must complete even after the user backgrounds the app.

**Why it matters for KMP WorkManager:**
- Unlike `BGProcessingTask`, this task fires **immediately** when a user-initiated action
  sends the app to the background — no opportunistic scheduling delay.
- Conforms to `NSProgressReporting` — **mandatory progress reporting**, which maps
  naturally onto our existing `WorkerProgress` + `TaskProgressBus` contract.
- Optional **GPU access** (`requiredResources = .gpu`) — critical for camera-app video
  encoding pipelines that today must stay in foreground.
- iOS system displays task progress to the user and allows manual cancellation.

**Planned implementation:**
- `IosBackgroundContinuedTaskWorker` — new built-in worker wrapping `BGContinuedProcessingTask`.
- `BGContinuedProcessingTaskConfig` — config with `localizedTitle`, `localizedSubtitle`,
  `requiresGpu: Boolean`, `submissionStrategy` (fail / queue).
- `BGTaskScheduler` handler registration mirrors the existing `IosBackgroundDownloadWorker`
  pattern but uses the new request type.
- Progress relay: `task.progress` (NSProgress) ← `WorkerProgress.progress` via
  `IosLiveActivityBridge` so Dynamic Island updates flow automatically.
- Expiration handler: saves `ChainProgress` snapshot and calls `task.setTaskCompletedWithSuccess(false)`.
- **Not supported on iOS Simulator** — physical device required (same constraint as
  `IosBackgroundDownloadWorker`).

**Before implementation:**
1. ✅ iOS 26 public release.
2. ⏳ Upgrade Kotlin from 2.1.21 to 2.3.20 or later, together with KSP, Compose and the
   compile-testing dependencies. Raising it also raises the minimum Kotlin version for iOS
   consumers of the published klibs, so it needs a release-note entry.
3. ⏳ Verify that `BGTaskScheduler.shared.supportedResources` is queryable from
   Kotlin/Native without crashing on iOS < 26.

### 1. ChainExecutor → explicit state machine
- 💭 `ChainExecutor` and `ChainRun` (2,034 lines in one file at 3.5.0, about 1,400 in two since 3.5.2)
  hide the lifecycle inside imperative coroutine code; recovery from process death depends on subtle
  ordering of progress writes vs. step execution. A typed state machine
  (`enum ChainState { PENDING, EXECUTING_STEP(idx), AWAITING_RETRY(idx, until), … }`)
  with a transition log unlocks:
  - **Fuzz testing** — generate random transition sequences and assert that
    every reachable state is recoverable from disk.
  - **Observability** — a single transition log line per state change for
    `SRE_RUNBOOK.md`.
  - **Reasoning** — invariants (e.g. "progress is persisted before
    `EXECUTING_STEP(i)` advances to `EXECUTING_STEP(i+1)`") become explicit
    rather than implicit in code order.

### 2. wasmJs target
- 💭 Add `wasmJs()` target so the Compose-Web demo app can use the same
  scheduler/contracts as Android/iOS. The web scheduler would be a thin
  `setTimeout`-backed implementation that respects the same `Constraints` API
  but obviously cannot persist past page reload. Useful for documenting the
  API in a runnable playground.

### 3. ~~Gradle plugin `io.brewkits.kmpworker`~~ — superseded by #82
Originally proposed a Gradle plugin generating/validating `Info.plist` +
`AndroidManifest.xml` declarations from `@Worker` annotations. Superseded:
iOS already fails loudly via the KSP-generated `BgTaskIdProvider`, and a
Gradle plugin can't reliably validate the Android side (`@Worker` is
`SOURCE`-retention; `foregroundServiceType` is a computed `open val`, not a
literal a plugin could resolve). See
[#82](https://github.com/brewkits/kmpworkmanager/issues/82) and "Next up"
above for the shipped replacement (manifest-mismatch diagnostics inside
`KmpHeavyWorker.doWork()`).

### 4. Flutter parity — Group 3 built-in workers (long tail)
- 💭 **Image processing worker** — resize (maxWidth/maxHeight + maintain aspect
  ratio), crop(x, y, w, h), format convert (JPEG ↔ PNG ↔ WEBP), quality 0-100.
  Requires platform-specific image decoder bindings (`UIImage` on iOS,
  `BitmapFactory` on Android) — non-trivial cinterop scope.
- 💭 **Typed result classes** — `DownloadResult`, `ParallelUploadResult` as
  data classes with computed properties (`successCount`, `failedCount`,
  `totalBytes`) instead of raw `JsonObject?`. Cleaner consumer ergonomics but
  requires a parallel typed-result surface and a deserialization story for
  cross-process delivery.

---

## How to suggest a change

1. Open an issue tagged `roadmap` with a 3-line summary.
2. Link the closest in-repo prior art (file path or test name).
3. If it's a P0/P1, propose how it should be tested.

The bar for P0 is "we have evidence a production user hit this." Everything
else lives under P1 / P2 / P3 until a real signal appears.
