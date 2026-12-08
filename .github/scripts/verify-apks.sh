#!/usr/bin/env bash
# verify-apks.sh — CI contract (SPEC §2): assembleRelease must produce the 4 ABI splits
# plus the universal APK at android/app/build/outputs/apk/<abi>/release/app-<abi>-release.apk.
set -euo pipefail

cd "$(dirname "$0")/../.."   # repo root

for abi in arm64-v8a armeabi-v7a x86_64 x86; do
  test -s "android/app/build/outputs/apk/$abi/release/app-$abi-release.apk" || { echo "missing $abi"; exit 1; }
done
test -s android/app/build/outputs/apk/universal/release/app-universal-release.apk || { echo "missing universal"; exit 1; }
echo "APK splits OK (5)"
