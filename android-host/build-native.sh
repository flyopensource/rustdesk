#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME}" "${VCPKG_ROOT:?Set VCPKG_ROOT}"
export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
export CARGO_PROFILE_RELEASE_OPT_LEVEL=z
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,--icf=safe -C force-unwind-tables=no"
export CFLAGS_aarch64_linux_android="-Oz -ffunction-sections -fdata-sections"
export CXXFLAGS_aarch64_linux_android="$CFLAGS_aarch64_linux_android"
cargo ndk --platform 21 --target aarch64-linux-android build --lib --release --locked --features android-host,hwcodec
jni=android-host/app/build/native/arm64-v8a
toolchain="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
mkdir -p "$jni"
cp "${CARGO_TARGET_DIR:-target}/aarch64-linux-android/release/liblibrustdesk.so" "$jni/librustdesk.so"
cp "$toolchain/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" "$jni/"
"$toolchain/bin/llvm-strip" "$jni/"*.so
