## Summary

<!-- Briefly describe what changed and why. Link the related issue if applicable (e.g. Closes #123). -->

## Module(s) Affected

- [ ] `kmpworkmanager` (`:kmpworker` — core engine)
- [ ] `kmpworkmanager-http` (`:kmpworker-http` — Ktor 3 HTTP workers)
- [ ] `kmpworker-annotations` / `kmpworker-ksp`
- [ ] `kmpworker-testing`
- [ ] `composeApp` / `iosApp` (demo app)
- [ ] `docs` / `website`

## Verification

- [ ] `./gradlew detekt apiCheck` passes (and `.api` / `.klib.api` updated if public API was intentionally added)
- [ ] Android/JVM tests pass (`./gradlew :kmpworker-ksp:test :kmpworker:testDebugUnitTest :kmpworker-http:testDebugUnitTest :kmpworker-testing:testDebugUnitTest`)
- [ ] iOS Simulator tests pass (`./gradlew :kmpworker:iosSimulatorArm64Test :kmpworker-http:iosSimulatorArm64Test :kmpworker-testing:iosSimulatorArm64Test`)
- [ ] `CancellationException` is never swallowed, and any iOS file access uses `IosFileCoordinator.coordinate()`
