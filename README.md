# OpenVM

**OpenVM** adalah aplikasi yang membawa mesin Linux sungguhan ke dalam satu aplikasi:
kernel **Linux 7.3.8 yang dikompilasi ke WebAssembly** (proyek [unkernel](https://github.com/pithings/unkernel),
guest aarch64) beserta **opencode**, **agent-browser**, dan **python3**, semuanya
ter-bundle di dalam aplikasi dan berjalan **sepenuhnya di perangkat** (on-device) —
tanpa server VM di luar, tanpa akun, tanpa koneksi ke host jarak jauh untuk menjalankan VM-nya.
Tersedia untuk **Android (APK)** dan **Desktop (Electron)**.

## Komponen

| Komponen | Versi | Keterangan |
| --- | --- | --- |
| unkernel (Linux 7.3.8 → WebAssembly, guest aarch64) | 0.3.0-261207-8a09fc1 | Kernel Linux asli sebagai satu modul wasm; boot ~0,3–1,0 detik |
| opencode | 2.4.6 | Coding agent berbasis terminal, berjalan di dalam VM |
| agent-browser | 0.45.0 | CLI otomasi browser untuk agent, berjalan di dalam VM |
| python3 | mengikuti distro (Alpine) | Interpreter Python di dalam VM |

Keempat komponen di atas **bundle penuh di dalam aplikasi** dan berjalan sepenuhnya on-device.

## Arsitektur (ringkas)

Inti yang sama dipakai kedua platform: **engine** (`engine/src/core.mjs`) yang membungkus
unkernel dan berbicara dengan UI lewat satu protokol pesan JSON, serta **web UI** bersama
(`webui/`, vanilla JS + xterm.js).

- **Android**: UI Compose menampilkan **WebView** yang memuat web UI + `engine.web`;
  WebView menjalankan `unkernel/web` (wasm VM). Jaringan VM disambungkan ke internet
  sungguhan lewat **Wisp proxy internal** berbahasa Kotlin (`WispServer.kt`) yang
  mendengarkan di `127.0.0.1` dan meneruskan stream WebSocket ke socket TCP nyata.
- **Desktop**: **Electron** (Node ≥ 24) menjalankan `unkernel/node` dengan
  `directBackend()` — jaringan TCP langsung, tanpa proxy.
- **Distro**: rootfs kustom (opencode, agent-browser, python3) dibangun oleh pipeline
  `distro/` (docker arm64 + qemu → `openvm-distro.erofs`) di CI, lalu dimuat sebagai
  asset APK.

Detail lengkap: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Fitur

- **Terminal** penuh (xterm.js) dengan status boot (progress 0–100) sebagai chip status
  inline — bukan popup/Toast/Snackbar.
- **Layanan latar belakang** (foreground service) + notifikasi progres boot, status
  "VM berjalan", notifikasi error, dan aksi **Stop VM / Restart VM** dari notifikasi.
- **Pengaturan**: RAM VM (default 512 MiB), CPU (1–4, default 1), ukuran font terminal,
  auto-start saat boot (default mati), keep-screen-on, endpoint agent-browser, dan tombol
  permintaan pengecualian optimasi baterai.
- **Rilis APK bertanda tangan per-ABI** (arm64-v8a, armeabi-v7a, x86_64, x86, universal)
  plus `SHA256SUMS.txt` untuk verifikasi.

## Instalasi (Android)

1. Buka halaman [Releases](../../releases) di repositori ini.
2. Unduh APK yang sesuai ABI perangkat Anda — untuk ponsel modern (sekitar 2019 ke atas)
   pilih **arm64-v8a**; universal cocok untuk semua perangkat tapi lebih besar.
3. Instal APK (izinkan instalasi dari sumber ini bila diminta Android).
4. Buka OpenVM; VM boot dalam sekitar satu detik. Notifikasi "VM berjalan" akan muncul
   selama VM aktif.

Desktop: unduh artefak (AppImage Linux / portabel Windows) dari halaman Releases yang sama.

## Pengembangan

**Semua build hanya dilakukan di GitHub Actions** (kebijakan no-local-builds):

- **Push ke `main`** → pipeline CI berjalan (lint, unit test, e2e VM nyata dengan Alpine,
  build distro, lint+unit Android, test desktop) dan menghasilkan **prerelease**
  `v0.1.0-rc.<run-number>`.
- **Tag `v*`** → rilis stabil bertanda tangan dengan kelima APK + artefak desktop +
  `SHA256SUMS.txt`.

Tidak ada wrapper Gradle yang di-commit dan tidak ada langkah build lokal; clone repositori
ini dan tekan push, sisanya dikerjakan CI. Lihat [docs/RELEASE.md](docs/RELEASE.md) untuk
alur rilis, secrets yang dibutuhkan, dan matriks penamaan APK, serta
[CONTRIBUTING.md](CONTRIBUTING.md) untuk alur kerja berbasis spesifikasi.

## Struktur repositori

```
engine/    engine lintas-platform (ESM .mjs, Node 24, tanpa dependency runtime selain unkernel)
engine/src/core.mjs        logika konfigurasi + bridge + status (host-agnostic)
engine/src/node.mjs        entri desktop (unkernel/node, directBackend)
engine/src/web.mjs         entri browser/WebView (unkernel/web, wispBackend)
engine/test/unit/*.test.mjs      unit test (node:test)
engine/test/e2e/*.e2e.mjs        e2e VM nyata (boot + exec + jaringan)
android/   aplikasi Android Kotlin (satu proyek Gradle, root di android/)
desktop/   aplikasi Electron (memakai engine/node + webui)
webui/     web UI bersama (vanilla JS + xterm.js): index.html, terminal.js, status.js, settings.js
distro/    pipeline build rootfs kustom (docker arm64 + qemu → openvm-distro.erofs)
.github/   workflows + scripts
docs/      ARCHITECTURE.md, RELEASE.md, ANDROID_SKILLS_APPLIED.md, THIRD-PARTY.md, android-skills/, licenses/
```

## Lisensi

Kode proyek OpenVM sendiri dirilis di bawah **[MIT](LICENSE)**. Aplikasi ini membawa
komponen pihak ketiga — termasuk kernel Linux (GPL-2.0) di dalam unkernel — yang
memiliki lisensinya masing-masing; lihat [THIRD-PARTY.md](THIRD-PARTY.md) untuk
daftar lengkap, kewajiban kepatuhan GPL, dan [docs/licenses/](docs/licenses) untuk teks
lisensi yang disertakan.

## Dokumentasi

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — diagram komponen, alur boot, protokol bridge, batasan
- [docs/RELEASE.md](docs/RELEASE.md) — alur rilis, secrets CI, matriks APK, verifikasi
- [docs/ANDROID_SKILLS_APPLIED.md](docs/ANDROID_SKILLS_APPLIED.md) — penerapan android/skills pada proyek ini
- [THIRD-PARTY.md](THIRD-PARTY.md) — lisensi pihak ketiga dan kepatuhan GPL
- [CONTRIBUTING.md](CONTRIBUTING.md) — alur kontribusi dan kebijakan build
- [SECURITY.md](SECURITY.md) — versi yang didukung dan cara melaporkan kerentanan

## English

**OpenVM** ships a real Linux VM inside a single app: the **Linux 7.3.8 kernel compiled
to WebAssembly** ([unkernel](https://github.com/pithings/unkernel), aarch64 guest) bundled
with **opencode v2.4.6**, **agent-browser v0.45.0** and **python3** — everything runs
**fully on-device**, for **Android (APK)** and **Desktop (Electron)**.

| Component | Version | Notes |
| --- | --- | --- |
| unkernel (Linux 7.3.8 → WebAssembly, guest aarch64) | 0.3.0-261207-8a09fc1 | Real Linux kernel as a single wasm module; boots in ~0.3–1.0 s |
| opencode | 2.4.6 | Terminal-based coding agent, runs inside the VM |
| agent-browser | 0.45.0 | Browser-automation CLI for agents, runs inside the VM |
| python3 | per distro (Alpine) | Python interpreter inside the VM |

All components are **bundled into the app** and run entirely on-device.

**Architecture (summary).** Both platforms share the same core: an **engine**
(`engine/src/core.mjs`) that wraps unkernel and speaks a single JSON message protocol to a
shared **web UI** (`webui/`, vanilla JS + xterm.js). On **Android**, a Compose UI hosts a
**WebView** running `unkernel/web` (the wasm VM); VM networking reaches the real internet
through an **in-app Wisp proxy** written in Kotlin (`WispServer.kt`) listening on
`127.0.0.1` that relays WebSocket streams to real TCP sockets. On **Desktop**, **Electron**
(Node ≥ 24) runs `unkernel/node` with `directBackend()` — direct TCP, no proxy. The custom
rootfs (opencode, agent-browser, python3) is built by the `distro/` pipeline (docker
arm64 + qemu → `openvm-distro.erofs`) in CI and loaded as an APK asset. See
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

**Features.** Full terminal (xterm.js) with boot progress shown as inline status chips
(no popups/Toasts/Snackbars); a foreground service with boot-progress, running-status and
error notifications plus Stop VM / Restart VM actions; settings for VM RAM (default
512 MiB), CPUs (1–4), terminal font size, auto-start on boot (default off), keep-screen-on,
agent-browser endpoint and a battery-optimization exemption button; signed per-ABI APK
releases (arm64-v8a, armeabi-v7a, x86_64, x86, universal) with `SHA256SUMS.txt`.

**Install (Android).** Download the APK for your device's ABI from the
[Releases](../../releases) page — modern phones (roughly 2019 onward) should pick
**arm64-v8a**; universal works everywhere but is larger. Desktop artifacts (Linux AppImage,
Windows portable) are on the same Releases page.

**Development.** Builds happen **only in GitHub Actions** (no-local-builds policy):
push to `main` → CI pipeline (lint, unit tests, real-VM e2e with Alpine, distro build,
Android lint+unit, desktop tests) publishes a **prerelease** `v0.1.0-rc.<run-number>`;
pushing a tag `v*` → signed stable release with all five APKs, desktop artifacts and
`SHA256SUMS.txt`. No Gradle wrapper is committed and there is no local build step — clone,
push, and CI does the rest. See [docs/RELEASE.md](docs/RELEASE.md) and
[CONTRIBUTING.md](CONTRIBUTING.md).

**License.** OpenVM's own code is released under the [MIT](LICENSE) license. The app
bundles third-party components — including the Linux kernel (GPL-2.0) inside unkernel —
under their own licenses; see [THIRD-PARTY.md](THIRD-PARTY.md) for the full
list, the GPL compliance approach, and [docs/licenses/](docs/licenses) for the shipped
license texts.
