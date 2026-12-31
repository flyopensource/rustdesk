#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?}" "${ANDROID_NDK_HOME:?}" "${VCPKG_ROOT:?}"
: "${RUD_CFG_URL:?}" "${RUD_CFG_SECRETBOX_KEY_B64:?}" "${RUD_CFG_VERIFY_PUBLIC_KEY_B64:?}" "${RUD_DEVICE_ENROLLMENT_KEY_B64:?}"
case "$RUD_CFG_URL" in
    *replace-me*|*.invalid*|*你的地址*) echo "Placeholder provisioning URL" >&2; exit 1 ;;
    https://?*|http://?*) ;;
    *) echo 'Invalid provisioning URL' >&2; exit 1 ;;
esac
[[ -f flutter/android/key.properties ]] || { echo 'Missing Android signing configuration' >&2; exit 1; }
output=${OUTPUT_DIR:-android-host/build/releases/$(date +%Y%m%d-%H%M%S)}
[[ ! -e "$output" ]] || { echo 'Output directory already exists' >&2; exit 1; }
android-host/build-native.sh
unset RUD_CFG_SECRETBOX_KEY_B64 RUD_CFG_VERIFY_PUBLIC_KEY_B64 RUD_DEVICE_ENROLLMENT_KEY_B64 RUD_CFG_KEY_ID
# Gradle doesn't need the configuration compiled into the Rust library.
(
    unset RUD_CFG_URL
    if [[ -f flutter/android/gradlew && -f flutter/android/gradle/wrapper/gradle-wrapper.jar ]]; then
        gradle=(bash flutter/android/gradlew)
    else
        gradle=(gradle)
    fi
    "${gradle[@]}" -p android-host --no-daemon --console=plain :app:assembleRelease
)
python3 android-host/verify-apk.py "$output"
(cd "$output" && sha256sum -c SHA256SUMS)
echo "Artifacts: $output"
