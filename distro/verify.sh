#!/bin/sh
# OpenVM distro smoke checks.
#
# Runs INSIDE an aarch64 (linux/arm64) alpine:3.21 container after
# build-rootfs.sh, against the rootfs tree mounted at $ROOTFS
# (host: distro/out/rootfs). Exits non-zero on the first failed check.
#
# Note: the checks below run the rootfs binaries directly in the container
# (same Alpine release, same musl) with LD_LIBRARY_PATH pointing at the
# rootfs libs. The authoritative end-to-end proof that the built IMAGE
# boots and works is distro/test-local.mjs (local, boots the real VM).
set -euo pipefail

ROOTFS="${ROOTFS:-/openvm-rootfs}"
OPENVM_VERSION="${OPENVM_VERSION:-0.1.0}"
OPENVM_OPENCODE_VERSION="${OPENVM_OPENCODE_VERSION:-2.4.6}"
OPENVM_AGENT_BROWSER_VERSION="${OPENVM_AGENT_BROWSER_VERSION:-0.45.0}"
AGENT_BROWSER_ENDPOINT_DEFAULT="http://127.0.0.1:9223"
KW_DISTRO="openvm"
RFS_ENV="LD_LIBRARY_PATH=$ROOTFS/usr/lib HOME=/tmp TMPDIR=/tmp"

pass() { printf '[verify] PASS  %s\n' "$1"; }
fail() { printf '[verify] FAIL  %s\n' "$1" >&2; exit 1; }

[ -d "$ROOTFS" ] || fail "rootfs $ROOTFS missing"

# --- required binaries --------------------------------------------------------
for f in usr/bin/python3 usr/bin/opencode usr/bin/agent-browser sbin/init; do
	[ -x "$ROOTFS/$f" ] || fail "missing executable /$f"
done
pass "binaries present (python3, opencode, agent-browser, /sbin/init)"

mode="$(stat -c '%a' "$ROOTFS/usr/bin/opencode")"
[ "$mode" = "755" ] || fail "/usr/bin/opencode mode is $mode, expected 755"
mode="$(stat -c '%a' "$ROOTFS/usr/bin/agent-browser")"
[ "$mode" = "755" ] || fail "/usr/bin/agent-browser mode is $mode, expected 755"
pass "binary permissions are 0755"

# --- architecture / linkage (file + readelf + loader) ---------------------------
file "$ROOTFS/usr/bin/opencode" | grep -q "ARM aarch64" \
	|| fail "opencode is not an aarch64 ELF"
file "$ROOTFS/usr/bin/opencode" | grep -q "/lib/ld-musl-aarch64.so.1" \
	|| fail "opencode is not musl-linked"
file "$ROOTFS/usr/bin/agent-browser" | grep -q "ARM aarch64" \
	|| fail "agent-browser is not an aarch64 ELF"
file "$ROOTFS/usr/bin/agent-browser" | grep -q "statically linked" \
	|| fail "agent-browser is not static"
readelf -h "$ROOTFS/usr/bin/opencode" | grep -q "Machine:.*AArch64" \
	|| fail "readelf: opencode is not AArch64"
readelf -h "$ROOTFS/usr/bin/agent-browser" | grep -q "Machine:.*AArch64" \
	|| fail "readelf: agent-browser is not AArch64"
LD_TRACE_LOADED_OBJECTS=1 "$ROOTFS/usr/bin/opencode" 2>/dev/null \
	| grep -q "libc.musl-aarch64.so.1" \
	|| fail "opencode does not link against musl libc"
LD_TRACE_LOADED_OBJECTS=1 "$ROOTFS/usr/bin/opencode" 2>/dev/null \
	| grep -q "libstdc++.so.6" \
	|| fail "opencode does not link against libstdc++.so.6"
if LD_TRACE_LOADED_OBJECTS=1 "$ROOTFS/usr/bin/opencode" 2>/dev/null \
	| grep -q "not found"; then
	fail "opencode has unresolved shared libraries"
fi
pass "arch + musl linkage verified (opencode dynamic-musl, agent-browser static)"

# --- runtime version checks (SPEC e2e contract) ---------------------------------
py_out="$(env $RFS_ENV "$ROOTFS/usr/bin/python3" --version 2>&1)" \
	|| fail "python3 --version exited non-zero: $py_out"
case "$py_out" in
	Python\ 3.*) : ;;
	*) fail "python3 --version did not report Python 3: $py_out" ;;
esac
pass "python3 --version -> $py_out"

oc_out="$(env $RFS_ENV "$ROOTFS/usr/bin/opencode" --version 2>&1)" \
	|| fail "opencode --version exited non-zero: $oc_out"
case "$oc_out" in
	*"$OPENVM_OPENCODE_VERSION"*) : ;;
	*) fail "opencode --version does not mention $OPENVM_OPENCODE_VERSION: $oc_out" ;;
esac
pass "opencode --version -> $oc_out"

ab_out="$(env $RFS_ENV "$ROOTFS/usr/bin/agent-browser" --version 2>&1)" \
	|| fail "agent-browser --version exited non-zero: $ab_out"
[ -n "$ab_out" ] || fail "agent-browser --version produced no output"
pass "agent-browser --version -> $ab_out"

# --- openvm configuration --------------------------------------------------------
ep="$(env $RFS_ENV /bin/sh -c ". $ROOTFS/etc/profile.d/openvm.sh && echo \$AGENT_BROWSER_ENDPOINT")"
[ "$ep" = "$AGENT_BROWSER_ENDPOINT_DEFAULT" ] \
	|| fail "profile.d did not export the default AGENT_BROWSER_ENDPOINT (got $ep)"
grep -q "127.0.0.1:9223" "$ROOTFS/etc/profile.d/openvm.sh" \
	|| fail "openvm.sh missing the default endpoint"
pass "/etc/profile.d/openvm.sh exports AGENT_BROWSER_ENDPOINT=$ep"

# Manifest: valid JSON with the required fields (validated with the
# rootfs's own python3).
env $RFS_ENV "$ROOTFS/usr/bin/python3" - "$OPENVM_VERSION" \
	"$OPENVM_OPENCODE_VERSION" "$OPENVM_AGENT_BROWSER_VERSION" <<'PYEOF'
import json, sys
m = json.load(open("/openvm-rootfs/etc/openvm/openvm-manifest.json"))
assert m["name"] == "openvm-distro", m
assert m["version"] == sys.argv[1], m
c = m["components"]
assert c["python3"].startswith("3."), c
assert c["opencode"] == sys.argv[2], c
assert c["agent-browser"] == sys.argv[3], c
print("manifest OK:", m["name"], m["version"], c)
PYEOF
pass "openvm-manifest.json is valid and matches the pinned versions"

# --- distro identity markers (see distro/README.md) -------------------------------
kd="$(cat "$ROOTFS/usr/lib/kw-distro")"
[ "$kd" = "$KW_DISTRO" ] || fail "/usr/lib/kw-distro is '$kd', expected '$KW_DISTRO'"
case "$kd" in
	*[!a-z0-9]*) fail "kw-distro name '$kd' must match [a-z0-9]+" ;;
esac
ki="$(cat "$ROOTFS/usr/lib/kw-image")"
case "$ki" in
	openvm-*.*) : ;;
	*) fail "/usr/lib/kw-image '$ki' does not look like openvm-<version>-<hash>" ;;
esac
expected_hash="$(sha256sum "$ROOTFS/etc/openvm/openvm-manifest.json" | cut -b1-16)"
case "$ki" in
	*-"$expected_hash") : ;;
	*) fail "kw-image '$ki' hash does not match manifest sha256 prefix $expected_hash" ;;
esac
pass "markers: kw-distro=$kd kw-image=$ki"

[ -s "$ROOTFS/etc/resolv.conf" ] || fail "/etc/resolv.conf empty"
pass "/etc/resolv.conf present"

printf '[verify] ALL CHECKS PASSED for %s (%s)\n' "$ki" "$OPENVM_VERSION"
