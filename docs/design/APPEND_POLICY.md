# Design: `ExistingPolicy.APPEND` (3.6.0)

Status: **implemented for 3.6.0**. The four questions of section 7 were answered as recommended.

Differences from the text below: a second, blocking lock in `ChainDefinitionStore` keeps `cancel(id)`, which does not
suspend, apart from an append that is writing. The WorkManager behaviour of section 2 is confirmed by
`V360AppendPolicyAndroidTest` (Robolectric, not on a device).

## 1. What it does

`APPEND` adds the steps of a new chain to the end of the chain with the same id, for queues such as an outbox:

```kotlin
scheduler.beginWith(TaskRequest("UploadWorker", inputJson = item))
    .withId("outbox", policy = ExistingPolicy.APPEND)
    .enqueue()
```

| The chain with this id | Result |
|---|---|
| does not exist, or has finished, failed or been cancelled | a new chain is started |
| is waiting or running | the steps run after all steps it has now |
| is quarantined (iOS) | `enqueueChain` throws: the new steps would never run |

A chain that fails takes the steps that still wait with it, appended ones included. This is what WorkManager does with
`ExistingWorkPolicy.APPEND_OR_REPLACE`, which is the Android mapping.

`APPEND` is **for chains only**. `enqueue()` with `APPEND` returns `REJECTED_OS_POLICY`. It is not idempotent: calling it
twice adds the steps twice.

## 2. Android

`APPEND` maps to `ExistingWorkPolicy.APPEND_OR_REPLACE` in `enqueueChain`. Two things break if that is all:

1. **Large inputs are lost.** The overflow file of a step is registered under `chainId#stepIndex#taskIndex`
   (`OverflowFileRegistry.chainStepKey`), and `register` deletes the file that was there before. Appended steps start at
   index 0 again, so appending to a chain whose first step has a large input deletes that input.
   **Fix:** put a random id of the enqueue into the key, `chainId#<enqueue>#stepIndex#taskIndex`. The key still starts
   with `chainId#`, so `cancel(chainId)` finds all files. The worker takes the path of the file from its input data
   and does not rebuild the key, and `deleteOrphans` compares the key with the `id-` tag of the request, so nothing
   else needs the random id.
2. **`stepIndex` and `totalSteps` count within one enqueue.** History and telemetry of appended steps say "step 1 of 1".
   Counting over the whole chain needs a query before each enqueue and is racy. Proposal: leave it and document it.

One difference to iOS stays: WorkManager also gives a step appended after a chain *succeeded* the output of its last
step (`mergeOutputFromPreviousStep`). iOS has deleted that output by then. Proposal: document it.

Chains and tasks share the names of WorkManager's unique work. With the id of a one-time task, the appended steps run
after it. With the id of a periodic task they would never run: `enqueueChain` throws. An exact alarm with the same id
is not work and is left alone, as with the other policies.

The behaviour of `APPEND_OR_REPLACE` described here is taken from the WorkManager documentation. Tests must confirm it
before anything is built on it.

## 3. iOS

`ChainRun` loads the definition once, and deletes definition and progress when the last step is done. Steps appended
while it runs would be lost.

### 3.1 One lock per chain

A lock keyed by storage directory and chain id, shared by all `IosFileStorage` instances of the process, held

- by `enqueueChain` with `APPEND`: read definition, add steps, write;
- by `ChainRun` when it ends a chain (completed, given up, past its window): read the definition again. If it grew and
  the chain completed, go on with the new steps; else delete.

So an append either happens before the end and is seen, or after it and starts a new chain.

`cancel` and `REPLACE` change the same files and take the lock too, but **only after** `ChainJobRegistry.cancel` has
returned. It joins the run of the chain, which may be ending the chain without being cancellable, and so waiting for
this lock. Nobody may join a run while holding it. Order of locks: chain lock, then `queueMutex`, then `enqueueMutex`.

For another process (an app extension on an App Group), the
read and write must happen inside one coordinated write of `IosFileCoordinator`. Tests cannot reach that path.

`ChainJobRegistry.cancel` is **not** called for `APPEND`.

### 3.2 The executor

- Before each step, read the definition again. Appending never changes or renumbers existing steps, so the indices in
  `ChainProgress` stay valid. If it cannot be read (device locked), stop and put the chain back.
- Set `ChainProgress.totalSteps` from the definition when it is loaded and when it grew. `getNextStepIndex` depends on
  it, and with a stale value the check for tasks that must not run twice is skipped, and the next wake-up is
  scheduled with the constraints of the first step.
- Recompute `maxRetries`: a new step may ask for more.
- `totalSteps` and `maxRetries` get a `// LIFECYCLE:` comment that says when they change.

### 3.3 Enqueue

| State | Action |
|---|---|
| no definition | as a new chain (clear the deleted marker) |
| queued or running | write the longer definition; no new queue entry |
| definition but not in the queue | write, `putBackChain`, submit the BGTask (as `KEEP` does) |
| quarantined | throw |

### 3.4 Retry budget

`ChainProgress.retryCount` is one budget for the whole chain, and a completed step does not give it back. A queue that
lives long would use it up through unrelated failures and be given up **with everything that waits**. Android counts per
step.

**Proposal:** reset `retryCount` when a step completes, for all chains, with a `// LIFECYCLE:` comment on the field. This matches Android and needs no new state. It
is a change for chains without `APPEND`: they can try more often in total than before.

### 3.5 Size

Done steps stay in the definition, and each append rewrites the file. The limit is 10 MB
(`MAX_CHAIN_SIZE_BYTES`); over it, `enqueueChain` throws. A queue that never drains reaches it. Removing done steps
would renumber the rest, so it is not part of 3.6.0.

## 4. API

- New entry `ExistingPolicy.APPEND`. Code with an exhaustive `when` over the enum needs a new branch.
- `FakeBackgroundTaskScheduler` records appended chains.
- `.api` dumps, KDoc, `docs/task-chains.md`, release notes.

## 5. Tests

Policy against state, on both platforms where it applies:

| | none | waiting | running a step | ending | failed | cancelled | quarantined |
|---|---|---|---|---|---|---|---|
| `APPEND` | new chain | longer | longer | longer or new, never lost | new | new | throws |

Invariants:

- unless the chain fails or is cancelled, no appended step is skipped, and none runs again once its completion was
  recorded;
- the order of steps is the order of the appends;
- no overflow file of a waiting step is deleted;
- many appends while the executor runs lose nothing (run repeatedly);
- after a kill at any point, the chain resumes with all steps;
- `REPLACE` and `cancel` while a chain is ending do not hang, and leave nothing of the old chain.

## 6. Order of work

1. Retry budget (3.4), on its own.
2. Android mapping and overflow key.
3. iOS lock, executor, enqueue.
4. Fake, documents.

## 7. To decide

1. Reset the retry budget per step for all chains (3.4)? Recommended: yes.
2. `APPEND` for chains only, not for `enqueue()`? Recommended: yes.
3. Quarantined chain: throw? Recommended: yes.
4. Accept the two differences on Android (step counts, output after success)? Recommended: yes.
