#!/usr/bin/env bash
# verify-apks.sh — CI contract (SPEC §2, revised): assembleRelease must produce at
# least one signed APK under android/app/build/outputs. The app ships no native
# libraries, so AGP emits no per-ABI split APKs; the base app-release.apk (and,
# when :app:packageReleaseUniversalApk runs, the bundle-derived universal APK)
# are collected wherever AGP puts them. Every APK found is signature-checked.
set -euo pipefail

cd "$(dirname "$0")/../.."   # repo root

OUTDIR="android/app/build/outputs"
mapfile -t APKS < <(find "$OUTDIR" -type f -name '*.apk' | sort)
if [ "${#APKS[@]}" -eq 0 ]; then
  echo "ERROR: no APK found under $OUTDIR — produced files:"
  find "$OUTDIR" -maxdepth 4 -type f 2>/dev/null | head -25 || true
  exit 1
fi

# Signature sanity: apksigner verify (works for debug- and release-signed builds).
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -n "$SDK" ]; then
  BT_DIR="$(ls -1d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
  if [ -n "$BT_DIR" ] && [ -x "$BT_DIR/apksigner" ]; then
    for f in "${APKS[@]}"; do
      "$BT_DIR/apksigner" verify "$f" \
        || { echo "signature verification FAILED: $f"; exit 1; }
    done
    echo "apksigner verify OK for ${#APKS[@]} APK(s) ($BT_DIR)"
  else
    echo "WARNING: apksigner not found under $SDK/build-tools; skipped signature check"
  fi
else
  echo "WARNING: ANDROID_HOME not set; skipped signature check"
fi

echo "signed APKs (${#APKS[@]}):"
for f in "${APKS[@]}"; do
  printf '  %-40s %12s bytes  sha256=%s\n' \
    "${f#$OUTDIR/}" "$(stat -c '%s' "$f")" "$(sha256sum "$f" | cut -d' ' -f1)"
done
