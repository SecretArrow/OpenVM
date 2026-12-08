# OpenVM distro (`openvm-distro.erofs`)

CI-built aarch64 Alpine 3.21 rootfs containing **python3**, **opencode 2.4.6**
and **agent-browser 0.45.0**, packed as an erofs image bootable by the
unkernel VM (`unkernel` 0.3.0-261207-8a09fc1, Linux 7.3.8 compiled to
WebAssembly). This document records the EXACT image-format requirements
reverse-engineered from the unkernel SDK (read-only local sources) and how
the build satisfies them.

## 1. What `createKernel({ distro })` expects — research findings

Everything below was verified against the local unkernel package at
`node_modules/unkernel/dist/` (`_chunks/core.mjs`, `node.d.mts`,
`_chunks/index.d.mts`), against the shipped reference image
`cache/.../alpine.erofs`, and against a **live local boot** of that image
(`uname` → `Linux unkernel 7.3.8+ aarch64`). There is no magic number check
beyond the two below, and **no `distros.json` is needed** for a direct-path
distro (see 1.5).

### 1.1 Filesystem probe (hard requirement)

`DistroDisk.open()` reads the first 64 KiB and `probeDistro()` rejects any
image that is neither erofs nor ext4 (`"… is neither an erofs nor an ext4
image"`). For erofs it reads (little-endian):

| what | offset in image | expected |
| --- | --- | --- |
| magic | 1024, u32 | `0xE0F5E1E2` |
| uuid | 1072..1088 | 16 B (recorded into the disk identity) |
| volume label | 1088..1104 | **must be `kwroot`** |

The label is a **hard functional requirement**: the base initramfs mounts the
distro with `bylabel kwroot` and drops to the base shell with *"no distro
image (no disk labelled kwroot)"* if it is missing. The host additionally
warns *"… is labelled X, not kwroot: the base initramfs will not find it"*.
The build therefore runs `mkfs.erofs -L kwroot`.

### 1.2 KWDISTRO header (optional, recommended)

`readDistroHeader()` (chunk `core.mjs`, `HEADER_MAGIC = "KWDISTRO"`) parses a
128-byte header **overlaid at offset 0** of the image — the unused zero area
before the erofs superblock at 1024 (`mkfs.erofs` leaves bytes 0..1023 zero;
the reference `alpine.erofs` carries exactly this header, and bytes 128..1023
remain zero). The header is **not required to boot**: if absent, malformed or
stale, `DistroDisk.open()` simply records no hint. It exists for the host: it
names the distro and gives the HTTP prefetch hints (`HttpBase`), and it must
be written **after** `mkfs.erofs`, with `size` equal to the final file size
(a mismatch makes the host ignore it silently).

Byte layout (all integers little-endian; verified byte-for-byte against
`alpine.erofs`):

| offset | size | field | value in openvm-distro |
| --- | --- | --- | --- |
| 0 | 8 | magic | ASCII `KWDISTRO` |
| 8 | 4 | version, u32 | `1` |
| 12 | 4 | header length, u32 | `128` (≤127 → ignored; `≥136` enables the background field) |
| 16 | 8 | image size, u64 | final image size in bytes (must match exactly) |
| 24 | 8 | prefetch, u64 | `0` (no hint; alpine.erofs uses full size because it is 4 MB) |
| 32 | 32 | distro name | `openvm` (NUL-padded) — mirrors `/usr/lib/kw-distro` |
| 64 | 64 | image id | `openvm-<version>-<hash16>` — mirrors `/usr/lib/kw-image` |
| 128 | 8 | background, u64 | only present when header length ≥ 136; we use hlen 128, so none |

`build-docker.sh` writes this header with an embedded python3 step and
self-verifies it afterwards (magic, version, size, erofs magic at 1024, label
`kwroot`).

### 1.3 Marker files inside the rootfs (hard requirement for persistence)

The base initramfs (embedded in `unkernel.wasm`) reads two files from the
distro tree:

- `/usr/lib/kw-distro` — the distro name; **must match `[a-z0-9]+`**
  (`case $name in '' | *[!a-z0-9]*)` → *"the image has no valid
  /usr/lib/kw-distro … so its changes cannot be kept"* → no overlay
  persistence). We write `openvm`. Note the CI-artifact/file name stays
  `openvm-distro.erofs` per SPEC pin — the name inside the file is what must
  be `[a-z0-9]+`.
- `/usr/lib/kw-image` — the image id, recorded in `/run/kw-base` (`image=…`)
  and used for snapshot identity. Format `<name>-<version>-<hash>`; we write
  `openvm-<version>-<first 16 hex of sha256(openvm-manifest.json)>`, which
  makes the id deterministic and identical to the KWDISTRO header field.

`/usr/lib/kw-base` is the initramfs-side base id (`base-<hash>`) — part of
unkernel, not of our rootfs.

### 1.4 Guest mount contract (observed in the live boot)

The image attaches read-only as the **first disk `/dev/wda`**, the initramfs
mounts it `ro,relatime` as erofs, then overlays it:
`overlay on / (lowerdir=/kw/layer:/kw/distro, upperdir=/kw/tmp/upper …)` —
upper is a tmpfs unless a data disk exists (`/run/kw-base` says
`upper=tmpfs`, `why=no data disk`). The guest then runs the distro's
`/sbin/init` (alpine-base's openrc). Consequences for the rootfs: it needs
`/sbin/init` (checked), and the guest never writes the image.

### 1.5 `distros.json` (NOT needed for this image)

`DistroIndex`/`distros.json` is the index shipped **next to** distro images in
unkernel *release bundles* and consumed by `fetchDistro(name, { releaseUrl })`
(name, file, size, sha256, image per entry). Passing a local path directly —
`createKernel({ distro: '<path>' })`, as the engine's `distro.e2e.mjs` does
via `OPENVM_DISTRO_PATH` — performs no `distros.json` lookup and no
sha256 check (the host probes the bytes themselves). So our build does **not**
produce a `distros.json`; if the image is ever published for
`fetchDistro`, an entry with `name: "openvm"`, `file: "openvm-distro.erofs"`,
`size`, `sha256`, `image` (same id as 1.2/1.3) must be added at that point.

### 1.6 Compression

The guest kernel's erofs driver **does support compression** — the wasm
kernel image contains the erofs lz4/lzma/zstd decompressor code (`invalid lz4
cfgs`, `erofs.lzma_streams`, `erofs.zstd_streams`, `unsupported zstd
format`). The reference `alpine.erofs` is **uncompressed**
(`feature_compat = 3` = dir_index + ignore_unknown, no incompat compression
features). **Decision: default to NO compression** for safety and fastest
boot; the guest driver side is proven only for the uncompressed case by the
reference image. Opt in later with
`OPENVM_EROFS_COMPRESSION=lz4|lz4hc|zstd|deflate` (passed to
`mkfs.erofs -z`), which must then be proven with `distro/test-local.mjs`
before shipping.

## 2. Pipeline

```
distro/build-docker.sh   host orchestration (docker + mkfs.erofs + header)
  ├─ docker run --platform linux/arm64 alpine:3.21  sh build-rootfs.sh   (rootfs → distro/out/rootfs)
  ├─ docker run --platform linux/arm64 alpine:3.21  sh verify.sh         (in-container smoke checks)
  ├─ mkfs.erofs -L kwroot -U <uuid> -T <epoch> [-z algo] out/openvm-distro.erofs out/rootfs
  └─ python3 → writes + verifies the 128-byte KWDISTRO header at offset 0
.github/scripts/build-distro.sh   CI wrapper (installs erofs-utils if missing, runs the above)
distro/test-local.mjs             local proof harness: boots the image in the real VM (never in CI)
```

Outputs (CI contract): rootfs at `distro/out/rootfs`, image at
`distro/out/openvm-distro.erofs`, downloads cache at `distro/out/downloads`
(the big tarball/binary downloads, so re-runs and cached CI runs skip them).
`build-docker.sh` prints size + sha256 of the image; the workflow uploads the
`openvm-distro` artifact.

Env knobs: `OPENVM_VERSION` (0.1.0), `OPENVM_ALPINE_TAG` (3.21),
`OPENVM_EROFS_COMPRESSION` (none), `OPENVM_SKIP_ROOTFS=1` (reuse an existing
`out/rootfs`), `SOURCE_DATE_EPOCH` (fixed `mkfs.erofs -T`; default 0). The
image uuid is derived deterministically from the manifest sha256 (stable
identity across rebuilds of the same content).

`build-rootfs.sh` (inside the arm64 container) installs `alpine-base python3
py3-pip libstdc++` via `apk add --root`, then fetches
`opencode-linux-arm64-musl.tar.gz` v2.4.6 (single `opencode` file at tarball
root) → `/usr/bin/opencode` and `agent-browser-linux-musl-arm64` v0.45.0 →
`/usr/bin/agent-browser` (0755), writes `/etc/profile.d/openvm.sh`
(`AGENT_BROWSER_ENDPOINT`, default `http://127.0.0.1:9223`),
`/etc/openvm/openvm-manifest.json`, `/etc/resolv.conf` (the base initramfs
manages no DNS) and the two identity markers, and verifies
arch/linkage (`file`/`readelf`/loader trace) plus `python3 --version`,
`opencode --version`, `agent-browser --version`.

Compatibility facts baked into the checks (measured against the real release
assets): `opencode` is a **dynamically musl-linked** aarch64 ELF
(interpreter `/lib/ld-musl-aarch64.so.1`, `NEEDED: libstdc++.so.6,
libc.musl-aarch64.so.1`) — hence `libstdc++` in the package list;
`agent-browser` is a **statically linked** aarch64 ELF.

## 3. Size estimate (honest, measured)

| component | measured/estimated |
| --- | --- |
| opencode 2.4.6 binary | 262,216,808 B (250.0 MiB) — measured from the v2.4.6 arm64-musl asset; the tar.gz is 130.5 MB compressed |
| agent-browser 0.45.0 binary | 19,941,768 B (19.0 MiB) — measured |
| alpine 3.21 base + python3 + py3-pip + libstdc++ | ≈ 70–90 MB installed (python3 ≈ 50 MB incl. deps, base + busybox + openrc ≈ 15 MB, libstdc++ ≈ 4 MB) |
| **rootfs total** | **≈ 340–360 MB** |
| **erofs image, no compression** | **≈ 340–370 MB** (erofs overhead < 1% on uncompressed data) |
| erofs image with `-z lz4` (opt-in) | ≈ 150–220 MB expected (the opencode text segment compresses well) |

Implication: uncompressed, this is what ships inside the Android APK asset
path (`android/app/src/main/assets/webapp/distro/openvm-distro.erofs`) —
compressing (or shipping the image as a release download instead of an APK
asset) is worth revisiting once the lz4 path is proven via
`test-local.mjs`.

## 4. Local proof before CI

```sh
distro/build-docker.sh          # needs docker + qemu binfmt + erofs-utils + python3
node distro/test-local.mjs      # needs Node >= 24; boots the image in the real unkernel VM
```

`test-local.mjs` asserts the SPEC distro-e2e contract (`python3 --version` →
`Python 3`, `opencode --version` → `2.4.6`, `agent-browser --version` exit 0)
plus the format findings of section 1 (markers, manifest, profile.d, erofs
mount, `/run/kw-base` acceptance), using `OPENVM_DISTRO_PATH` /
`UNKERNEL_PATH` / `OPENVM_RAM_MIB` env overrides.

CI note: `ci.yml` runs the distro job only on `distro/**` changes, caches
`distro/out` keyed by `hashFiles('distro/**')` + pinned versions, and needs
`docker/setup-qemu-action` for `linux/arm64` containers — `build-docker.sh`
fails with that hint if binfmt is not registered.
