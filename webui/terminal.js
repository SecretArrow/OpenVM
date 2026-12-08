/* OpenVM shared web UI — xterm terminal wiring.
 *
 * - "out"   → base64-decode (UTF-8, streaming) → term.write. Remote content is
 *             only ever written to the terminal; it is NEVER eval'd.
 * - "ready" → banner "OpenVM siap — Linux 7.3.8 (aarch64)".
 * - input   → {"t":"input","data":…} (xterm sends "\r" on Enter; lone "\n"
 *             from paste is normalized to "\r" for the guest PTY).
 * - resize  → FitAddon + {"t":"resize","cols","rows"}, including Android
 *             keyboard via visualViewport listeners.
 * - quick command row → {"t":"exec","file","args"}.
 *
 * Vendor files are expected at ./vendor/xterm.js + ./vendor/xterm.css +
 * ./vendor/xterm-addon-fit.js (provided by CI). If they are missing the
 * failure is shown as an inline banner inside the terminal area.
 */
(function () {
  'use strict';

  var STORE_KEY = 'openvm.settings.v1';

  var termHost = document.getElementById('term-container');
  var vendorError = document.getElementById('vendor-error');

  var term = null;
  var fitAddon = null;
  /* Streaming decoder: handles UTF-8 sequences split across "out" chunks. */
  var decoder = new TextDecoder('utf-8');

  function logLine(text) {
    var el = document.getElementById('logline');
    if (el) {
      el.textContent = text;
      el.title = text;
    }
  }

  function showVendorError(missing) {
    if (!vendorError) return;
    vendorError.hidden = false;
    vendorError.textContent =
      'Gagal memuat pustaka terminal (' + missing + '). Berkas vendor xterm ' +
      'tidak ditemukan di ./vendor/. Terminal tidak dapat dijalankan, namun ' +
      'chip status dan panel pengaturan tetap berfungsi.';
    logLine('Pustaka terminal tidak termuat: ' + missing);
  }

  function base64ToBytes(b64) {
    var bin = atob(b64);
    var bytes = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return bytes;
  }

  function writeOut(b64) {
    var text;
    try {
      text = decoder.decode(base64ToBytes(b64), { stream: true });
    } catch (err) {
      logLine('Data keluaran tidak valid (bukan base64 yang sah).');
      return;
    }
    if (term) term.write(text);
  }

  function sendResize() {
    if (!term) return;
    window.__openvmSend({ t: 'resize', cols: term.cols, rows: term.rows });
  }

  function scheduleFit() {
    if (!fitAddon || !term) return;
    clearTimeout(scheduleFit._timer);
    scheduleFit._timer = setTimeout(function () {
      try {
        fitAddon.fit();
      } catch (err) {
        /* container temporarily has zero size (e.g. settings covering) */
      }
    }, 120);
  }

  function setFontSize(n) {
    if (!term) return;
    var v = Math.round(Number(n));
    if (isNaN(v)) v = 14;
    term.options.fontSize = Math.min(20, Math.max(12, v));
    scheduleFit();
  }

  function initTerminal() {
    var initialFont = 14;
    try {
      var raw = window.localStorage.getItem(STORE_KEY);
      if (raw) {
        var cfg = JSON.parse(raw);
        if (cfg && cfg.ui && typeof cfg.ui.fontSize === 'number') {
          initialFont = Math.min(20, Math.max(12, Math.round(cfg.ui.fontSize)));
        }
      }
    } catch (err) {
      /* ignore corrupt stored values */
    }

    term = new window.Terminal({
      fontFamily: 'ui-monospace, "Noto Sans Mono", "DejaVu Sans Mono", Consolas, monospace',
      fontSize: initialFont,
      cursorBlink: true,
      scrollback: 5000,
      convertEol: false,
      theme: {
        background: '#0b1020',
        foreground: '#e6e8f0',
        cursor: '#e6e8f0',
        selectionBackground: '#2b3a67'
      }
    });
    fitAddon = new window.FitAddon.FitAddon();
    term.loadAddon(fitAddon);
    term.open(termHost);
    try {
      fitAddon.fit();
    } catch (err) {
      /* zero-size container; a later resize event will fit */
    }

    term.onData(function (data) {
      /* xterm delivers "\r" for Enter; normalize lone "\n" (pasted text)
       * to "\r" because the guest line discipline expects CR. */
      var payload = data.replace(/\r\n/g, '\r').replace(/\n/g, '\r');
      window.__openvmSend({ t: 'input', data: payload });
    });
    term.onResize(function () {
      sendResize();
    });

    term.writeln('Menunggu mesin virtual\u2026');
    term.focus();
  }

  /* Pinned SPEC banner text. */
  function showReadyBanner() {
    if (!term) {
      logLine('OpenVM siap — Linux 7.3.8 (aarch64)');
      return;
    }
    term.write('\x1b[1;32mOpenVM siap\x1b[0m — Linux 7.3.8 (aarch64)\r\n');
  }

  /* Engine→UI message handlers. */
  window.__openvmUI.on('out', function (msg) {
    if (typeof msg.data === 'string') writeOut(msg.data);
  });
  window.__openvmUI.on('ready', function () {
    showReadyBanner();
  });
  window.__openvmUI.on('exit', function (msg) {
    var code = typeof msg.code === 'number' ? msg.code : '?';
    if (term) {
      term.write('\r\n\x1b[2m[Proses keluar dengan kode ' + code + ']\x1b[0m\r\n');
    }
  });
  window.__openvmUI.on('pong', function () {
    logLine('Terhubung ke mesin virtual.');
  });

  /* Quick command row → {"t":"exec"}. The button carries declarative
   * file/args data; nothing from the remote side can inject commands. */
  var quickbar = document.getElementById('quickbar');
  if (quickbar) {
    quickbar.addEventListener('click', function (ev) {
      var btn = ev.target && ev.target.closest ? ev.target.closest('.qbtn[data-file]') : null;
      if (!btn) return;
      var args = [];
      try {
        var parsed = JSON.parse(btn.getAttribute('data-args') || '[]');
        if (Array.isArray(parsed)) args = parsed.map(String);
      } catch (err) {
        args = [];
      }
      window.__openvmSend({ t: 'exec', file: btn.getAttribute('data-file'), args: args });
    });
  }

  var btnStop = document.getElementById('btn-stop');
  if (btnStop) {
    btnStop.addEventListener('click', function () {
      window.__openvmSend({ t: 'stop' });
      logLine('Perintah hentikan dikirim.');
    });
  }

  /* Resize sources: window resize, orientation change, and the Android
   * keyboard (visualViewport). All funnel into a debounced fit; the
   * term.onResize hook then reports {"t":"resize"} to the engine. */
  window.addEventListener('resize', scheduleFit);
  window.addEventListener('orientationchange', scheduleFit);
  if (window.visualViewport) {
    window.visualViewport.addEventListener('resize', scheduleFit);
    window.visualViewport.addEventListener('scroll', scheduleFit);
  }

  /* Access surface for settings.js. */
  window.__openvmTerminal = {
    setFontSize: setFontSize,
    fit: scheduleFit
  };

  /* Vendor presence check with a clear inline failure banner. */
  if (typeof window.Terminal === 'function') {
    if (window.FitAddon && typeof window.FitAddon.FitAddon === 'function') {
      initTerminal();
    } else {
      showVendorError('./vendor/xterm-addon-fit.js');
    }
  } else {
    showVendorError('./vendor/xterm.js');
  }

  /* Ask the engine to identify itself; the {"t":"pong"} reply confirms the
   * bridge is alive even before boot progress starts. */
  window.__openvmSend({ t: 'ping' });

  /* Enable engine→UI routing only now that every handler is registered. */
  window.__openvmUI.markReady();
})();
