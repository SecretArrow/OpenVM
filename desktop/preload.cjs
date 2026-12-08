/* OpenVM desktop — preload bridge.
 *
 * Exposes ONLY the message-passing surface to the renderer (shared webui).
 * No Node APIs, no ipcRenderer handle leakage: the exposed functions take
 * plain strings/callbacks only.
 */
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('openvmDesktop', {
  /* UI→engine: raw JSON string; the main process validates it. */
  send: (msg) => ipcRenderer.send('openvm-to-engine', msg),
  /* engine→UI: callback receives each raw JSON string from the main process. */
  onEvent: (cb) => {
    if (typeof cb !== 'function') return;
    ipcRenderer.on('openvm-from-engine', (_event, msg) => cb(msg));
  }
});
