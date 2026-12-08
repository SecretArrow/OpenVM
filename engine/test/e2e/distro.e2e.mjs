// e2e: boot the custom OpenVM distro (opencode + agent-browser + python3).
//
// Runs only when OPENVM_DISTRO_PATH points to an existing
// openvm-distro.erofs image; skips otherwise (SPEC section 3).
import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { createNodeEngine } from "../../src/node.mjs";

const engineRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const cacheDir = path.join(engineRoot, ".cache");
const distroPath = process.env.OPENVM_DISTRO_PATH;
const distroReady = typeof distroPath === "string" && distroPath.length > 0 && existsSync(distroPath);

test(
  "openvm distro: python3, opencode, agent-browser, manifest",
  { skip: distroReady ? false : "set OPENVM_DISTRO_PATH to a built openvm-distro.erofs" },
  async (t) => {
    const engine = createNodeEngine({
      distroCacheDir: cacheDir,
      log: (line) => t.diagnostic(line),
    });
    try {
      await engine.boot({ distroPath });
      assert.equal(engine.state, "running");

      const python = await engine.exec("python3", ["--version"]);
      assert.equal(python.exitCode, 0, `python3 stderr: ${python.stderr}`);
      assert.ok(
        python.stdout.startsWith("Python 3"),
        `python3 --version: ${python.stdout}`,
      );

      const opencode = await engine.exec("opencode", ["--version"]);
      assert.ok(
        `${opencode.stdout}${opencode.stderr}`.includes("2.4.6"),
        `opencode --version: ${opencode.stdout} ${opencode.stderr}`,
      );

      const agentBrowser = await engine.exec("agent-browser", ["--version"]);
      assert.equal(agentBrowser.exitCode, 0, `agent-browser stderr: ${agentBrowser.stderr}`);

      const manifest = await engine.exec("sh", ["-c", "cat /etc/openvm/openvm-manifest.json"]);
      assert.equal(manifest.exitCode, 0, "manifest must be readable in the guest");
      const parsed = JSON.parse(manifest.stdout);
      t.diagnostic(`manifest: ${JSON.stringify(parsed).slice(0, 200)}`);

      await engine.stop();
      assert.equal(engine.state, "stopped");
    } finally {
      if (engine.state === "running") {
        await engine.stop();
      }
    }
  },
);
