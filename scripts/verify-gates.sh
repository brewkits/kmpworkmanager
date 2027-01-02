#!/usr/bin/env bash
set -euo pipefail

# Unified 7-Gate verification script for kmpworkmanager.
# Usage:
#   ./scripts/verify-gates.sh                 # source gates + detekt + apiCheck + JVM/Android unit tests
#   ./scripts/verify-gates.sh --with-ios      # also run iOS Simulator unit tests (macOS Apple Silicon)
#   ./scripts/verify-gates.sh --with-docs     # also run Dokka V2 + VitePress docs portal build
#   ./scripts/verify-gates.sh --all           # everything above

WITH_IOS=false
WITH_DOCS=false

for arg in "$@"; do
  case "$arg" in
    --with-ios)  WITH_IOS=true ;;
    --with-docs) WITH_DOCS=true ;;
    --all)       WITH_IOS=true; WITH_DOCS=true ;;
    -h|--help)
      sed -n '3,8p' "$0"
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 2
      ;;
  esac
done

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "==> [1/3] Source-level 7-gate self-test & scan"
python3 scripts/gates.py --self-test
python3 scripts/gates.py

echo "==> [2/3] Static analysis, binary compatibility & JVM/Android unit tests"
./gradlew \
  detekt \
  apiCheck \
  :kmpworker-ksp:test \
  :kmpworker:testDebugUnitTest \
  :kmpworker-http:testDebugUnitTest \
  :kmpworker-testing:testDebugUnitTest

if [ "$WITH_IOS" = true ]; then
  echo "==> [3a] iOS Simulator unit tests (Apple Silicon)"
  ./gradlew \
    :kmpworker:iosSimulatorArm64Test \
    :kmpworker-http:iosSimulatorArm64Test \
    :kmpworker-testing:iosSimulatorArm64Test
fi

if [ "$WITH_DOCS" = true ]; then
  echo "==> [3b] Dokka V2 API reference + VitePress docs portal"
  ./gradlew dokkaGenerate
  (cd website && npm run docs:build)
fi

echo "==> All requested gates PASSED."
