# OpenVM Desktop (Electron)

OpenVM desktop bundles the on-device Linux VM (unkernel, Linux 7.3.8 guest
aarch64) plus opencode, agent-browser and python3 into an Electron app. The VM
engine runs **inside the main process**; the renderer is the shared `webui/`
(vanilla JS + xterm.js) used by both desktop and Android.

## Layout

```
desktop/
  main.mjs              Electron main process: window, engine, IPC, notifications
  preload.cjs           contextBridge: exposes window.openvmDesktop only
  bridge-protocol.mjs   PURE shared protocol helpers (no Electron import)
  test/unit/            node:test unit tests for the protocol helpers
  electron-builder.yml  packaging (AppImage+deb, win portable; no mac)
  eslint.config.mjs     ESLint 9 flat config
```

## Bridge contract

- Renderer → engine: `window.openvmDesktop.send(msgJsonString)` (preload) →
  `ipcMain` `openvm-to-engine` → validated via `bridge-protocol.mjs` →
  `engine.send(msgJsonString)`.
- Engine → renderer: `createOpenVM({ config, dispatch })` where
  `dispatch(msgJsonString)` → buffered until the page has listeners →
  `webContents.send('openvm-from-engine', …)` → preload `onEvent` →
  `window.__openvmDispatch(msgJsonString)` in the shared webui.
- Status transitions (`running`/`stopped`/`error`) are mirrored to Electron
  `Notification` (VM berjalan / VM berhenti / VM gagal). No dialogs, no toasts.

## Engine bundle path

`main.mjs` imports the CI-built bundle `engine/dist/openvm-engine.node.mjs`
(contract: exports `createOpenVM({ config, dispatch })` returning
`{ send, stop }`):

- packaged builds: `<resources>/engine/openvm-engine.node.mjs`
  (`electron-builder.yml` copies `../engine/dist` there via `extraResources`)
- dev: `../engine/dist/openvm-engine.node.mjs` (repo layout)

If the bundle is missing or fails to import, the window shows an inline
Indonesian error page instead of the terminal and stays open.

## Prerequisites

- Node.js ≥ 24 (CI toolchain).
- Engine bundle built by CI: `engine/dist/openvm-engine.node.mjs`
  (esbuild, ESM, unkernel bundled).
- `webui/vendor/` with `xterm.js`, `xterm.css`, `xterm-addon-fit.js`
  (xterm 5.5 + addon-fit 0.10.0 dist files, copied by the CI prepare script).
  If they are missing, the UI shows a clear inline banner in the terminal area.

## Commands

| Command | What it does |
| --- | --- |
| `npm install` | installs electron/eslint/electron-builder (dev only) |
| `npm start` | runs the app locally (requires the engine bundle) |
| `npm run lint` | ESLint 9 flat config over `*.mjs` / `*.cjs` |
| `npm test` | `node --test` over `test/unit/*.test.mjs` (pure, no Electron) |
| `npm run build:linux` | electron-builder: AppImage + deb |
| `npm run build:win` | electron-builder: Windows portable |
| `npm run build` | linux + windows builds |

Per project policy, **packaged builds are produced by CI only**; local
`npm start` against a locally built engine is supported for development.

## Testing notes

`npm test` runs only pure unit tests (bridge encode/decode, config validation).
They must pass with no engine and no Electron installed. Real VM behaviour is
covered by the engine e2e suite (`engine/test/e2e/`), not here.
