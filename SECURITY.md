# Security Policy

## Supported versions

OpenVM is pre-1.0 and only the latest published release line receives security fixes.

| Version / channel | Supported |
| --- | --- |
| Latest stable release from a `v*` tag (currently the `v0.1.0` line) | Yes — security fixes land here |
| Latest prerelease built from `main` (`v0.1.0-rc.<run>`) | Best effort — fixes arrive via the next `main` build |
| Older releases / older tags | Not supported — please update to the latest release |

Because builds are produced only in CI, always install the newest APK or desktop artifact
from the [Releases](../../releases) page; artifacts are published with `SHA256SUMS.txt`
so you can verify what you downloaded (see [`docs/RELEASE.md`](docs/RELEASE.md)).

## Reporting a vulnerability

Please **do not open a public issue** for security problems.

Report vulnerabilities through **GitHub's private vulnerability reporting** on this
repository: open the repository's **Security** tab and use **"Report a vulnerability"**
to file a private GitHub Security Advisory. This reaches the maintainers directly and
keeps details confidential until a fix is published. If you cannot use the Security tab,
contact the maintainers through the GitHub project owner profile
([SecretArrow on GitHub](https://github.com/SecretArrow)) — do not include exploit
details in any public channel.

Please include: the affected component (engine / Android app / desktop app / distro
pipeline / workflows), the release or commit you tested against, steps to reproduce or a
proof of concept, and the impact you believe it enables. You will receive an assessment,
and together we will agree on a disclosure date after a fixed release is out.

## Scope and security model

What is in scope:

- The **engine** (`engine/`) — unkernel integration, bridge protocol, configuration.
- The **Android app** (`android/`) — WebView integration, `WispServer.kt`, foreground
  service, notifications, deep link handling, DataStore-backed settings.
- The **desktop app** (`desktop/`) — Electron main/renderer split, IPC surface.
- The **distro pipeline** (`distro/`) and **CI workflows** (`.github/`) — for example
  workflow injection or artifact tampering.

What the model is, and what we rely on:

- **VM isolation.** The guest Linux runs as WebAssembly inside a WebView (Android) or the
  Electron renderer (desktop); its isolation level is the **browser sandbox** around wasm
  execution. The guest has no access to host files, host processes, or native device
  capabilities beyond what the bridge explicitly passes. Treat anything that breaks the
  wasm/WebView sandbox as critical.
- **Wisp proxy.** On Android the in-app Wisp proxy (`WispServer.kt`) binds to
  **127.0.0.1 only** and exists to relay the guest's WebSocket streams to real TCP
  sockets. It is not a network-exposed service; anything that makes it reachable from
  other processes or devices is in scope.
- **Bridge protocol.** The JSON bridge between UI and engine is the only channel into the
  guest. Reports about unvalidated messages, unexpected host-side command execution, or
  path/protocol confusion on this boundary are in scope.

Out of scope:

- Vulnerabilities in upstream projects themselves (Linux kernel, unkernel, opencode,
  agent-browser, Electron, Chromium) — please report those to the respective upstream
  projects; we will track and update our pins.
- Attacks that already require root on the device, physical access with the device
  unlocked, or modification of the signed APK.
- The guest attacking itself from inside its own VM, or denial of service by exhausting
  the VM's own configured RAM/CPU.
