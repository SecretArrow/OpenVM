// OpenVM engine — WebView/browser entry (Android app, desktop webui).
//
// Wires the host-agnostic core to unkernel's browser runtime: networking via
// wispBackend() (the Android app runs an in-app Wisp proxy on 127.0.0.1), the
// kernel WebAssembly from config "vm.kernelUrl" (default: the bundle next to
// the engine), and the guest image from config "vm.distroUrl" or from bytes
// provided at boot (the APK ships openvm-distro.erofs as an asset). The
// interactive shell uses spawnPty()/attachPty() on the instance's vsock.

import {
  attachPty,
  createKernel,
  spawnPty,
  wispBackend,
} from "unkernel/web";

import { OpenVMEngine, bytesBlockDevice } from "./core.mjs";

/**
 * Create the WebView/browser engine.
 *
 * @param {object} [options]
 * @param {object} [options.config] partial engine config overlay
 * @param {(msg: object) => void} [options.send] engine→UI message sink
 * @param {(line: string) => void} [options.log] engine log sink
 * @returns {OpenVMEngine}
 */
export function createWebEngine({ config, send, log } = {}) {
  return new OpenVMEngine({
    platform: "web",
    config: { "net.mode": "wisp", ...config },
    send,
    log,
    kernelFactory: (opts, engineConfig) => {
      const kernelUrl = engineConfig["vm.kernelUrl"];
      return createKernel(kernelUrl ? { ...opts, kernel: kernelUrl } : opts);
    },
    netBackendFactory: (engineConfig) =>
      wispBackend(engineConfig["net.wispUrl"], {
        log: (msg) => log?.(`[wisp] ${msg}`),
      }),
    distroResolver: async (descriptor, engineConfig) => {
      switch (descriptor.kind) {
        case "url":
          return descriptor.source;
        case "bytes":
          return bytesBlockDevice(descriptor.bytes);
        case "release": {
          const url = engineConfig["vm.distroUrl"];
          if (!url) {
            throw new Error(
              "vm.distroUrl must be configured on the web platform (there is no fetchDistro in a browser)",
            );
          }
          return url;
        }
        case "path":
          throw new Error(
            "host file paths are not a distro source on the web platform; use vm.distroUrl or distro bytes",
          );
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
 * Contract entry for host applications (used by the Android WebView bootstrap).
 * The host passes dispatch(msgJsonString); UI→engine traffic goes through
 * handle.send(rawJsonText). Unlike the Node entry this does NOT boot by
 * default — the host applies its config (kernelUrl/distroUrl/wispUrl) and
 * calls handle.boot({ name: "openvm" }) itself.
 *
 * @param {object} [options]
 * @param {object} [options.config] config overlay (normalized by core.mjs)
 * @param {(msgJsonString: string) => void} [options.dispatch] engine→UI sink
 * @param {(line: string) => void} [options.log] engine log sink
 * @param {string} [options.distro] registry name to boot (default "openvm")
 * @param {boolean} [options.autoBoot] boot immediately (default false)
 * @returns {{ engine: OpenVMEngine, send: (raw: string) => boolean,
 *             boot: (o?: object) => Promise<object>, exec: (f: string, a?: string[]) => Promise<object>,
 *             stop: (reason?: string) => Promise<void> }}
 */
export function createOpenVM({ config, dispatch, log, distro = "openvm", autoBoot = false } = {}) {
  const engine = createWebEngine({
    config,
    send: (msg) => dispatch?.(JSON.stringify(msg)),
    log,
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
  spawnPty,
  wispBackend,
};
