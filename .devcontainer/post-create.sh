#!/usr/bin/env bash
set -euo pipefail

sdkmanager="${ANDROID_HOME}/cmdline-tools/latest/bin/sdkmanager"

test -x "${sdkmanager}"
test -d "${ANDROID_HOME}/platforms/android-36"
test -d "${ANDROID_HOME}/build-tools/35.0.0"
test -x "${ANDROID_HOME}/platform-tools/adb"

printf 'sdk.dir=%s\n' "${ANDROID_HOME}" > local.properties

java -version
"${sdkmanager}" --version
