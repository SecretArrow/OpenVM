/* OpenVM shared web UI — status chips + small inline log line.
 *
 * UI rule (user requirement): NO snackbar, NO toast, NO dialog. All status
 * output goes into the chips row and the single inline log line only.
 *
 * Test surface: window.__openvmStatus (snapshot / update / setComponentVersion).
 */
(function () {
  'use strict';

  var chipStatus = document.getElementById('chip-status');
  var logline = document.getElementById('logline');
  var badges = {
    'python3': document.getElementById('badge-python3'),
    'opencode': document.getElementById('badge-opencode'),
    'agent-browser': document.getElementById('badge-agent-browser')
  };

  var CHIP_LABEL = {
    unknown: 'Menunggu\u2026',
    booting: 'Booting\u2026',
    running: 'Berjalan',
    stopped: 'Berhenti',
    error: 'Galat'
  };

  var state = {
    state: 'unknown',
    progress: null,
    message: '',
    lastLogLine: '',
    components: {}, /* name -> version string, once known */
    updatedAt: null
  };

  function chipClassFor(s) {
    return 'chip chip-' + (Object.prototype.hasOwnProperty.call(CHIP_LABEL, s) ? s : 'unknown');
  }

  function renderStatus() {
    if (!chipStatus) return;
    var label = Object.prototype.hasOwnProperty.call(CHIP_LABEL, state.state)
      ? CHIP_LABEL[state.state]
      : CHIP_LABEL.unknown;
    if (state.state === 'booting' && typeof state.progress === 'number') {
      label = 'Booting ' + Math.round(state.progress) + '%';
    }
    chipStatus.textContent = label;
    chipStatus.className = chipClassFor(state.state);
    chipStatus.title = state.message || label;
  }

  function renderLog() {
    if (!logline) return;
    var line = state.lastLogLine || '';
    logline.textContent = line.length > 300 ? line.slice(0, 300) + '\u2026' : line;
    logline.title = line;
  }

  /* Component versions become known from engine log lines such as
   * "python3 3.12.1 siap" or "opencode v2.4.6". Badges stay hidden until a
   * version is actually seen — nothing is ever invented here. */
  var VERSION_RE = /(^|[\s(:["'])(python3|opencode|agent-browser)\s+v?([0-9]+\.[0-9]+(?:\.[0-9]+)*)/i;

  function scanComponents(line) {
    if (typeof line !== 'string') return;
    var m = VERSION_RE.exec(line);
    if (m) setComponentVersion(m[2].toLowerCase(), m[3]);
  }

  function setComponentVersion(name, version) {
    if (typeof name !== 'string' || typeof version !== 'string') return;
    if (!Object.prototype.hasOwnProperty.call(badges, name)) return;
    state.components[name] = version;
    var el = badges[name];
    if (el) {
      el.textContent = name + ' ' + version;
      el.classList.remove('hidden');
    }
  }

  function handleStatus(msg) {
    state.updatedAt = Date.now();
    if (typeof msg.state === 'string') state.state = msg.state;
    if (typeof msg.progress === 'number') state.progress = msg.progress;
    if (typeof msg.message === 'string' && msg.message) {
      state.message = msg.message;
      state.lastLogLine = msg.message;
      renderLog();
    }
    renderStatus();
  }

  function handleLog(msg) {
    if (typeof msg.line !== 'string') return;
    state.lastLogLine = msg.line;
    state.updatedAt = Date.now();
    renderLog();
    scanComponents(msg.line);
  }

  window.__openvmUI.on('status', handleStatus);
  window.__openvmUI.on('log', handleLog);

  function snapshot() {
    return {
      state: state.state,
      progress: state.progress,
      message: state.message,
      lastLogLine: state.lastLogLine,
      components: Object.assign({}, state.components),
      updatedAt: state.updatedAt
    };
  }

  /* Test surface (engine/Android JVM tests mirror the codec; this object lets
   * browser-level tests drive and inspect the chip state machine). */
  window.__openvmStatus = {
    update: function (msg) {
      if (!msg || typeof msg !== 'object') return null;
      if (msg.t === 'status') {
        handleStatus(msg);
        return snapshot();
      }
      if (msg.t === 'log') {
        handleLog(msg);
        return snapshot();
      }
      return null;
    },
    setComponentVersion: setComponentVersion,
    snapshot: snapshot
  };

  renderStatus();
})();
