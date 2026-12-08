// e2e: boot the real Alpine distro from the pinned unkernel release and
// exercise exec + networking + clean stop through the engine.
//
// Skipped when OPENVM_SKIP_E2E=1. The distro image is downloaded once into
// engine/.cache/ (override the release directory with OPENVM_RELEASE_URL).
import assert from "node:assert/strict";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { createNodeEngine } from "../../src/node.mjs";

const engineRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const cacheDir = path.join(engineRoot, ".cache");

test("alpine: boot, uname, network, clean stop", { skip: process.env.OPENVM_SKIP_E2E === "1" }, async (t) => {
  if (process.env.OPENVM_SKIP_E2E === "1") {
    await t.skip("OPENVM_SKIP_E2E=1");
    return;
  }
  const engine = createNodeEngine({
    distroCacheDir: cacheDir,
    log: (line) => t.diagnostic(line),
  });
  try {
    await engine.boot();
    assert.equal(engine.state, "running");
    assert.ok(
      engine.drainMessages().some((m) => m.t === "ready"),
      "engine must emit ready after boot",
    );

    const uname = await engine.exec("uname", ["-a"]);
    assert.equal(uname.exitCode, 0);
    assert.ok(uname.stdout.includes("unkernel 7.3.8"), `uname: ${uname.stdout}`);
    assert.ok(uname.stdout.includes("aarch64"), `uname: ${uname.stdout}`);

    const page = await engine.exec("wget", ["-qO-", "https://example.com"]);
    assert.equal(page.exitCode, 0, `wget exit ${page.exitCode}, stderr: ${page.stderr}`);
    assert.ok(page.stdout.includes("Example Domain"), `page: ${page.stdout.slice(0, 200)}`);

    const pong = engine.drainMessages().some((m) => m.t === "pong");
    assert.ok(!pong, "no pong without a ping request");

    await engine.stop();
    assert.equal(engine.state, "stopped");
    assert.ok(
      engine.drainMessages().some((m) => m.t === "status" && m.state === "stopped"),
      "engine must emit a stopped status",
    );
  } finally {
    if (engine.state === "running") {
      await engine.stop();
    }
  }
});
