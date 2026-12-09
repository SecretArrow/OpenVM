# OpenVM — Development Spec (AUTHORITATIVE)

Every agent MUST read this file first and follow every pin. If two agents disagree,
this file wins. Do not change pins without main-agent approval.

## 0. Product

OpenVM bundles a real Linux VM (unkernel — Linux 7.3.8 compiled to WebAssembly, guest
aarch64) plus **opencode v2.4.6**, **agent-browser v0.45.0** and **python3** into one
app for **Android (APK)** and **Desktop**. Features are implemented for BOTH platforms;
platform differences are allowed only where the host engine differs (see mapping table).

Architecture decision (B, user-approved): the VM runs **inside the app process**,
fully on-device. Networking is real (no external proxy server):
- Desktop (Node.js ≥ 24): `unkernel/node` + `directBackend()`.
- Android (WebView): `unkernel/web` + an **in-app Wisp proxy** written in Kotlin that
  listens on 127.0.0.1 and relays WebSocket streams to real TCP sockets.
  (nodejs-mobile was rejected: it embeds Node 18.20.4 but `unkernel` requires node ≥ 24.)

Verified API facts (from unkernel 0.3.0-261207-8a09fc1, smoke-tested):
```js
import { createKernel, fetchDistro, directBackend, wispBackend } from 'unkernel/node'; // or 'unkernel/web'
const vm = await createKernel({ distro: '<path-or-source>', net: directBackend() /* node */, cpus: 1 });
// option is `net` (NOT `network`). Values: NetDevice | NetBackend | NetSpec.
const r = await vm.exec('uname', ['-a']); // → { stdout, stderr, exitCode, signal }
// boot ~0.3–1.0 s. Missing binary throws Error('kwtty: exec X: No such file or directory')
// fetchDistro(name, { releaseUrl, cacheDir }) downloads+SHA-verifies from GitHub releases.
```
Pinned unkernel version: `0.3.0-261207-8a09fc1` (npm: `unkernel`). Web distro assets for
Android come from the same npm package (`dist/web.mjs`, `dist/unkernel.wasm`).

## 1. Repository layout (pin)

```
engine/    shared host-agnostic engine (ESM .mjs, Node 24, zero runtime deps except `unkernel`)
engine/src/core.mjs        config+bridge+status logic (host-agnostic)
engine/src/node.mjs        desktop entry (imports unkernel/node, directBackend)
engine/src/web.mjs         browser/WebView entry (imports unkernel/web, wispBackend)
engine/test/unit/*.test.mjs     node:test unit tests
engine/test/e2e/*.e2e.mjs       real VM e2e (boot + exec + net)
android/   Kotlin Android app (single Gradle project, root at android/)
desktop/   Electron app (uses engine/node + webui)
webui/     SHARED web UI (vanilla JS + xterm.js): index.html, terminal.js, status.js, settings.js
distro/    custom rootfs build pipeline (docker arm64 + qemu → openvm-distro.erofs)
.github/   workflows + scripts
docs/      ARCHITECTURE.md, THIRD-PARTY.md, android-skills/, etc.
```

## 2. Hard pins

- Package/namespace: Gradle `dev.openvm.app`; name `OpenVM`; root project `:app` only.
- Android: minSdk 26, compileSdk 35, targetSdk 35, JDK 17, Gradle 8.11.1, AGP 8.7.3,
  Kotlin 2.0.21, Compose BOM 2024.12.01, material3, activity-compose 1.9.3.
- Node toolchain: Node 24 (CI), esbuild 0.24.x, eslint 9 flat config, `node:test` runner.
- Electron 33, xterm 5.5 (desktop only).
- Versions: `versionName` 0.1.0, `versionCode` from CI (run number) — release workflow injects
  via `-Popenvm.versionCode=` `-Popenvm.versionName=`; gradle defaults versionCode=1.
- APK packaging: `splits { abi { reset(); isEnable = true; include('arm64-v8a','armeabi-v7a','x86_64','x86'); isUniversalApk = true } }` — with no native libraries AGP emits the universal split only (per-ABI splits would be identical), so the signed artifacts are the base APK plus the bundle-derived universal APK (when :app:packageReleaseUniversalApk runs).
  Output path (CI contract): `android/app/build/outputs/apk/<abi>/release/app-<abi>-release.apk`.
- Signing (CI contract): gradle reads env `KEYSTORE_FILE` (base64-decoded to a temp file by CI),
  `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`; if env missing → debug signing. Release
  workflow sets these from GitHub secrets of the same names.
- Gradle tasks CI calls: `:app:lintDebug`, `:app:testDebugUnitTest`, `:app:assembleRelease`.
  No gradle wrapper committed; CI uses `gradle-actions` with gradle-version 8.11.1.
- Distro image name: `openvm-distro.erofs` (CI artifact name `openvm-distro`; asset in
  `android/app/src/main/assets/webapp/distro/openvm-distro.erofs`).
- Engine bundles (esbuild, CI contract): `engine/dist/openvm-engine.node.mjs` and
  `engine/dist/openvm-engine.web.mjs` (format esm, bundle unkernel inside; wasm NOT inlined).
- Android assets dir (CI contract, populated by `.github/scripts/prepare-android-assets.mjs`):
  `android/app/src/main/assets/webapp/` containing: `index.html`, `terminal.js`, `status.js`,
  `settings.js` (copied from `webui/`), `engine/openvm-engine.web.mjs`, `unkernel/web.mjs` +
  `unkernel.wasm` (from npm package), `distro/openvm-distro.erofs`. Committed repo does NOT
  contain any of these big files (all built in CI).
- Bridge protocol (shared JSON, both platforms; exact same encoder in engine/src/core.mjs):
  UI→engine: `{"t":"input","data":"<text>"}` | `{"t":"resize","cols":80,"rows":24}` |
  `{"t":"exec","file":"…","args":[…]}` | `{"t":"stop"}` | `{"t":"ping"}`
  engine→UI: `{"t":"out","data":"<base64 utf8>"}` | `{"t":"exit","code":n}` |
  `{"t":"status","state":"booting|running|stopped|error","progress":0-100,"message":"…"}` |
  `{"t":"log","line":"…"}` | `{"t":"pong"}` | `{"t":"ready"}` (sent once after boot)
- UI language: Indonesian (id). Code identifiers/comments in English.
- **UI rules (user requirement):** NO Snackbar, NO Toast, NO popup/dialog for status —
  status is shown via inline status chips + the notification system only.
  UI MUST respect insets: content padded below the status bar (top) and above the
  gesture/navigation bar (bottom); use `enableEdgeToEdge()` + WindowInsets-driven padding.
- Android service: foreground service `type=dataSync`, `START_STICKY`, persistent
  notification (channel `vm_status`, low importance) + events channel `vm_events` +
  errors channel `vm_errors` (+ progress via `setProgress`). Notification actions:
  Stop VM, Restart VM. Boot-completed auto-start is a settings toggle (default off).
- Config keys (shared; engine default in engine/src/core.mjs, mirrored in Android
  DataStore + desktop): `vm.ramMiB` (default 512), `vm.cpus` (1..4, default 1),
  `net.mode` (fixed per platform), `agentbrowser.endpoint` (default http://127.0.0.1:9223),
  `ui.fontSize` (12–20, default 14), `behavior.autoStartOnBoot` (false), `behavior.keepScreenOn` (false).

## 3. Testing contract (user requires: every feature tested, CI green)

- engine unit tests (node:test): config merge/validation, bridge encode/decode round-trip,
  status mapping (BootStage→progress %), distro registry.
- engine e2e (`node:test`, tagged by filename *.e2e.mjs): boots REAL alpine via
  `fetchDistro('alpine')`, asserts `uname` contains `unkernel 7.3.8` and `aarch64`,
  asserts net via `wget -qO- https://example.com` contains `Example Domain`;
  custom-distro e2e (`distro.e2e.mjs`) runs only when `OPENVM_DISTRO_PATH` env points to a
  built distro (skips otherwise): asserts `python3 --version` → `Python 3`,
  `opencode --version` prints `2.4.6`, `agent-browser --version` exits 0.
- Android JVM unit tests (no emulator on CI): WispServer RFC6455 relay test (must be
  pure-JVM Kotlin, no `android.*` imports), bridge codec mirror test, insets padding math,
  notification constants/ids contract. Robolectric allowed ONLY for notification channel test.
- CI (`ci.yml`) jobs: engine-lint (eslint) → engine-unit → engine-e2e (alpine) →
  distro-build+distro-e2e (docker/qemu, cached) → android-lint+android-unit → desktop-tests.
  Concurrency cancel-in-progress; caches: npm, gradle, distro artifact keyed by
  hashFiles('distro/**') + pinned versions. Android jobs run only on `android/**` changes;
  engine job on `engine/**` or workflows; distro job on `distro/**`.
- Release (`release.yml`): on tag `v*` AND on push to `main` (auto-release). Produces
  signed APKs (base + bundle-derived universal) + desktop artifacts (linux AppImage, win portable)
  + SHA256SUMS.txt, publishes GitHub Release (prerelease when built from main,
  stable when tag), `generate_release_notes: true`.

## 4. Background + notifications (user requirement)

Android: foreground service keeps VM running in background; battery-optimization
exemption button in Settings (ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS); partial
wake lock ONLY during boot. Notifications: boot progress (0→100), "VM berjalan" persistent,
error notifications (vm_errors, high), events (boot selesai, VM berhenti). Deep link
`openvm://terminal` opens MainActivity. Desktop mirrors events via Electron `Notification`.

## 5. Agent rules for subagents

- Write files ONLY inside your assigned scope (listed in your prompt). Absolute base:
  `/home/z/my-project/OpenVM/`.
- DO NOT run: git, npm install, gradle, docker, any build. Allowed: reading files,
  `node --check` for syntax sanity of .mjs files you write, WebFetch (docs only).
- No placeholder markers of any kind (see the qa-check list) and no "to be filled"
  text. Every file you write must be final content.
- If you must deviate from a pin, do NOT deviate silently — document the deviation in
  your final report.
- Reference for unkernel internals (read-only): `/home/z/my-project/scripts/enginetest/node_modules/unkernel/dist/`.
