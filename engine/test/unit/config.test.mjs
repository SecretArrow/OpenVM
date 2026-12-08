// Unit tests: config merge + validation (SPEC section 2 config keys).
import assert from "node:assert/strict";
import { describe, it } from "node:test";

import {
  CONFIG_DEFAULTS,
  CONFIG_REBOOT_KEYS,
  applyConfigPatch,
  mergeConfig,
  validateConfig,
} from "../../src/core.mjs";

describe("config defaults", () => {
  it("pinned SPEC defaults", () => {
    assert.equal(CONFIG_DEFAULTS["vm.ramMiB"], 512);
    assert.equal(CONFIG_DEFAULTS["vm.cpus"], 1);
    assert.equal(CONFIG_DEFAULTS["net.mode"], "direct");
    assert.equal(CONFIG_DEFAULTS["agentbrowser.endpoint"], "http://127.0.0.1:9223");
    assert.equal(CONFIG_DEFAULTS["ui.fontSize"], 14);
    assert.equal(CONFIG_DEFAULTS["behavior.autoStartOnBoot"], false);
    assert.equal(CONFIG_DEFAULTS["behavior.keepScreenOn"], false);
  });

  it("every default has a schema entry and vice versa", () => {
    for (const key of Object.keys(CONFIG_DEFAULTS)) {
      assert.ok(applyConfigPatch(CONFIG_DEFAULTS, { [key]: CONFIG_DEFAULTS[key] }).errors.length === 0, key);
    }
  });

  it("reboot keys cover the boot-time options", () => {
    for (const key of ["vm.ramMiB", "vm.cpus", "net.mode"]) {
      assert.ok(CONFIG_REBOOT_KEYS.includes(key), key);
    }
    assert.ok(!CONFIG_REBOOT_KEYS.includes("ui.fontSize"));
  });
});

describe("mergeConfig", () => {
  it("merges layers over the defaults in order", () => {
    const merged = mergeConfig(
      { "vm.ramMiB": 1024 },
      { "vm.ramMiB": 2048, "ui.fontSize": 16 },
    );
    assert.equal(merged["vm.ramMiB"], 2048);
    assert.equal(merged["ui.fontSize"], 16);
    assert.equal(merged["net.mode"], "direct");
  });

  it("ignores nullish values and non-object layers", () => {
    const merged = mergeConfig(null, { "vm.cpus": 2, "ui.fontSize": undefined });
    assert.equal(merged["vm.cpus"], 2);
    assert.equal(merged["ui.fontSize"], 14);
  });

  it("does not mutate the defaults", () => {
    mergeConfig({ "vm.ramMiB": 4096 });
    assert.equal(CONFIG_DEFAULTS["vm.ramMiB"], 512);
  });
});

describe("applyConfigPatch", () => {
  it("applies valid keys and reports what changed", () => {
    const result = applyConfigPatch(CONFIG_DEFAULTS, {
      "vm.cpus": 4,
      "ui.fontSize": 16,
    });
    assert.deepEqual(result.errors, []);
    assert.equal(result.config["vm.cpus"], 4);
    assert.equal(result.config["ui.fontSize"], 16);
    assert.deepEqual(result.changed.sort(), ["ui.fontSize", "vm.cpus"]);
  });

  it("keeps a key unchanged when the patch sets the same value", () => {
    const result = applyConfigPatch(CONFIG_DEFAULTS, { "vm.cpus": 1 });
    assert.deepEqual(result.changed, []);
  });

  it("clamps integers into range with a warning", () => {
    const low = applyConfigPatch(CONFIG_DEFAULTS, { "vm.cpus": 0 });
    assert.equal(low.config["vm.cpus"], 1);
    assert.ok(low.warnings.some((w) => w.includes("vm.cpus")));
    assert.deepEqual(low.errors, []);

    const high = applyConfigPatch(CONFIG_DEFAULTS, { "ui.fontSize": 99 });
    assert.equal(high.config["ui.fontSize"], 20);

    const ram = applyConfigPatch(CONFIG_DEFAULTS, { "vm.ramMiB": 100000 });
    assert.equal(ram.config["vm.ramMiB"], 8192);
  });

  it("rejects wrong types and keeps the previous value", () => {
    const result = applyConfigPatch(CONFIG_DEFAULTS, {
      "vm.cpus": 2.5,
      "behavior.autoStartOnBoot": "yes",
    });
    assert.equal(result.config["vm.cpus"], 1, "previous value kept");
    assert.equal(result.config["behavior.autoStartOnBoot"], false);
    assert.equal(result.errors.length, 2);
    assert.ok(result.errors[0].includes("vm.cpus"));
  });

  it("rejects NaN and non-integer numbers for int keys", () => {
    const result = applyConfigPatch(CONFIG_DEFAULTS, { "vm.ramMiB": Number.NaN });
    assert.equal(result.errors.length, 1);
    assert.equal(result.config["vm.ramMiB"], 512);
  });

  it("enforces the net.mode enum", () => {
    const good = applyConfigPatch(CONFIG_DEFAULTS, { "net.mode": "wisp" });
    assert.equal(good.config["net.mode"], "wisp");
    const bad = applyConfigPatch(CONFIG_DEFAULTS, { "net.mode": "bridge" });
    assert.equal(bad.errors.length, 1);
    assert.equal(bad.config["net.mode"], "direct");
  });

  it("validates URL-shaped keys", () => {
    const good = applyConfigPatch(CONFIG_DEFAULTS, {
      "agentbrowser.endpoint": "http://127.0.0.1:9999",
      "net.wispUrl": "wss://wisp.example/",
      "vm.distroUrl": "https://assets.example/openvm-distro.erofs",
      "vm.kernelUrl": "",
    });
    assert.deepEqual(good.errors, []);

    const bad = applyConfigPatch(CONFIG_DEFAULTS, {
      "net.wispUrl": "http://not-a-ws-url/",
      "agentbrowser.endpoint": "not a url",
      "vm.kernelUrl": "ftp://nope",
    });
    assert.equal(bad.errors.length, 3);
  });

  it("reports unknown keys as warnings and drops them", () => {
    const result = applyConfigPatch(CONFIG_DEFAULTS, { "vm.magic": true });
    assert.deepEqual(result.errors, []);
    assert.ok(result.warnings.some((w) => w.includes("vm.magic")));
    assert.ok(!("vm.magic" in result.config));
  });

  it("treats nullish patch entries as unset", () => {
    const result = applyConfigPatch(CONFIG_DEFAULTS, {
      "vm.cpus": null,
      "ui.fontSize": undefined,
    });
    assert.deepEqual(result.errors, []);
    assert.deepEqual(result.changed, []);
  });

  it("rejects a non-object patch", () => {
    const result = applyConfigPatch(CONFIG_DEFAULTS, "nope");
    assert.equal(result.errors.length, 1);
    assert.deepEqual(result.config, CONFIG_DEFAULTS);
  });

  it("never mutates the input config", () => {
    const current = { ...CONFIG_DEFAULTS };
    applyConfigPatch(current, { "vm.cpus": 3 });
    assert.equal(current["vm.cpus"], 1);
  });
});

describe("validateConfig", () => {
  it("accepts a full valid config", () => {
    const result = validateConfig({
      "vm.ramMiB": 1024,
      "vm.cpus": 2,
      "net.mode": "wisp",
      "ui.fontSize": 18,
      "behavior.autoStartOnBoot": true,
    });
    assert.equal(result.ok, true);
    assert.equal(result.config["vm.cpus"], 2);
  });

  it("fails on invalid keys but still returns a usable config", () => {
    const result = validateConfig({ "vm.cpus": 9, "ui.fontSize": "big" });
    assert.equal(result.ok, false);
    assert.equal(result.errors.length, 1);
    assert.ok(result.errors[0].includes("ui.fontSize"));
    assert.ok(result.warnings.some((w) => w.includes("vm.cpus")), "clamping warned");
    assert.equal(result.config["vm.cpus"], 4, "clamped to the max");
    assert.equal(result.config["ui.fontSize"], 14, "default kept");
  });
});
