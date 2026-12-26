# Lelink (乐播 / 乐联) v1 Receiver Support

## Scope

MyCasting now registers `CastProtocol.LELINK` and starts a Lebo Lelink receiver with the
other casting protocols. The implementation is clean-room Kotlin and does not copy or load any
proprietary native library from the reference APK.

Reference inputs:

- `lbtp_8.20.76_dangbei.apk` (`com.hpplay.happyplay.aw`, version `8.20.76`): `liblelink.so`
  strings were used to confirm the `_leboremote._tcp.` service, `magic-number:PTBL` envelope,
  `/send_videoInfo`, `/lelink-player-info`, `/stream.xml`, `/stream`, `Stream-Time`,
  `Happycast/1.0`, `/heartbat`, `/app_stop_url`, `/reverse`, and the v2 `/lelink-*` routes.
- Public clean-room protocol work used as wire-format cross-checks:
  - <https://github.com/ukewu/macast-lelink-plugin> (MIT) — UDP envelope fields, 128-byte
    mirror framing, IV derivation, and v1 mirror sequence.
  - <https://github.com/wangshuo1468/nubia-link-linux> (Apache-2.0) — POST `/stream`, raw
    AAC-ELD RTP packets, and RTSP audio setup details.
  - <https://github.com/LiYinMeow/NVA2DLNA> (commit `b634a77`, Sep 2026) — phone-verified V1
    browse/reply framing and the minimal numeric device record. This source corrected the earlier
    reply-envelope assumption: the sender probes with `PTBL` but parses `LBTP` replies that are
    broadcast to UDP 25353 (as well as unicast to the probe endpoint).
  - <https://github.com/szf2020/Lebo-mDNS-Client> — real `_leboremote._tcp` TXT sample showing
    the distinct `lelinkport` / `airplay` / `raop` / `mirror` fields.

No reference repository code was copied verbatim. The implementation below is original Kotlin
built around the published protocol facts.

## Supported surface

| Capability | Status |
| --- | --- |
| UDP 25353 discovery (`PTBL` probe → `LBTP` broadcast + unicast legacy record, periodic beacon) | Supported |
| mDNS `_leboremote._tcp.local.` advertisement and refresh on IP/device-name change | Supported |
| Video / music / photo URL push (`/send_videoInfo`, `/play`) | Supported via existing ExoPlayer low-RAM player |
| Play, pause, resume, seek ± seconds, volume ±5, `/scrub`, `/rate` | Supported |
| Reverse `POST /reverse` PTTH event channel: loading/playing/paused/error/stopped, progress, completion, phone-video-hide | Supported |
| Lelink v1 screen mirroring: H.264, AES-CBC I-frame decryption, SPS/PPS replay | Supported |
| Lelink v1 mirror audio: RTP AAC-ELD (payload type 96, 44.1 kHz stereo) | Supported through existing low-latency AAC-ELD player |
| Reverse touch / mouse / keyboard control | Not implemented |
| Proprietary Lelink v2 SRP/Ed25519/ChaCha20 handshake | Not required for discovery/casting; legacy record omits `vv`; v2 setup returns `501` |

Per the current phone-verified V1 implementation, `vv=="2"` is the sole selector for the
proprietary v2 handshake. A record with **no `vv` member** is treated as a legacy/v1 receiver.
MyCasting therefore omits `vv` (it does not rely on `vv=0`). V2 is not required for normal
discovery or casting; the sender chooses the plaintext V1 paths. A sender that still probes
`/lelink-player-info` with a `LeLink-Client-ID` header receives the AirPlay-style capability
plist (`features=223`, H.264 `mst=2`, one display).

## Discovery

### UDP 25353

The sender's probe is `PTBL`. The reply is **`LBTP`**, followed by `xor-key:0000` and the JSON
record on the third CRLF-separated line:

```text
probe:
magic-number:PTBL\r\n
xor-key:0000\r\n
{"type":"search","ver":"31899","sign":"","md5":""}

reply:
magic-number:LBTP\r\n
xor-key:0000\r\n
{...numeric legacy record...}\r\n
```

Only `type=search` probes are answered. The sender usually sends from an ephemeral port but
listens for replies on **UDP 25353**, so the LBTP reply is sent twice: broadcast to limited /
per-interface broadcast addresses on 25353, and unicast to the probe's source endpoint. Sending
only a unicast PTBL reply was the root cause of modern senders showing no device. The receiver
also broadcasts a periodic LBTP record every 30 seconds and ignores its own echoes.

The reply JSON matches the phone-verified minimal record: numeric `lelinkport` / `raop` /
`airplay`, a stable `u`, `deviceip`, `devicename`, and channel `5.0.1`. `vv` is absent.
MyCasting adds the legacy mirror/data fields after those required fields:

```json
{
  "devicename": "Living Room TV",
  "deviceip": "192.168.1.20",
  "u": "<stable device UUID>",
  "lelinkport": 52245,
  "raop": 52245,
  "airplay": 52245,
  "channel": "5.0.1",
  "devicemac": "02:AA:BB:CC:DD:EE",
  "mirror": "40105",
  "port": 52245,
  "remote": 52245,
  "name": "Living Room TV",
  "ip": "192.168.1.20",
  "deviceid": "02AABBCCDDEE",
  "version": "1",
  "w": 1920,
  "h": 1080,
  "feature": "0",
  "lebofeature": "0",
  "ver": "3.18.99"
}
```

`lelinkport` is the HTTP/RTSP control port. `mirror` is the raw H.264 data port. For maximum
compatibility this implementation binds control and mirror to the same control listener and
points `port`, `lelinkport`, `raop`, `airplay`, and `remote` at it. The control port prefers
`52245` and falls back to an ephemeral port when occupied. The mirror port is always ephemeral.

### mDNS

JmDNS registers `_leboremote._tcp.local.` on the active LAN IPv4 with the same `lelinkport`,
`mirror`, `raop`, `airplay`, `u`, `ver`, `devicemac`, display dimensions, channel `5.0.1`, and
device name as TXT records (again without `vv`). The advertisement is refreshed when `deviceName`, `maxResolution`, `maxFps`, or
the LAN IP changes. If UDP 25353 cannot be bound, mDNS/HTTP stay active and the protocol status
remains available; the warning is logged.

## HTTP control (control port)

| Method | Path | Behavior |
| --- | --- | --- |
| GET | `/server-info` | XML plist device/model/flags handshake |
| GET | `/ping`, `/info` | Empty `200 text/parameters` |
| GET | `/scrub` | Optionally applies `position` (seconds or `HH:MM:SS`) and `volume` (0..100), then returns `duration: %.3f\r\nposition: %.3f\r\n` |
| GET | `/playback-info`, `/lelink-playinfo` | XML plist `duration`, `position`, `uuid`, `playid`, `state`, `rate` |
| GET | `/lelink-player-info` | Playback plist for v1; capability plist when a v2 client header is present |
| POST | `/send_videoInfo` (case-insensitive) | JSON `{playUrl/url, urlId/urlID, mStartPosition/startPosition, header}` |
| POST | `/play` | `text/parameters` or plist `Content-Location`, `Start-Position`, `Content-URLID` |
| POST | `/rate?value=` | `<= 0` pauses, `> 0` resumes |
| POST | `/scrub?position=&volume=` | Applies seek/volume |
| POST | `/add_volume`, `/volume_up` / `/sub_volume`, `/volume_down` | Adjusts logical volume by 5 |
| POST | `/stop`, `/app_stop_url`, `/close_cast` | Ends local playback/mirror and sends stopped + `phonevideohide` |
| POST/GET | `/reverse` | Upgrades to `101 Switching Protocols`, `Upgrade: PTTH/1.0`; pushes XML plist events |
| POST | `/heartbat`, `/feedback`, `/lelink-feedback` | Empty success heartbeat |
| PUT | any | Reads and discards a bounded body, then returns success |

Unknown non-v2 requests also return a permissive empty success, matching senders' expectations.
Request bodies are capped at 2 MiB, headers at 64 KiB, and malformed/oversized requests are dropped
without affecting the listener.

### Media request details

`/send_videoInfo` accepts `header` as a JSON object, a JSON-encoded object string, or raw
`Key: Value` lines. `Referer`, `User-Agent`, `Cookie`, and custom `X-*` headers are preserved.
Hop-by-hop or unsafe headers (`Host`, `Content-Length`, `Transfer-Encoding`, `Connection`, ...)
and `Accept-Encoding` are removed before handing the map to ExoPlayer. `Start-Position` accepts
seconds (`12.5`) or a clock string (`00:01:30.500`). `/play` also accepts XML/binary plist bodies
through the existing `PlistCodec.parseMapAuto`.

The request starts a new `CastProtocol.LELINK` URL session using the existing low-memory ExoPlayer
path. The start offset is passed as `UrlMedia.startPositionMs`, and custom headers are passed as
`UrlMedia.headers`.

### Reverse event channel

After `101 Switching Protocols`, the server pushes concatenated XML plist documents. Events:

- `{"state":"loading"|"playing"|"paused"|"error"|"stopped","urlID":"..."}`
- every 1.5 s while playing/paused with a known duration:
  `{"Duration":<seconds>,"Position":<seconds>,"urlID":"..."}`
- natural end of a URL item: `{"stoptype":"media_completion","urlID":"..."}`
- sender-requested stop: state `stopped`, then `{"stoptype":"phonevideohide","urlID":""}`

The initial state is sent 250 ms after the 101 response (but never a bare `stopped`, which some
senders interpret as a stop command). Event output is serialized per socket and dead channels are
removed on write failure or EOF.

## Lelink v1 screen mirroring

### RTSP-style control

The `lelinkport` listener also accepts unencrypted AirPlay-style RTSP:

- `GET /stream RTSP/1.0` / `GET /stream.xml` → plist with `width`, `height`,
  `refreshRate=60.0`, `overscanned=false`, and
  `streams[0] = {type:110, dataPort:<mirror port>, controlPort:<mirror port>}`.
- `ANNOUNCE` → starts/keeps the mirror session.
- `SETUP` (video) → `Transport: RTP/AVP/TCP;unicast;mode=record;server_port=<mirror port>`.
- `SETUP` for an audio path or a UDP transport → reserves a real UDP port and returns a canonical
  `RTP/AVP/UDP;...;server_port/control_port/timing_port=<port>` transport while preserving the
  sender's `client_port`.
- `RECORD`, `OPTIONS`, `GET_PARAMETER`, `SET_PARAMETER` → prompt `200 RTSP/1.0` with `CSeq` and
  `Session`.
- `TEARDOWN` → `200`, then closes the active mirror data connection and ends the cast session.

`POST /stream` is also accepted on either the control port or mirror data port. It returns the
stream plist and switches that same socket to raw frames after the response.

### Data stream

The mirror data socket accepts any combination of:

1. HTTP-style handshake requests (`GET /stream.xml`, `GET /stream`, `POST /stream`) with a
   `Stream-Time` header.
2. Raw 128-byte little-endian frame headers followed by payload:

| Offset | Size | Meaning |
| --- | --- | --- |
| 0 | u32 LE | frame/payload length |
| 4 | u8 | payload type: `0` video, `1` AVCC codec config; values `>1` are timing/metadata skipped |
| 5 | u8 | payload flags; AirPlay-style senders set `0x10` on an IDR. Legacy Lelink may instead use a u16 LE type at 4..5. |
| 6 | u16 LE | legacy marker: real phones keep `262` for video **and** codec config; older variants use `6` for AVCC config and `4` for legacy SPS/PPS config |
| 8 | u64 LE | sender timestamp (informational) |
| 16 / 20 | f32 LE | width / height |
| 127 | u8 | explicit legacy AES-encrypted-IDR marker (`1` = encrypted). It is **not** a generic keyframe flag. |

Heartbeat frames have marker 262 and length 0; they never reach the decoder. Payload may be raw
H.264 NAL, Annex-B, or 4-byte-length-prefixed AVCC. The implementation accepts both layouts and
detects the optional extra 4-byte payload-length prefix used by different SDKs.

**Payload type must win over marker.** A physical OPPO phone (`PMA110`, `HappyCast3,1` /
`AirPlay/150.33`) captured on the LAN sent SPS/PPS with byte4=`1`, byte5=`0`, bytes6..7=`0x0106`
(marker 262), while video frames use byte4=`0`, marker 262. Classifying by marker first treats the
AVCDecoderConfigurationRecord as a fake H.264 NAL, so the decoder never receives SPS/PPS and the
screen stays black even though RTSP and frames look healthy. MyCasting now classifies byte4
(`payloadType`) first, then uses the legacy marker only for payloadType 0.

### H.264 keyframe protection

Some legacy Lelink v1 senders AES-128-CBC encrypt only the slice bytes of IDR frames:

```text
key = MD5("Happycast/1.0") XOR 0x78
iv  = MD5(Stream-Time header string) XOR 0x78
```

The one-byte NAL header remains plaintext. Encryption is performed **only when header byte 127 is
exactly 1**, which is the explicit encryption marker. A `Stream-Time` header or an H.264 NAL type 5
does not by itself mean the frame is encrypted. The captured OPPO phone sends `Stream-Time` and
plaintext IDRs with byte127=0; decrypting every NAL type 5 corrupted normal frames (ffmpeg reported
`non-existing PPS 1 referenced` / `non-intra slice in an IDR`). After removing any outer 4-byte
payload-length prefix, `floor((nal_au_size - 1) / 32) * 16` bytes immediately after the NAL header
are decrypted when encrypted; the tail stays plaintext. The pin vectors used by unit tests are:

```text
key = 89c69b1c25b0aaf889f22875cabdf38e
iv("12345") = fa04b37692f20814344cd910e9803603
```

Decrypted frames are normalized to Annex-B, SPS/PPS from AVCDecoderConfigurationRecord (or the
legacy marker-4 layout) are submitted as codec config, and the newest parameter sets are replayed
in front of every IDR so a decoder reconfigure/orientation change never loses its CSD.

### Audio

Mirror audio uses RTP payload type 96 with raw AAC-ELD access units (no ADTS header). The RTSP
negotiation allocates a UDP port; the RTP receiver source-IP/source-port locks to the active
sender, drops duplicate/reordered sequence numbers, handles CSRC/extension/padding, and submits
the raw access unit to the existing low-latency audio player as `AudioCodec.AAC_ELD` at 44.1 kHz,
stereo, with AudioSpecificConfig `F8 E8 50 00` (AOT 39, 480 samples). If a device has no AAC-ELD
decoder, video mirroring still runs; audio simply produces no output.

### Lifecycle and safety

- One mirror session is active at a time. A sender IP change or a new URL push closes the old raw
  socket and starts the new session.
- Data sockets have a 20 s read timeout. A watchdog ends a session after 30 s with no frames, or
  20 s after the last video frame (heartbeats alone do not keep a dead picture alive).
- `TEARDOWN`, sender socket EOF, local TV Stop, a URL push, or another protocol preempting the
  cast all reset the same session state and remove sockets.
- All lifecycle operations are idempotent; malformed headers/frames are bounded and close only
  that connection.

## Integration

- `core/model/CastProtocol.kt`: `LELINK("乐播 Lelink")`.
- `core/model/AppSettings.kt` + `core/settings/SettingsRepository.kt`: `enableLelink`, default on,
  persisted under `enable_lelink`.
- `core/bus/ProtocolRegistry.kt`: `LelinkProtocolFactory`.
- `service/CastReceiverService.kt`: syncs LELINK like the other protocols; multicast/Wi-Fi/wake
  locks already held by the service cover UDP/mDNS.
- `ui/StandbyViewController.kt` + `res/layout/activity_main.xml`: a wide Lelink status strip shows
  the live protocol state/port.
- `ui/SettingsDialogController.kt` + `res/layout/dialog_settings.xml`: Lelink on/off row in the
  settings protocol list (D-pad chain: DLNA → Lelink → Android Mirror → optional Miracast).
- Diagnostics lists Lelink alongside the existing protocols.

The `AirPlayRtspMirrorServer` snapshot call was also changed from Kotlin `toList()` to
`toTypedArray()` because `ConcurrentHashMap.newKeySet()` is weakly consistent; the full suite
previously hit an intermittent `NoSuchElementException` during concurrent `stop()`.

## Runtime validation

The debug APK was installed on a disposable Android 14 / API 34 Android TV x86_64 emulator and
exercised over adb:

- logs showed `_airplay`, `_mycasting`, and `_leboremote` mDNS registration plus
  `Lelink control server started on TCP port 52245` and an ephemeral mirror data port;
- after correcting the reply framing, a real UDP `PTBL` search datagram sent through an emulator
  host-UDP redirect received the expected `magic-number:LBTP` third-line JSON record with numeric
  `lelinkport` / `raop` / `airplay` = 52245, `channel="5.0.1"`, and no `vv` member;
- `GET /server-info` returned `200` with the XML plist; `POST /send_videoInfo` created an ExoPlayer
  and a `LELINK` `UrlMedia` session (the fullscreen UI showed the buffering state); `POST /stop`
  returned to the standby dashboard;
- the D-pad reached the new Lelink settings row, toggling it persisted `enable_lelink=false`,
  closed the control port, and toggling it again restarted the listener and mDNS advertisement;
- the standby screenshot confirmed the new wide Lelink status strip fits the existing TV layout
  alongside AirPlay, DLNA, and Android Mirror.

Android runtime checks cover startup, discovery, HTTP control, UI integration, and service
lifecycle.

### Physical-phone screen-mirror capture

The protocol classes were also run on the Windows host as a manual LAN diagnostic harness
(`LelinkLanLiveHarness`), and a physical OPPO phone (`192.168.5.221`, `PMA110`, Android Lebo app)
connected through the real Wi-Fi LAN. Captured exchanges included:

- `GET /server-info` with `HappyCast3,1` / `x-lelink-session-id` / `x-lelink-platform: Android`;
- data-socket `GET /stream.xml` with `User-Agent: Happycast/1.0` and
  `Stream-Time: 2026-12-26 13:22:06`;
- RTSP `ANNOUNCE` SDP for AAC-ELD, `/41/video` TCP SETUP, `/41/audio` UDP SETUP, `RECORD`,
  `GET_PARAMETER`, `SET_PARAMETER`, periodic `OPTIONS`;
- `POST /stream` with a binary plist mirror-info body;
- real 128-byte headers with payloadType=1/config marker262, payloadType=0/video marker262,
  byte127=0 plaintext IDRs, and AAC-ELD RTP payload type 96.

With both fixes in place, the full captured Annex-B bitstream was decoded by ffmpeg to a
1920x1080 image of the phone's home screen (not just parsed headers). This is direct real-phone
interoperability evidence for discovery, RTSP mirror negotiation, config extraction, IDR handling
and H.264 validity. The final Android APK still needs the normal on-device check on the user's TV
decoder hardware.

## Tests

`app/src/test/java/com/hinnka/mycasting/protocol/lelink/` covers:

- protocol constants, discovery envelope/JSON/TXT, real search parsing, media request headers and
  clock positions, plist responses, factory registration (`LelinkProtocolCodecTest`);
- pinned key/IV vectors, frame header parsing including byte4 payloadType/byte5 flags/byte127
  encryption marker, AES-CBC decryption of raw/Annex-B/AVCC encrypted keyframes, plaintext IDR
  pass-through, AVCC config conversion, RTP AAC-ELD parser (`LelinkMirrorCodecTest`);
- real UDP loopback search/reply and non-search echo suppression (`LelinkUdpDiscoveryTest`);
- raw data-socket handshake, Stream-Time IV, config/keyframe decryption, the real-phone
  payloadType=1/config + marker262 capture shape, plaintext IDR handling, SPS/PPS replay, prefix
  handling, sender disconnect and RTP audio delivery (`LelinkMirrorManagerTest`);
- full HTTP receiver loopback: `/send_videoInfo`, reverse PTTH events, playback-info, rate/scrub/
  volume commands, stop; RTSP mirror: `/stream`, audio SETUP, encrypted H.264 frames, dimension
  change, AAC-ELD RTP and TEARDOWN (`LelinkReceiverTest`).

Run:

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleDebug
```

These are JVM loopback tests plus a compiled debug APK. They do not claim a physical-device
interop certification against the supplied Lebo APK; the v2 encrypted protocol and reverse-control
channel remain explicit non-goals.
