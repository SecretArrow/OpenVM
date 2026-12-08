# Applied Android Skills

OpenVM's Android app follows selected skills from Google's
[`android/skills`](https://github.com/android/skills) repository — a collection of
AI-optimized, modular guidance files (`SKILL.md`) for Android development best practices.
This document maps each applied skill to the concrete places in this repository where it
is applied, so the guidance and the code stay in sync.

## Provenance

- Source repository: **https://github.com/android/skills** (Apache-2.0; its `LICENSE.txt`
  is shipped next to the copies as [`docs/android-skills/LICENSE.txt`](android-skills/LICENSE.txt)).
- All files below were fetched verbatim from the repository's `main` branch on
  **2026-12-08** and are stored unmodified under `docs/android-skills/`. They are
  documentation (guidance), not app code.
- Skills considered but **not** adopted, because they target components OpenVM does not
  use: wearables (`wear/`), TV (`tv/`), XR (`xr/`), media/camera (`media/`, `camera/`),
  Play Billing and Play policies (`play/`), identity/credentials (`identity/`),
  device AI / ML Kit (`device-ai/`), Glance widgets (`system/glance-*`), Navigation 3
  (`navigation/navigation-3`), AGP 9 upgrade, iOS migration, and app-functions/LiteRT.
  OpenVM's UI is a single-activity Compose screen hosting the terminal WebView; none of
  those components appear in the app.

## Applied skills and where they are applied

### 1. `system/edge-to-edge` → [`docs/android-skills/edge-to-edge.md`](android-skills/edge-to-edge.md)

Guidance: migrate Compose apps to edge-to-edge, keep UI out from under the system bars,
handle IME insets and system bar legibility.

Applied in:

- `android/app/src/main/java/dev/openvm/app/MainActivity.kt` — `enableEdgeToEdge()` is
  called before `setContent`; the terminal and settings content is laid out edge-to-edge.
- `android/app/src/main/java/dev/openvm/app/ui/*` — content padding is driven by
  `WindowInsets` (safe drawing + navigation bars + IME), per the pinned UI rule in
  `SPEC.md` §2: content must be padded below the status bar and above the gesture
  navigation bar. No status or error message is allowed to sit under a system bar.
- `android/app/src/test/*` — the insets padding math is covered by a pure-JVM unit test
  (a pinned item of the testing contract), so inset behavior is verified without an
  emulator.

### 2. `testing/testing-setup` → [`docs/android-skills/testing-setup.md`](android-skills/testing-setup.md)

Guidance: build a testing strategy — unit tests, UI tests, screenshot tests, e2e — and
set up the test infrastructure deliberately.

Applied in:

- `android/app/src/test/*` — JVM-only unit tests (CI has no emulator), pinned in
  `SPEC.md` §3: WispServer RFC6455 relay test (pure JVM, no `android.*` imports), bridge
  codec mirror test against the shared `engine/src/core.mjs` protocol, insets padding
  math, and the notification constants/ids contract. Robolectric is permitted only for
  the notification channel test.
- `engine/test/unit/*.test.mjs` and `engine/test/e2e/*.e2e.mjs` — the shared engine
  follows the same strategy: unit tests with `node:test` for config/bridge/status, plus
  real-VM e2e that boots Alpine and asserts `uname` output and network access, so the
  "test the real thing" tier exists for the VM path too.
- `.github/workflows/ci.yml` job split (android-lint + android-unit, engine-unit,
  engine-e2e, desktop-tests) runs every tier on every relevant path change.

### 3. `jetpack-compose/jetpack-compose-performance` → [`docs/android-skills/compose-performance.md`](android-skills/compose-performance.md)

Guidance: minimize recomposition overhead and dropped frames — state derivation,
stability, avoid backwards writes, efficient layouts.

Applied in:

- `android/app/src/main/java/dev/openvm/app/ui/*` — boot progress arrives as a stream of
  bridge `status` messages (progress 0–100); the status chips hold that progress in
  Compose state and derive everything else from it (no duplicated state, no
  backwards writes from composition), so a 0→100 boot animates without recomposing the
  whole screen. Terminal output goes to the WebView/xterm.js layer, not through Compose
  state, keeping the high-frequency path out of recomposition entirely.
- Status is shown only as inline chips — combined with the no-Snackbar/no-Toast/no-dialog
  rule — so transient state never triggers full-screen recomposition.

### 4. `performance/anr-audit-and-fix` → [`docs/android-skills/anr-audit-and-fix.md`](android-skills/anr-audit-and-fix.md)

Guidance: statically audit code for ANR risks — thread-blocking operations on the main
thread — and structure work so the main thread never blocks.

Applied in:

- `android/app/src/main/java/dev/openvm/app/*` — the VM itself runs inside the WebView
  (wasm), and everything the host does around it (reading the bundled
  `openvm-distro.erofs` asset, decoding bridge messages, touching DataStore settings,
  notification updates) runs off the main thread; the main thread only renders Compose UI
  and posts notifications. Boot progress updates are posted to the notification via
  `setProgress` from the service, not computed in composition.
- `android/app/src/main/java/dev/openvm/app/VmForegroundService.kt` — a partial wake
  lock is held **only during boot** and released when boot completes (or fails), which
  keeps the boot path responsive without leaking wake locks; `START_STICKY` plus the
  persistent notification keeps the service lifecycle predictable for the system.

### 5. `security/android-permissions-security` → [`docs/android-skills/permissions-security.md`](android-skills/permissions-security.md)

Guidance: audit and remediate permissions and IPC component security — manifest
declarations, custom permissions, exported components, runtime permission flows.

Applied in:

- `android/app/src/main/AndroidManifest.xml` — the foreground service is declared with
  the correct narrow type (`foregroundServiceType="dataSync"`) and the corresponding
  `FOREGROUND_SERVICE_DATA_SYNC` permission; only `MainActivity` (the deep-link entry
  point) is exported, and `WispServer.kt` binds to `127.0.0.1` only, so there is no
  exported IPC surface beyond the documented entry point.
- `android/app/src/main/java/dev/openvm/app/ui/*` — the runtime-permission flows follow
  the guidance: notifications permission is requested in context on API 33+ when the VM
  first runs, and the battery-optimization exemption uses
  `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` from an explicit Settings button
  (`behavior` section), not an automatic prompt.
- `android/app/src/test/*` — the notification channel/ids contract test pins the
  `vm_status` / `vm_events` / `vm_errors` channels so permission-relevant notification
  behavior cannot drift silently.

### 6. `security/android-intent-security` → [`docs/android-skills/intent-security.md`](android-skills/intent-security.md)

Guidance: audit Intent and component security — Intent redirection, exported
activities, PendingIntent handling.

Applied in:

- `android/app/src/main/AndroidManifest.xml` and
  `android/app/src/main/java/dev/openvm/app/MainActivity.kt` — the deep link
  `openvm://terminal` opens `MainActivity` as an exported activity that only ever
  navigates to the terminal screen; it reads nothing attacker-controlled from extras and
  performs no redirection based on incoming Intent contents, so the classic
  Intent-redirection pattern is structurally absent.
- Notification actions (**Stop VM**, **Restart VM**) build PendingIntents with explicit
  mutability flags and explicit component targets — no implicit PendingIntents, matching
  the sender-of-pending-intents guidance the skill points to.

## Keeping this mapping honest

When the Android app changes shape (new screens, new services, new entry points), update
this file in the same change: add the affected paths above, or move a skill to the
"not adopted" list if the component it guided disappears. The verbatim copies in
`docs/android-skills/` are refreshed only deliberately (they are pinned to the
2026-12-08 fetch); a refresh must re-verify the upstream files and update the provenance
date above.
