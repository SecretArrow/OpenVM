// Unit tests: BootStage→progress mapping and exit→status mapping.
import assert from "node:assert/strict";
import { describe, it } from "node:test";

import {
  BOOT_STATUS_STATES,
  bootProgressToStatus,
  exitToStatus,
  isEngineMessage,
} from "../../src/core.mjs";

describe("BOOT_STATUS_STATES", () => {
  it("is exactly the SPEC's four states", () => {
    assert.deepEqual([...BOOT_STATUS_STATES].sort(), ["booting", "error", "running", "stopped"]);
  });
});

describe("bootProgressToStatus", () => {
  it("maps each BootProgress stage", () => {
    assert.equal(bootProgressToStatus({ stage: "worker", jspi: true }).progress, 2);
    assert.equal(bootProgressToStatus({ stage: "compile" }).progress, 38);
    assert.equal(bootProgressToStatus({ stage: "instantiate" }).progress, 60);
    assert.equal(bootProgressToStatus({ stage: "start", cmdline: "console=hvc0" }).progress, 70);
  });

  it("always reports the booting state with a message", () => {
    for (const p of [
      { stage: "worker", jspi: false },
      { stage: "download", what: "kernel", loaded: 0, total: 100, done: false },
      { stage: "compile" },
      { stage: "memory", mib: 512, requestedMiB: 512, failures: [], memory64: false },
      { stage: "start", cmdline: "" },
    ]) {
      const status = bootProgressToStatus(p);
      assert.equal(status.state, "booting");
      assert.equal(typeof status.message, "string");
      assert.ok(status.message.length > 0);
    }
  });

  it("scales kernel download progress inside its band", () => {
    const start = bootProgressToStatus({ stage: "download", what: "kernel", loaded: 0, total: 100, done: false });
    const mid = bootProgressToStatus({ stage: "download", what: "kernel", loaded: 50, total: 100, done: false });
    const end = bootProgressToStatus({ stage: "download", what: "kernel", loaded: 100, total: 100, done: true });
    assert.equal(start.progress, 3);
    assert.ok(mid.progress > start.progress && mid.progress < 30, `${mid.progress}`);
    assert.equal(end.progress, 30);
  });

  it("handles unknown download totals", () => {
    const status = bootProgressToStatus({ stage: "download", what: "kernel", loaded: 1000, total: 0, done: false });
    assert.ok(status.progress >= 3 && status.progress <= 30);
  });

  it("puts the initramfs download after the kernel download", () => {
    const initrd = bootProgressToStatus({ stage: "download", what: "initrd", loaded: 0, total: 10, done: false });
    assert.ok(initrd.progress >= 30 && initrd.progress <= 35);
  });

  it("reports compile time and allocated memory in the message", () => {
    const compiled = bootProgressToStatus({ stage: "compiled", ms: 120, memory64: false });
    assert.equal(compiled.progress, 45);
    assert.ok(compiled.message.includes("120"));

    const memory = bootProgressToStatus({ stage: "memory", mib: 512, requestedMiB: 512, failures: [], memory64: false });
    assert.equal(memory.progress, 50);
    assert.ok(memory.message.includes("512"));
  });

  it("stays monotonically non-decreasing over a full boot", () => {
    const sequence = [
      { stage: "worker", jspi: true },
      { stage: "download", what: "kernel", loaded: 10, total: 100, done: false },
      { stage: "download", what: "kernel", loaded: 100, total: 100, done: true },
      { stage: "download", what: "initrd", loaded: 10, total: 10, done: true },
      { stage: "compile" },
      { stage: "compiled", ms: 88, memory64: false },
      { stage: "memory", mib: 512, requestedMiB: 512, failures: [], memory64: false },
      { stage: "instantiate" },
      { stage: "start", cmdline: "console=hvc0 root=/dev/wda rw" },
    ];
    let last = 0;
    for (const p of sequence) {
      const status = bootProgressToStatus(p);
      assert.ok(status, `unmapped stage ${p.stage}`);
      assert.ok(status.progress >= last, `${p.stage}: ${status.progress} < ${last}`);
      assert.ok(status.progress >= 0 && status.progress <= 90);
      last = status.progress;
    }
  });

  it("returns null for unknown or malformed events", () => {
    assert.equal(bootProgressToStatus({ stage: "warp" }), null);
    assert.equal(bootProgressToStatus(null), null);
    assert.equal(bootProgressToStatus("compile"), null);
    assert.equal(bootProgressToStatus(undefined), null);
  });

  it("produces wire-valid status messages", () => {
    const msg = { t: "status", ...bootProgressToStatus({ stage: "start", cmdline: "" }) };
    assert.equal(isEngineMessage(msg), true);
  });
});

describe("exitToStatus", () => {
  it("maps clean exits to stopped", () => {
    assert.deepEqual(exitToStatus({ code: 0, reason: "poweroff", kind: "halt" }), {
      state: "stopped",
      progress: 0,
      message: "VM stopped (code 0): poweroff",
    });
    assert.equal(exitToStatus({ code: 0, reason: "ui", kind: "stopped" }).state, "stopped");
  });

  it("maps kernel failures to error", () => {
    for (const kind of ["panic", "trap", "fatal"]) {
      const status = exitToStatus({ code: 253, reason: "oops", kind });
      assert.equal(status.state, "error");
      assert.equal(status.progress, 0);
      assert.ok(status.message.includes(kind));
      assert.equal(isEngineMessage({ t: "status", ...status }), true);
    }
  });

  it("tolerates missing fields", () => {
    assert.equal(exitToStatus(undefined).state, "stopped");
    assert.equal(exitToStatus({}).state, "stopped");
    assert.equal(exitToStatus({}).message, "VM stopped (code 0)");
  });

  it("maps a stop request to a plain stopped status", () => {
    const status = exitToStatus({ code: 0, reason: "openvm: ui stop request", kind: "stopped" });
    assert.equal(status.state, "stopped");
  });
});
