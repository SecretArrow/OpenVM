// OpenVM wisp mirror — the Node twin of android/.../wisp/WispServer.kt.
//
// Implements the protocol documented in docs/WISP_BRIDGE.md byte-for-byte so it
// can be validated in CI against the REAL unkernel client: the e2e test boots
// the actual Alpine VM with `net: wispBackend("ws://127.0.0.1:<port>/")` and
// proves guest TCP + TLS + server-side DNS through this relay.
//
// Semantics mirrored from WispServer.kt (docs/WISP_BRIDGE.md is authoritative):
//   frame: opcode u8 | streamId u32 LE | payload
//   CONNECT: type u8 (1 TCP / 2 UDP), port u16 LE, host UTF-8
//   server sends CONTINUE(0, 65536) right after the upgrade
//   accept-reply: CONTINUE(id, 65536); refill after REFILL_THRESHOLD packets
//   early DATA buffered (≤ 1 MiB); ≤ 16 concurrent streams
//   CLOSE reasons: clean 0x02, network 0x03, invalid 0x41, unreachable 0x42,
//     timeout 0x43, refused 0x44, throttled 0x49

import net from "node:net";
import dgram from "node:dgram";
import http from "node:http";
import crypto from "node:crypto";

export const OP_CONNECT = 1;
export const OP_DATA = 2;
export const OP_CONTINUE = 3;
export const OP_CLOSE = 4;

export const WISP_TCP = 1;
export const WISP_UDP = 2;

export const CLOSE_CLEAN = 0x02;
export const CLOSE_NETWORK_ERROR = 0x03;
export const CLOSE_INVALID_INFO = 0x41;
export const CLOSE_HOST_UNREACHABLE = 0x42;
export const CLOSE_CONNECT_TIMEOUT = 0x43;
export const CLOSE_CONNECTION_REFUSED = 0x44;
export const CLOSE_THROTTLED = 0x49;

const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
const MAX_INBOUND_FRAME = 1 << 20;
const MAX_PENDING_BYTES = 1 << 20;
const RELAY_CHUNK = 64 * 1024;
const MAX_DATAGRAM = 65536;

// --- frame helpers (exported for the framing unit tests) ---

/** Build a wisp frame buffer. */
export function encodeWispFrame(opcode, streamId, payload = Buffer.alloc(0)) {
  const out = Buffer.alloc(5 + payload.length);
  out.writeUInt8(opcode, 0);
  out.writeUInt32LE(streamId >>> 0, 1);
  Buffer.from(payload).copy(out, 5);
  return out;
}

/** Build a WS binary frame as the server sends it (unmasked). */
export function encodeWsBinary(payload) {
  const len = payload.length;
  let header;
  if (len < 126) {
    header = Buffer.from([0x82, len]);
  } else if (len < 65536) {
    header = Buffer.alloc(4);
    header[0] = 0x82;
    header[1] = 126;
    header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = 0x82;
    header[1] = 127;
    header.writeBigUInt64BE(BigInt(len), 2);
  }
  return Buffer.concat([header, payload]);
}

/** Minimal parse of one client WS frame from `buf` at `pos`. Returns null when incomplete. */
export function parseWsFrame(buf, pos = 0) {
  if (buf.length - pos < 2) return null;
  const b0 = buf[pos];
  const b1 = buf[pos + 1];
  const fin = (b0 & 0x80) !== 0;
  const opcode = b0 & 0x0f;
  const masked = (b1 & 0x80) !== 0;
  let len = b1 & 0x7f;
  let offset = pos + 2;
  if (len === 126) {
    if (buf.length - offset < 2) return null;
    len = buf.readUInt16BE(offset);
    offset += 2;
  } else if (len === 127) {
    if (buf.length - offset < 8) return null;
    const v = buf.readBigUInt64BE(offset);
    if (v > BigInt(MAX_INBOUND_FRAME)) return { error: "too-big" };
    len = Number(v);
    offset += 8;
  }
  if (len > MAX_INBOUND_FRAME) return { error: "too-big" };
  let mask = null;
  if (masked) {
    if (buf.length - offset < 4) return null;
    mask = buf.subarray(offset, offset + 4);
    offset += 4;
  }
  if (buf.length - offset < len) return null;
  const payload = Buffer.from(buf.subarray(offset, offset + len));
  if (mask) {
    for (let i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
  }
  return { frame: { fin, opcode, payload }, next: offset + len };
}

// --- the relay ---

/**
 * Create the mirror server. Resolves once listening on 127.0.0.1.
 * @returns {Promise<{port: number, close: () => void}>}
 */
export async function createWispMirror({
  maxStreams = 16,
  initialCredit = 65536,
  refillThreshold = 1024,
  connectTimeoutMs = 10_000,
  log = () => {},
} = {}) {
  const server = http.createServer((req, res) => {
    res.writeHead(404, { "Content-Length": 0 });
    res.end();
  });

  const connections = new Set();
  let nextConnId = 0;

  server.on("upgrade", (req, socket) => {
    const key = req.headers["sec-websocket-key"];
    const upgrade = String(req.headers["upgrade"] ?? "").toLowerCase();
    const connection = String(req.headers["connection"] ?? "").toLowerCase();
    if (!key || !upgrade.includes("websocket") || !connection.includes("upgrade")) {
      socket.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
      socket.destroy();
      return;
    }
    const accept = crypto
      .createHash("sha1")
      .update(key + WS_GUID, "ascii")
      .digest("base64");
    socket.write(
      "HTTP/1.1 101 Switching Protocols\r\n" +
        "Upgrade: websocket\r\n" +
        "Connection: Upgrade\r\n" +
        `Sec-WebSocket-Accept: ${accept}\r\n` +
        "\r\n",
    );
    socket.setNoDelay(true);
    const conn = new Conn(++nextConnId, socket);
    connections.add(conn);
    socket.on("close", () => connections.delete(conn));
  });

  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", resolve);
  });

  function close() {
    for (const conn of connections) conn.shutdown();
    connections.clear();
    server.close();
  }

  class Conn {
    constructor(id, socket) {
      this.id = id;
      this.socket = socket;
      this.streams = new Map();
      this.alive = true;
      this.buffer = Buffer.alloc(0);
      this.fragments = [];
      socket.on("data", (chunk) => this.onData(chunk));
      socket.on("error", () => this.shutdown());
      socket.on("close", () => this.shutdown());
      // Handshake CONTINUE on stream 0 (docs/WISP_BRIDGE.md §3).
      this.sendWisp(
        encodeWispFrame(OP_CONTINUE, 0, (() => {
          const c = Buffer.alloc(4);
          c.writeUInt32LE(initialCredit, 0);
          return c;
        })()),
      );
    }

    sendWisp(wispFrame) {
      if (!this.alive) return;
      try {
        this.socket.write(encodeWsBinary(wispFrame));
      } catch {
        this.alive = false;
      }
    }

    onData(chunk) {
      this.buffer = Buffer.concat([this.buffer, chunk]);
      for (;;) {
        const parsed = parseWsFrame(this.buffer, 0);
        if (!parsed) return;
        if (parsed.error) {
          this.shutdown();
          return;
        }
        this.buffer = this.buffer.subarray(parsed.next);
        const { fin, opcode, payload } = parsed.frame;
        if (opcode === 0x2) {
          this.handleWispFrame(payload);
        } else if (opcode === 0x0) {
          this.fragments.push(payload);
          if (fin) {
            const joined = Buffer.concat(this.fragments);
            this.fragments = [];
            this.handleWispFrame(joined);
          }
        } else if (opcode === 0x9) {
          if (!this.alive) return;
          const pong = Buffer.concat([
            Buffer.from([0x8a, payload.length]),
            payload,
          ]);
          try {
            this.socket.write(pong);
          } catch {
            this.alive = false;
          }
        } else if (opcode === 0x8) {
          this.shutdown();
          return;
        }
        // text frames (0x1) and pongs (0xa) are ignored
      }
    }

    handleWispFrame(msg) {
      if (msg.length < 5) return;
      const op = msg.readUInt8(0);
      const streamId = msg.readUInt32LE(1);
      const payload = msg.subarray(5);
      if (op === OP_CONNECT) this.onConnect(streamId, payload);
      else if (op === OP_DATA) this.onData2(streamId, payload);
      else if (op === OP_CLOSE) this.onCloseFrame(streamId);
      // CONTINUE is server→client only
    }

    onConnect(streamId, payload) {
      if (streamId === 0 || payload.length < 4) {
        this.closeStream(streamId, CLOSE_INVALID_INFO, streamId !== 0);
        return;
      }
      const type = payload.readUInt8(0);
      const port = payload.readUInt16LE(1);
      const host = payload.subarray(3).toString("utf8");
      if (
        (type !== WISP_TCP && type !== WISP_UDP) ||
        port < 1 ||
        port > 65535 ||
        host.length === 0 ||
        host.length > 255
      ) {
        this.closeStream(streamId, CLOSE_INVALID_INFO);
        return;
      }
      if (this.streams.size >= maxStreams) {
        this.closeStream(streamId, CLOSE_THROTTLED);
        return;
      }
      const stream = { id: streamId, udp: type === WISP_UDP, host, port, open: false, pending: [], pendingBytes: 0, packets: 0 };
      this.streams.set(streamId, stream);
      if (stream.udp) this.openUdp(stream);
      else this.openTcp(stream);
    }

    openTcp(stream) {
      const sock = net.connect({ host: stream.host, port: stream.port });
      stream.socket = sock;
      sock.setTimeout(connectTimeoutMs);
      sock.on("connect", () => {
        sock.setTimeout(0);
        stream.open = true;
        this.sendWisp(continueFrame(stream.id, initialCredit));
        this.flushPending(stream);
        pump(sock, (chunk) => this.sendWisp(dataFrame(stream.id, chunk)), () => {
          // EOF from the destination: clean close, mirroring WispServer.kt
          // (closeStream(reply = true) sends CLOSE(id, 0x02)).
          this.closeStream(stream.id, CLOSE_CLEAN);
        });
      });
      sock.on("timeout", () => {
        sock.destroy();
        this.closeStream(stream.id, CLOSE_CONNECT_TIMEOUT);
      });
      sock.on("error", (err) => {
        this.closeStream(stream.id, mapError(err));
      });
    }

    openUdp(stream) {
      const sock = dgram.createSocket("udp4");
      stream.udpSocket = sock;
      try {
        sock.bind(0);
      } catch {
        this.closeStream(stream.id, CLOSE_NETWORK_ERROR);
        return;
      }
      sock.on("message", (msg) => this.sendWisp(dataFrame(stream.id, msg)));
      sock.on("error", () => this.closeStream(stream.id, CLOSE_CONNECTION_REFUSED));
      // The connected-socket send target is set lazily on the first datagram.
      stream.target = { host: stream.host, port: stream.port };
    }

    onData2(streamId, payload) {
      const stream = this.streams.get(streamId);
      if (!stream) return;
      if (stream.udp) {
        const sock = stream.udpSocket;
        if (!sock) return;
        try {
          sock.send(payload, stream.target.port, stream.target.host);
        } catch {
          this.closeStream(streamId, CLOSE_CONNECTION_REFUSED);
        }
        return;
      }
      if (!stream.open) {
        if (stream.pendingBytes + payload.length > MAX_PENDING_BYTES) {
          this.closeStream(streamId, CLOSE_NETWORK_ERROR);
          return;
        }
        stream.pending.push(payload);
        stream.pendingBytes += payload.length;
        return;
      }
      const sock = stream.socket;
      if (!sock) return;
      sock.write(payload, () => {
        stream.packets += 1;
        if (stream.packets >= refillThreshold) {
          stream.packets = 0;
          this.sendWisp(continueFrame(streamId, initialCredit));
        }
      });
    }

    onCloseFrame(streamId) {
      const stream = this.streams.get(streamId);
      if (!stream) return;
      this.streams.delete(streamId);
      stream.socket?.destroy();
      try {
        stream.udpSocket?.close();
      } catch {
        /* already closed */
      }
    }

    closeStream(streamId, reason, reply = true) {
      const stream = this.streams.get(streamId);
      if (!stream) return;
      this.streams.delete(streamId);
      stream.socket?.destroy();
      try {
        stream.udpSocket?.close();
      } catch {
        /* already closed */
      }
      if (reply) this.sendWispClose(streamId, reason);
    }

    sendWispClose(streamId, reason) {
      this.sendWisp(encodeWispFrame(OP_CLOSE, streamId, Buffer.from([reason])));
    }

    flushPending(stream) {
      const sock = stream.socket;
      if (!sock) return;
      for (const chunk of stream.pending) sock.write(chunk);
      stream.pending = [];
      stream.pendingBytes = 0;
    }

    shutdown() {
      if (!this.alive) return;
      this.alive = false;
      for (const stream of this.streams.values()) {
        stream.socket?.destroy();
        try {
          stream.udpSocket?.close();
        } catch {
          /* already closed */
        }
      }
      this.streams.clear();
      try {
        this.socket.close();
      } catch {
        /* already closed */
      }
    }
  }

  return { port: server.address().port, close };
}

// --- small builders shared by the relay and tests ---

function dataFrame(streamId, chunk) {
  return encodeWispFrame(OP_DATA, streamId, chunk.subarray(0, RELAY_CHUNK));
}

function continueFrame(streamId, credit) {
  const payload = Buffer.alloc(4);
  payload.writeUInt32LE(credit, 0);
  return encodeWispFrame(OP_CONTINUE, streamId, payload);
}

function mapError(err) {
  if (err?.code === "ECONNREFUSED") return CLOSE_CONNECTION_REFUSED;
  if (err?.code === "ENOTFOUND" || err?.code === "EAI_AGAIN" || err?.code === "EHOSTUNREACH") {
    return CLOSE_HOST_UNREACHABLE;
  }
  if (err?.code === "ETIMEDOUT") return CLOSE_CONNECT_TIMEOUT;
  return CLOSE_NETWORK_ERROR;
}

/** Relay socket → DATA frames until EOF, then a clean close. */
function pump(sock, onData, onEnd) {
  sock.on("data", (chunk) => {
    for (let off = 0; off < chunk.length; off += RELAY_CHUNK) {
      onData(chunk.subarray(off, Math.min(chunk.length, off + RELAY_CHUNK)));
    }
  });
  sock.on("end", onEnd);
}
