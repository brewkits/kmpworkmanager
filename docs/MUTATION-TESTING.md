# Mutation Testing

**Not set up in this project.** There is no mutation testing tool in the build, and no mutation score has been measured.
An earlier version of this page showed example results that were not measurements. What is measured is in
[COVERAGE.md](COVERAGE.md).

## What it is

Line coverage shows which code the tests run, not whether they would notice a bug in it. Mutation testing changes the
code in small ways, for example `>` to `>=`, and runs the tests again. A change that no test notices points to a missing
assertion.

## Tools

[Pitest](https://pitest.org/) works on JVM bytecode, so it could cover the Android and JVM code here. We know of no such
tool for Kotlin/Native, which means that the iOS code could only be checked by hand.

## By hand

This works for every source set and is useful when you review a critical class:

1. Pick a condition, for example the range `16..31` for `172.16.0.0/12` in `SecurityValidator`.
2. Change it, for example to `16..32`.
3. Run the tests:
   ```bash
   ./gradlew :kmpworker:testDebugUnitTest
   ./gradlew :kmpworker:iosSimulatorArm64Test
   ```
4. If nothing fails, add a test for that boundary, and undo the change.

Good candidates are `SecurityValidator`, `ChainExecutor`, `AppendOnlyQueue` with `QueueFile`, and `NativeTaskScheduler`.
