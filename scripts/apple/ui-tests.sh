#!/usr/bin/env bash
# SPDX-License-Identifier: MPL-2.0
#
# The Apple UI state tests (fake core), on real hardware. They are not run in
# CI (ADR-0012, "UI state tests"): CI runs the functional tests, and these
# run here before a release (ADR-0016). They include the consent and code
# screen tests (a press that starts before a button arms never answers).
#
# Usage: bash scripts/apple/ui-tests.sh [--iphone UDID] [--mac] [-- extra xcodebuild args]
#   --iphone UDID  a real, unlocked iPhone or iPad (see: xcrun devicectl list devices)
#   --mac          this Mac (the windows open on the built-in display)
# With neither, DROPUMI_TEST_APPLE_DEVICE selects the iPhone.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "${root}"

iphone="${DROPUMI_TEST_APPLE_DEVICE:-}"
mac=false
extra=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --iphone) iphone="${2:?--iphone needs a UDID}"; shift 2 ;;
    --mac) mac=true; shift ;;
    --) shift; extra=("$@"); break ;;
    *) echo "usage: $0 [--iphone UDID] [--mac] [-- xcodebuild args]" >&2; exit 2 ;;
  esac
done
if [[ -z "${iphone}" && "${mac}" != true ]]; then
  echo "error: choose a device: --iphone UDID and/or --mac" >&2
  exit 2
fi

if ! bash scripts/apple/check-core-artifacts.sh >/dev/null; then
  bash scripts/ffi/build-apple.sh --profile dev
fi
(cd apps/apple && xcodegen generate --quiet)

status=0
if [[ -n "${iphone}" ]]; then
  echo "UI state tests (fake core) on the iPhone or iPad" >&2
  xcodebuild test -project apps/apple/Dropumi.xcodeproj -scheme Dropumi-iOS \
    -destination "platform=iOS,id=${iphone}" -derivedDataPath apps/apple/build \
    -only-testing:DropumiUITests ${extra[@]+"${extra[@]}"} || status=1
fi
if [[ "${mac}" == true ]]; then
  echo "UI state tests (fake core) on this Mac" >&2
  xcodebuild test -project apps/apple/Dropumi.xcodeproj -scheme Dropumi-macOS \
    -destination "platform=macOS,arch=arm64" -derivedDataPath apps/apple/build \
    -only-testing:DropumiMacUITests ${extra[@]+"${extra[@]}"} || status=1
fi
exit "${status}"
