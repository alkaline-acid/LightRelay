#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

: "${APK_KEYSTORE:?Set APK_KEYSTORE to your signing keystore}"
: "${APK_KEY_ALIAS:?Set APK_KEY_ALIAS to your signing key alias}"

tools="${ANDROID_BUILD_TOOLS:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/build-tools/35.0.0}"
output="${1:-LightRelay.apk}"
./gradlew :app:assembleRelease
"$tools/apksigner" sign --ks "$APK_KEYSTORE" --ks-key-alias "$APK_KEY_ALIAS" --out "$output" \
    app/build/outputs/apk/release/app-release-unsigned.apk
"$tools/apksigner" verify "$output"
