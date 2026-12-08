#!/usr/bin/env bash
# OpenVM CI wrapper for the distro build (called by .github/workflows/ci.yml).
#
# Non-interactive and cache-friendly:
#   - installs erofs-utils on the runner only if mkfs.erofs is missing;
#   - keeps every artifact under distro/out/ (rootfs in distro/out/rootfs,
#     image in distro/out/openvm-distro.erofs) so the workflow can cache
#     the directory (key: hashFiles('distro/**') + pinned versions) and
#     upload distro/out/openvm-distro.erofs as the "openvm-distro" artifact;
#   - uploads nothing itself (the CI workflow handles artifacts).
#
# Pass-through env (see distro/build-docker.sh):
#   OPENVM_VERSION, OPENVM_ALPINE_TAG, OPENVM_EROFS_COMPRESSION,
#   OPENVM_SKIP_ROOTFS, SOURCE_DATE_EPOCH
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive

BASE="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

sudo() { if [ "$(id -u)" = "0" ]; then "$@"; else command sudo "$@"; fi; }

log() { printf '[build-distro] %s\n' "$*"; }
die() { printf '[build-distro] ERROR: %s\n' "$*" >&2; exit 1; }

command -v python3 >/dev/null || die "python3 missing on the runner"
command -v docker >/dev/null || die "docker missing on the runner"

if ! command -v mkfs.erofs >/dev/null; then
  log "installing erofs-utils"
  if command -v apt-get >/dev/null; then
    sudo apt-get update -qq
    sudo apt-get install -y --no-install-recommends erofs-utils
  elif command -v dnf >/dev/null; then
    sudo dnf install -y erofs-utils
  elif command -v apk >/dev/null; then
    sudo apk add --no-cache erofs-utils
  else
    die "no supported package manager found to install erofs-utils"
  fi
fi

log "running distro/build-docker.sh"
exec "$BASE/distro/build-docker.sh"
