# WISP_BRIDGE.md — OpenVM Wisp relay protocol (single source of truth)

This document is the **single source of truth** for the Wisp wire protocol as used by
OpenVM. It is implemented twice, byte-for-byte identically:

| Implementation | File | Runs where |
| --- | --- | --- |
| Android (production) | `android/app/src/main/java/dev/openvm/app/wisp/WispServer.kt` | inside the app process, `127.0.0.1`, pure JVM (no `android.*` imports) |
| CI/desktop mirror | `scripts/wisp-mirror.mjs` | Node ≥ 24, zero dependencies |

Both are validated against the **real client**: `wispBackend()` from `unkernel`
(`0.3.0-261207-8a09fc1`), extracted from `unkernel/dist/_chunks/core.mjs`
(function `wispBackend`, `packet()`, `CLOSE_REASONS`, `TYPE_TCP/TYPE_UDP`,
`FAKE_BASE`). The extraction below was cross-checked against the public spec
(<https://github.com/MercuryWorkshop/wisp-protocol/blob/v2/protocol.md>, "Wisp v2.1").
Where the public spec and the unkernel client disagree, **the unkernel client wins**
(documented case: the INFO handshake frame — see §3).

## 1. Transport

- One WebSocket connection (RFC 6455) between the guest's network backend
  (`wispBackend` inside the WebView page) and the on-device relay.
- URL: `ws://127.0.0.1:<port>/` (trailing slash; any path is accepted).
  The relay binds **only** to `127.0.0.1` — nothing off-device can reach it.
- The client is a browser WebSocket (`new WebSocket(url)`): it requests **no
  subprotocol** and always sends **masked** frames. The server must therefore
  accept an upgrade request without `Sec-WebSocket-Protocol` and must unmask
  client frames. The server does not echo a subprotocol.
- Server→client frames are unmasked, opcode `0x2` (binary). Client→server frames
  are opcode `0x2` (binary); `0x1` text is ignored; `0x0` continuation is
  assembled; `0x9`/`0xA` ping/pong handled per RFC 6455.
- One wisp frame == one WebSocket binary message. The client never fragments a
  wisp frame across continuation frames, but the server tolerates it.
- Inbound frame cap: 1 MiB (larger → WS close 1009).

### Upgrade handshake (server side)

```
GET / HTTP/1.1
Host: 127.0.0.1:<port>
Upgrade: websocket
Connection: Upgrade
Sec-WebSocket-Key: <base64 16 random bytes>
Sec-WebSocket-Version: 13
Origin: https://appassets.androidplatform.net   (browser)
```

Response (no subprotocol line):

```
HTTP/1.1 101 Switching Protocols\r\n
Upgrade: websocket\r\n
Connection: Upgrade\r\n
Sec-WebSocket-Accept: base64(sha1(Sec-WebSocket-Key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))\r\n
\r\n
```

The page origin is `https://appassets.androidplatform.net`, so the WebView runs
with `mixedContentMode = MIXED_CONTENT_ALWAYS_ALLOW` (EngineController) to allow
the `ws://` connection — otherwise the browser blocks it as mixed content.

## 2. Frame layout

Every wisp frame is exactly:

```
offset 0      opcode   uint8
offset 1      streamId uint32 little-endian
offset 5      payload  (rest of the message, may be empty)
```

All integers are **little-endian**. `streamId` is chosen by the client
(unkernel: sequential starting at 1; the public spec says random — the server
never assumes). Stream id `0` is reserved for the handshake (§3).

## 3. Handshake after upgrade — CONTINUE on stream 0

Immediately after sending `101`, the server MUST send:

```
opcode 0x03 CONTINUE, streamId = 0, payload = uint32 LE = INITIAL_CREDIT (65536)
```

The unkernel client waits for this frame as its handshake probe: the first
message must be opcode `3` with `length >= 9`; it reads the credit at offset 5
LE into `initialCredit` and applies it to **every stream it later opens**
(`st.credit = initialCredit`). It does not check the stream id, but the public
spec reserves id 0 for it, so id 0 it is.

**Deviation from wisp v2.1:** the public spec defines a `0x05 INFO` exchange
(server INFO → client INFO → CONTINUE stream 0). The unkernel client never sends
INFO and would ignore a leading INFO frame forever (it only accepts opcode 3 as
the first message; a spec-conformant server would then time out waiting for the
client INFO). OpenVM therefore speaks the v1-style handshake the client actually
implements: no INFO, straight to `CONTINUE(0, 65536)`. The client's failure to
send INFO also means the server must not require `Sec-WebSocket-Protocol`.

Credit semantics (both directions of understanding):
- Credit counts **packets** (DATA frames), not bytes.
- The client sends a DATA frame only while `credit > 0` and decrements its
  credit by 1 per DATA frame (TCP streams only; UDP is never credit-gated).
- A CONTINUE frame from the server **replaces** the client's credit with the
  payload value (`st.credit = getUint32(payload)`), i.e. the payload means
  "you may send this many more packets". The server sends `CONTINUE(id, 65536)`
  on TCP stream accept and again after every `REFILL_THRESHOLD` (1024)
  consumed packets.

## 4. CONNECT (opcode 0x01, client → server)

Payload:

```
offset 0    streamType uint8    0x01 = TCP, 0x02 = UDP
offset 1    port       uint16 little-endian
offset 3    host       UTF-8 bytes, no NUL, to end of payload
```

- The client may send DATA for the stream immediately after CONNECT, without
  waiting for the accept CONTINUE — the server must buffer that data until the
  destination socket is established (buffer cap 1 MiB).
- **DNS**: the guest's DNS is intercepted inside unkernel's net stack
  (`dnsQuery()` → `backend.lookup(name)`); `wispBackend.lookup()` hands out
  synthetic IPv4s in `198.18.0.0/16` and maps them back to names, so the server
  receives the **hostname**, not an IP, in CONNECT. The server performs DNS
  resolution itself (its own resolver / system DNS). Direct dials to real IPs
  (e.g. `127.0.0.1`) arrive as the IP string and work the same way.
- Invalid CONNECT (bad type, port 0, empty/oversized host) → CLOSE `0x41`.
- CONNECT on an already-used stream id → CLOSE `0x41`.
- More than `MAX_STREAMS` (16) concurrent streams → CLOSE `0x49` (throttled).

## 5. DATA (opcode 0x02)

- Payload is raw bytes for/from the destination.
- Client → server: TCP payload chunks are coalesced by the client up to
  `MAX_PACKET = 65536` bytes per frame; every DATA frame consumes one credit.
  UDP datagrams are one datagram per DATA frame, no credit.
- Server → client: relayed socket bytes; the server keeps frames ≤ 64 KiB.

## 6. CONTINUE (opcode 0x03, server → client)

Payload: `uint32 LE` = number of packets the client may now send (credit is
replaced, not added — §3). Never sent for UDP streams. The client never sends
CONTINUE.

## 7. CLOSE (opcode 0x04, both directions)

Payload: one `uint8` reason. Any CLOSE immediately tears the stream (and its
socket) down.

| Byte | Meaning | Sent by |
| --- | --- | --- |
| `0x01` | unspecified error | server |
| `0x02` | voluntary/clean close | both |
| `0x03` | network error | server |
| `0x41` | invalid destination info | server |
| `0x42` | host unreachable / unresolvable | server |
| `0x43` | connect timed out | server |
| `0x44` | connection refused | server |
| `0x47` | transfer timed out | server (unused in OpenVM) |
| `0x48` | blocked by proxy | server (unused in OpenVM) |
| `0x49` | throttled (stream limit) | server |
| `0x04`, `0x81`, `0xC0`–`0xC2` | v2.1 handshake/client/auth codes | not used (no INFO) |

The unkernel client maps CLOSE reasons to guest-visible errors: `0x02` → clean
close; `0x44` → `ECONNREFUSED`; everything else → error with the reason text.
CLEAN TCP close (socket EOF) is reported as CLOSE `0x02`. Socket errors are
CLOSE `0x03`; DNS failure CLOSE `0x42`; connect timeout (10 s) CLOSE `0x43`;
connection refused CLOSE `0x44`.

When the client closes (guest closed the socket), it sends CLOSE `0x02` and the
server releases the stream without replying.

## 8. UDP streams (CONNECT streamType `0x02`)

- The server binds an ephemeral UDP socket and "connects" it to `host:port`.
- DATA frames ↔ datagrams 1:1 in both directions; **no CONTINUE ever**.
- ICMP port-unreachable → CLOSE `0x44`; other socket errors → CLOSE `0x03`.
- The guest's normal DNS does **not** use wisp UDP (net stack intercepts it,
  §4); UDP streams carry everything else (QUIC, NTP, direct resolver queries…).

## 9. Server requirements (both implementations)

1. Bind `127.0.0.1`, pick a free port (port 0), expose the chosen port.
2. RFC 6455 upgrade per §1; unmask client frames; answer pings; obey close
   handshake; lengths 7/16/64-bit (big-endian inside the WS layer).
3. Send `CONTINUE(0, 65536)` immediately after the upgrade.
4. CONNECT → real socket via the OS resolver; map failures to CLOSE reasons;
   accept-reply with `CONTINUE(id, 65536)`; buffer early DATA (≤ 1 MiB).
5. Relay both directions concurrently (thread pair per stream or selector).
6. Enforce ≤ 16 concurrent streams (configurable in the Kotlin server).
7. Tear every stream down when the WebSocket dies; clean shutdown on stop().
8. Never accept connections off loopback.

## 10. How this is proven

- `scripts/wisp-mirror.test.mjs` boots the **real** unkernel Alpine VM on Node 24
  with `net: wispBackend("ws://127.0.0.1:<mirrorPort>/")`, drives all guest
  traffic through `scripts/wisp-mirror.mjs` (the JS twin of `WispServer.kt`),
  and asserts `vm.exec('wget', ['-qO-', 'https://example.com'])` returns
  `Example Domain` — i.e. guest TCP + TLS + server-side DNS through the relay
  all work. Runs in CI (`OPENVM_SKIP_E2E=1` skips).
- `android/app/src/test/java/dev/openvm/app/wisp/WispServerTest.kt` runs the
  Kotlin server on the plain JVM: connects with `java.net.http` WebSocket
  client, hand-writes a CONNECT to a local TCP echo socket, and asserts DATA
  relay in both directions plus clean CLOSE teardown, per this document.
