# OpenVM engine

Shared, host-agnostic engine for OpenVM: it boots the unkernel VM
(Linux 7.3.8 / aarch64, WebAssembly) and talks to the UI over the OpenVM
bridge protocol. One core (`src/core.mjs`), two platform entries.

## Layout

```
src/core.mjs   config merge+validate, bridge codec, boot-status mapping,
               distro registry, OpenVMEngine class (dependency injection)
src/node.mjs   desktop/Node entry: unkernel/node, directBackend(), fetchDistro()
src/web.mjs    WebView/browser entry: unkernel/web, wispBackend(); kernel from
               config vm.kernelUrl, distro from vm.distroUrl or bytes
test/unit/     node:test unit tests (pure logic, no VM, no network)
test/e2e/      real-VM e2e (alpine; custom distro behind OPENVM_DISTRO_PATH)
```

## Usage (desktop / Node >= 24)

```js
import { createNodeEngine } from "@openvm/engine";

const engine = createNodeEngine({
  send: (msg) => hostTransport.send(JSON.stringify(msg)), // optional; else drainMessages()
  log: (line) => console.error(line),
  distroCacheDir: "/path/to/cache",   // default: unkernel defaultCacheDir()
});
await engine.boot();                  // downloads alpine once, boots, opens a shell
engine.handleUiMessage('{"t":"input","data":"uname -a\\n"}');
const r = await engine.exec("uname", ["-a"]);
await engine.stop();
```

Android (WebView): `import { createWebEngine } from "./openvm-engine.web.mjs"`;
the kernel wasm comes from `vm.kernelUrl` (set it to the bundled
`unkernel/unkernel.wasm` asset), the guest image from `vm.distroUrl`
(asset URL) or from bytes passed to `boot({ distroBytes })`. Networking goes
through the in-app Wisp proxy (`net.wispUrl`, default `ws://127.0.0.1:9224/`).

## Bridge protocol (SPEC section 2)

UI→engine: `{"t":"input","data":"…"}` `{"t":"resize","cols":n,"rows":n}`
`{"t":"exec","file":"…","args":[…]}` `{"t":"stop"}` `{"t":"ping"}`
`{"t":"config","config":{…}}` (extra pair: echoed back after applyConfig)

engine→UI: `{"t":"out","data":"<base64 utf8>"}` `{"t":"exit","code":n}`
(reply to `exec`; 128+signal when killed) `{"t":"status","state":…,"progress":…,"message":…}`
`{"t":"log","line":"…"}` `{"t":"pong"}` `{"t":"ready"}` (once after boot)
`{"t":"config","config":{…}}` (echo of the effective config)

VM termination is reported via `status` (`stopped`/`error`); `exit` is the
`exec` completion code. `out` carries the interactive shell's pty bytes.

## Config keys

`vm.ramMiB` (512, 64–8192), `vm.cpus` (1–4), `net.mode` (direct|wisp),
`net.wispUrl` (web), `vm.kernelUrl` / `vm.distroUrl` (web), `agentbrowser.endpoint`
(`http://127.0.0.1:9223`, exported to the guest as `OPENVM_AGENTBROWSER_ENDPOINT`),
`ui.fontSize` (12–20), `behavior.autoStartOnBoot`, `behavior.keepScreenOn`.
The engine echoes the effective config on every `config` message; `vm.*`/`net.*`
changes need a reboot (`engine.rebootNeeded`).

## Interactive shell (PTY)

At boot the engine spawns a login shell with
`spawnPty(instance.vsock, undefined, undefined, { cols: 80, rows: 24, term: "xterm-256color" })`
injected as `ptyFactory`; `pty.output` is pumped to the UI as `out` messages,
`input` writes to the pty, `resize` calls `pty.resize()`. When the shell exits
while the VM keeps running, a fresh shell is spawned automatically (limit 10
per boot). `engine.attachSession(id)` takes over a detachable session via
`attachPty(instance.vsock, id, …)` (snapshot restore path).

## Tests

```
npm test          # unit: node --test test/unit/
npm run test:e2e  # real alpine boot (fetchDistro into engine/.cache)
npm run lint      # eslint 9 flat config
npm run build     # esbuild bundles: dist/openvm-engine.{node,web}.mjs
```

E2E env: `OPENVM_SKIP_E2E=1` skips the alpine e2e; `OPENVM_RELEASE_URL`
overrides the release directory; `OPENVM_DISTRO_PATH=/abs/openvm-distro.erofs`
enables the custom-distro e2e (python3, opencode 2.4.6, agent-browser,
/etc/openvm/openvm-manifest.json).
