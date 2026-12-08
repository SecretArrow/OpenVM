#!/usr/bin/env bash
# OpenVM distro image builder (host side).
#
# 1. Probes that docker + qemu aarch64 binfmt are available, then runs
#    distro/build-rootfs.sh and distro/verify.sh inside an aarch64
#    alpine:3.21 container over the rootfs volume (distro/out/rootfs).
# 2. On the host, packs the rootfs with mkfs.erofs (package erofs-utils)
#    into distro/out/openvm-distro.erofs — labelled "kwroot", NO
#    compression by default (see README; OPENVM_EROFS_COMPRESSION opts in).
# 3. Writes the 128-byte "KWDISTRO" header over the image's first 128
#    bytes (unused zero area before the erofs superblock at 1024) and
#    prints the image's size and sha256.
#
# Env:
#   OPENVM_VERSION               distro version        (default 0.1.0)
#   OPENVM_ALPINE_TAG            container tag         (default 3.21)
#   OPENVM_EROFS_COMPRESSION     none|lz4|lz4hc|zstd|deflate (default none)
#   OPENVM_SKIP_ROOTFS           1 = reuse existing distro/out/rootfs
#   SOURCE_DATE_EPOCH            fixed mkfs.erofs build time (default 0)
set -euo pipefail

BASE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DISTRO="$BASE/distro"
OUT="$DISTRO/out"
ROOTFS="$OUT/rootfs"
CACHE="$OUT/downloads"
IMAGE="$OUT/openvm-distro.erofs"

OPENVM_VERSION="${OPENVM_VERSION:-0.1.0}"
ALPINE_TAG="${OPENVM_ALPINE_TAG:-3.21}"
COMPRESSION="${OPENVM_EROFS_COMPRESSION:-none}"
SKIP_ROOTFS="${OPENVM_SKIP_ROOTFS:-0}"

log() { printf '[build-docker] %s\n' "$*"; }
die() { printf '[build-docker] ERROR: %s\n' "$*" >&2; exit 1; }

mkdir -p "$OUT" "$ROOTFS" "$CACHE"

command -v docker >/dev/null || \
	die "docker not found; CI must provide docker with qemu binfmt (docker/setup-qemu-action)"
command -v mkfs.erofs >/dev/null || \
	die "mkfs.erofs not found; install erofs-utils (apt-get install erofs-utils)"
command -v python3 >/dev/null || \
	die "python3 not found on the host (needed to write the KWDISTRO header)"

# --- probe aarch64 emulation ----------------------------------------------------
log "probing linux/arm64 containers (qemu binfmt must be registered)"
if ! timeout 120 docker run --rm --platform linux/arm64 "alpine:$ALPINE_TAG" true 2>/dev/null; then
	die "cannot run linux/arm64 containers; register binfmt (CI: docker/setup-qemu-action@v3)"
fi

# --- rootfs phase (in-container) --------------------------------------------------
if [ "$SKIP_ROOTFS" = "1" ] && [ -f "$ROOTFS/etc/openvm/openvm-manifest.json" ]; then
	log "OPENVM_SKIP_ROOTFS=1 and $ROOTFS looks built: skipping the rootfs phase"
else
	rm -rf "$ROOTFS"
	mkdir -p "$ROOTFS"
	log "building rootfs in alpine:$ALPINE_TAG (linux/arm64)"
	docker run --rm --platform linux/arm64 \
		-v "$ROOTFS:/openvm-rootfs" \
		-v "$CACHE:/openvm-cache" \
		-v "$DISTRO:/openvm/scripts:ro" \
		-e ROOTFS=/openvm-rootfs \
		-e CACHE=/openvm-cache \
		-e OPENVM_VERSION="$OPENVM_VERSION" \
		"alpine:$ALPINE_TAG" sh /openvm/scripts/build-rootfs.sh
fi

log "verifying rootfs in alpine:$ALPINE_TAG (linux/arm64)"
docker run --rm --platform linux/arm64 \
	-v "$ROOTFS:/openvm-rootfs" \
	-v "$DISTRO:/openvm/scripts:ro" \
	-e ROOTFS=/openvm-rootfs \
	-e OPENVM_VERSION="$OPENVM_VERSION" \
	"alpine:$ALPINE_TAG" sh -c \
	"apk add --no-cache --no-progress file binutils >/dev/null && sh /openvm/scripts/verify.sh"

# --- erofs packing (host) ----------------------------------------------------------
MANIFEST="$ROOTFS/etc/openvm/openvm-manifest.json"
KW_DISTRO="$(tr -d '\n' < "$ROOTFS/usr/lib/kw-distro")"
KW_IMAGE="$(tr -d '\n' < "$ROOTFS/usr/lib/kw-image")"
[ -n "$KW_DISTRO" ] && [ -n "$KW_IMAGE" ] || die "rootfs identity markers missing"

HASH="$(sha256sum "$MANIFEST" | awk '{print $1}')"
UUID="${HASH:0:8}-${HASH:8:4}-${HASH:12:4}-${HASH:16:4}-${HASH:20:12}"

MKFS_ARGS=(-L kwroot -U "$UUID" -T "${SOURCE_DATE_EPOCH:-0}" --quiet)
case "$COMPRESSION" in
	none) log "compression: none (default; guest driver supports lz4/zstd, see README)" ;;
	lz4|lz4hc|zstd|deflate) MKFS_ARGS+=(-z "$COMPRESSION"); log "compression: $COMPRESSION" ;;
	*) die "OPENVM_EROFS_COMPRESSION must be one of: none lz4 lz4hc zstd deflate (got $COMPRESSION)" ;;
esac

# Safety net for OPENVM_SKIP_ROOTFS=1 rebuilds (the container-side chmod in
# build-rootfs.sh is authoritative for fresh builds): tolerate unreadable
# dirs here instead of dying on find's traversal errors.
find "$ROOTFS" -type d -exec chmod a+rX {} + 2>/dev/null || true

log "packing erofs image (mkfs.erofs $(mkfs.erofs --version 2>/dev/null || echo unknown))"
rm -f "$IMAGE"
# Run the packer as root when possible: the rootfs was written by a root
# container and individual entries (not dirs — those are already opened up)
# can still be unreadable by the CI runner user.
if [ "$(id -u)" = "0" ] || ! command -v sudo >/dev/null 2>&1; then
	mkfs.erofs "${MKFS_ARGS[@]}" "$IMAGE" "$ROOTFS"
else
	sudo mkfs.erofs "${MKFS_ARGS[@]}" "$IMAGE" "$ROOTFS"
	sudo chown "$(id -u):$(id -g)" "$IMAGE"
fi

# --- KWDISTRO header (128 bytes over the zero area before the superblock) -----------
# Layout (reverse-engineered from unkernel 0.3.0 readDistroHeader, see README):
#   0..8   "KWDISTRO"   8..12 version=1 (u32le)   12..16 hlen=128 (u32le)
#   16..24 size (u64le, must equal the file size) 24..32 prefetch (u64le)
#   32..64 distro name  64..128 image id
python3 - "$IMAGE" "$KW_DISTRO" "$KW_IMAGE" <<'PYEOF'
import struct, sys, os
path, distro, image = sys.argv[1], sys.argv[2], sys.argv[3]
size = os.path.getsize(path)
hdr = bytearray(128)
hdr[0:8] = b"KWDISTRO"
struct.pack_into("<I", hdr, 8, 1)       # version
struct.pack_into("<I", hdr, 12, 128)    # header length (no background field)
struct.pack_into("<Q", hdr, 16, size)   # image size (host re-reads and compares)
struct.pack_into("<Q", hdr, 24, 0)      # prefetch hint: none (340+ MB image)
hdr[32:64] = distro.encode()[:32].ljust(32, b"\0")
hdr[64:128] = image.encode()[:64].ljust(64, b"\0")
with open(path, "r+b") as f:
    head = f.read(4096)
    if head[:8] == b"KWDISTRO":
        old = struct.unpack_from("<Q", head, 16)[0]
        print(f"replacing stale KWDISTRO header (size {old})")
    else:
        # The KWDISTRO header lives in the zero area before the erofs
        # superblock (standard layout: magic at 1024, label at 1088).
        if any(head[:128]):
            print("ERROR: bytes 0..128 are not free — refusing to overwrite:",
                  head[:128].hex())
            sys.exit(1)
        magic_off = head.find(bytes.fromhex("e2e1f5e0"))
        if magic_off < 128:
            print(f"ERROR: erofs magic at offset {magic_off} (<128); "
                  f"no room for the KWDISTRO header. First 64 bytes: "
                  f"{head[:64].hex()}")
            sys.exit(1)
        if magic_off != 1024:
            print(f"NOTE: erofs magic at {magic_off} (not the usual 1024)")
    f.seek(0)
    f.write(hdr)
# self-check: read back and re-verify like unkernel's readDistroHeader
with open(path, "rb") as f:
    b = f.read(4096)  # must cover the 128-byte header AND the erofs superblock
assert b[:8] == b"KWDISTRO" and struct.unpack_from("<I", b, 8)[0] == 1
assert struct.unpack_from("<I", b, 12)[0] >= 128
assert struct.unpack_from("<Q", b, 16)[0] == size
magic_off = b.find(bytes.fromhex("e2e1f5e0"))
assert magic_off >= 128, f"erofs magic not found past the header (found at {magic_off})"
print(f"erofs magic at offset {magic_off}")
lbl_off = b.find(b"kwroot", magic_off, magic_off + 256)
assert lbl_off > 0, f"volume label 'kwroot' not found near the superblock"
print(f"volume label at offset {lbl_off} (superblock +{lbl_off - magic_off})")
print(f"KWDISTRO header written: size={size} distro={distro} image={image}")
PYEOF

# --- summary -------------------------------------------------------------------------
SIZE="$(stat -c '%s' "$IMAGE")"
SHA="$(sha256sum "$IMAGE" | awk '{print $1}')"
log "image: $IMAGE"
log "size:  $SIZE bytes ($(awk "BEGIN{printf \"%.1f\", $SIZE/1048576}") MiB)"
log "sha256: $SHA"
