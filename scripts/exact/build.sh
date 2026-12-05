#!/usr/bin/env bash
# SPDX-License-Identifier: MPL-2.0
#
# Builds the Exact app (apps/exact, ADR-0017) for one platform.
# 1. Prepares the pinned Exact checkout (setup.sh).
# 2. Builds the Rust core with the repository's own scripts (scripts/ffi/*),
#    and stages it with its generated bindings into apps/exact (gitignored):
#    Apple: a dynamic DropumiFFI.framework per platform in one xcframework
#    (Exact's iOS privacy check rejects a static link); Android: the .so files
#    for patch 0001's extraJniLibs.
# 3. Runs Exact's build for the platform, with EXACT_FEEDBACK=0.
#
# Usage: bash scripts/exact/build.sh mac|ios|android [extra Exact arguments]
#   ios builds for a connected device (--device); pass --run to start it.
# Environment: DEVELOPMENT_TEAM (Apple signing), ANDROID_NDK_HOME (Android).
set -euo pipefail

platform="${1:-}"; shift || true
case "${platform}" in mac | ios | android) ;; *) echo "usage: $0 mac|ios|android [args]" >&2; exit 2 ;; esac
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
app="${root}/apps/exact"
EXACT="$(bash "${root}/scripts/exact/setup.sh")"
export EXACT EXACT_FEEDBACK=0
cd "${root}"

work="$(mktemp -d)"
trap 'rm -rf "${work}"' EXIT

# One dynamic framework: framework_for <dylib> <ios|macos> <out dir>.
framework_for() {
  local dylib="$1" kind="$2" out="$3" fw
  fw="${out}/DropumiFFI.framework"
  local header="${root}/apps/apple/DropumiKit/Artifacts/DropumiFFI.xcframework/ios-arm64/Headers/DropumiFFI/DropumiFFI.h"
  if [[ "${kind}" == ios ]]; then
    mkdir -p "${fw}/Headers" "${fw}/Modules"
    cp "${dylib}" "${fw}/DropumiFFI"
    install_name_tool -id @rpath/DropumiFFI.framework/DropumiFFI "${fw}/DropumiFFI"
    cp "${header}" "${fw}/Headers/"
    printf 'framework module DropumiFFI {\n    umbrella header "DropumiFFI.h"\n    export *\n}\n' > "${fw}/Modules/module.modulemap"
    plist "${fw}/Info.plist" iPhoneOS MinimumOSVersion 17.0
  else
    local v="${fw}/Versions/A"
    mkdir -p "${v}/Headers" "${v}/Modules" "${v}/Resources"
    cp "${dylib}" "${v}/DropumiFFI"
    install_name_tool -id @rpath/DropumiFFI.framework/Versions/A/DropumiFFI "${v}/DropumiFFI"
    cp "${header}" "${v}/Headers/"
    printf 'framework module DropumiFFI {\n    umbrella header "DropumiFFI.h"\n    export *\n}\n' > "${v}/Modules/module.modulemap"
    plist "${v}/Resources/Info.plist" MacOSX LSMinimumSystemVersion 14.0
    ln -s A "${fw}/Versions/Current"
    for l in DropumiFFI Headers Modules Resources; do ln -s "Versions/Current/${l}" "${fw}/${l}"; done
  fi
}
plist() {
  cat > "$1" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleExecutable</key><string>DropumiFFI</string>
  <key>CFBundleIdentifier</key><string>io.github.dropumi.ffi</string>
  <key>CFBundleName</key><string>DropumiFFI</string>
  <key>CFBundlePackageType</key><string>FMWK</string>
  <key>CFBundleShortVersionString</key><string>0.1.0</string>
  <key>CFBundleVersion</key><string>1</string>
  <key>CFBundleSupportedPlatforms</key><array><string>$2</string></array>
  <key>$3</key><string>$4</string>
</dict></plist>
PLIST
}

case "${platform}" in
  mac | ios)
    bash scripts/ffi/build-apple.sh --profile release --slices all >&2
    cargo build --locked --release -p dropumi-ffi --lib --target aarch64-apple-darwin >&2
    framework_for "${root}/target/aarch64-apple-ios/release/libdropumi_ffi.dylib" ios "${work}/ios"
    framework_for "${root}/target/aarch64-apple-darwin/release/libdropumi_ffi.dylib" macos "${work}/macos"
    rm -rf "${app}/modules/apple/DropumiFFI.xcframework"
    xcodebuild -create-xcframework -framework "${work}/macos/DropumiFFI.framework" \
      -framework "${work}/ios/DropumiFFI.framework" -output "${app}/modules/apple/DropumiFFI.xcframework" >&2
    cp apps/apple/DropumiKit/Sources/DropumiBindings/DropumiBindings.swift "${app}/modules/apple/"
    ;;
  android)
    bash scripts/ffi/build-android.sh --abis arm64-v8a,x86_64 --profile release >&2
    libs="${app}/build/jniLibs"
    rm -rf "${libs}"
    jna_aar="$(find "${HOME}/.gradle/caches/modules-2/files-2.1/net.java.dev.jna/jna/5.19.1" -name 'jna-5.19.1.aar' | head -n 1)"
    [[ -n "${jna_aar}" ]] || { echo "error: jna-5.19.1.aar is not in the Gradle cache; build apps/android once" >&2; exit 1; }
    for abi in arm64-v8a x86_64; do
      mkdir -p "${libs}/${abi}"
      cp "apps/android/core-bindings/build/rust/jniLibs/${abi}/libdropumi_ffi.so" "${libs}/${abi}/"
      unzip -q -j -o "${jna_aar}" "jni/${abi}/libjnidispatch.so" -d "${libs}/${abi}/"
    done
    mkdir -p "${app}/modules/android/io/github/dropumi/ffi"
    cp apps/android/core-bindings/src/main/kotlin/io/github/dropumi/ffi/dropumi_ffi.kt "${app}/modules/android/io/github/dropumi/ffi/"
    export ORG_GRADLE_PROJECT_extraJniLibs="${libs}" ORG_GRADLE_PROJECT_extraProguard="${app}/android/proguard-dropumi.pro"
    ;;
esac

verb="${platform}"
[[ "${platform}" == ios ]] && set -- --device "$@"
bun "${root}/scripts/exact/run.mjs" "${app}" "${verb}" "$@"
