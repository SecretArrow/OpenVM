// OpenVM shared engine core: host-agnostic logic only.
//
// This module must stay free of any `unkernel` and `node:*` imports so it can
// run unchanged on Node.js (desktop) and in the WebView (Android). The
// platform entries (src/node.mjs, src/web.mjs) import unkernel and inject
// their factories into OpenVMEngine.
//
// Sections: config, bridge codec, boot-status mapping, distro registry,
// in-memory block device for distro bytes, and the OpenVMEngine class.

// ---------------------------------------------------------------------------
// Config
// ---------------------------------------------------------------------------

/**
 * Engine configuration defaults (SPEC section 2, "Config keys").
 * Flat map of dotted keys to scalar values, shared verbatim with the Android
 * DataStore and the desktop settings.
 */
export const CONFIG_DEFAULTS = Object.freeze({
  "vm.ramMiB": 512,
  "vm.cpus": 1,
  "vm.kernelUrl": "",
  "vm.distroUrl": "",
  "net.mode": "direct",
  "net.wispUrl": "ws://127.0.0.1:9224/",
  "agentbrowser.endpoint": "http://127.0.0.1:9223",
  "ui.fontSize": 14,
  "behavior.autoStartOnBoot": false,
  "behavior.keepScreenOn": false,
});

// Value kinds used by CONFIG_SCHEMA.
const KIND_INT = "int";
const KIND_BOOL = "bool";
const KIND_ENUM = "enum";
const KIND_URL = "url"; // non-empty http(s)/ws(s) URL
const KIND_WS_URL = "wsurl"; // non-empty ws:// or wss:// URL
const KIND_URL_OR_EMPTY = "urlempty"; // "" or a http(s)/ws(s) URL

const URL_RE = /^(https?|wss?):\/\//i;
const WS_URL_RE = /^wss?:\/\//i;

/**
 * Validation schema per config key. Numbers are clamped into [min, max]
 * (with a warning); every other mismatch is an error.
 */
export const CONFIG_SCHEMA = Object.freeze({
  "vm.ramMiB": { kind: KIND_INT, min: 64, max: 8192 },
  "vm.cpus": { kind: KIND_INT, min: 1, max: 4 },
  "vm.kernelUrl": { kind: KIND_URL_OR_EMPTY },
  "vm.distroUrl": { kind: KIND_URL_OR_EMPTY },
  "net.mode": { kind: KIND_ENUM, values: ["direct", "wisp"] },
  "net.wispUrl": { kind: KIND_WS_URL },
  "agentbrowser.endpoint": { kind: KIND_URL },
  "ui.fontSize": { kind: KIND_INT, min: 12, max: 20 },
  "behavior.autoStartOnBoot": { kind: KIND_BOOL },
  "behavior.keepScreenOn": { kind: KIND_BOOL },
});

/** Keys that only take effect on the next boot (the engine cannot apply them live). */
export const CONFIG_REBOOT_KEYS = Object.freeze([
  "vm.ramMiB",
  "vm.cpus",
  "vm.kernelUrl",
  "vm.distroUrl",
  "net.mode",
  "net.wispUrl",
]);

function validateConfigValue(key, value) {
  const spec = CONFIG_SCHEMA[key];
  if (!spec) {
    return { ok: false, error: "unknown config key" };
  }
  switch (spec.kind) {
    case KIND_INT: {
      if (typeof value !== "number" || !Number.isInteger(value)) {
        return { ok: false, error: `expected an integer, got ${JSON.stringify(value)}` };
      }
      if (value < spec.min || value > spec.max) {
        const clamped = Math.min(spec.max, Math.max(spec.min, value));
        return { ok: true, value: clamped, clamped: true };
      }
      return { ok: true, value };
    }
    case KIND_BOOL:
      if (typeof value !== "boolean") {
        return { ok: false, error: `expected true or false, got ${JSON.stringify(value)}` };
      }
      return { ok: true, value };
    case KIND_ENUM:
      if (typeof value !== "string" || !spec.values.includes(value)) {
        return { ok: false, error: `expected one of ${spec.values.join(", ")}, got ${JSON.stringify(value)}` };
      }
      return { ok: true, value };
    case KIND_URL:
      if (typeof value !== "string" || !URL_RE.test(value)) {
        return { ok: false, error: `expected an http(s) or ws(s) URL, got ${JSON.stringify(value)}` };
      }
      return { ok: true, value };
    case KIND_WS_URL:
      if (typeof value !== "string" || !WS_URL_RE.test(value)) {
        return { ok: false, error: `expected a ws:// or wss:// URL, got ${JSON.stringify(value)}` };
      }
      return { ok: true, value };
    case KIND_URL_OR_EMPTY:
      if (typeof value !== "string" || (value !== "" && !URL_RE.test(value))) {
        return { ok: false, error: `expected an empty string or an http(s)/ws(s) URL, got ${JSON.stringify(value)}` };
      }
      return { ok: true, value };
    default:
      return { ok: false, error: "unsupported schema kind" };
  }
}

/**
 * Map one config patch onto the canonical flat dotted keys.
 *
 * Accepts THREE shapes so every client works unchanged:
 *  1. flat dotted keys            { "vm.ramMiB": 512 }              (canonical)
 *  2. nested groups               { vm: { ramMiB: 512 } }           (webui/desktop)
 *  3. Android-flat aliases        { ramMiB: 512, fontSize: 14, ... } (OpenVmConfig.toJson)
 *
 * Unknown keys pass through untouched so applyConfigPatch still reports them.
 */
const ANDROID_FLAT_ALIASES = Object.freeze({
  ramMiB: "vm.ramMiB",
  cpus: "vm.cpus",
  fontSize: "ui.fontSize",
  autoStartOnBoot: "behavior.autoStartOnBoot",
  keepScreenOn: "behavior.keepScreenOn",
  agentBrowserEndpoint: "agentbrowser.endpoint",
});

export function normalizeConfigPatch(patch) {
  if (!isPlainObjectValue(patch)) {
    return patch;
  }
  const out = {};
  for (const [key, value] of Object.entries(patch)) {
    if (value === undefined || value === null) {
      continue;
    }
    if (!key.includes(".") && Object.prototype.hasOwnProperty.call(ANDROID_FLAT_ALIASES, key)) {
      out[ANDROID_FLAT_ALIASES[key]] = value;
      continue;
    }
    if (key.includes(".")) {
      out[key] = value;
      continue;
    }
    if (isPlainObjectValue(value)) {
      // nested group: { vm: { ramMiB: 512 } } → { "vm.ramMiB": 512 }
      for (const [sub, subValue] of Object.entries(value)) {
        if (subValue === undefined || subValue === null) {
          continue;
        }
        const dotted = `${key}.${sub}`;
        if (Object.prototype.hasOwnProperty.call(CONFIG_SCHEMA, dotted)) {
          out[dotted] = subValue;
        } else if (Object.prototype.hasOwnProperty.call(ANDROID_FLAT_ALIASES, sub)) {
          out[ANDROID_FLAT_ALIASES[sub]] = subValue;
        } else {
          out[dotted] = subValue; // unknown: let validation report it
        }
      }
      continue;
    }
    out[key] = value; // scalar under a group name: validation reports it
  }
  return out;
}

/**
 * Inverse of normalizeConfigPatch for the UI echo: flat dotted keys → the
 * nested shape webui/settings.js renders ({ vm: {...}, ui: {...}, ... }).
 */
export function denormalizeConfig(flat) {
  const nested = {};
  for (const [key, value] of Object.entries(flat ?? {})) {
    if (!key.includes(".")) {
      continue;
    }
    const dot = key.indexOf(".");
    const group = key.slice(0, dot);
    const sub = key.slice(dot + 1);
    if (!nested[group]) {
      nested[group] = {};
    }
    nested[group][sub] = value;
  }
  return nested;
}

function isPlainObjectValue(v) {
  return typeof v === "object" && v !== null && !Array.isArray(v);
}

/**
 * Overlay `patch` on top of `current`: valid keys are applied (ints clamped),
 * invalid keys are reported and keep their previous value, unknown keys are
 * reported as warnings and dropped. Never mutates `current`. Nested-group and
 * Android-flat patches are normalized first (see normalizeConfigPatch).
 *
 * @returns {{ config: object, errors: string[], warnings: string[], changed: string[] }}
 */
export function applyConfigPatch(current, patch) {
  const base = current ?? CONFIG_DEFAULTS;
  const next = { ...base };
  const errors = [];
  const warnings = [];
  const changed = [];
  patch = normalizeConfigPatch(patch);
  if (typeof patch !== "object" || patch === null || Array.isArray(patch)) {
    errors.push("config patch must be an object");
    return { config: next, errors, warnings, changed };
  }
  for (const [key, value] of Object.entries(patch)) {
    if (value === undefined || value === null) {
      continue; // treat nullish as "not set" so partial UI payloads are safe
    }
    if (!Object.prototype.hasOwnProperty.call(CONFIG_SCHEMA, key)) {
      warnings.push(`${key}: unknown config key (dropped)`);
      continue;
    }
    const result = validateConfigValue(key, value);
    if (!result.ok) {
      errors.push(`${key}: ${result.error}`);
      continue;
    }
    if (result.clamped) {
      warnings.push(`${key}: value clamped to ${result.value}`);
    }
    if (next[key] !== result.value) {
      next[key] = result.value;
      changed.push(key);
    }
  }
  return { config: next, errors, warnings, changed };
}

/**
 * Validate a standalone config object against the defaults.
 * @returns {{ ok: boolean, config: object, errors: string[], warnings: string[] }}
 */
export function validateConfig(raw) {
  const result = applyConfigPatch(CONFIG_DEFAULTS, raw);
  return {
    ok: result.errors.length === 0,
    config: result.config,
    errors: result.errors,
    warnings: result.warnings,
  };
}

/**
 * Raw shallow merge of partial config layers over the defaults (no
 * validation). Useful for building platform defaults before validation.
 */
export function mergeConfig(...layers) {
  const out = { ...CONFIG_DEFAULTS };
  for (const layer of layers) {
    if (typeof layer !== "object" || layer === null || Array.isArray(layer)) {
      continue;
    }
    for (const [key, value] of Object.entries(layer)) {
      if (value !== undefined && value !== null) {
        out[key] = value;
      }
    }
  }
  return out;
}

// ---------------------------------------------------------------------------
// Bridge codec (SPEC section 2, "Bridge protocol")
// ---------------------------------------------------------------------------

/** Message types the UI may send to the engine. */
export const UI_MESSAGE_TYPES = Object.freeze(["input", "resize", "exec", "stop", "ping", "config"]);
/** Message types the engine sends to the UI. */
export const ENGINE_MESSAGE_TYPES = Object.freeze(["out", "exit", "status", "log", "pong", "ready", "config"]);

const STATUS_STATES = Object.freeze(["booting", "running", "stopped", "error"]);

const isString = (v) => typeof v === "string";
const isInt = (v) => typeof v === "number" && Number.isInteger(v);
const isPlainObject = (v) =>
  typeof v === "object" && v !== null && !Array.isArray(v);

/** True when `msg` is a well-formed UI→engine message. */
export function isUiMessage(msg) {
  if (!isPlainObject(msg)) {
    return false;
  }
  switch (msg.t) {
    case "input":
      return isString(msg.data);
    case "resize":
      return isInt(msg.cols) && msg.cols > 0 && isInt(msg.rows) && msg.rows > 0;
    case "exec":
      return (
        isString(msg.file) &&
        msg.file.length > 0 &&
        (msg.args === undefined ||
          (Array.isArray(msg.args) && msg.args.every(isString)))
      );
    case "stop":
    case "ping":
      return true;
    case "config":
      return isPlainObject(msg.config);
    default:
      return false;
  }
}

/** True when `msg` is a well-formed engine→UI message. */
export function isEngineMessage(msg) {
  if (!isPlainObject(msg)) {
    return false;
  }
  switch (msg.t) {
    case "out":
      return isString(msg.data);
    case "exit":
      return isInt(msg.code);
    case "status":
      return (
        STATUS_STATES.includes(msg.state) &&
        isInt(msg.progress) &&
        msg.progress >= 0 &&
        msg.progress <= 100 &&
        isString(msg.message)
      );
    case "log":
      return isString(msg.line);
    case "pong":
    case "ready":
      return true;
    case "config":
      return isPlainObject(msg.config);
    default:
      return false;
  }
}

/**
 * Decode a UI→engine message from its JSON text. Returns null for anything
 * malformed (never throws): the bridge must not crash on UI garbage.
 */
export function decodeMessage(text) {
  if (!isString(text)) {
    return null;
  }
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    return null;
  }
  return isUiMessage(parsed) ? parsed : null;
}

/**
 * Encode an engine→UI message to its JSON text. Throws TypeError on a
 * message that violates the protocol: emitting a broken message is an
 * engine bug and must be caught in development, not silently dropped.
 */
export function encodeMessage(msg) {
  if (!isEngineMessage(msg)) {
    throw new TypeError(`not a valid engine message: ${JSON.stringify(msg)}`);
  }
  return JSON.stringify(msg);
}

// --- base64 helpers (pure JS: identical on Node and in the browser) ---

const B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/** Encode bytes as standard base64 (with padding). */
export function base64Encode(bytes) {
  const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let out = "";
  let i = 0;
  for (; i + 2 < view.length; i += 3) {
    const n = (view[i] << 16) | (view[i + 1] << 8) | view[i + 2];
    out +=
      B64_ALPHABET[(n >> 18) & 63] +
      B64_ALPHABET[(n >> 12) & 63] +
      B64_ALPHABET[(n >> 6) & 63] +
      B64_ALPHABET[n & 63];
  }
  const rest = view.length - i;
  if (rest === 1) {
    const n = view[i] << 16;
    out += B64_ALPHABET[(n >> 18) & 63] + B64_ALPHABET[(n >> 12) & 63] + "==";
  } else if (rest === 2) {
    const n = (view[i] << 16) | (view[i + 1] << 8);
    out +=
      B64_ALPHABET[(n >> 18) & 63] +
      B64_ALPHABET[(n >> 12) & 63] +
      B64_ALPHABET[(n >> 6) & 63] +
      "=";
  }
  return out;
}

/** Decode standard base64 (padding and whitespace tolerated) to bytes. */
export function base64Decode(text) {
  if (!isString(text)) {
    throw new TypeError("base64 input must be a string");
  }
  // Only whitespace and padding are tolerated; anything else is invalid.
  const clean = text.replace(/[\s=]/g, "");
  const out = new Uint8Array(Math.floor((clean.length * 3) / 4));
  let acc = 0;
  let bits = 0;
  let p = 0;
  for (let i = 0; i < clean.length; i++) {
    const v = B64_ALPHABET.indexOf(clean[i]);
    if (v < 0) {
      throw new TypeError("invalid base64 character");
    }
    acc = (acc << 6) | v;
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      out[p++] = (acc >> bits) & 0xff;
    }
  }
  return out.subarray(0, p);
}

/**
 * Build an `out` message: raw text, or bytes already UTF-8.
 * The wire format carries base64-encoded UTF-8.
 */
export function encodeOut(textOrBytes) {
  const bytes = isString(textOrBytes)
    ? new TextEncoder().encode(textOrBytes)
    : textOrBytes;
  return { t: "out", data: base64Encode(bytes) };
}

/** Decode the `data` field of an `out` message back into text. */
export function decodeOutData(data) {
  return new TextDecoder().decode(base64Decode(data));
}

/** Build a `log` message (English log lines; the UI may translate). */
export function logMessage(line) {
  return { t: "log", line: String(line) };
}

/** Build a `status` message from a { state, progress, message } triple. */
export function statusMessage(status) {
  return { t: "status", state: status.state, progress: status.progress, message: status.message };
}

// ---------------------------------------------------------------------------
// Boot-status mapping
// ---------------------------------------------------------------------------

/** The four states of the bridge `status` message. */
export { STATUS_STATES as BOOT_STATUS_STATES };

/**
 * Map one unkernel BootProgress event to a bridge status while booting.
 * Progress climbs monotonically 0 → 90; the engine reports "running"/100
 * itself once the interactive shell is up. Returns null for unknown events.
 *
 * Stages (unkernel BootProgress): worker, download, compile, compiled,
 * memory, instantiate, start.
 */
export function bootProgressToStatus(progress) {
  if (!isPlainObject(progress) || !isString(progress.stage)) {
    return null;
  }
  const booting = (p, message) => ({ state: "booting", progress: p, message });
  const downloadBand = (what, lo, hi) => {
    const loaded = isInt(progress.loaded) ? progress.loaded : 0;
    const total = isInt(progress.total) ? progress.total : 0;
    const label = what === "initrd" ? "initramfs" : "kernel";
    if (progress.done) {
      return booting(hi, `Downloaded ${label}`);
    }
    if (total <= 0) {
      return booting(Math.round((lo + hi) / 2), `Downloading ${label}`);
    }
    const p = lo + Math.min(1, loaded / total) * (hi - lo);
    return booting(Math.round(p), `Downloading ${label}: ${loaded}/${total} bytes`);
  };
  switch (progress.stage) {
    case "worker":
      return booting(2, "Worker started");
    case "download":
      return progress.what === "initrd"
        ? downloadBand("initrd", 30, 35)
        : downloadBand("kernel", 3, 30);
    case "compile":
      return booting(38, "Compiling kernel");
    case "compiled": {
      const ms = isInt(progress.ms) ? progress.ms : 0;
      return booting(45, `Kernel compiled in ${ms} ms`);
    }
    case "memory": {
      const mib = isInt(progress.mib) ? progress.mib : 0;
      return booting(50, `Allocated ${mib} MiB of guest memory`);
    }
    case "instantiate":
      return booting(60, "Instantiating kernel");
    case "start":
      return booting(70, "Kernel started");
    default:
      return null;
  }
}

/**
 * Map an unkernel ExitResult to the terminal bridge status. halt/stopped are
 * a clean stop; panic/trap/fatal surface as errors.
 */
export function exitToStatus(exit) {
  const kind = isPlainObject(exit) && isString(exit.kind) ? exit.kind : "stopped";
  const code = isPlainObject(exit) && isInt(exit.code) ? exit.code : 0;
  const failed = kind === "panic" || kind === "trap" || kind === "fatal";
  const reason = isPlainObject(exit) && isString(exit.reason) && exit.reason ? `: ${exit.reason}` : "";
  return failed
    ? { state: "error", progress: 0, message: `VM error: ${kind} (code ${code})${reason}` }
    : { state: "stopped", progress: 0, message: `VM stopped (code ${code})${reason}` };
}

// ---------------------------------------------------------------------------
// Distro registry
// ---------------------------------------------------------------------------

/**
 * Known guest images. kind "release" means: fetched by name from the pinned
 * unkernel GitHub release on Node (fetchDistro); on the web the image must
 * be provided via vm.distroUrl or distro bytes instead.
 */
export const DISTRO_REGISTRY = Object.freeze({
  alpine: {
    name: "alpine",
    label: "Alpine Linux",
    kind: "release",
    description: "Minimal Alpine Linux aarch64 guest image from the unkernel release.",
  },
  debian: {
    name: "debian",
    label: "Debian GNU/Linux",
    kind: "release",
    description: "Debian aarch64 guest image from the unkernel release.",
  },
  openvm: {
    name: "openvm",
    label: "OpenVM",
    kind: "release",
    description: "OpenVM custom rootfs: opencode, agent-browser and python3 preinstalled.",
  },
});

/** Look up one registry entry, or undefined for an unknown name. */
export function getDistro(name) {
  return Object.prototype.hasOwnProperty.call(DISTRO_REGISTRY, name)
    ? DISTRO_REGISTRY[name]
    : undefined;
}

/** All registry entries as an array. */
export function listDistros() {
  return Object.values(DISTRO_REGISTRY);
}

/**
 * Resolve where the guest image comes from. Precedence: explicit bytes,
 * explicit URL, explicit host path, then the named registry entry.
 *
 * @param {string} name registry name (default "alpine")
 * @param {{ distroBytes?: Uint8Array|ArrayBuffer, distroUrl?: string,
 *           distroPath?: string, name?: string }} overrides
 * @returns {{ kind: "release"|"path"|"url"|"bytes", name: string, label?: string,
 *             source?: string, bytes?: Uint8Array } | null} null for an unknown name
 */
export function resolveDistroSource(name = "alpine", overrides = {}) {
  const opts = typeof overrides === "object" && overrides !== null ? overrides : {};
  const label = (entryName) => getDistro(entryName)?.label ?? entryName;
  const id = isString(opts.name) && opts.name ? opts.name : name;
  if (opts.distroBytes) {
    const bytes = opts.distroBytes instanceof Uint8Array
      ? opts.distroBytes
      : new Uint8Array(opts.distroBytes);
    return { kind: "bytes", name: id, label: label(id), bytes };
  }
  if (isString(opts.distroUrl) && opts.distroUrl) {
    return { kind: "url", name: id, label: label(id), source: opts.distroUrl };
  }
  if (isString(opts.distroPath) && opts.distroPath) {
    return { kind: "path", name: id, label: label(id), source: opts.distroPath };
  }
  const entry = getDistro(id);
  if (!entry) {
    return null;
  }
  return { kind: entry.kind, name: entry.name, label: entry.label };
}

// ---------------------------------------------------------------------------
// In-memory read-only block device (distro bytes on the web)
// ---------------------------------------------------------------------------

// unkernel BlockDevice flag F_RO (index.d.mts: F_RO = 1).
const F_RO = 1;

/**
 * Wrap raw image bytes as a read-only BlockDevice so they can be passed as
 * the `distro` source (DistroSource accepts BlockDevice, wrapped read-only
 * by unkernel). The buffer is zero-padded to a 512-byte multiple.
 */
export function bytesBlockDevice(bytes) {
  const src = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  const size = Math.ceil(src.length / 512) * 512;
  const data = size === src.length ? src : new Uint8Array(size);
  if (data !== src) {
    data.set(src);
  }
  return {
    size,
    flags: F_RO,
    readOnly: true,
    blockSize: 512,
    read(off, views) {
      for (const view of views) {
        if (off + view.length > size) {
          throw new Error("read past end of distro disk");
        }
        view.set(data.subarray(off, off + view.length));
        off += view.length;
      }
    },
    write() {
      throw new Error("distro disk is read-only");
    },
  };
}

// ---------------------------------------------------------------------------
// OpenVMEngine
// ---------------------------------------------------------------------------

const SHELL_COLS = 80;
const SHELL_ROWS = 24;
const SHELL_TERM = "xterm-256color";
const MAX_SHELL_RESPAWNS = 10;

/**
 * The shared OpenVM engine. Host-agnostic: every platform touchpoint is
 * injected via `deps`.
 *
 * deps:
 * - kernelFactory(opts, config) → Promise<kernelInstance>
 *     receives unkernel-shaped createKernel options (distro, net, cpus,
 *     memoryMiB, log, onProgress). Entries pass `createKernel` directly.
 * - netBackendFactory(config) → netBackend | undefined
 *     `directBackend()` on Node, `wispBackend(...)` on the web.
 * - distroResolver(descriptor, config) → Promise<DistroSource>
 *     maps a resolveDistroSource() descriptor to what createKernel's
 *     `distro` option accepts (path / URL / BlockDevice).
 * - ptyFactory(instance, opts) → Promise<Pty>          (interactive shell)
 *     entries pass spawnPty(instance.vsock, undefined, undefined, opts).
 * - ptyAttacher(instance, sessionId, opts) → Promise<Pty>
 *     entries pass attachPty(instance.vsock, sessionId, opts).
 * - config: partial config overlay on CONFIG_DEFAULTS
 * - send(msg): push engine→UI message objects to the host transport; when
 *     omitted, messages queue and the host pulls them with drainMessages().
 * - log(line): engine log sink (in addition to `log` bridge messages).
 */
export class OpenVMEngine {
  #deps;
  #config;
  #state;
  #instance;
  #pty;
  #queue;
  #stopping;
  #shellRespawns;
  #bootInProgress;
  #rebootNeeded;

  constructor(deps = {}) {
    const d = typeof deps === "object" && deps !== null ? deps : {};
    this.#deps = {
      platform: d.platform ?? "generic",
      kernelFactory: d.kernelFactory ?? null,
      netBackendFactory: d.netBackendFactory ?? null,
      distroResolver:
        d.distroResolver ?? (async (descriptor) => defaultDistroResolver(descriptor)),
      ptyFactory:
        d.ptyFactory ?? (async (instance, opts) => instance.spawn(undefined, undefined, opts)),
      ptyAttacher:
        d.ptyAttacher ?? (async (instance, sessionId, opts) => instance.attach(sessionId, opts)),
      send: typeof d.send === "function" ? d.send : null,
      log: typeof d.log === "function" ? d.log : null,
    };
    this.#config = applyConfigPatch(CONFIG_DEFAULTS, d.config).config;
    this.#state = "stopped";
    this.#instance = null;
    this.#pty = null;
    this.#queue = [];
    this.#stopping = false;
    this.#shellRespawns = 0;
    this.#bootInProgress = false;
    this.#rebootNeeded = false;
  }

  /** Platform label ("node", "web", "generic"). */
  get platform() {
    return this.#deps.platform;
  }

  /** Effective engine config (all keys, validated). */
  get config() {
    return { ...this.#config };
  }

  /** Current lifecycle state: "booting" | "running" | "stopped" | "error". */
  get state() {
    return this.#state;
  }

  /** True while a booted kernel instance is held. */
  get running() {
    return this.#state === "running" && this.#instance !== null;
  }

  /** True when config changes await the next boot (vm.* and net.* keys). */
  get rebootNeeded() {
    return this.#rebootNeeded;
  }

  /** The underlying kernel instance (unkernel KernelInstance), or null. */
  get kernel() {
    return this.#instance;
  }

  /** Pull queued engine→UI messages (used when no `send` was injected). */
  drainMessages() {
    const out = this.#queue;
    this.#queue = [];
    return out;
  }

  // --- outbound plumbing ---

  #emit(msg) {
    if (!isEngineMessage(msg)) {
      throw new TypeError(`refusing to emit an invalid engine message: ${JSON.stringify(msg)}`);
    }
    if (this.#deps.send) {
      this.#deps.send(msg);
    } else {
      this.#queue.push(msg);
    }
  }

  #log(line) {
    this.#deps.log?.(line);
    this.#emit(logMessage(line));
  }

  #status(state, progress, message) {
    this.#emit(statusMessage({ state, progress, message }));
  }

  #out(bytes) {
    this.#emit({ t: "out", data: base64Encode(bytes) });
  }

  // --- boot / lifecycle ---

  /**
   * Boot the VM. `overrides` (all optional): { name, distroPath, distroUrl,
   * distroBytes } to control the guest image. Resolves with the kernel
   * instance once the interactive shell is up and `ready` was emitted.
   */
  async boot(overrides = {}) {
    if (this.#bootInProgress) {
      throw new Error("boot already in progress");
    }
    if (this.#instance) {
      throw new Error("VM is already running; stop() it first");
    }
    this.#bootInProgress = true;
    this.#rebootNeeded = false;
    this.#shellRespawns = 0;
    this.#stopping = false;
    this.#state = "booting";
    this.#status("booting", 0, "Booting OpenVM");
    try {
      const descriptor = resolveDistroSource(overrides.name ?? "alpine", overrides);
      if (!descriptor) {
        throw new Error(`unknown distro: ${String(overrides.name)}`);
      }
      const distro = await this.#deps.distroResolver(descriptor, this.#config);
      const net = this.#deps.netBackendFactory
        ? await this.#deps.netBackendFactory(this.#config)
        : undefined;
      const opts = {
        distro,
        net,
        cpus: this.#config["vm.cpus"],
        memoryMiB: this.#config["vm.ramMiB"],
        log: (msg) => this.#log(`[kernel] ${msg}`),
        onProgress: (p) => {
          const status = bootProgressToStatus(p);
          if (status) {
            this.#status("booting", status.progress, status.message);
          }
        },
      };
      this.#log(`booting distro ${descriptor.name} (${descriptor.kind})`);
      const instance = await this.#deps.kernelFactory(opts, this.#config);
      this.#instance = instance;
      this.#watchExit(instance);
      this.#status("booting", 90, "Starting shell");
      await this.#openShell({ opts: shellOptions(this.#config) });
      this.#state = "running";
      this.#status("running", 100, "VM running");
      this.#emit({ t: "ready" });
      return instance;
    } catch (err) {
      this.#state = "error";
      this.#instance = null;
      this.#status("error", 0, `Boot failed: ${err?.message ?? String(err)}`);
      throw err;
    } finally {
      this.#bootInProgress = false;
    }
  }

  /**
   * Take over a detachable terminal session by id (snapshot restore path),
   * replacing the current shell pty.
   */
  async attachSession(sessionId, opts = {}) {
    if (!this.#instance) {
      throw new Error("VM is not running");
    }
    const pty = await this.#deps.ptyAttacher(this.#instance, sessionId, {
      ...shellOptions(this.#config),
      ...opts,
    });
    await this.#replacePty(pty);
    return pty;
  }

  /**
   * Run a program to completion. Resolves with { stdout, stderr, exitCode,
   * signal }. Rejects if the VM is not running or the binary is missing.
   */
  async exec(file, args = []) {
    if (!this.#instance || this.#state !== "running") {
      throw new Error("VM is not running");
    }
    return this.#instance.exec(file, args);
  }

  /** Stop the VM (clean engine-side stop; the guest is not asked to shut down). */
  async stop(reason = "stop requested") {
    if (!this.#instance) {
      this.#log(`stop ignored: ${reason} (no VM running)`);
      return;
    }
    if (this.#stopping) {
      return;
    }
    this.#stopping = true;
    const instance = this.#instance;
    this.#log(`stopping VM: ${reason}`);
    if (this.#pty) {
      try {
        await this.#pty.close();
      } catch {
        // the pty connection may already be gone with the kernel
      }
      this.#pty = null;
    }
    try {
      await instance.stop({ reason: `openvm: ${reason}` });
    } catch (err) {
      this.#log(`stop failed: ${err?.message ?? String(err)}`);
    }
  }

  /** Validate and apply a config patch; returns { config, errors, warnings, changed }. */
  applyConfig(patch) {
    const result = applyConfigPatch(this.#config, patch);
    this.#config = result.config;
    if (result.changed.some((key) => CONFIG_REBOOT_KEYS.includes(key))) {
      this.#rebootNeeded = true;
    }
    return result;
  }

  /**
   * Handle one raw UI→engine bridge message (JSON text). Malformed input is
   * logged, never thrown. Returns true when the message was understood.
   */
  handleUiMessage(text) {
    const msg = decodeMessage(text);
    if (!msg) {
      this.#log("ignored malformed bridge message");
      return false;
    }
    this.dispatchUiMessage(msg);
    return true;
  }

  /**
   * Dispatch an already-parsed UI→engine message. Unknown but well-formed
   * types are ignored with a log line (forward compatibility).
   */
  dispatchUiMessage(msg) {
    if (!isUiMessage(msg)) {
      this.#log("ignored malformed bridge message");
      return;
    }
    switch (msg.t) {
      case "input": {
        const target = this.#pty ?? this.#instance;
        if (!target) {
          this.#log("input ignored: VM is not running");
          break;
        }
        Promise.resolve(target.write(msg.data)).catch((err) =>
          this.#log(`input write failed: ${err?.message ?? String(err)}`),
        );
        break;
      }
      case "resize": {
        if (this.#pty) {
          this.#pty.resize(msg.cols, msg.rows);
        } else if (this.#instance) {
          this.#instance.resize(msg.cols, msg.rows);
        }
        break;
      }
      case "exec": {
        this.#runBridgeExec(msg.file, msg.args ?? []);
        break;
      }
      case "stop": {
        void this.stop("ui stop request");
        break;
      }
      case "ping": {
        this.#emit({ t: "pong" });
        break;
      }
      case "config": {
        const result = this.applyConfig(msg.config);
        this.#emit({ t: "config", config: denormalizeConfig(this.config) });
        if (result.errors.length > 0) {
          this.#log(`config rejected keys: ${result.errors.join("; ")}`);
        }
        if (result.warnings.length > 0) {
          this.#log(`config warnings: ${result.warnings.join("; ")}`);
        }
        if (this.#rebootNeeded) {
          this.#log("config applied; reboot the VM for vm/net changes to take effect");
        }
        break;
      }
      default:
        this.#log(`ignored unknown message type: ${String(msg.t)}`);
    }
  }

  // --- internals ---

  #runBridgeExec(file, args) {
    this.exec(file, args)
      .then((result) => {
        const code =
          result.exitCode ?? (result.signal != null ? 128 + result.signal : -1);
        this.#emit({ t: "exit", code });
      })
      .catch((err) => {
        this.#log(`exec ${file} failed: ${err?.message ?? String(err)}`);
        this.#emit({ t: "exit", code: -1 });
      });
  }

  async #openShell(mode) {
    if (!this.#instance) {
      throw new Error("VM is not running");
    }
    const pty = mode.attach
      ? await this.#deps.ptyAttacher(this.#instance, mode.attach, mode.opts)
      : await this.#deps.ptyFactory(this.#instance, mode.opts);
    this.#pty = pty;
    this.#log(`shell session open (pid ${pty.pid}, /dev/pts/${pty.pts})`);
    this.#pumpPty(pty);
    pty.ended.then(
      (end) => this.#onShellEnd(pty, end),
      () => this.#onShellEnd(pty, { type: "lost" }),
    );
    return pty;
  }

  async #replacePty(pty) {
    const old = this.#pty;
    this.#pty = pty;
    if (old && old !== pty) {
      try {
        await old.close();
      } catch {
        // already gone
      }
    }
    this.#log(`session attached (pid ${pty.pid}, /dev/pts/${pty.pts})`);
    this.#pumpPty(pty);
    pty.ended.then(
      (end) => this.#onShellEnd(pty, end),
      () => this.#onShellEnd(pty, { type: "lost" }),
    );
    return pty;
  }

  #pumpPty(pty) {
    const reader = pty.output.getReader();
    const pump = async () => {
      for (;;) {
        const { value, done } = await reader.read();
        if (done) {
          return;
        }
        this.#out(value);
      }
    };
    pump().catch((err) => this.#log(`pty output error: ${err?.message ?? String(err)}`));
  }

  #onShellEnd(pty, end) {
    if (this.#pty !== pty) {
      return; // a newer session replaced this one
    }
    this.#pty = null;
    const kind = end && typeof end.type === "string" ? end.type : "lost";
    this.#log(`shell session ended (${kind})`);
    if (this.#state !== "running" || this.#stopping) {
      return;
    }
    if (this.#shellRespawns >= MAX_SHELL_RESPAWNS) {
      this.#log("shell restart limit reached; reboot the VM to get a new shell");
      return;
    }
    this.#shellRespawns += 1;
    this.#openShell({ opts: shellOptions(this.#config) }).catch((err) =>
      this.#log(`shell restart failed: ${err?.message ?? String(err)}`),
    );
  }

  #watchExit(instance) {
    Promise.resolve(instance.exited).then(
      (exit) => {
        if (this.#instance !== instance) {
          return;
        }
        this.#instance = null;
        this.#stopping = false;
        const status = exitToStatus(exit);
        this.#state = status.state;
        this.#status(status.state, status.progress, status.message);
      },
      (err) => {
        if (this.#instance !== instance) {
          return;
        }
        this.#instance = null;
        this.#stopping = false;
        this.#state = "error";
        this.#status("error", 0, `VM exit unknown: ${err?.message ?? String(err)}`);
      },
    );
  }
}

function shellOptions(config) {
  return {
    cols: SHELL_COLS,
    rows: SHELL_ROWS,
    term: SHELL_TERM,
    env: {
      OPENVM_AGENTBROWSER_ENDPOINT: config["agentbrowser.endpoint"],
    },
  };
}

function defaultDistroResolver(descriptor) {
  if (descriptor.kind === "path" || descriptor.kind === "url") {
    return descriptor.source;
  }
  if (descriptor.kind === "bytes") {
    return bytesBlockDevice(descriptor.bytes);
  }
  throw new Error(
    `distro kind "${descriptor.kind}" needs a platform distroResolver (Node: fetchDistro; web: vm.distroUrl)`,
  );
}
