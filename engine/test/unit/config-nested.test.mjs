// Unit tests for the config-shape normalization in core.mjs: the engine accepts
// three patch shapes (flat dotted keys, nested groups, Android-flat aliases)
// and echoes the nested shape back to the webui.
import test from "node:test";
import assert from "node:assert/strict";

import {
  CONFIG_DEFAULTS,
  applyConfigPatch,
  denormalizeConfig,
  normalizeConfigPatch,
} from "../../src/core.mjs";

test("nested-group patches normalize to dotted keys", () => {
  const flat = normalizeConfigPatch({
    vm: { ramMiB: 1024, cpus: 2 },
    ui: { fontSize: 16 },
    behavior: { keepScreenOn: true },
    agentbrowser: { endpoint: "http://127.0.0.1:9000" },
  });
  assert.deepEqual(flat, {
    "vm.ramMiB": 1024,
    "vm.cpus": 2,
    "ui.fontSize": 16,
    "behavior.keepScreenOn": true,
    "agentbrowser.endpoint": "http://127.0.0.1:9000",
  });
});

test("android-flat aliases normalize to dotted keys", () => {
  const flat = normalizeConfigPatch({
    ramMiB: 256,
    cpus: 4,
    fontSize: 12,
    autoStartOnBoot: true,
    keepScreenOn: false,
    agentBrowserEndpoint: "http://127.0.0.1:9223",
  });
  assert.deepEqual(flat, {
    "vm.ramMiB": 256,
    "vm.cpus": 4,
    "ui.fontSize": 12,
    "behavior.autoStartOnBoot": true,
    "behavior.keepScreenOn": false,
    "agentbrowser.endpoint": "http://127.0.0.1:9223",
  });
});

test("flat dotted keys pass through unchanged", () => {
  const flat = normalizeConfigPatch({ "vm.ramMiB": 768, "net.wispUrl": "ws://127.0.0.1:1/" });
  assert.deepEqual(flat, { "vm.ramMiB": 768, "net.wispUrl": "ws://127.0.0.1:1/" });
});

test("applyConfigPatch accepts the nested shape (webui/desktop)", () => {
  const result = applyConfigPatch(CONFIG_DEFAULTS, { vm: { ramMiB: 1024 } });
  assert.deepEqual(result.errors, []);
  assert.equal(result.config["vm.ramMiB"], 1024);
  assert.deepEqual(result.changed, ["vm.ramMiB"]);
});

test("applyConfigPatch accepts the Android-flat shape", () => {
  const result = applyConfigPatch(CONFIG_DEFAULTS, { ramMiB: 640, fontSize: 18 });
  assert.deepEqual(result.errors, []);
  assert.equal(result.config["vm.ramMiB"], 640);
  assert.equal(result.config["ui.fontSize"], 18);
});

test("nested values are still clamped/validated", () => {
  // Out-of-range ints clamp (KIND_INT); wrong types are rejected.
  const result = applyConfigPatch(CONFIG_DEFAULTS, { vm: { ramMiB: 999999, cpus: "banyak" } });
  assert.deepEqual(result.errors, ["vm.cpus: expected an integer, got \"banyak\""]);
  assert.equal(result.config["vm.ramMiB"], 8192); // clamped
  assert.ok(result.warnings.some((w) => w.startsWith("vm.ramMiB")));
});

test("unknown nested keys are dropped with warnings", () => {
  const result = applyConfigPatch(CONFIG_DEFAULTS, { vm: { bogus: 1 } });
  assert.equal(result.config["vm.bogus"], undefined);
  assert.ok(result.warnings.some((w) => w.includes("vm.bogus")));
});

test("denormalizeConfig mirrors the nested shape the webui renders", () => {
  const nested = denormalizeConfig({
    "vm.ramMiB": 512,
    "vm.cpus": 1,
    "net.wispUrl": "ws://127.0.0.1:9224/",
    "agentbrowser.endpoint": "http://127.0.0.1:9223",
    "ui.fontSize": 14,
    "behavior.autoStartOnBoot": false,
    "behavior.keepScreenOn": false,
    "vm.kernelUrl": "",
    "vm.distroUrl": "",
    "net.mode": "wisp",
  });
  assert.deepEqual(nested, {
    vm: { ramMiB: 512, cpus: 1, kernelUrl: "", distroUrl: "" },
    net: { wispUrl: "ws://127.0.0.1:9224/", mode: "wisp" },
    agentbrowser: { endpoint: "http://127.0.0.1:9223" },
    ui: { fontSize: 14 },
    behavior: { autoStartOnBoot: false, keepScreenOn: false },
  });
});
