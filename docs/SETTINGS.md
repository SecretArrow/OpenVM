# SETTINGS.md — konfigurasi OpenVM

Dokumen ini menjelaskan semua kunci konfigurasi OpenVM, tipe dan rentangnya,
di mana nilai disimpan di setiap platform, dan bagaimana perubahan sampai ke
mesin virtual. Sumber otoritatif bentuk data: `SPEC.md` §2; skema validasi
engine: `engine/src/core.mjs` (`CONFIG_DEFAULTS`, `CONFIG_SCHEMA`).

## Ringkasan

- Satu set kunci konfigurasi dipakai di semua platform (Android, Desktop,
  engine). Bentuk kanonik adalah **kunci dotted flat** (`"vm.ramMiB"`).
- Engine menerima TIGA bentuk patch dan menormalisasi semuanya
  (`normalizeConfigPatch` di `engine/src/core.mjs`):
  1. flat dotted: `{ "vm.ramMiB": 512 }` (kanonik)
  2. nested group: `{ vm: { ramMiB: 512 } }` (dipakai `webui/settings.js` dan
     `desktop/bridge-protocol.mjs`)
  3. alias flat Android: `{ ramMiB: 512, fontSize: 14, ... }` (dipakai
     `OpenVmConfig.toJson()` di Android)
- Echo konfigurasi dari engine ke UI (`{"t":"config","config":{…}}`) selalu
  berbentuk **nested** agar langsung dirender `webui/settings.js`.

## Tabel kunci

| Kunci | Tipe | Default | Rentang/aturan | Dipakai di | Efek |
| --- | --- | --- | --- | --- | --- |
| `vm.ramMiB` | int | 512 | 64–8192 (clamp) | engine boot, Android slider, webui | Memori guest; berlaku setelah boot berikutnya |
| `vm.cpus` | int | 1 | 1–4 | engine boot, Android segmented, webui | Jumlah vCPU; berlaku setelah boot berikutnya |
| `vm.kernelUrl` | string | `""` | `""` atau http(s) URL | WebView (Android) | Lokasi `unkernel.wasm` di asset webapp |
| `vm.distroUrl` | string | `""` | `""` atau http(s) URL | WebView (Android) | Lokasi `openvm-distro.erofs` di asset webapp |
| `net.mode` | enum | `direct` | `direct` \| `wisp` | engine | Desktop = `direct` (backend socket asli), Android = `wisp` |
| `net.wispUrl` | string | `ws://127.0.0.1:9224/` | ws(s) URL | WebView (Android) | URL relay Wisp lokal (port aktual di-inject bootstrap) |
| `agentbrowser.endpoint` | string | `http://127.0.0.1:9223` | http(s) URL | agent-browser di guest | Endpoint CDP untuk agent-browser |
| `ui.fontSize` | int | 14 | 12–20 | webui xterm, Android slider | Ukuran font terminal |
| `behavior.autoStartOnBoot` | bool | false | — | BootReceiver (Android) | Mulai VM saat perangkat dinyalakan |
| `behavior.keepScreenOn` | bool | false | — | MainActivity (Android), webui wake-lock | Jaga layar tetap menyala |

## Persistensi per platform

| Platform | Penyimpanan | Nama store | Kunci |
| --- | --- | --- | --- |
| Android | `SharedPreferences` | `openvm_settings` (`ConfigKeys.PREFS_NAME`) | kunci dotted, lihat `ConfigKeys.kt` |
| Desktop | `localStorage` webui (display-only) + DEFAULT_CONFIG proses | `openvm.settings.v1` | bentuk nested |
| WebView (Android) | engine config in-memory + `engine-config.json` (bootstrap) | — | bentuk dotted |

`BootReceiver` dan `MainActivity` membaca SharedPreferences yang sama dengan
`SettingsRepository`, sehingga toggle "mulai otomatis saat boot" dan
"jaga layar menyala" berlaku lintas proses.

## Jalur perubahan ke mesin virtual

1. Pengguna menyimpan di `SettingsScreen` (Android) → `SettingsRepository.save()`
   memvalidasi (`OpenVmConfig.validate()`), menulis SharedPreferences, dan UI
   memanggil `EngineBridge.applyConfig(config)`.
2. `EngineController.applyConfig` mengirim pesan bridge
   `{"t":"config","config":{…}}` ke engine di WebView.
3. `OpenVMEngine.dispatchUiMessage` memvalidasi patch (`applyConfigPatch`):
   - int di-clamp ke rentang (dengan warning),
   - kunci tidak valid ditolak (error, nilai lama dipakai),
   - kunci tak dikenal ditandai warning dan dibuang.
4. Engine mengirim echo `{"t":"config","config":{…}}` (bentuk nested) — webui
   merender nilai terbaru.
5. Kunci yang menuntut reboot (`vm.*`, `net.*` — lihat `CONFIG_REBOOT_KEYS`)
   menghasilkan log "reboot the VM for changes to take effect"; restart VM dari
   notifikasi (tindakan "Mulai ulang VM") menerapkan nilai barunya.
6. Di desktop, panel `webui/settings.js` mengirim pesan `config` yang sama
   melalui IPC (`preload.cjs` → `main.mjs` → `engine.send`).

## Validasi agent-browser endpoint

`OpenVmConfig.validate()` menolak endpoint yang bukan http(s) URL absolut;
`webui/settings.js` melakukan validasi yang sama sebelum mengirim. Endpoint
diteruskan ke guest sebagai `OPENVM_AGENTBROWSER_ENDPOINT` (env PTY) dan
dipakai agent-browser untuk menyambung ke backend CDP.

## Batasan yang diketahui

- Perubahan `vm.ramMiB`/`vm.cpus`/`net.*` tidak berlaku hidup; butuh restart VM.
- Perangkat 13+ yang menolak izin notifikasi tetap berfungsi: status VM tampil
  di chip status inline, notifikasi menghilang sampai izin diberikan.
