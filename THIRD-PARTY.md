# Third-Party Software and Licenses

OpenVM bundles third-party components. This file lists every bundled component, the
license it carries, where it comes from, and which artifact in the app contains it. All
license information below was verified against the upstream sources on **2026-12-08**
(repository license detection plus the upstream license files themselves). Verbatim
license texts are shipped in [`docs/licenses/`](docs/licenses).

OpenVM's own code is licensed MIT (see [`LICENSE`](LICENSE)); the statements below apply
to the bundled components, not to OpenVM's own code.

## Bundled components

| Component | Version | License | Source URL | Bundled artifact |
| --- | --- | --- | --- | --- |
| unkernel (JavaScript SDK, CLI, web entry) | 0.3.0-261207-8a09fc1 | MIT AND GPL-2.0-only (npm `license` field; SDK = MIT, kernel = GPL-2.0) | https://github.com/pithings/unkernel | `engine/dist/openvm-engine.node.mjs` / `openvm-engine.web.mjs` (bundled by esbuild); Android assets `unkernel/web.mjs` |
| Linux kernel compiled to WebAssembly | 7.3.8 (as built by unkernel) | GPL-2.0 | https://github.com/pithings/unkernel (see its `LICENSE`) | Android asset `unkernel/unkernel.wasm`; the same wasm inside the engine bundles |
| opencode | 2.4.6 | MIT | https://github.com/anomalyco/opencode | Inside the distro rootfs `openvm-distro.erofs` |
| agent-browser | 0.45.0 | Apache-2.0 | https://github.com/vercel-labs/agent-browser | Inside the distro rootfs `openvm-distro.erofs` |
| python3 (Alpine package) | follows the Alpine image used at build time (3.14.10-r1 on Alpine edge as of the 2026-12-08 check) | PSF-2.0 | https://pkgs.alpinelinux.org/package/edge/main/x86_64/python3 | Inside the distro rootfs `openvm-distro.erofs` |
| Alpine Linux userland (busybox, musl libc, apk, OpenRC, base packages) | per package, resolved at build time | per-package licenses, many GPL-2.0 (for example busybox) | https://alpinelinux.org/about/ (project site; per-package licenses are declared in the Alpine package index, see the python3 link above as an example) | Inside the distro rootfs `openvm-distro.erofs` |
| @xterm/xterm | 5.5 | MIT | https://github.com/xtermjs/xterm.js | Shared web UI (`webui/`, loaded by the Android WebView and the desktop renderer) |
| Electron | 33 | MIT | https://github.com/electron/electron | Desktop app runtime |
| Kotlin (toolchain and stdlib) | 2.0.21 | Apache-2.0 | https://github.com/JetBrains/kotlin | Android APK build tooling |
| Android Gradle Plugin | 8.7.3 | Apache-2.0 | POM: https://dl.google.com/android/maven2/com/android/tools/build/gradle/8.7.3/gradle-8.7.3.pom ("The Apache Software License, Version 2.0") | Android APK build tooling |
| Gradle | 8.11.1 | Apache-2.0 | https://www.apache.org/licenses/LICENSE-2.0 (Gradle is distributed under Apache-2.0; text shipped below) | Android APK build tooling (installed by CI via gradle-actions) |
| AndroidX Compose BOM | 2024.12.01 | Apache-2.0 | POM: https://dl.google.com/android/maven2/androidx/compose/compose-bom/2024.12.01/compose-bom-2024.12.01.pom ("The Apache Software License, Version 2.0") | Inside the APK |
| androidx.activity:activity-compose | 1.9.3 | Apache-2.0 | POM: https://dl.google.com/android/maven2/androidx/activity/activity-compose/1.9.3/activity-compose-1.9.3.pom ("The Apache Software License, Version 2.0") | Inside the APK |
| android/skills documentation collection | `main` as fetched on 2026-12-08 | Apache-2.0 | https://github.com/android/skills | Verbatim copies in `docs/android-skills/` (documentation only, not app code) |

Notes on the unkernel license split (verified from https://github.com/pithings/unkernel
and the npm package metadata): the repository carries two license files — `LICENSE`
(GPL-2.0) and `LICENSE-MIT` (MIT). The kernel, its patches, the emulator and the JIT are
GPL-2.0 (or later where stated upstream); the JavaScript SDK and web entry are MIT. The
npm package therefore declares `"license": "MIT AND GPL-2.0-only"`, because the
distributed package bundles the GPL kernel together with the MIT SDK.

## GPL compliance (Linux kernel and Alpine userland)

The app **redistributes compiled GPL-2.0 software**: `unkernel.wasm` contains the Linux
7.3.8 kernel compiled to WebAssembly, and the distro rootfs `openvm-distro.erofs`
contains GPL packages from Alpine (busybox and others). Redistributing these binaries in
the signed APKs and desktop bundles triggers the GPLv2 obligation to make the
corresponding source available. OpenVM's compliance approach:

1. **Unmodified upstream binaries.** OpenVM does not modify, patch, or rebuild the Linux
   kernel or unkernel's wasm output; it consumes the pinned npm package
   `unkernel@0.3.0-261207-8a09fc1` as published upstream. The complete corresponding
   source is therefore the upstream repository at the pinned version:
   **https://github.com/pithings/unkernel** (tag/commit for `0.3.0-261207-8a09fc1`),
   which contains the kernel sources, build scripts, and the GPL-2.0 `LICENSE`.
2. **Persistent link in the app.** The in-app About screen carries a third-party notice
   naming the bundled components with the upstream repository link and the pinned version
   above, so every recipient of the APK can reach the source at no charge.
3. **License and notice files shipped with the repository.** The GPL-2.0 text is shipped
   verbatim in `docs/licenses/unkernel-LICENSE-GPL-2.0.txt`, the upstream MIT SDK license
   in `docs/licenses/unkernel-LICENSE-MIT.txt`, and unkernel's own third-party notice in
   `docs/licenses/unkernel-THIRD-PARTY.txt` (copied unmodified from the npm package).
4. **Distro rootfs rebuild recipe.** The `distro/` directory in this repository contains
   the complete build pipeline (Dockerfile for arm64 + qemu, package list, `mkfs.erofs`
   step) that reproduces `openvm-distro.erofs` from the official Alpine repositories, so
   the exact userland — including its GPL packages — can be rebuilt from source. Package
   sources come from the Alpine package repositories at the versions selected at build
   time.
5. **Scope of the GPL.** No kernel or Alpine GPL code is copied into OpenVM's own source
   tree. OpenVM's own code (engine, Android app, desktop app, web UI) is MIT and only
   *aggregates* the GPL components as separate artifacts; the GPL applies to those
   artifacts, and this section documents how their source is offered.

The remaining bundled components have obligations that are satisfied by the attribution
table above: MIT components (opencode, @xterm/xterm, Electron) require keeping their
copyright and license notices — shipped in `docs/licenses/`; Apache-2.0 components
(agent-browser, Kotlin, AGP, Gradle, AndroidX, android/skills) require notice retention —
no separate `NOTICE` file exists upstream for agent-browser (checked 2026-12-08), and the
Apache-2.0 text is shipped below; python3 carries the PSF-2.0 license shipped below.

## Shipped license texts (`docs/licenses/`)

Every file below was fetched verbatim from the upstream source on 2026-12-08; nothing was
reconstructed from memory.

| File | Fetched verbatim from | Covers |
| --- | --- | --- |
| `unkernel-LICENSE-GPL-2.0.txt` | https://raw.githubusercontent.com/pithings/unkernel/main/LICENSE | Linux kernel wasm inside unkernel |
| `unkernel-LICENSE-MIT.txt` | https://raw.githubusercontent.com/pithings/unkernel/main/LICENSE-MIT | unkernel JavaScript SDK / web entry |
| `unkernel-THIRD-PARTY.txt` | npm package `unkernel@0.3.0-261207-8a09fc1` (`THIRD-PARTY.md`) | unkernel's own third-party notice |
| `opencode-LICENSE.txt` | https://raw.githubusercontent.com/anomalyco/opencode/dev/LICENSE | opencode |
| `agent-browser-LICENSE.txt` | https://raw.githubusercontent.com/vercel-labs/agent-browser/main/LICENSE | agent-browser |
| `python-cpython-LICENSE.txt` | https://raw.githubusercontent.com/python/cpython/main/LICENSE | python3 (PSF) |
| `xterm-LICENSE.txt` | https://raw.githubusercontent.com/xtermjs/xterm.js/master/LICENSE | @xterm/xterm |
| `electron-LICENSE.txt` | https://raw.githubusercontent.com/electron/electron/main/LICENSE | Electron |
| `apache-2.0.txt` | https://www.apache.org/licenses/LICENSE-2.0.txt | agent-browser, Kotlin, AGP, Gradle, AndroidX, android/skills |

The Alpine Linux project does not publish a single distribution-level license; its
packages carry per-package licenses declared in the package index (verified example:
python3 → PSF-2.0 at https://pkgs.alpinelinux.org/package/edge/main/x86_64/python3).
GPL package sources (for example busybox) are available from the Alpine package
repositories, per the rebuild recipe in `distro/`.
