# Performance

Earlier versions of this page had tables with latencies, battery use, success rates and case studies. They were recorded
at v2.3.1 or could not be reproduced with anything in this repository, so they are gone. This page lists what the code
guarantees and the benchmarks that you can run.

## Benchmarks

| Benchmark | What it measures | Fails above |
|---|---|---|
| [`NativeTaskSchedulerBenchmarkTest`](https://github.com/brewkits/kmpworkmanager/blob/main/kmpworker/src/androidUnitTest/kotlin/dev/brewkits/kmpworkmanager/background/data/NativeTaskSchedulerBenchmarkTest.kt) | 100 × `enqueue()` on Android, with Robolectric | 10 s |
| [`QueuePerformanceBenchmark`](https://github.com/brewkits/kmpworkmanager/blob/main/kmpworker/src/iosTest/kotlin/dev/brewkits/kmpworkmanager/QueuePerformanceBenchmark.kt) | 100 × enqueue in the iOS chain queue | 500 ms |
| | 100 × dequeue | 2 s |
| | 300 × enqueue and 300 × dequeue, mixed | 5 s |

```bash
./gradlew :kmpworker:testDebugUnitTest --tests "*.NativeTaskSchedulerBenchmarkTest"
./gradlew :kmpworker:iosSimulatorArm64Test --tests "*.QueuePerformanceBenchmark"
```

They print the measured time. The limits are loose on purpose: they catch a large regression, and they say nothing about
a real device. To know how your app behaves, measure your own workers on the oldest device you support. A
`TelemetryHook` gives you the duration of every task, see the [API reference](api-reference.md#telemetryhook).

## How it scales

- **iOS chain queue:** adding a chain appends one record to a file, and taking one reads one record. Neither reads or
  rewrites the other records. Memory holds the position of each record, not its content. The queue takes at most 1000
  chains.
- **iOS task files:** each task and each chain has its own file. Listing goes through the directory one file at a time.
- **iOS chain progress:** writes are collected for 100 ms, so that many short steps do not cause a write each.
- **Android:** WorkManager stores the tasks in its own SQLite database.
- **HTTP workers:** file transfers are streamed, so memory use does not grow with the size of the file.

## Limits

| | Android | iOS |
|---|---|---|
| Time for a task | About 10 minutes, longer with `isHeavyTask` | 25 s, in a chain 120 s. iOS can stop it earlier |
| Time for a run of chains | – | About 4 minutes, up to 3 chains |
| Chains waiting | – | 1000 |
| Input | Above 8 KB (2 KB in a chain) it goes to a file. For a periodic task, more than 8 KB is refused | 10 MB for the definition of a whole chain |
| Output passed to the next step | 6 KB | No limit of its own |
| Request body and upload of the HTTP workers | 10 MB | 10 MB |
| Download of the HTTP workers | 50 MB | 50 MB. Larger: [background URL session](IOS_BACKGROUND_URL_SESSION.md) |

## Tips

- Put tasks that do not depend on each other into one step: `beginWith(listOf(a, b, c))`. They run at the same time.
- Split long work into short steps. On iOS, a chain continues after the last finished step.
- Keep `inputJson` small: pass an ID or a path, not the data.
- Schedule periodic tasks as rarely as your feature allows, and let constraints such as `requiresCharging` or
  `requiresUnmeteredNetwork` move heavy work to a good moment.
