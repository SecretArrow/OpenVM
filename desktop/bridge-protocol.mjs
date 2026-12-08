/* OpenVM desktop — shared bridge protocol helpers.
 *
 * PURE module: no Electron import, no Node-only APIs beyond URL. Imported by
 * main.mjs and unit-tested directly in test/unit/protocol.test.mjs.
 *
 * Mirrors the bridge protocol of engine/src/core.mjs (SPEC §2):
 *   UI→engine:  {"t":"input","data":"…"} | {"t":"resize","cols","rows"} |
 *               {"t":"exec","file","args"} | {"t":"config","config":{…}} |
 *               {"t":"stop"} | {"t":"ping"}
 *   engine→UI:  {"t":"out","data":"<base64 utf8>"} | {"t":"exit","code":n} |
 *               {"t":"status","state":"booting|running|stopped|error",
 *                "progress":0-100,"message":"…"} | {"t":"log","line":"…"} |
 *               {"t":"pong"} | {"t":"ready"} | {"t":"config","config":{…}}
 */

export const UI_TO_ENGINE_TYPES = ['input', 'resize', 'exec', 'config', 'stop', 'ping'];
export const ENGINE_TO_UI_TYPES = ['out', 'exit', 'status', 'log', 'pong', 'ready', 'config'];
export const STATUS_STATES = ['booting', 'running', 'stopped', 'error'];

/* Engine default config (SPEC §2). net.mode is fixed per platform, so the
 * desktop default is the node backend. */
export const DEFAULT_CONFIG = {
  vm: { ramMiB: 512, cpus: 1 },
  net: { mode: 'direct' },
  agentbrowser: { endpoint: 'http://127.0.0.1:9223' },
  ui: { fontSize: 14 },
  behavior: { autoStartOnBoot: false, keepScreenOn: false }
};

/* Validation limits. cpus 1..4 and fontSize 12..20 are pinned in SPEC §2;
 * ramMiB bounds are a desktop+webui assumption (SPEC pins only default 512)
 * and are kept identical in webui/settings.js. */
export const CONFIG_LIMITS = {
  ramMiBMin: 128,
  ramMiBMax: 8192,
  cpusMin: 1,
  cpusMax: 4,
  fontSizeMin: 12,
  fontSizeMax: 20,
  maxInputLength: 1_000_000,
  maxExecFileLength: 4096,
  maxExecArgs: 256
};

const BASE64_RE = /^[A-Za-z0-9+/=_-]*$/;

function isPlainObject(v) {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

function isInt(v) {
  return typeof v === 'number' && Number.isInteger(v);
}

function isHttpUrl(v) {
  if (typeof v !== 'string' || v.length === 0 || v.length > 2048) return false;
  try {
    const u = new URL(v);
    return u.protocol === 'http:' || u.protocol === 'https:';
  } catch {
    return false;
  }
}

/* Mirror of the engine config validation rules. Sections may be absent
 * (partial merge updates are allowed); present values must satisfy the
 * pinned ranges/types. Unknown keys are tolerated. */
export function isValidConfig(config) {
  if (!isPlainObject(config)) return false;

  if (config.vm !== undefined) {
    if (!isPlainObject(config.vm)) return false;
    const { ramMiB, cpus } = config.vm;
    if (
      ramMiB !== undefined &&
      (!isInt(ramMiB) ||
        ramMiB < CONFIG_LIMITS.ramMiBMin ||
        ramMiB > CONFIG_LIMITS.ramMiBMax)
    ) {
      return false;
    }
    if (
      cpus !== undefined &&
      (!isInt(cpus) || cpus < CONFIG_LIMITS.cpusMin || cpus > CONFIG_LIMITS.cpusMax)
    ) {
      return false;
    }
  }

  if (config.net !== undefined) {
    if (!isPlainObject(config.net)) return false;
    if (config.net.mode !== undefined && typeof config.net.mode !== 'string') return false;
  }

  if (config.agentbrowser !== undefined) {
    if (!isPlainObject(config.agentbrowser)) return false;
    if (
      config.agentbrowser.endpoint !== undefined &&
      !isHttpUrl(config.agentbrowser.endpoint)
    ) {
      return false;
    }
  }

  if (config.ui !== undefined) {
    if (!isPlainObject(config.ui)) return false;
    const { fontSize } = config.ui;
    if (
      fontSize !== undefined &&
      (!isInt(fontSize) ||
        fontSize < CONFIG_LIMITS.fontSizeMin ||
        fontSize > CONFIG_LIMITS.fontSizeMax)
    ) {
      return false;
    }
  }

  if (config.behavior !== undefined) {
    if (!isPlainObject(config.behavior)) return false;
    for (const key of ['autoStartOnBoot', 'keepScreenOn']) {
      if (config.behavior[key] !== undefined && typeof config.behavior[key] !== 'boolean') {
        return false;
      }
    }
  }

  return true;
}

/* Validate a UI→engine message and encode it to the canonical JSON string.
 * Throws TypeError on any protocol violation; returns the exact JSON the
 * engine expects (only the protocol-relevant fields are kept). */
export function encodeUiMessage(msg) {
  if (!isPlainObject(msg)) {
    throw new TypeError('ui message must be a plain object');
  }
  if (!UI_TO_ENGINE_TYPES.includes(msg.t)) {
    throw new TypeError(`unknown ui message type: ${JSON.stringify(msg.t)}`);
  }

  switch (msg.t) {
    case 'input': {
      if (typeof msg.data !== 'string') {
        throw new TypeError('"input" requires a string "data"');
      }
      if (msg.data.length > CONFIG_LIMITS.maxInputLength) {
        throw new TypeError('"input" data exceeds the size limit');
      }
      return JSON.stringify({ t: 'input', data: msg.data });
    }
    case 'resize': {
      const ok =
        isInt(msg.cols) &&
        isInt(msg.rows) &&
        msg.cols >= 1 &&
        msg.cols <= 1000 &&
        msg.rows >= 1 &&
        msg.rows <= 1000;
      if (!ok) {
        throw new TypeError('"resize" requires integer "cols"/"rows" in 1..1000');
      }
      return JSON.stringify({ t: 'resize', cols: msg.cols, rows: msg.rows });
    }
    case 'exec': {
      if (typeof msg.file !== 'string' || msg.file.length === 0) {
        throw new TypeError('"exec" requires a non-empty string "file"');
      }
      if (msg.file.length > CONFIG_LIMITS.maxExecFileLength) {
        throw new TypeError('"exec" file name exceeds the size limit');
      }
      const args = msg.args === undefined ? [] : msg.args;
      if (!Array.isArray(args) || !args.every((a) => typeof a === 'string')) {
        throw new TypeError('"exec" requires "args" to be an array of strings');
      }
      if (args.length > CONFIG_LIMITS.maxExecArgs) {
        throw new TypeError('"exec" has too many arguments');
      }
      return JSON.stringify({ t: 'exec', file: msg.file, args });
    }
    case 'config': {
      if (!isValidConfig(msg.config)) {
        throw new TypeError('"config" requires a valid config object');
      }
      return JSON.stringify({ t: 'config', config: msg.config });
    }
    case 'stop':
    case 'ping':
      return JSON.stringify({ t: msg.t });
    default:
      throw new TypeError('unreachable ui message type');
  }
}

/* Parse and validate an engine→UI JSON string. Returns a normalized object
 * (only protocol fields, never arbitrary extra fields from the engine side)
 * or null when the message is malformed. Never throws. */
export function parseEngineMessage(raw) {
  if (typeof raw !== 'string') return null;

  let msg;
  try {
    msg = JSON.parse(raw);
  } catch {
    return null;
  }
  if (!isPlainObject(msg) || !ENGINE_TO_UI_TYPES.includes(msg.t)) return null;

  switch (msg.t) {
    case 'out': {
      if (typeof msg.data !== 'string' || !BASE64_RE.test(msg.data)) return null;
      return { t: 'out', data: msg.data };
    }
    case 'exit': {
      if (!isInt(msg.code)) return null;
      return { t: 'exit', code: msg.code };
    }
    case 'status': {
      if (!STATUS_STATES.includes(msg.state)) return null;
      const out = { t: 'status', state: msg.state };
      if (msg.progress !== undefined) {
        if (typeof msg.progress !== 'number' || msg.progress < 0 || msg.progress > 100) {
          return null;
        }
        out.progress = msg.progress;
      }
      if (msg.message !== undefined) {
        if (typeof msg.message !== 'string') return null;
        out.message = msg.message;
      }
      return out;
    }
    case 'log': {
      if (typeof msg.line !== 'string') return null;
      return { t: 'log', line: msg.line };
    }
    case 'config': {
      if (!isPlainObject(msg.config)) return null;
      return { t: 'config', config: msg.config };
    }
    case 'pong':
    case 'ready':
      return { t: msg.t };
    default:
      return null;
  }
}
