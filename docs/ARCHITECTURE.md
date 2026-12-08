# OpenVM Architecture

This document describes how OpenVM puts a real Linux VM (unkernel — Linux 7.3.8 compiled
to WebAssembly, guest aarch64) inside one application on two platforms, how the pieces
talk to each other, and what the current limits are. It mirrors the pins in
[`SPEC.md`](../SPEC.md); where wording differs, `SPEC.md` is authoritative.

## Component diagram

```
                            ┌──────────────────────────────────────────────────────────┐
                            │                       SHARED CODE                        │
                            │                                                          │
                            │  engine/src/core.mjs      config + bridge + status logic │
                            │  webui/  index.html, terminal.js, status.js, settings.js │
                            │           (vanilla JS + xterm.js)                        │
                            └───────┬───────────────────────────────────┬──────────────┘
                                    │                                   │
              ┌─────────────────────▼──────────────┐    ┌───────────────────▼─────────────┐
              │            ANDROID (APK)           │    │        DESKTOP (Electron)       │
              │                                    │    │                                 │
              │  Compose UI (dev.openvm.app)       │    │  Renderer process               │
              │   │  insets-aware, status chips    │    │   └─ webui/ (xterm.js)          │
              │   │  no Snackbars/Toasts/popups    │    │        ▲                        │
              │   ▼                                │    │        │ IPC (bridge JSON)      │
              │  MainActivity ─► WebView           │    │   Main process (Node ≥ 24)      │
              │   └─ loads webapp/ assets:         │    │    └─ engine/src/node.mjs       │
              │       index.html, terminal.js,     │    │        └─ unkernel/node         │
              │       status.js, settings.js,      │    │            └─ directBackend()   │
              │       engine/openvm-engine.web.mjs │    │               │                 │
              │       unkernel/web.mjs,            │    │               ▼                 │
              │       unkernel.wasm,               │    │          Real TCP sockets       │
              │       distro/openvm-distro.erofs   │    │                                 │
              │        │                           │    │                                 │
              │        ▼                           │    │                                 │
              │  wispBackend() (engine.web) ──ws──►│    │                                 │
              │        ▲                           │    │                                 │
              │        │ WebSocket 127.0.0.1       │    │                                 │
              │  WispServer.kt (Kotlin)            │    │                                 │
              │   └─ relay ws streams ─► TCP       │    │                                 │
              │                                    │    │                                 │
              │  VmForegroundService               │    │                                 │
              │   └─ notifications (vm_status,     │    │                                 │
              │      vm_events, vm_errors),        │    │                                 │
              │      START_STICKY, wake lock       │    │                                 │
              │      (boot only)                   │    │                                 │
              └────────────────────────────────────┘    └─────────────────────────────────┘
                                     ▲
                                     │ CI pipeline (.github/) — the only place builds happen
                                     │
              ┌──────────────────────┴───────────────────────────────────────────┐
              │                    DISTRO PIPELINE (CI job)                      │
              │  distro/ Dockerfile (docker arm64 + qemu)                        │
              │    └─ installs opencode 2.4.6, agent-browser 0.45.0, python3     │
              │    └─ mkfs.erofs ─► openvm-distro.erofs ─► CI artifact           │
              │    └─ .github/scripts/prepare-android-assets.mjs copies it into  │
              │       android/app/src/main/assets/webapp/distro/                 │
              │  engine bundles: esbuild ─► engine/dist/openvm-engine.{node,web}.mjs │
              └──────────────────────────────────────────────────────────────────┘
```

Key idea: **one engine, one web UI, two hosts.** `engine/src/core.mjs` holds everything
host-agnostic (config merge/validation, the bridge codec, boot-stage → progress mapping).
`engine/src/node.mjs` and `engine/src/web.mjs` are thin host adapters. The web UI never
knows which host it is on; it speaks the bridge protocol below.

Networking differs by host (the only platform-specific engine path):

- Desktop: `unkernel/node` + `directBackend()` → the guest's TCP/IP reaches real sockets
  directly from the Node host process.
- Android: `unkernel/web` runs in the WebView, which cannot open raw sockets, so the
  engine uses `wispBackend()`, which hands guest TCP streams to `WispServer.kt` (Kotlin)
  listening on `127.0.0.1`; the Kotlin relay turns the WebSocket streams into real TCP
  sockets. No external proxy server is involved.

## Boot flow

```
 UI (webui)            engine (core.mjs)          unkernel                host
     │                        │                       │                     │
     │  {"t":"exec",...} or auto-boot              │                     │
     │───────────────────────►│                       │                     │
     │                        │ createKernel({        │                     │
     │                        │   distro: <path>,     │                     │
     │                        │   net: backend,       │                     │
     │                        │   cpus: N })          │                     │
     │                        │──────────────────────►│  load unkernel.wasm │
     │                        │                       │  load distro erofs  │
     │  {"t":"status","state":"booting",          │  kernel boot        │
     │        "progress":0..100} (per stage)      │  (~0.3–1.0 s)       │
     │◄───────────────────────│◄──────────────────────│                     │
     │  {"t":"ready"}   (sent exactly once after boot)                    │
     │◄───────────────────────│                       │                     │
     │  {"t":"out","data":...} shell/pty output    │                     │
     │◄───────────────────────│◄──────────────────────│                     │
     │  {"t":"exit","code":n} when a process ends  │                     │
     │◄───────────────────────│                       │                     │
```

Notes:

- `createKernel` takes `net` (not `network`), whose value is a `NetDevice`, `NetBackend`
  or `NetSpec` — on desktop `directBackend()`, on Android `wispBackend()`.
- The distro is fetched/located before boot: `fetchDistro(name, { releaseUrl, cacheDir })`
  downloads and SHA-verifies a distro; on Android the distro is the bundled asset
  `openvm-distro.erofs` (no download).
- A missing binary in the guest makes `vm.exec` throw
  `Error('kwtty: exec X: No such file or directory')`.
- Status progress is derived in `core.mjs` by mapping unkernel boot stages to 0–100 %.

## Bridge protocol

One JSON protocol, identical on both platforms (exact same encoder in
`engine/src/core.mjs`), carried over the WebView postMessage/Node channel respectively.

| Direction | `t` | Payload | Meaning |
| --- | --- | --- | --- |
| UI → engine | `input` | `data: <text>` | Text typed into the terminal |
| UI → engine | `resize` | `cols`, `rows` | Terminal size change |
| UI → engine | `exec` | `file`, `args` | Run a binary in the guest |
| UI → engine | `stop` | — | Stop the VM |
| UI → engine | `ping` | — | Liveness probe |
| engine → UI | `out` | `data: <base64 utf8>` | PTY/stdout output |
| engine → UI | `exit` | `code: n` | A process exited |
| engine → UI | `status` | `state: booting\|running\|stopped\|error`, `progress: 0–100`, `message` | VM lifecycle status |
| engine → UI | `log` | `line` | Diagnostic log line |
| engine → UI | `pong` | — | Reply to `ping` |
| engine → UI | `ready` | — | Sent exactly once, after boot completes |

## Background behavior (Android)

- The VM runs inside a **foreground service** (`type=dataSync`, `START_STICKY`) so it
  keeps running while the app is backgrounded.
- Notifications use three channels: `vm_status` (persistent "VM berjalan", low
  importance, boot progress via `setProgress`), `vm_events` (boot finished, VM stopped),
  and `vm_errors` (high importance). Notification actions: **Stop VM** and **Restart VM**.
- A partial wake lock is held **only during boot**; afterwards the VM runs without
  keeping the CPU awake.
- Boot-completed auto-start exists behind a settings toggle (`behavior.autoStartOnBoot`,
  default **off**). Settings also expose a battery-optimization exemption button
  (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).
- The UI shows all state as inline status chips (no Snackbar/Toast/dialog); content is
  padded with `enableEdgeToEdge()` + WindowInsets so it never sits under system bars.
- Desktop mirrors the same events via Electron `Notification`.

## Limits (current, documented honestly)

- **No IPv6, no ICMP.** The unkernel networking path does not provide IPv6 or ICMP;
  guest tools that rely on them (for example `ping`) will not work. TCP/UDP traffic
  through the Wisp relay (Android) or `directBackend` (desktop) is what works.
- **1 CPU default.** `vm.cpus` defaults to 1 (settings allow 1–4); more vCPUs raise
  wasm memory/GC pressure in the host.
- **agent-browser needs a browser endpoint.** The bundled agent-browser CLI inside the
  distro automates a browser over a debugging endpoint (settings key
  `agentbrowser.endpoint`, default `http://127.0.0.1:9223`). OpenVM ships the CLI but
  **not** a full browser inside the VM: the user must provide a reachable endpoint
  (for example a Chromium instance started with remote debugging). This is a current
  limitation, documented as such, not a planned silent fallback.
- **RAM is fixed at boot.** `vm.ramMiB` (default 512) applies to the next boot.
- **Android networking needs the relay alive.** If the foreground service is killed by
  the system, both the VM session and its networking die with it; the service is
  `START_STICKY` and battery-exemption is offered in Settings, but the OS can still
  stop it under extreme memory pressure.
