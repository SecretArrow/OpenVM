/* OpenVM shared web UI — settings panel.
 *
 * Collapsible inline section (NOT a modal dialog, per user requirement).
 * Edits the shared config keys (SPEC §2) and sends {"t":"config","config":…}
 * to the engine. Current values are rendered from the engine's {"t":"config"}
 * echo; if the host never answers, the values remain display-only.
 */
(function () {
  'use strict';

  var STORE_KEY = 'openvm.settings.v1';

  var btnSettings = document.getElementById('btn-settings');
  var panel = document.getElementById('settings');
  var fields = {
    ramMiB: document.getElementById('set-ram'),
    cpus: document.getElementById('set-cpus'),
    fontSize: document.getElementById('set-fontsize'),
    endpoint: document.getElementById('set-endpoint'),
    autoStartOnBoot: document.getElementById('set-autoboot'),
    keepScreenOn: document.getElementById('set-keepscreen')
  };
  var errBox = document.getElementById('settings-error');
  var btnApply = document.getElementById('btn-apply');

  /* Same limits as desktop/bridge-protocol.mjs (engine mirror). */
  var LIMITS = {
    ramMin: 128,
    ramMax: 8192,
    cpuMin: 1,
    cpuMax: 4,
    fontMin: 12,
    fontMax: 20
  };

  var wakeLock = null;

  function setLogLine(text) {
    var log = document.getElementById('logline');
    if (log) {
      log.textContent = text;
      log.title = text;
    }
  }

  function showError(text) {
    if (!errBox) return;
    if (text) {
      errBox.textContent = text;
      errBox.hidden = false;
    } else {
      errBox.textContent = '';
      errBox.hidden = true;
    }
  }

  /* Read the panel into the shared nested config shape. */
  function readDisplayConfig() {
    var ram = parseInt(fields.ramMiB.value, 10);
    var cpu = parseInt(fields.cpus.value, 10);
    var font = parseInt(fields.fontSize.value, 10);
    return {
      vm: {
        ramMiB: isNaN(ram) ? 512 : ram,
        cpus: isNaN(cpu) ? 1 : cpu
      },
      agentbrowser: {
        endpoint: fields.endpoint.value.trim() || 'http://127.0.0.1:9223'
      },
      ui: {
        fontSize: isNaN(font) ? 14 : font
      },
      behavior: {
        autoStartOnBoot: !!fields.autoStartOnBoot.checked,
        keepScreenOn: !!fields.keepScreenOn.checked
      }
    };
  }

  function renderConfig(cfg) {
    if (!cfg || typeof cfg !== 'object') return;
    if (cfg.vm && typeof cfg.vm.ramMiB === 'number') fields.ramMiB.value = String(cfg.vm.ramMiB);
    if (cfg.vm && typeof cfg.vm.cpus === 'number') fields.cpus.value = String(cfg.vm.cpus);
    if (cfg.ui && typeof cfg.ui.fontSize === 'number') fields.fontSize.value = String(cfg.ui.fontSize);
    if (cfg.agentbrowser && typeof cfg.agentbrowser.endpoint === 'string') {
      fields.endpoint.value = cfg.agentbrowser.endpoint;
    }
    if (cfg.behavior && typeof cfg.behavior.autoStartOnBoot === 'boolean') {
      fields.autoStartOnBoot.checked = cfg.behavior.autoStartOnBoot;
    }
    if (cfg.behavior && typeof cfg.behavior.keepScreenOn === 'boolean') {
      fields.keepScreenOn.checked = cfg.behavior.keepScreenOn;
    }
  }

  /* Display-only persistence so a reload keeps what the user typed, even
   * before (or without) an engine echo. Never treated as authoritative. */
  function persistDisplay(cfg) {
    try {
      window.localStorage.setItem(STORE_KEY, JSON.stringify(cfg));
    } catch (err) {
      /* storage unavailable: keep display-only in memory */
    }
  }

  function loadPersisted() {
    try {
      var raw = window.localStorage.getItem(STORE_KEY);
      if (raw) renderConfig(JSON.parse(raw));
    } catch (err) {
      /* ignore corrupt stored values */
    }
  }

  function applyFontSize(n) {
    if (window.__openvmTerminal && typeof window.__openvmTerminal.setFontSize === 'function') {
      window.__openvmTerminal.setFontSize(n);
    }
  }

  /* best-effort Screen Wake Lock (Android WebView / Chromium); silently
   * degrades — result is reported on the inline log line only. */
  function applyKeepScreenOn(on) {
    try {
      if (on && navigator.wakeLock && typeof navigator.wakeLock.request === 'function') {
        navigator.wakeLock.request('screen').then(function (lock) {
          wakeLock = lock;
          lock.addEventListener('release', function () {
            wakeLock = null;
          });
          setLogLine('Layar akan tetap menyala.');
        }).catch(function (err) {
          setLogLine('Layar menyala tidak tersedia: ' + (err && err.message ? err.message : 'tidak didukung'));
        });
      } else if (!on && wakeLock) {
        try {
          wakeLock.release();
        } catch (err) {
          /* already released */
        }
        wakeLock = null;
        setLogLine('Layar menyala dimatikan.');
      }
    } catch (err) {
      /* wake lock unsupported: ignore */
    }
  }

  function onApply() {
    var cfg = readDisplayConfig();
    if (cfg.vm.ramMiB < LIMITS.ramMin || cfg.vm.ramMiB > LIMITS.ramMax) {
      showError('RAM harus antara ' + LIMITS.ramMin + ' sampai ' + LIMITS.ramMax + ' MiB.');
      return;
    }
    if (cfg.vm.cpus < LIMITS.cpuMin || cfg.vm.cpus > LIMITS.cpuMax) {
      showError('Jumlah CPU harus antara ' + LIMITS.cpuMin + ' sampai ' + LIMITS.cpuMax + '.');
      return;
    }
    if (cfg.ui.fontSize < LIMITS.fontMin || cfg.ui.fontSize > LIMITS.fontMax) {
      showError('Ukuran font harus antara ' + LIMITS.fontMin + ' sampai ' + LIMITS.fontMax + '.');
      return;
    }
    try {
      var u = new URL(cfg.agentbrowser.endpoint);
      if (u.protocol !== 'http:' && u.protocol !== 'https:') {
        throw new Error('protokol');
      }
    } catch (err) {
      showError('Endpoint agent-browser harus berupa URL http(s) yang valid.');
      return;
    }
    showError('');
    renderConfig(cfg);
    persistDisplay(cfg);
    applyFontSize(cfg.ui.fontSize);
    applyKeepScreenOn(cfg.behavior.keepScreenOn);
    window.__openvmSend({ t: 'config', config: cfg });
    setLogLine('Pengaturan dikirim ke mesin virtual.');
  }

  function onToggle() {
    if (!panel) return;
    var willShow = panel.hidden;
    panel.hidden = !willShow;
    if (btnSettings) btnSettings.setAttribute('aria-expanded', willShow ? 'true' : 'false');
    if (!willShow && window.__openvmTerminal && typeof window.__openvmTerminal.fit === 'function') {
      window.__openvmTerminal.fit();
    }
  }

  /* Engine config echo → render current values (authoritative display). */
  window.__openvmUI.on('config', function (msg) {
    if (msg && msg.config && typeof msg.config === 'object') {
      renderConfig(msg.config);
      if (msg.config.ui && typeof msg.config.ui.fontSize === 'number') {
        applyFontSize(msg.config.ui.fontSize);
      }
      setLogLine('Konfigurasi mesin virtual diterima.');
    }
  });

  if (btnApply) btnApply.addEventListener('click', onApply);
  if (btnSettings) btnSettings.addEventListener('click', onToggle);

  loadPersisted();
})();
