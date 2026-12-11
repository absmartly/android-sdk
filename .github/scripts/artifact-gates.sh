#!/usr/bin/env bash
# The checks an artifact must pass, run by the PR workflow (android-ci.yml) and by the release
# workflow (publish.yml), which runs them before it imports any credential. Each gate is its own
# log group; the first one that fails stops the script and fails the step. With VERSION_NAME set,
# as the release workflow sets it from the tag, every Gradle gate builds that version.
set -euo pipefail

cd "$(dirname "$0")/../.."

version=()
if [ -n "${VERSION_NAME:-}" ]; then
  version=("-PVERSION_NAME=$VERSION_NAME")
fi

gate() {
  echo "::group::$1"
  shift
  "$@"
  echo "::endgroup::"
}

gate "Check the vendored cross-SDK scenarios" python3 -I .github/scripts/check_cross_sdk_scenarios.py
gate "Run unit tests" ./gradlew ${version[@]+"${version[@]}"} :android-sdk:test --no-daemon --stacktrace
gate "Run Android lint" ./gradlew ${version[@]+"${version[@]}"} :android-sdk:lint --no-daemon --stacktrace
gate "Assemble release and check its consumer R8 rules" \
  ./gradlew ${version[@]+"${version[@]}"} :android-sdk:assembleRelease :android-sdk:checkConsumerProguardRules --no-daemon --stacktrace
# No emulator runs the instrumented test; this checks that its APK still packages.
gate "Assemble instrumented test APK" ./gradlew ${version[@]+"${version[@]}"} :android-sdk:assembleDebugAndroidTest --no-daemon --stacktrace
