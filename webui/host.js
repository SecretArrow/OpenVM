/* OpenVM shared web UI — host adapter + engine→UI dispatch entry point.
 *
 * Loaded FIRST so that window.__openvmDispatch exists before any engine or
 * native code can call it. Messages that arrive before the UI modules have
 * registered their handlers are buffered and replayed on markReady().
 *
 * Contract (SPEC §2 bridge protocol):
 *   engine→UI: window.__openvmDispatch(msgJsonString)  — called by native/main
 *   UI→engine: window.__openvmSend(msgObject)          — routed to host adapter
 *
 * Host detection order:
 *   1. window.OpenVMHost.postFromWeb(String) — Android @JavascriptInterface
 *   2. window.openvmDesktop.send(String)     — Electron preload contextBridge
 *   3. otherwise                             — no-op (Node/browser test harness)
 */
(function () {
  'use strict';

  var handlers = Object.create(null);
  var pending = [];
  var routingReady = false;

  function route(msg) {
    var fns = handlers[msg.t];
    if (!fns) return;
    for (var i = 0; i < fns.length; i++) {
      try {
        fns[i](msg);
      } catch (err) {
        console.error('[openvm] handler gagal untuk pesan t=' + msg.t, err);
      }
    }
  }

  /* Engine→UI entry point (global contract). Native Android code calls this
   * directly (evaluateJavascript); the Electron main process messages are
   * piped here by the onEvent subscription at the bottom of this file. */
  window.__openvmDispatch = function (msgJsonString) {
    var msg = null;
    try {
      msg = JSON.parse(msgJsonString);
    } catch (err) {
      return;
    }
    if (!msg || typeof msg !== 'object' || typeof msg.t !== 'string') return;
    if (!routingReady) {
      pending.push(msg);
      if (pending.length > 500) pending.shift();
      return;
    }
    route(msg);
  };

  /* UI-side registration surface for the other webui modules. */
  window.__openvmUI = {
    on: function (type, fn) {
      if (typeof type !== 'string' || typeof fn !== 'function') return;
      if (!handlers[type]) handlers[type] = [];
      handlers[type].push(fn);
    },
    markReady: function () {
      if (routingReady) return;
      routingReady = true;
      var queued = pending.splice(0, pending.length);
      for (var i = 0; i < queued.length; i++) route(queued[i]);
    }
  };

  function detectHost() {
    if (window.OpenVMHost && typeof window.OpenVMHost.postFromWeb === 'function') {
      return {
        kind: 'android',
        sendString: function (s) {
          window.OpenVMHost.postFromWeb(s);
        }
      };
    }
    if (window.openvmDesktop && typeof window.openvmDesktop.send === 'function') {
      return {
        kind: 'desktop',
        sendString: function (s) {
          window.openvmDesktop.send(s);
        }
      };
    }
    /* Node / Electron-main test harness or a plain browser preview:
     * there is no engine attached, sending is a no-op. */
    return {
      kind: 'none',
      sendString: function () {}
    };
  }

  var host = detectHost();

  /* UI→engine send path. Takes a plain object, serializes once, hands the
   * JSON string to the host adapter. Returns true when handed off. */
  window.__openvmSend = function (msgObj) {
    var s;
    try {
      s = JSON.stringify(msgObj);
    } catch (err) {
      return false;
    }
    try {
      host.sendString(s);
      return true;
    } catch (err) {
      console.error('[openvm] gagal mengirim pesan ke host', err);
      return false;
    }
  };

  /* Descriptor for tests / debugging. */
  window.__openvmHost = {
    kind: host.kind,
    send: window.__openvmSend,
    dispatch: window.__openvmDispatch
  };

  /* Desktop renderer: the preload bridge pushes every main-process message
   * into the same dispatch entry point used on Android. */
  if (host.kind === 'desktop' && typeof window.openvmDesktop.onEvent === 'function') {
    window.openvmDesktop.onEvent(function (msgJsonString) {
      window.__openvmDispatch(msgJsonString);
    });
  }
})();
