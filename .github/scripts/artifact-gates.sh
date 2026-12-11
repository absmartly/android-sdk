#!/usr/bin/env bash
# The checks an artifact must pass, run by the PR workflow (android-ci.yml) and by the release
# workflow (publish.yml), which runs them before it imports any credential. Each gate is its own
# log group; the first one that fails stops the script and fails the step.
set -euo pipefail

cd "$(dirname "$0")/../.."

gate() {
  echo "::group::$1"
  shift
  "$@"
  echo "::endgroup::"
}

gate "Check the vendored cross-SDK scenarios" python3 -I .github/scripts/check_cross_sdk_scenarios.py
gate "Run unit tests" ./gradlew :android-sdk:test --no-daemon --stacktrace
gate "Run Android lint" ./gradlew :android-sdk:lint --no-daemon --stacktrace
gate "Assemble release and check its consumer R8 rules" \
  ./gradlew :android-sdk:assembleRelease :android-sdk:checkConsumerProguardRules --no-daemon --stacktrace
# No emulator runs the instrumented test; this checks that its APK still packages.
gate "Assemble instrumented test APK" ./gradlew :android-sdk:assembleDebugAndroidTest --no-daemon --stacktrace
