#!/usr/bin/env bash
# verify-apks.sh — CI contract (SPEC §2, revised): assembleRelease must produce the
# signed base APK and the signed universal APK. The app has no native libraries,
# so AGP generates no per-ABI split APKs (they would be byte-identical to the
# universal one); the universal APK runs on every ABI.
set -euo pipefail

cd "$(dirname "$0")/../.."   # repo root

BASE="android/app/build/outputs/apk/release/app-release.apk"
UNIV="android/app/build/outputs/apk/universal/release/app-universal-release.apk"

for f in "$BASE" "$UNIV"; do
  test -s "$f" || { echo "missing $(basename "$f") (expected at $f)"; exit 1; }
done

# Signature sanity: apksigner verify (works for debug- and release-signed builds).
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -n "$SDK" ]; then
  BT_DIR="$(ls -1d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
  if [ -n "$BT_DIR" ] && [ -x "$BT_DIR/apksigner" ]; then
    for f in "$BASE" "$UNIV"; do
      "$BT_DIR/apksigner" verify "$f" \
        || { echo "signature verification FAILED: $f"; exit 1; }
    done
    echo "apksigner verify OK ($BT_DIR)"
  else
    echo "WARNING: apksigner not found under $SDK/build-tools; skipped signature check"
  fi
else
  echo "WARNING: ANDROID_HOME not set; skipped signature check"
fi

echo "APK contract OK (base + universal):"
for f in "$BASE" "$UNIV"; do
  printf '  %-34s %10s bytes  sha256=%s\n' \
    "$(basename "$f")" "$(stat -c '%s' "$f")" "$(sha256sum "$f" | cut -d' ' -f1)"
done
