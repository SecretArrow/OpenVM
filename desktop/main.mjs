/* OpenVM desktop — Electron main process.
 *
 * The VM engine runs IN this process (no utility process): we import the CI
 * built bundle `openvm-engine.node.mjs` and call its contract entry point
 * `createOpenVM({ config, dispatch })`, where `dispatch(msgJsonString)` pushes
 * engine→UI messages and the returned handle exposes
 * `{ send(msgJsonString), stop() }` for UI→engine traffic.
 *
 * Import path contract:
 *   - packaged: `<resources>/engine/openvm-engine.node.mjs` (electron-builder
 *     extraResources copies ../engine/dist there — see electron-builder.yml)
 *   - dev:      `../engine/dist/openvm-engine.node.mjs` (repo layout)
 *
 * UI rules: no dialogs/toasts for status. Status is mirrored to Electron
 * Notifications only, as state TRANSITIONS (running/stopped/error).
 */

import { app, BrowserWindow, ipcMain, Notification } from 'electron';
import { existsSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

import { DEFAULT_CONFIG, encodeUiMessage, parseEngineMessage } from './bridge-protocol.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const APP_ID = 'dev.openvm.desktop';

/* ---------------------------------------------------------------- state */

let mainWin = null;
let engine = null; /* handle: { send, stop } */
let windowLoaded = false;
let stopping = false;

const uiToEngineQueue = []; /* renderer messages before the engine is ready */
const engineToUiQueue = []; /* engine messages before the page has listeners */
let lastNotifiedState = null;

/* ------------------------------------------------------- engine loading */

function engineCandidates() {
  const list = [];
  if (app.isPackaged) {
    list.push(path.join(process.resourcesPath, 'engine', 'openvm-engine.node.mjs'));
  }
  list.push(path.join(__dirname, '..', 'engine', 'dist', 'openvm-engine.node.mjs'));
  return list;
}

async function loadEngineModule() {
  let lastError = new Error('Berkas mesin tidak ditemukan.');
  for (const candidate of engineCandidates()) {
    if (!existsSync(candidate)) {
      lastError = new Error(`Berkas mesin tidak ditemukan: ${candidate}`);
      continue;
    }
    try {
      const mod = await import(pathToFileURL(candidate).href);
      if (!mod || typeof mod.createOpenVM !== 'function') {
        lastError = new Error(`createOpenVM tidak diekspor oleh: ${candidate}`);
        continue;
      }
      return { mod, path: candidate, error: null };
    } catch (err) {
      lastError = err instanceof Error ? err : new Error(String(err));
    }
  }
  return { mod: null, path: null, error: lastError };
}

/* ------------------------------------------- engine→UI dispatch (contract) */

function dispatchFromEngine(msgJsonString) {
  const raw = typeof msgJsonString === 'string' ? msgJsonString : '';
  if (!raw) return;

  /* Parsed copy is used ONLY for notification mirroring; the renderer always
   * receives the original raw string so future protocol additions survive. */
  const parsed = parseEngineMessage(raw);
  if (parsed) mirrorNotification(parsed);

  if (mainWin && !mainWin.isDestroyed() && windowLoaded) {
    mainWin.webContents.send('openvm-from-engine', raw);
  } else {
    engineToUiQueue.push(raw);
    if (engineToUiQueue.length > 1000) engineToUiQueue.shift();
  }
}

function flushEngineToUi() {
  const queued = engineToUiQueue.splice(0, engineToUiQueue.length);
  for (const raw of queued) {
    if (mainWin && !mainWin.isDestroyed()) {
      mainWin.webContents.send('openvm-from-engine', raw);
    }
  }
}

/* ------------------------------------------------- notifications (mirror) */

function mirrorNotification(msg) {
  if (!Notification.isSupported()) return;
  if (!msg || msg.t !== 'status') return;
  if (msg.state === lastNotifiedState) return; /* only on transitions */
  const bodies = { running: 'VM berjalan', stopped: 'VM berhenti', error: 'VM gagal' };
  const body = bodies[msg.state];
  if (!body) return;
  lastNotifiedState = msg.state;
  try {
    new Notification({ title: 'OpenVM', body }).show();
  } catch {
    /* notifications are best-effort */
  }
}

/* ------------------------------------------------------- UI→engine path */

function engineSend(raw) {
  if (engine) {
    try {
      engine.send(raw);
    } catch (err) {
      console.error('[openvm] engine.send gagal:', err);
    }
  } else {
    uiToEngineQueue.push(raw);
    if (uiToEngineQueue.length > 1000) uiToEngineQueue.shift();
  }
}

function flushUiToEngine() {
  const queued = uiToEngineQueue.splice(0, uiToEngineQueue.length);
  for (const raw of queued) engineSend(raw);
}

/* -------------------------------------------------------------- window */

function createWindow() {
  windowLoaded = false;
  mainWin = new BrowserWindow({
    width: 1024,
    height: 768,
    minWidth: 900,
    minHeight: 600,
    title: 'OpenVM',
    backgroundColor: '#0b1020',
    autoHideMenuBar: true,
    show: false,
    webPreferences: {
      preload: path.join(__dirname, 'preload.cjs'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      spellcheck: false
    }
  });
  mainWin.once('ready-to-show', () => {
    if (mainWin) mainWin.show();
  });
  mainWin.webContents.on('did-finish-load', () => {
    windowLoaded = true;
    flushEngineToUi();
  });
  mainWin.on('closed', () => {
    mainWin = null;
  });
  /* Packaged builds carry the shared webui in resources (electron-builder
   * extraResources ../webui -> webui); dev runs resolve the repo copy. */
  const webuiDir = app.isPackaged
    ? path.join(process.resourcesPath, 'webui')
    : path.join(__dirname, '..', 'webui');
  mainWin.loadFile(path.join(webuiDir, 'index.html'));
  return mainWin;
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c]);
}

/* Inline Indonesian error page when the engine bundle cannot be loaded.
 * No dialog is opened and the window stays alive. */
function showEngineErrorPage(win, err) {
  const detail = err && err.message ? err.message : String(err);
  const html = [
    '<!doctype html><html lang="id"><head><meta charset="utf-8">',
    '<meta name="viewport" content="width=device-width, initial-scale=1">',
    '<title>OpenVM — Gagal memuat mesin</title>',
    '<style>',
    'body{background:#0b1020;color:#e6e8f0;font-family:ui-monospace,monospace;',
    'display:flex;align-items:center;justify-content:center;height:100vh;margin:0}',
    '.card{max-width:660px;padding:24px;border:1px solid #26304d;border-radius:12px;line-height:1.6}',
    'h1{font-size:18px;color:#ef4444;margin:0 0 12px}code{color:#9aa3c0;word-break:break-all}',
    '</style></head><body><div class="card">',
    '<h1>Gagal memuat mesin virtual</h1>',
    '<p>Paket mesin OpenVM tidak dapat dimuat, sehingga terminal tidak bisa dijalankan.</p>',
    '<p>Lokasi yang dicari:</p><ul>',
    '<li><code>resources/engine/openvm-engine.node.mjs</code> (paket terpasang)</li>',
    '<li><code>engine/dist/openvm-engine.node.mjs</code> (mode pengembangan)</li>',
    '</ul>',
    '<p>Bangun paket mesin terlebih dahulu (lihat engine/), lalu jalankan ulang aplikasi.</p>',
    '<p><code>' + escapeHtml(detail) + '</code></p>',
    '</div></body></html>'
  ].join('');
  win.loadURL('data:text/html;charset=utf-8,' + encodeURIComponent(html));
}

async function startEngine(win) {
  const loaded = await loadEngineModule();
  if (!loaded.mod) {
    console.error('[openvm] gagal memuat mesin:', loaded.error && loaded.error.message);
    showEngineErrorPage(win, loaded.error);
    return;
  }
  try {
    engine = loaded.mod.createOpenVM({
      config: DEFAULT_CONFIG,
      dispatch: dispatchFromEngine
    });
  } catch (err) {
    engine = null;
    console.error('[openvm] createOpenVM gagal:', err);
    showEngineErrorPage(win, err);
    return;
  }
  flushUiToEngine();
}

/* ------------------------------------------------------------ lifecycle */

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (mainWin && !mainWin.isDestroyed()) {
      if (mainWin.isMinimized()) mainWin.restore();
      mainWin.show();
      mainWin.focus();
    }
  });

  app.whenReady().then(async () => {
    app.setAppUserModelId(APP_ID);

    /* UI→engine IPC. Every message is re-validated through the shared pure
     * protocol module before it reaches the engine. */
    ipcMain.on('openvm-to-engine', (_event, raw) => {
      if (typeof raw !== 'string') return;
      let obj;
      try {
        obj = JSON.parse(raw);
      } catch {
        return;
      }
      let encoded;
      try {
        encoded = encodeUiMessage(obj);
      } catch (err) {
        console.warn('[openvm] pesan UI tidak valid, diabaikan:', err && err.message);
        return;
      }
      engineSend(encoded);
    });

    const win = createWindow();
    await startEngine(win);
  });

  app.on('activate', () => {
    /* macOS only in practice; the engine keeps running across window reloads. */
    if (BrowserWindow.getAllWindows().length === 0) {
      const win = createWindow();
      flushEngineToUi();
      void win;
    }
  });

  app.on('window-all-closed', () => {
    if (process.platform !== 'darwin') app.quit();
  });

  app.on('before-quit', () => {
    if (stopping) return;
    stopping = true;
    try {
      if (engine && typeof engine.stop === 'function') engine.stop();
    } catch {
      /* best-effort shutdown */
    }
  });
}
