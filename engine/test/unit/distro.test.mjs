// Unit tests: distro registry + source resolution + bytes block device.
import assert from "node:assert/strict";
import { describe, it } from "node:test";

import {
  DISTRO_REGISTRY,
  bytesBlockDevice,
  getDistro,
  listDistros,
  resolveDistroSource,
} from "../../src/core.mjs";

describe("distro registry", () => {
  it("ships the pinned guest images", () => {
    assert.deepEqual(Object.keys(DISTRO_REGISTRY).sort(), ["alpine", "debian", "openvm"]);
  });

  it("marks registry distros as release-fetched", () => {
    for (const entry of listDistros()) {
      assert.equal(entry.kind, "release");
      assert.equal(typeof entry.label, "string");
      assert.ok(entry.description.length > 0);
    }
  });

  it("looks entries up by name and returns undefined for unknown ones", () => {
    assert.equal(getDistro("alpine").name, "alpine");
    assert.equal(getDistro("nope"), undefined);
  });

  it("lists all entries", () => {
    assert.equal(listDistros().length, 3);
  });
});

describe("resolveDistroSource", () => {
  it("resolves a registry name to a release descriptor", () => {
    assert.deepEqual(resolveDistroSource("alpine"), {
      kind: "release",
      name: "alpine",
      label: "Alpine Linux",
    });
    assert.deepEqual(resolveDistroSource(), {
      kind: "release",
      name: "alpine",
      label: "Alpine Linux",
    });
  });

  it("prefers explicit bytes over everything", () => {
    const bytes = new Uint8Array([1, 2, 3]);
    const d = resolveDistroSource("alpine", {
      distroBytes: bytes,
      distroUrl: "https://x/y.erofs",
      distroPath: "/tmp/y.erofs",
    });
    assert.equal(d.kind, "bytes");
    assert.deepEqual(d.bytes, bytes);
    assert.equal(d.name, "alpine");
  });

  it("prefers an explicit URL over a host path", () => {
    const d = resolveDistroSource("openvm", {
      distroUrl: "https://assets.openvm/openvm-distro.erofs",
      distroPath: "/opt/openvm-distro.erofs",
    });
    assert.equal(d.kind, "url");
    assert.equal(d.source, "https://assets.openvm/openvm-distro.erofs");
  });

  it("uses the explicit host path when nothing else is set", () => {
    const d = resolveDistroSource("openvm", { distroPath: "/opt/openvm-distro.erofs" });
    assert.equal(d.kind, "path");
    assert.equal(d.source, "/opt/openvm-distro.erofs");
  });

  it("accepts an arbitrary name with an explicit source (custom distro)", () => {
    const d = resolveDistroSource("custom", { distroPath: "/tmp/disk.erofs" });
    assert.equal(d.kind, "path");
    assert.equal(d.name, "custom");
  });

  it("honours overrides.name over the registry name", () => {
    const d = resolveDistroSource("alpine", { distroUrl: "https://x/y.erofs", name: "mydistro" });
    assert.equal(d.name, "mydistro");
  });

  it("returns null for an unknown name without overrides", () => {
    assert.equal(resolveDistroSource("centos"), null);
  });

  it("wraps ArrayBuffer bytes", () => {
    const d = resolveDistroSource("openvm", { distroBytes: new ArrayBuffer(8) });
    assert.equal(d.kind, "bytes");
    assert.equal(d.bytes.length, 8);
  });
});

describe("bytesBlockDevice", () => {
  it("exposes a read-only device sized to a 512-byte multiple", () => {
    const dev = bytesBlockDevice(new Uint8Array(600));
    assert.equal(dev.size, 1024);
    assert.equal(dev.readOnly, true);
    assert.equal(dev.blockSize, 512);
    assert.equal(dev.flags & 1, 1, "F_RO flag set");
  });

  it("serves reads and pads the last block with zeros", () => {
    const src = new Uint8Array(600);
    src[0] = 0xaa;
    src[599] = 0x55;
    const dev = bytesBlockDevice(src);
    const view = new Uint8Array(512);
    dev.read(0, [view]);
    assert.equal(view[0], 0xaa);
    const tail = new Uint8Array(512);
    dev.read(512, [tail]);
    assert.equal(tail[87], 0x55); // 599 - 512
    for (let i = 88; i < 512; i++) {
      assert.equal(tail[i], 0);
    }
  });

  it("serves multi-view reads contiguously", () => {
    const src = new TextEncoder().encode("abcdefgh");
    const dev = bytesBlockDevice(src);
    const a = new Uint8Array(3);
    const b = new Uint8Array(3);
    dev.read(1, [a, b]);
    assert.equal(new TextDecoder().decode(a), "bcd");
    assert.equal(new TextDecoder().decode(b), "efg");
  });

  it("refuses writes and reads past the end", () => {
    const dev = bytesBlockDevice(new Uint8Array(512));
    assert.throws(() => dev.write(0, [new Uint8Array(1)]));
    assert.throws(() => dev.read(512, [new Uint8Array(1)]));
  });
});
