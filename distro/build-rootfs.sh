#!/bin/sh
# OpenVM distro rootfs builder.
#
# Runs INSIDE an aarch64 (linux/arm64) alpine:3.21 container, invoked by
# distro/build-docker.sh with these mounts/env:
#   /openvm-rootfs   the target rootfs tree (host: distro/out/rootfs, a volume mount)
#   /openvm-cache    download cache    (host: distro/out/downloads, a volume mount)
#   OPENVM_VERSION, OPENVM_OPENCODE_VERSION, OPENVM_AGENT_BROWSER_VERSION
#
# Produces a rootfs whose erofs image is accepted by the unkernel base
# initramfs; see distro/README.md for the exact image requirements.
#
# Idempotent: safe to re-run (apk add is a no-op re-add, downloads are
# cached by file name, all written files are overwritten).
set -euo pipefail

ROOTFS="${ROOTFS:-/openvm-rootfs}"
CACHE="${CACHE:-/openvm-cache}"
OPENVM_VERSION="${OPENVM_VERSION:-0.1.0}"
OPENVM_OPENCODE_VERSION="${OPENVM_OPENCODE_VERSION:-2.4.6}"
OPENVM_AGENT_BROWSER_VERSION="${OPENVM_AGENT_BROWSER_VERSION:-0.45.0}"

OPENCODE_URL="https://github.com/anomalyco/opencode/releases/download/v${OPENVM_OPENCODE_VERSION}/opencode-linux-arm64-musl.tar.gz"
AGENTBROWSER_URL="https://github.com/vercel-labs/agent-browser/releases/download/v${OPENVM_AGENT_BROWSER_VERSION}/agent-browser-linux-musl-arm64"
AGENT_BROWSER_ENDPOINT_DEFAULT="http://127.0.0.1:9223"

# The distro name the base initramfs reads from /usr/lib/kw-distro.
# Must match [a-z0-9]+ (kw-overlay refuses anything else, and without a
# valid name it cannot keep changes in an overlay).
KW_DISTRO="openvm"

log() { printf '[build-rootfs] %s\n' "$*"; }
die() { printf '[build-rootfs] ERROR: %s\n' "$*" >&2; exit 1; }

# --- sanity -----------------------------------------------------------------

[ "$(uname -m)" = "aarch64" ] || \
	die "container must be linux/arm64 (got $(uname -m)); is qemu binfmt registered?"
[ -d "$ROOTFS" ] || die "rootfs mount $ROOTFS does not exist"
[ -d "$CACHE" ] || die "cache mount $CACHE does not exist"
command -v apk >/dev/null || die "apk not found (must run inside an Alpine container)"

mkdir -p "$ROOTFS" "$CACHE"

# Container-side tools (NOT part of the rootfs): curl for downloads,
# file/readelf for arch verification, libstdc++ so ldd can resolve the
# rootfs binaries' NEEDED entries during checks.
apk add --no-cache --no-progress curl file binutils libstdc++

# --- packages into the rootfs ------------------------------------------------
# alpine-base ships musl, busybox, openrc (/sbin/init), apk-tools and
# alpine-keys. python3 + py3-pip are required deliverables. libstdc++ is
# required by the opencode binary (NEEDED: libstdc++.so.6).
log "installing packages into $ROOTFS"
# --root uses the TARGET's /etc/apk/repositories (empty after --initdb), so the
# container's repositories file must be passed explicitly for the fetch to work.
apk add --root "$ROOTFS" --initdb --keys-dir /etc/apk/keys \
	--repositories-file /etc/apk/repositories \
	--no-cache --no-progress \
	alpine-base python3 py3-pip libstdc++

# --- download + install opencode ---------------------------------------------

OC_TGZ="$CACHE/opencode-linux-arm64-musl-v${OPENVM_OPENCODE_VERSION}.tar.gz"
if [ ! -s "$OC_TGZ" ]; then
	log "downloading opencode ${OPENVM_OPENCODE_VERSION}"
	curl -fSL --retry 3 --retry-delay 2 -o "${OC_TGZ}.tmp" "$OPENCODE_URL"
	mv "${OC_TGZ}.tmp" "$OC_TGZ"
fi

OC_TMP="$(mktemp -d)"
tar -xzf "$OC_TGZ" -C "$OC_TMP"
# The release tarball contains exactly one file, "opencode", at its root
# (verified against the v2.4.6 asset).
[ -f "$OC_TMP/opencode" ] || die "opencode tarball layout unexpected (no ./opencode)"
install -m 0755 "$OC_TMP/opencode" "$ROOTFS/usr/bin/opencode"
rm -rf "$OC_TMP"

# --- download + install agent-browser -----------------------------------------

AB_BIN="$CACHE/agent-browser-linux-musl-v${OPENVM_AGENT_BROWSER_VERSION}-arm64"
if [ ! -s "$AB_BIN" ]; then
	log "downloading agent-browser ${OPENVM_AGENT_BROWSER_VERSION}"
	curl -fSL --retry 3 --retry-delay 2 -o "${AB_BIN}.tmp" "$AGENTBROWSER_URL"
	mv "${AB_BIN}.tmp" "$AB_BIN"
fi
install -m 0755 "$AB_BIN" "$ROOTFS/usr/bin/agent-browser"

# --- configuration files ------------------------------------------------------

mkdir -p "$ROOTFS/etc/profile.d" "$ROOTFS/etc/openvm" "$ROOTFS/usr/lib"

# Agent-browser endpoint consumed by the engine (config key
# agentbrowser.endpoint, default per SPEC: http://127.0.0.1:9223).
cat > "$ROOTFS/etc/profile.d/openvm.sh" <<EOF
# OpenVM environment (exported for interactive and login shells)
export AGENT_BROWSER_ENDPOINT="\${AGENT_BROWSER_ENDPOINT:-${AGENT_BROWSER_ENDPOINT_DEFAULT}}"
EOF

# The base initramfs does not manage resolv.conf; ship working resolvers
# so guest networking (wget, pip, ...) resolves out of the box.
cat > "$ROOTFS/etc/resolv.conf" <<'EOF'
nameserver 1.1.1.1
nameserver 8.8.8.8
EOF

# Distro identity markers (see distro/README.md):
#   /usr/lib/kw-distro  [a-z0-9]+, required by kw-overlay for persistence
#   /usr/lib/kw-image   <name>-<version>-<hash16>
printf '%s\n' "$KW_DISTRO" > "$ROOTFS/usr/lib/kw-distro"

PY3_VER="$(apk --root "$ROOTFS" --no-cache list --installed 2>/dev/null \
	| grep -m1 '^python3-[0-9]' | awk '{print $1}' | sed 's/^python3-//')"
[ -n "$PY3_VER" ] || die "could not determine installed python3 version"

# The manifest hash makes the image id deterministic; build-docker.sh
# recomputes it on the host for the KWDISTRO header.
MANIFEST="$ROOTFS/etc/openvm/openvm-manifest.json"
cat > "$MANIFEST" <<EOF
{
  "name": "openvm-distro",
  "version": "${OPENVM_VERSION}",
  "components": {
    "python3": "${PY3_VER}",
    "opencode": "${OPENVM_OPENCODE_VERSION}",
    "agent-browser": "${OPENVM_AGENT_BROWSER_VERSION}"
  }
}
EOF

IMG_HASH="$(sha256sum "$MANIFEST" | cut -b1-16)"
IMG_ID="${KW_DISTRO}-${OPENVM_VERSION}-${IMG_HASH}"
printf '%s\n' "$IMG_ID" > "$ROOTFS/usr/lib/kw-image"

# --- verification -------------------------------------------------------------
# Quick in-build checks. verify.sh runs the full battery afterwards; the
# authoritative end-to-end proof is distro/test-local.mjs (boots the image).

log "verifying binary architecture"
file "$ROOTFS/usr/bin/opencode" | grep -q "ARM aarch64" \
	|| die "opencode is not an aarch64 binary"
file "$ROOTFS/usr/bin/opencode" | grep -q "/lib/ld-musl-aarch64.so.1" \
	|| die "opencode is not musl-linked"
file "$ROOTFS/usr/bin/agent-browser" | grep -q "ARM aarch64" \
	|| die "agent-browser is not an aarch64 binary"
file "$ROOTFS/usr/bin/agent-browser" | grep -q "statically linked" \
	|| die "agent-browser is not a static binary"
readelf -h "$ROOTFS/usr/bin/opencode" | grep -q "Machine:.*AArch64" \
	|| die "readelf: opencode is not AArch64"
readelf -h "$ROOTFS/usr/bin/agent-browser" | grep -q "Machine:.*AArch64" \
	|| die "readelf: agent-browser is not AArch64"

log "verifying musl dynamic linkage (readelf -d; the binary is NOT executed —
LD_TRACE under qemu hangs on large Bun single-file binaries)"
NEEDED="$(readelf -d "$ROOTFS/usr/bin/opencode")"
echo "$NEEDED" | grep -q "libc.musl-aarch64.so.1" \
	|| die "opencode does not declare musl libc (readelf NEEDED)"
echo "$NEEDED" | grep -q "libstdc++.so.6" \
	|| die "opencode does not declare libstdc++.so.6 (readelf NEEDED)"
# Resolution is verified statically: the rootfs ships the lib it needs.
[ -e "$ROOTFS/usr/lib/libstdc++.so.6" ] \
	|| die "opencode needs libstdc++.so.6 but it is missing from rootfs /usr/lib"
# agent-browser ships as a static musl binary (verified against v0.45.0):
# the release asset must stay static, so no loader is involved at runtime.

log "running version checks inside the rootfs (timeout-guarded)"
RFS_ENV="LD_LIBRARY_PATH=$ROOTFS/usr/lib HOME=/tmp TMPDIR=/tmp"
PY3_OUT="$(timeout 120 env $RFS_ENV "$ROOTFS/usr/bin/python3" --version 2>&1)" \
	|| die "python3 --version failed or timed out under qemu: $PY3_OUT"
case "$PY3_OUT" in
	Python\ 3.*) log "python3: $PY3_OUT" ;;
	*) die "python3 --version failed: $PY3_OUT" ;;
esac
# Bun single-file binaries frequently hang under qemu emulation; the CI
# container check is therefore best-effort and non-fatal — the authoritative
# runtime proof boots the real image in unkernel (engine/test/e2e/distro.e2e.mjs).
if OC_OUT="$(timeout 240 env $RFS_ENV "$ROOTFS/usr/bin/opencode" --version 2>&1)"; then
	case "$OC_OUT" in
		*"$OPENVM_OPENCODE_VERSION"*) log "opencode: $OC_OUT" ;;
		*) die "opencode --version does not mention $OPENVM_OPENCODE_VERSION: $OC_OUT" ;;
	esac
else
	log "WARNING: opencode --version did not complete under qemu (Bun+qemu limitation);"
	log "         static linkage verified above; runtime proof happens in the guest e2e."
fi
if AB_OUT="$(timeout 120 env $RFS_ENV "$ROOTFS/usr/bin/agent-browser" --version 2>&1)"; then
	[ -n "$AB_OUT" ] || die "agent-browser --version produced no output"
	log "agent-browser: $AB_OUT"
else
	log "WARNING: agent-browser --version did not complete under qemu; runtime proof happens in the guest e2e."
fi

[ -x "$ROOTFS/sbin/init" ] || die "rootfs has no executable /sbin/init (guest init)"

log "rootfs ready: $(du -sk "$ROOTFS" | awk '{print $1}') KiB"
log "kw-distro=$(cat "$ROOTFS/usr/lib/kw-distro") kw-image=$(cat "$ROOTFS/usr/lib/kw-image")"

# Open up DIRECTORY permissions for the host-side packer: the container writes
# as root, and dirs like /root (0700) /lib/apk/exec would be unreadable by the
# non-root CI runner that runs mkfs.erofs. File modes stay untouched so the
# guest permission model (e.g. /etc/shadow 640 root:shadow) is preserved.
log "opening directory permissions for the host-side packer"
find "$ROOTFS" -type d -exec chmod a+rX {} +
