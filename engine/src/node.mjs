// OpenVM engine — desktop/Node entry.
//
// Wires the host-agnostic core to unkernel's Node runtime: real TCP
// networking via directBackend(), distro images via fetchDistro(), and the
// interactive shell via spawnPty()/attachPty() on the instance's vsock.

import {
  attachPty,
  createKernel,
  directBackend,
  fetchDistro,
  spawnPty,
} from "unkernel/node";

import { OpenVMEngine, bytesBlockDevice } from "./core.mjs";

/**
 * Create the desktop engine.
 *
 * @param {object} [options]
 * @param {object} [options.config] partial engine config overlay
 * @param {(msg: object) => void} [options.send] engine→UI message sink
 * @param {(line: string) => void} [options.log] engine log sink
 * @param {string} [options.distroCacheDir] cache directory for fetchDistro()
 *     (default: unkernel's defaultCacheDir(), or $UNKERNEL_CACHE_DIR)
 * @param {string} [options.distroReleaseUrl] release directory for
 *     fetchDistro() (default: $OPENVM_RELEASE_URL, else $UNKERNEL_RELEASE_URL,
 *     else the pinned unkernel release)
 * @param {(p: object) => void} [options.onDistroProgress] download progress
 * @returns {OpenVMEngine}
 */
export function createNodeEngine({
  config,
  send,
  log,
  distroCacheDir,
  distroReleaseUrl,
  onDistroProgress,
} = {}) {
  const releaseUrl =
    distroReleaseUrl ??
    (typeof process !== "undefined" ? process.env.OPENVM_RELEASE_URL : undefined);
  return new OpenVMEngine({
    platform: "node",
    config: { "net.mode": "direct", ...config },
    send,
    log,
    kernelFactory: (opts) => createKernel(opts),
    netBackendFactory: () => directBackend(),
    distroResolver: async (descriptor) => {
      switch (descriptor.kind) {
        case "release":
          return fetchDistro(descriptor.name, {
            cacheDir: distroCacheDir,
            releaseUrl,
            onProgress: onDistroProgress,
          });
        case "path":
        case "url":
          return descriptor.source;
        case "bytes":
          return bytesBlockDevice(descriptor.bytes);
        default:
          throw new Error(`unsupported distro source: ${descriptor.kind}`);
      }
    },
    ptyFactory: (instance, opts) => {
      if (!instance.vsock) {
        throw new Error("guest has no vsock transport; cannot open a shell");
      }
      return spawnPty(instance.vsock, undefined, undefined, opts);
    },
    ptyAttacher: (instance, sessionId, opts) => {
      if (!instance.vsock) {
        throw new Error("guest has no vsock transport; cannot attach a session");
      }
      return attachPty(instance.vsock, sessionId, opts);
    },
  });
}

/**
 * Contract entry for host applications (used by desktop/main.mjs).
 *
 * @param {object} [options]
 * @param {object} [options.config] config overlay (flat dotted, nested groups,
 *     or Android-flat aliases — core.mjs normalizes all three)
 * @param {(msgJsonString: string) => void} [options.dispatch] engine→UI sink;
 *     receives each bridge message as its JSON text
 * @param {(line: string) => void} [options.log] engine log sink
 * @param {string} [options.distro] registry name to boot ("alpine" default;
 *     "openvm" needs a fetchable release or vm.distroUrl/distraPath override)
 * @param {boolean} [options.autoBoot] boot immediately (desktop passes no
 *     explicit boot call, so this defaults to true)
 * @returns {{ engine: OpenVMEngine, send: (raw: string) => boolean,
 *             boot: (o?: object) => Promise<object>, exec: (f: string, a?: string[]) => Promise<object>,
 *             stop: (reason?: string) => Promise<void> }}
 */
export function createOpenVM({
  config,
  dispatch,
  log,
  distro = "alpine",
  autoBoot = true,
  distroCacheDir,
  distroReleaseUrl,
  onDistroProgress,
} = {}) {
  const engine = createNodeEngine({
    config,
    send: (msg) => dispatch?.(JSON.stringify(msg)),
    log,
    distroCacheDir,
    distroReleaseUrl,
    onDistroProgress,
  });
  const handle = {
    engine,
    send: (raw) => engine.handleUiMessage(raw),
    boot: (overrides) => engine.boot(overrides),
    exec: (file, args) => engine.exec(file, args),
    stop: (reason) => engine.stop(reason),
  };
  if (autoBoot) {
    engine.boot({ name: distro }).catch(() => {
      // boot() already emitted the error status message before throwing
    });
  }
  return handle;
}

export {
  OpenVMEngine,
  attachPty,
  bytesBlockDevice,
  createKernel,
  directBackend,
  fetchDistro,
  spawnPty,
};
