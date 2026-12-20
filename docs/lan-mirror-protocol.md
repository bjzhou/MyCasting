# MyCasting LAN Mirror Wire Protocol Specification (v1)

> **Architecture (方案 2)**: Wi-Fi Video-Only Direct Mirroring + Phone Bluetooth A2DP Audio + TV Adjustable Video Sync Delay.
>
> This document is the authoritative wire contract between the TV Receiver module (`:app`, `com.hinnka.mycasting.protocol.lanmirror`) and the Android Phone Sender module (`:sender`, `com.hinnka.mycasting.sender`). Both modules MUST conform to this specification verbatim so they interoperate without shared runtime code.

---

## 1. Design Overview

- **Video path**: The Android phone (`:sender`) captures its screen via `MediaProjection` + `VirtualDisplay`, hardware-encodes video to Annex-B H.264 (or optionally HEVC) using `MediaCodec`, and streams framed access units directly over a low-latency LAN TCP connection to the TV (`:app`). The TV feeds Annex-B units straight into `LowLatencyVideoDecoder`.
- **Audio path**: No audio is captured or transmitted over Wi-Fi. Audio stays on the phone and plays directly to the user's Bluetooth A2DP headphones or speaker. This avoids Android `AudioPlaybackCapture` DRM/game blocks and cuts Wi-Fi CPU/bandwidth overhead.
- **A/V Sync (Bluetooth latency compensation)**: Because Bluetooth A2DP typically introduces ~100–250 ms of playback latency relative to LAN video, the TV exposes an adjustable `btAudioSyncDelayMs` setting (`0..500 ms`, step `20 ms`, default `0 ms`). The TV delays video frame presentation by `btAudioSyncDelayMs` so on-screen video aligns with the phone's Bluetooth audio.

---

## 2. Protocol Constants Summary

| Constant | Value | Notes |
| :--- | :--- | :--- |
| Protocol Version (`ver`) | `1` | Integer `1` |
| mDNS Service Type (Android NSD) | `_mycasting._tcp.` | Trailing dot per `NsdManager` |
| mDNS Service Type (JmDNS) | `_mycasting._tcp.local.` | Full local domain for JmDNS |
| Preferred TCP Stream Port | `7237` | Fallback to OS ephemeral port (`0`) if bound |
| UDP Discovery Broadcast Port | `7238` | Fixed UDP port for discovery fallback |
| UDP Discovery Request Payload | `MYCAST_DISCOVER_V1` | Exact UTF-8 ASCII string |
| Packet Header Magic | `0x4D 0x43 0x53 0x54` | ASCII `"MCST"` |
| Packet Header Size | `20` bytes | Fixed, Big-Endian |
| Max Payload Length | `4_194_304` bytes (`4 MiB`) | Safety cap; larger values are framing errors |
| BT Sync Delay Range | `0..500` ms (step `20` ms) | Default `0` ms |

---

## 3. Discovery (Dual-Layer)

To guarantee reliable LAN discovery across home routers and Android OEM builds, the TV Receiver advertises via **both** mDNS/DNS-SD and a UDP broadcast responder simultaneously. The Phone Sender runs both discovery methods in parallel and deduplicates results by `id` (falling back to `ip:port` if `id` is empty).

### 3.1 Primary: mDNS / DNS-SD

- **TV Receiver (JmDNS)**:
  - Binds JmDNS explicitly to the active LAN IPv4 address (never loopback `127.x`, link-local `169.254.x`, or wildcard `0.0.0.0`).
  - Registers service type `_mycasting._tcp.local.` on the active TCP stream port (preferred `7237`, fallback ephemeral if `7237` is unavailable).
  - Service instance name: TV `deviceName` (sanitized to valid DNS-SD instance label, <= 63 UTF-8 bytes).
- **Phone Sender (`NsdManager`)**:
  - Discovers service type `_mycasting._tcp.` and resolves host IPv4 address, port, and TXT attributes.
- **Required TXT Record Keys** (UTF-8 key=value pairs):

| Key | Example Value | Type / Meaning |
| :--- | :--- | :--- |
| `ver` | `1` | Protocol version (integer as decimal string) |
| `name` | `MyCasting TV` | Human-readable TV display name (UTF-8) |
| `maxW` | `1920` | TV preferred max video width in pixels |
| `maxH` | `1080` | TV preferred max video height in pixels |
| `maxFps` | `60` | TV preferred max frame rate (15..60) |
| `codecs` | `h264` | Comma-separated lowercase video codecs (`h264` mandatory; may include `hevc`) |
| `audio` | `bt` | Fixed `"bt"` (video-only Wi-Fi stream; audio routed via phone Bluetooth A2DP) |
| `id` | `a1b2c3d4` | Stable 8–16 char hex/alphanumeric TV identifier for deduplication |

### 3.2 Fallback: UDP Broadcast Discovery (Port `7238`)

- **TV Receiver**:
  - Listens on UDP port `7238` (`SO_REUSEADDR = true`, `SO_BROADCAST = true`).
  - Ignores any datagram whose UTF-8 trimmed content is not exactly `MYCAST_DISCOVER_V1`.
  - Replies via **unicast UDP** back to `requestPacket.address` and `requestPacket.port` with a single UTF-8 JSON object:

```json
{"ver":1,"id":"a1b2c3d4","name":"MyCasting TV","ip":"192.168.1.50","port":7237,"maxW":1920,"maxH":1080,"maxFps":60,"codecs":"h264","audio":"bt"}
```

- **Response JSON Fields**:
  - `ver` (`int`): Protocol version (`1`).
  - `id` (`string`): Same stable short device ID advertised in mDNS TXT `id`.
  - `name` (`string`): TV display name (`AppSettings.deviceName`).
  - `ip` (`string`): TV active LAN IPv4 address. If blank, sender falls back to `responsePacket.address.hostAddress`.
  - `port` (`int`): Active TCP stream port (e.g. `7237` or fallback ephemeral port).
  - `maxW` (`int`), `maxH` (`int`), `maxFps` (`int`): TV capability caps from `AppSettings`.
  - `codecs` (`string`): Comma-separated lowercase codec list (e.g. `"h264"` or `"h264,hevc"`).
  - `audio` (`string`): `"bt"`.

- **Phone Sender**:
  - Sends UTF-8 `MYCAST_DISCOVER_V1` to `255.255.255.255:7238` (and subnet broadcast address when available) on scan start and periodically (recommended every `1500 ms`–`2000 ms`) while the discovery screen is active.
  - Also supports manual `ip[:port]` connection (defaulting to port `7237` when `:port` is omitted) for isolated networks.

---

## 4. TCP Stream Framing

### 4.1 Socket Requirements

- **Transport**: IPv4 TCP connection initiated by the Phone Sender to TV `ip:port`.
- **Low-Latency Socket Options** (both sides):
  - `tcpNoDelay = true` (`TCP_NODELAY`) — **REQUIRED** to disable Nagle's algorithm.
  - `keepAlive = true` (`SO_KEEPALIVE`).
  - Recommended `receiveBufferSize` / `sendBufferSize` >= `262144` (256 KiB).
  - Recommended read timeout (`soTimeout`): `5000 ms` during initial `HELLO` handshake, then `10000 ms`–`15000 ms` during active streaming (kept alive by periodic `PING`/`PONG`).
- **Byte Order**: All multi-byte integers are **Big-Endian** (Network Byte Order).
- **Writer Serialization**: Each endpoint MUST serialize writes on the TCP `OutputStream` (single writer lock or coroutine actor) so concurrent control packets (`PING`, `REQUEST_IDR`, `STOP`) never interleave with video frames.

### 4.2 Fixed 20-Byte Packet Header

Every message in both directions consists of an exact **20-byte aligned header** immediately followed by `payloadLength` raw payload bytes:

```text
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                magic = "MCST" (0x4D 0x43 0x53 0x54)           |  bytes 0..3
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|     type      |     flags     |          reserved (0)         |  bytes 4..7
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                   payloadLength (int32 BE)                    |  bytes 8..11
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                                                               |  bytes 12..15
+                       ptsUs (int64 BE)                        +
|                                                               |  bytes 16..19
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                 payload (payloadLength bytes)                 |  bytes 20..
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

| Offset | Length | Type | Field | Rules |
| :--- | :--- | :--- | :--- | :--- |
| `0..3` | 4 B | `byte[4]` | `magic` | Must equal `0x4D, 0x43, 0x53, 0x54` (`"MCST"`). Mismatch = fatal protocol error -> close socket. |
| `4` | 1 B | `uint8` | `type` | Message type ID (`0x01`–`0x09`). See Section 5. |
| `5` | 1 B | `uint8` | `flags` | Reserved for future bitflags. Senders MUST write `0x00` in v1. |
| `6..7` | 2 B | `uint16` (BE) | `reserved` | Alignment padding. Senders MUST write `0x0000`. |
| `8..11` | 4 B | `int32` (BE) | `payloadLength` | Payload length in bytes. Valid range: `0..4_194_304` (4 MiB). Negative or `> 4 MiB` = fatal protocol error -> close socket. |
| `12..19` | 8 B | `int64` (BE) | `ptsUs` | Monotonic presentation timestamp in microseconds (for video frames), or sender monotonic milliseconds (for `PING`/`PONG`), or `0` when unused. |

- **Unknown `type` handling**: If `magic` is valid and `0 <= payloadLength <= 4_194_304`, an unrecognized `type` SHOULD be skipped by reading and discarding `payloadLength` bytes (forward compatibility).
- **EOF handling**: Clean `EOF` while reading the 20-byte header terminates the session gracefully; truncated reads mid-header or mid-payload terminate the session immediately.

---

## 5. Message Types

| `type` | Name | Direction | `ptsUs` | Payload |
| :--- | :--- | :--- | :--- | :--- |
| `0x01` | `HELLO` | Sender -> TV | `0` | UTF-8 JSON handshake request |
| `0x02` | `HELLO_ACK` | TV -> Sender | `0` | UTF-8 JSON handshake response |
| `0x03` | `VIDEO_CONFIG` | Sender -> TV | `0` | Raw Annex-B SPS/PPS (or VPS/SPS/PPS) NAL units |
| `0x04` | `VIDEO_IDR` | Sender -> TV | Monotonic µs | Raw Annex-B IDR keyframe access unit |
| `0x05` | `VIDEO_FRAME` | Sender -> TV | Monotonic µs | Raw Annex-B non-keyframe (P-frame) access unit |
| `0x06` | `REQUEST_IDR` | TV -> Sender | `0` | Empty (`payloadLength = 0`) |
| `0x07` | `PING` | Sender -> TV | Sender monotonic ms | Empty (`payloadLength = 0`) |
| `0x08` | `PONG` | TV -> Sender | Echoed `PING.ptsUs` | Empty (`payloadLength = 0`) |
| `0x09` | `STOP` | Either -> Either | `0` | Empty (`payloadLength = 0`) |

### 5.1 `0x01` `HELLO` (Sender -> TV)

Sent as the **first** packet immediately after TCP connect.

```json
{
  "ver": 1,
  "clientName": "Pixel 8 Pro",
  "codec": "h264",
  "width": 1920,
  "height": 1080,
  "fps": 60,
  "rotation": 0
}
```

- `ver` (`int`, required): Must be `1`.
- `clientName` (`string`, required): Display name shown on the TV overlay (e.g. `Build.MODEL` or user device name; TV falls back to remote IP if blank).
- `codec` (`string`, required): `"h264"` (mandatory baseline) or `"hevc"`.
- `width` (`int`, required): Initial encoded video width in pixels (even positive integer, clamped reasonably e.g. `160..3840`).
- `height` (`int`, required): Initial encoded video height in pixels (even positive integer, clamped reasonably e.g. `160..2160`).
- `fps` (`int`, required): Target capture/encode frame rate (e.g. `30` or `60`).
- `rotation` (`int`, optional, default `0`): Informational screen rotation in degrees (`0`, `90`, `180`, `270`).

### 5.2 `0x02` `HELLO_ACK` (TV -> Sender)

TV replies immediately after validating `HELLO`.

```json
{
  "ver": 1,
  "accepted": true,
  "maxW": 1920,
  "maxH": 1080,
  "maxFps": 60,
  "syncDelayMs": 0
}
```

- `ver` (`int`): `1`.
- `accepted` (`boolean`): `true` if the TV accepts the session; `false` if rejected (e.g., unsupported version or codec). When `false`, the TV MAY include `"reason": "<message>"` and closes the socket after flushing `HELLO_ACK`.
- `maxW`, `maxH`, `maxFps` (`int`): TV's active capability limits from `AppSettings`.
- `syncDelayMs` (`int`): TV's current `btAudioSyncDelayMs` (`0..500`).
- **Preemption**: When `accepted == true`, the TV activates a `CastSession` with `CastProtocol.LAN_MIRROR` and `MediaSource.RawStreamMedia(..., audioCodec = null, lowLatency = true)`. Per `CastSessionManager` single-session policy, any prior active session (DLNA, AirPlay, Miracast, or a previous LAN Mirror client) is preempted; if a previous LAN Mirror socket was open, the TV sends `STOP` to it and closes it.

### 5.3 `0x03` `VIDEO_CONFIG` (Sender -> TV)

- Payload: Raw Annex-B codec configuration bytes (`00 00 00 01` or `00 00 01` start-code delimited):
  - H.264: SPS (NAL type 7) + PPS (NAL type 8).
  - HEVC: VPS (NAL type 32) + SPS (NAL type 33) + PPS (NAL type 34).
- `ptsUs`: `0`.
- MUST be sent after receiving `HELLO_ACK` (`accepted == true`) and before the first `VIDEO_IDR`.
- MUST be re-sent whenever the sender reconfigures its encoder (for example, on portrait <-> landscape orientation change or bitrate/resolution change).
- TV feeds `VIDEO_CONFIG` directly to `MediaPipelineHost.submitVideoAccessUnit(data, ptsUs = 0L, isAvcc = false)`.

### 5.4 `0x04` `VIDEO_IDR` & `0x05` `VIDEO_FRAME` (Sender -> TV)

- Payload: Single complete Annex-B encoded video access unit (`00 00 00 01` or `00 00 01` delimited NAL units).
- `0x04` (`VIDEO_IDR`): Marked when `MediaCodec.BufferInfo.flags` contains `MediaCodec.BUFFER_FLAG_KEY_FRAME` (sync frame). Senders SHOULD ensure SPS/PPS was sent via `VIDEO_CONFIG` prior to the IDR (and may also include inline SPS/PPS in the IDR access unit; TV `LowLatencyVideoDecoder` handles both).
- `0x05` (`VIDEO_FRAME`): Non-keyframe (P-frame). Senders MUST disable B-frames (e.g., Baseline/Constrained Baseline or Main profile with `KEY_MAX_B_FRAMES = 0` on API 29+) to keep end-to-end latency minimal.
- `ptsUs`: Monotonic presentation timestamp in microseconds (non-decreasing within a session; e.g., `bufferInfo.presentationTimeUs` from `MediaCodec` or monotonic `System.nanoTime() / 1000L` offset from session start).

### 5.5 `0x06` `REQUEST_IDR` (TV -> Sender)

- Empty payload (`payloadLength = 0`, `ptsUs = 0`).
- Triggered by the TV when `LowLatencyVideoDecoder` requests a fresh keyframe (`PlaybackCommand.RequestKeyFrame`) — e.g., after surface attachment, decoder reset, or packet/frame recovery.
- Sender MUST immediately request an on-demand sync frame from `MediaCodec`:
  ```kotlin
  val params = Bundle().apply {
      putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
  }
  codec.setParameters(params)
  ```

### 5.6 `0x07` `PING` & `0x08` `PONG` (Keepalive & RTT)

- Sender transmits `PING` (`payloadLength = 0`) every `2000 ms` with `ptsUs = SystemClock.elapsedRealtime()` (monotonic milliseconds).
- TV immediately replies with `PONG` (`payloadLength = 0`) echoing `ptsUs` verbatim.
- Sender calculates `rttMs = (SystemClock.elapsedRealtime() - pong.ptsUs).coerceAtLeast(0L)` and uses missed `PONG` responses (e.g., > `8000 ms` without traffic) to detect silent link loss.

### 5.7 `0x09` `STOP` (Either Side)

- Empty payload (`payloadLength = 0`, `ptsUs = 0`).
- Sent on graceful stop (phone user taps Stop, TV remote presses Back/Stop, TV service stops, or session preempted).
- Both sides flush `STOP` (best-effort) and close the TCP socket cleanly.

---

## 6. Session Lifecycle & Edge Cases

```mermaid
sequenceDiagram
    participant Phone as Phone Sender (:sender)
    participant TV as TV Receiver (:app)

    Note over Phone,TV: Discovery (mDNS _mycasting._tcp. + UDP 7238)
    Phone->>TV: UDP 7238 "MYCAST_DISCOVER_V1" (broadcast)
    TV-->>Phone: UDP JSON {"ver":1,"id":...,"ip":...,"port":7237,...}

    Note over Phone,TV: TCP Connect to ip:7237 (TCP_NODELAY=true)
    Phone->>TV: 0x01 HELLO (JSON: clientName, codec, W, H, fps, rotation)
    TV-->>Phone: 0x02 HELLO_ACK (JSON: accepted=true, maxW, maxH, maxFps, syncDelayMs)

    Note over Phone,TV: Active Streaming Loop
    Phone->>TV: 0x03 VIDEO_CONFIG (Annex-B SPS/PPS, ptsUs=0)
    Phone->>TV: 0x04 VIDEO_IDR (Annex-B keyframe, ptsUs=t0)
    Phone->>TV: 0x05 VIDEO_FRAME (Annex-B P-frame, ptsUs=t1)
    TV-->>Phone: 0x06 REQUEST_IDR (if decoder needs recovery/surface attach)
    Phone->>TV: 0x04 VIDEO_IDR (immediate sync frame)

    loop Every 2 seconds
        Phone->>TV: 0x07 PING (ptsUs=nowMs)
        TV-->>Phone: 0x08 PONG (ptsUs=echoedMs)
    end

    Note over Phone,TV: Orientation Change (same TCP connection)
    Phone->>TV: 0x03 VIDEO_CONFIG (new SPS/PPS with new WxH)
    Phone->>TV: 0x04 VIDEO_IDR (new keyframe)

    Note over Phone,TV: Graceful Teardown
    Phone->>TV: 0x09 STOP (or TV -> Phone STOP)
```

### 6.1 Screen Rotation / Resolution Change

When the phone switches between portrait and landscape:
1. The sender MAY keep the existing TCP connection open, recreate its `MediaCodec` + `VirtualDisplay` at the new even-aligned dimensions (within `maxW`/`maxH`), and emit a fresh `0x03 VIDEO_CONFIG` followed by `0x04 VIDEO_IDR`.
2. The TV's `LowLatencyVideoDecoder` parses the new Annex-B SPS dimensions and automatically updates the decoder and TV aspect ratio (`MediaPipelineHost.videoSize`).

### 6.2 TV Video Sync Delay (Bluetooth A2DP Compensation)

- Controlled by `AppSettings.btAudioSyncDelayMs` (`0..500 ms`, step `20 ms`, default `0 ms`).
- Adjusted live via TV Settings or on-screen casting overlay without restarting the TCP stream.
- When `btAudioSyncDelayMs == 0`, the TV submits/renders frames immediately with zero artificial delay.
- When `btAudioSyncDelayMs > 0`, the TV holds presentation by `btAudioSyncDelayMs` ms (bounded to prevent memory growth; dropping stale buffered frames on overflow or when delay is reduced to `0`).
- Audio remains completely independent on the phone's Bluetooth A2DP output.
