# Contributing to KMP WorkManager

Contributions — bug reports, test cases, documentation improvements, and feature proposals — are welcome.

## 1. Reporting Issues & Security Vulnerabilities

- **Bugs & Feature Requests**: Open an issue on the [GitHub tracker](https://github.com/brewkits/kmpworkmanager/issues) with platform details (Android API level / iOS version, physical device vs simulator) and a minimal reproducer.
- **Security Vulnerabilities**: Do **not** open a public issue. Follow the private disclosure instructions in [SECURITY.md](SECURITY.md).

## 2. Development Requirements

- **JDK 17+**
- **Android Studio Ladybug+ / IntelliJ IDEA**
- **Xcode 16.4+** (macOS, for iOS Simulator test suites)

```bash
git clone https://github.com/brewkits/kmpworkmanager.git
cd kmpworkmanager
```

## 3. Pull Request Verification Checklist

1. **Branch**: Branch from `main` (e.g., `fix/ios-chain-budget` or `docs/clarify-fgs-types`).
2. **Commits**: Follow [Conventional Commits](https://www.conventionalcommits.org/) (`feat:`, `fix:`, `docs:`, `test:`, `chore:`).
3. **Run static analysis, ABI checks & unit/simulator tests** before opening a PR (do not use `allTests` on Apple Silicon):

```bash
./gradlew detekt apiCheck :kmpworker-ksp:test \
  :kmpworker:testDebugUnitTest :kmpworker-http:testDebugUnitTest :kmpworker-testing:testDebugUnitTest \
  :kmpworker:iosSimulatorArm64Test :kmpworker-http:iosSimulatorArm64Test :kmpworker-testing:iosSimulatorArm64Test
```

## 4. Public Binary & Klib ABI Stability

`kmpworker`, `kmpworker-http`, `kmpworker-annotations`, and `kmpworker-testing` enforce strict ABI stability with [Kotlin Binary Compatibility Validator](https://github.com/Kotlin/binary-compatibility-validator) (both JVM `.api` and Kotlin/Native `.klib.api` dumps):

1. If an approved change adds public API, run `./gradlew apiDump` (which updates `.api` and `.klib.api` snapshots) and commit the updated files.
2. Never remove or break existing public signatures in a patch/minor change; discuss deprecations or `4.0` changes in an issue first.

## 5. Engineering & Testing Standards

- **Invariant & Regression Tests**: Name release regression suites `VXYZBugFixesTest.kt` without modifying older regression files. Isolate every iOS test class with its own `baseDirectory`.
- **Coroutine & Concurrency Discipline**: Always rethrow `CancellationException`. On iOS, route all file coordination exclusively through `IosFileCoordinator.coordinate()`.
- **KDoc**: Document public APIs with platform behavior differences (especially Android deterministic `WorkManager` vs iOS opportunistic `BGTaskScheduler`).
- **Code of Conduct**: All participation is governed by [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).
