// Unit tests: bridge codec encode/decode round-trips (SPEC section 2).
import assert from "node:assert/strict";
import { describe, it } from "node:test";

import {
  base64Decode,
  base64Encode,
  decodeMessage,
  decodeOutData,
  encodeMessage,
  encodeOut,
  isEngineMessage,
  isUiMessage,
  logMessage,
  statusMessage,
  ENGINE_MESSAGE_TYPES,
  UI_MESSAGE_TYPES,
} from "../../src/core.mjs";

describe("message type lists", () => {
  it("matches the SPEC pin", () => {
    assert.deepEqual([...UI_MESSAGE_TYPES].sort(), ["config", "exec", "input", "ping", "resize", "stop"]);
    assert.deepEqual([...ENGINE_MESSAGE_TYPES].sort(), ["config", "exit", "log", "out", "pong", "ready", "status"]);
  });
});

describe("isUiMessage", () => {
  it("accepts every SPEC message shape", () => {
    assert.equal(isUiMessage({ t: "input", data: "ls\n" }), true);
    assert.equal(isUiMessage({ t: "resize", cols: 80, rows: 24 }), true);
    assert.equal(isUiMessage({ t: "exec", file: "uname", args: ["-a"] }), true);
    assert.equal(isUiMessage({ t: "exec", file: "uname" }), true);
    assert.equal(isUiMessage({ t: "stop" }), true);
    assert.equal(isUiMessage({ t: "ping" }), true);
    assert.equal(isUiMessage({ t: "config", config: { "ui.fontSize": 16 } }), true);
  });

  it("rejects malformed shapes", () => {
    assert.equal(isUiMessage(null), false);
    assert.equal(isUiMessage("input"), false);
    assert.equal(isUiMessage([]), false);
    assert.equal(isUiMessage({ t: "nope" }), false);
    assert.equal(isUiMessage({ t: "input" }), false);
    assert.equal(isUiMessage({ t: "input", data: 42 }), false);
    assert.equal(isUiMessage({ t: "resize", cols: 0, rows: 24 }), false);
    assert.equal(isUiMessage({ t: "resize", cols: "80", rows: 24 }), false);
    assert.equal(isUiMessage({ t: "resize", cols: 80.5, rows: 24 }), false);
    assert.equal(isUiMessage({ t: "exec", file: "" }), false);
    assert.equal(isUiMessage({ t: "exec", args: "ls" }), false);
    assert.equal(isUiMessage({ t: "exec", args: [1] }), false);
    assert.equal(isUiMessage({ t: "config", config: "no" }), false);
    assert.equal(isUiMessage({ t: "config" }), false);
  });
});

describe("isEngineMessage", () => {
  it("accepts every SPEC message shape", () => {
    assert.equal(isEngineMessage({ t: "out", data: "aGk=" }), true);
    assert.equal(isEngineMessage({ t: "exit", code: 0 }), true);
    assert.equal(isEngineMessage({ t: "status", state: "booting", progress: 10, message: "x" }), true);
    assert.equal(isEngineMessage({ t: "log", line: "hi" }), true);
    assert.equal(isEngineMessage({ t: "pong" }), true);
    assert.equal(isEngineMessage({ t: "ready" }), true);
    assert.equal(isEngineMessage({ t: "config", config: {} }), true);
  });

  it("rejects malformed shapes", () => {
    assert.equal(isEngineMessage({ t: "out" }), false);
    assert.equal(isEngineMessage({ t: "exit", code: 1.5 }), false);
    assert.equal(isEngineMessage({ t: "status", state: "paused", progress: 1, message: "x" }), false);
    assert.equal(isEngineMessage({ t: "status", state: "running", progress: 101, message: "x" }), false);
    assert.equal(isEngineMessage({ t: "log" }), false);
    assert.equal(isEngineMessage({ t: "config" }), false);
    assert.equal(isEngineMessage({ t: "input", data: "x" }), false);
  });
});

describe("decodeMessage", () => {
  it("round-trips every UI message through JSON", () => {
    const messages = [
      { t: "input", data: "uname -a\n" },
      { t: "resize", cols: 100, rows: 30 },
      { t: "exec", file: "ls", args: ["-la", "/"] },
      { t: "stop" },
      { t: "ping" },
      { t: "config", config: { "vm.cpus": 2, "ui.fontSize": 18 } },
    ];
    for (const msg of messages) {
      const decoded = decodeMessage(JSON.stringify(msg));
      assert.deepEqual(decoded, msg);
    }
  });

  it("returns null for garbage instead of throwing", () => {
    assert.equal(decodeMessage("not json at all"), null);
    assert.equal(decodeMessage("[1,2,3]"), null);
    assert.equal(decodeMessage("null"), null);
    assert.equal(decodeMessage('{"t":"input"}'), null);
    assert.equal(decodeMessage(""), null);
    assert.equal(decodeMessage(42), null);
  });
});

describe("encodeMessage", () => {
  it("encodes valid engine messages", () => {
    assert.equal(encodeMessage({ t: "pong" }), '{"t":"pong"}');
    assert.equal(encodeMessage({ t: "exit", code: 0 }), '{"t":"exit","code":0}');
  });

  it("throws TypeError on protocol violations", () => {
    assert.throws(() => encodeMessage({ t: "input", data: "x" }), TypeError);
    assert.throws(() => encodeMessage({ t: "out" }), TypeError);
    assert.throws(() => encodeMessage(null), TypeError);
    assert.throws(() => encodeMessage({ t: "status", state: "nope", progress: 0, message: "" }), TypeError);
  });
});

describe("base64 helpers", () => {
  it("round-trips ASCII, empty and padded data", () => {
    assert.equal(base64Encode(new TextEncoder().encode("hi")), "aGk=");
    assert.equal(base64Encode(new Uint8Array(0)), "");
    const bytes = new Uint8Array([0, 1, 2, 250, 251, 252, 253, 254, 255]);
    assert.deepEqual(base64Decode(base64Encode(bytes)), bytes);
  });

  it("round-trips arbitrary byte lengths", () => {
    for (let len = 1; len <= 40; len++) {
      const bytes = new Uint8Array(len);
      for (let i = 0; i < len; i++) {
        bytes[i] = (i * 37 + len) & 0xff;
      }
      assert.deepEqual(base64Decode(base64Encode(bytes)), bytes, `len ${len}`);
    }
  });

  it("tolerates whitespace and padding when decoding", () => {
    assert.deepEqual(base64Decode("aG k=\n"), new TextEncoder().encode("hi"));
  });

  it("throws on invalid input", () => {
    assert.throws(() => base64Decode("!!"), TypeError);
    assert.throws(() => base64Decode(null), TypeError);
  });
});

describe("out messages", () => {
  it("encode UTF-8 text to base64 and back", () => {
    const text = "halo dunia — köszönöm 世界";
    const msg = encodeOut(text);
    assert.equal(msg.t, "out");
    assert.equal(decodeOutData(msg.data), text);
  });

  it("accepts pre-encoded bytes", () => {
    const bytes = new TextEncoder().encode("bytes path");
    const msg = encodeOut(bytes);
    assert.equal(decodeOutData(msg.data), "bytes path");
  });

  it("handles terminal control bytes intact", () => {
    const bytes = new Uint8Array([0x1b, 0x5b, 0x32, 0x4a, 0x0d, 0x0a]);
    const msg = { t: "out", data: base64Encode(bytes) };
    assert.deepEqual(base64Decode(msg.data), bytes);
  });
});

describe("message builders", () => {
  it("logMessage produces a valid log message", () => {
    const msg = logMessage("boot done");
    assert.deepEqual(msg, { t: "log", line: "boot done" });
    assert.equal(isEngineMessage(msg), true);
  });

  it("statusMessage produces a valid status message", () => {
    const msg = statusMessage({ state: "running", progress: 100, message: "VM running" });
    assert.deepEqual(msg, { t: "status", state: "running", progress: 100, message: "VM running" });
    assert.equal(isEngineMessage(msg), true);
  });
});
