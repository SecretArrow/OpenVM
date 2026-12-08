// CI proof of the OpenVM wisp relay protocol (docs/WISP_BRIDGE.md §10):
// boots the REAL unkernel Alpine VM on Node 24 with
// net: wispBackend("ws://127.0.0.1:<mirrorPort>/") and asserts that guest
// TCP + TLS + server-side DNS all work through scripts/wisp-mirror.mjs —
// the Node twin of the Android WispServer.kt.
//
// Runs in CI (ci.yml engine job) and locally: node --test scripts/wisp-mirror.test.mjs
// Skipped when OPENVM_SKIP_E2E=1 or when the engine deps are not installed.

import test from "node:test";
import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";

import {
  createWispMirror,
  encodeWispFrame,
  parseWsFrame,
  OP_CONNECT,
  OP_DATA,
  OP_CONTINUE,
  OP_CLOSE,
} from "./wisp-mirror.mjs";

const ENGINE_DIR = path.dirname(fileURLToPath(new URL("../engine/package.json", import.meta.url)));
const UNKERNEL_ENTRY = path.join(ENGINE_DIR, "node_modules", "unkernel", "dist", "node.mjs");

const SKIP_REASON =
  process.env.OPENVM_SKIP_E2E === "1"
    ? "OPENVM_SKIP_E2E=1"
    : existsSync(UNKERNEL_ENTRY)
      ? false
      : "engine deps not installed (run npm ci in engine/)";

test("wisp frame helpers round-trip", () => {
  const payload = Buffer.from([1, 2, 3]);
  const frame = encodeWispFrame(OP_CONNECT, 7, payload);
  assert.equal(frame.readUInt8(0), OP_CONNECT);
  assert.equal(frame.readUInt32LE(1), 7);
  assert.deepEqual(frame.subarray(5), payload);

  const data = encodeWispFrame(OP_DATA, 1, Buffer.from("hello"));
  const parsed = parseWsFrame(encodeWsWrap(data), 0);
  assert.ok(parsed && !parsed.error);
  assert.equal(parsed.frame.opcode, 0x2);
  assert.deepEqual(parsed.frame.payload, data);
});

/** Wrap a payload in a minimal client-style masked WS binary frame. */
function encodeWsWrap(payload) {
  const mask = Buffer.from([0x11, 0x22, 0x33, 0x44]);
  const masked = Buffer.from(payload);
  for (let i = 0; i < masked.length; i++) masked[i] ^= mask[i & 3];
  const header = payload.length < 126
    ? Buffer.from([0x82, 0x80 | payload.length])
    : Buffer.concat([Buffer.from([0x82, 0x80 | 126]), (() => {
        const h = Buffer.alloc(2);
        h.writeUInt16BE(payload.length, 0);
        return h;
      })()]);
  return Buffer.concat([header, mask, masked]);
}

test("wisp relay: real guest TCP+TLS+DNS through the mirror", { skip: SKIP_REASON, timeout: 180_000 }, async (t) => {
  const mirror = await createWispMirror({ log: (line) => process.stderr.write(`[mirror] ${line}\n`) });
  // Safety net: close the relay even when an assertion aborts the test body.
  t.after(() => mirror.close());
  const unkernel = await import(UNKERNEL_ENTRY);
  try {
    const distro = await unkernel.fetchDistro("alpine", {
      cacheDir: path.join(ENGINE_DIR, ".cache", "wisp"),
    });
    const vm = await unkernel.createKernel({
      distro,
      net: unkernel.wispBackend(`ws://127.0.0.1:${mirror.port}/`),
      memoryMiB: 256,
      cpus: 1,
    });
    const result = await vm.exec("wget", ["-qO-", "https://example.com"]);
    assert.match(String(result.stdout), /Example Domain/);
    await vm.stop();
  } finally {
    mirror.close();
  }
  // NOTE: the kernel keeps internal worker threads alive past vm.stop(), so the
  // runner must be invoked with --test-force-exit (see ci.yml) or the process
  // lingers after a fully green run.
});

// The frame helpers above re-export the constants used by CI; assert them so a
// protocol drift between the mirror and docs/WISP_BRIDGE.md fails loudly.
test("wisp opcode constants match docs/WISP_BRIDGE.md", () => {
  assert.equal(OP_CONNECT, 1);
  assert.equal(OP_DATA, 2);
  assert.equal(OP_CONTINUE, 3);
  assert.equal(OP_CLOSE, 4);
});
