# Reference APK Architectural & Compatibility Analysis

> **Scope & Provenance Notice**
> This document summarizes clean-room architectural, protocol-compatibility, manifest, and low-end Android TV hardware optimization findings derived from inspecting `com.hpplay.happycast.apk` (v6.0.66, `minSdk=24`, `targetSdk=34`) alongside Android TV platform specifications (API 24–37).
>
> **Important Finding on the Reference APK**: `com.hpplay.happycast.apk` (`versionName=6.0.66`) is the **HappyCast / 乐播投屏 mobile client** rather than the standalone TV APK (`com.hpplay.happyplay.aw`). However, it is unusually valuable as a reference because it bundles:
> 1. The complete **sender/source protocol stacks** (`AirPlay`, `FairPlay/RAOP`, `DLNA/UPnP`, `Wi-Fi Direct`, `mDNS`) used across major Chinese & international casting ecosystems—exposing the exact receiver-side TXT records, ports, SOAP actions, GENA events, and edge-case quirks senders expect.
> 2. Embedded **sink/receiver media engine components** (native `liblelink_rabbit.so`, `liblbplayer.so`, `MirrorPlayer`, `DecoderGLSurface`, `IjkMediaCodecInfo`) and TV troubleshooting/settings metadata—exposing production low-end TV/projector `MediaCodec` flags, SoC workarounds, and UX flows.
>
> No proprietary binaries, assets, keys, or source code are copied into `MyCasting`.

---

## 1. AndroidManifest, Permissions & Android TV Platform Requirements

### 1.1 Observations from Reference APK (`com.hpplay.happycast` v6.0.66)
- Declares `android:usesCleartextTraffic="true"` + `@xml/network_security_config` with `<base-config cleartextTrafficPermitted="true" />` (essential because LAN DLNA, AirPlay HTTP/RTSP, and local media URLs use cleartext HTTP).
- Declares `android:hardwareAccelerated="true"` and `android:largeHeap="true"` (useful as a safety net for photo/UI caches, though MyCasting should stay low-memory by design).
- Uses modern Android 14+ typed foreground services: `foregroundServiceType="mediaPlayback|connectedDevice"` (in `MediaPushService` and `ForegroundService`).
- Declares `CHANGE_WIFI_MULTICAST_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `WAKE_LOCK`, `MODIFY_AUDIO_SETTINGS`, `INTERNET`, `POST_NOTIFICATIONS`.
- Because the reference APK is a mobile client, it marks `camera`, `nfc`, `usb.host`, and `usb.accessory` as `android:required="true"` and lacks Leanback TV entries—**MyCasting must NOT copy those mobile-only requirements**.

### 1.2 Required `AndroidManifest.xml` Blueprint for MyCasting (Android TV, `minSdk=24`, `targetSdk=37`)

#### Hardware / Software Features
```xml
<uses-feature android:name="android.software.leanback" android:required="false" />
<uses-feature android:name="android.hardware.touchscreen" android:required="false" />
<uses-feature android:name="android.hardware.wifi" android:required="false" />
<uses-feature android:name="android.hardware.wifi.direct" android:required="false" />
<uses-feature android:name="android.hardware.microphone" android:required="false" />
```
- Marking `leanback` and `touchscreen` as `required="false"` allows installation on both certified Android TV / Google TV devices and uncertified AOSP Android TV boxes / budget projectors (which often omit the Leanback system feature flag or expose a fake touchscreen).
- Marking `wifi` / `wifi.direct` as `required="false"` lets Ethernet-only TV boxes still install the app and use DLNA + AirPlay while gracefully disabling Miracast at runtime via `PackageManager.hasSystemFeature(FEATURE_WIFI_DIRECT)`.

#### Permissions (API 24–37 Safe)
| Permission | API Scope | Purpose |
|---|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE` | All | TCP/UDP/HTTP/RTSP/RTP servers & network state monitoring |
| `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` | All | Wi-Fi IP/interface info, `WifiLock`, Wi-Fi Direct P2P |
| `CHANGE_WIFI_MULTICAST_STATE` | All | Required to acquire `WifiManager.MulticastLock` for SSDP (`239.255.255.250:1900`) and mDNS (`224.0.0.251:5353`) |
| `ACCESS_FINE_LOCATION` (+ `ACCESS_COARSE_LOCATION`) | `maxSdkVersion="32"` | Required by `WifiP2pManager` on Android 8–12 |
| `NEARBY_WIFI_DEVICES` (`usesPermissionFlags="neverForLocation"`) | API 33+ | Replaces location permission for `WifiP2pManager` and Wi-Fi Direct on Android 13–16+ |
| `WAKE_LOCK` | All | Keep CPU/network active during casting; pair with `WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON` during playback |
| `MODIFY_AUDIO_SETTINGS` | All | Audio focus & volume control for DLNA `RenderingControl` and AirPlay audio |
| `RECEIVE_BOOT_COMPLETED` | All | Optional auto-start receiver service on TV/projector boot |
| `FOREGROUND_SERVICE` | API 28+ | Keep receiver service alive in background |
| `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | API 34+ | Required for `mediaPlayback` foreground service type |
| `FOREGROUND_SERVICE_CONNECTED_DEVICE` | API 34+ | Required for `connectedDevice` foreground service type (Wi-Fi Direct / LAN casting) |
| `POST_NOTIFICATIONS` | API 33+ | Foreground service notification visibility |

#### Application, Activity, Service & Boot Receiver Rules
- `<application android:banner="@drawable/tv_banner" android:usesCleartextTraffic="true" android:networkSecurityConfig="@xml/network_security_config" ...>`
  - Provide a 320×180dp TV banner drawable so Android TV launchers display a crisp card.
- Main Activity:
  - Include **both** `android.intent.category.LEANBACK_LAUNCHER` and `android.intent.category.LAUNCHER` (so it appears on both Android TV Leanback and AOSP/projector launchers).
  - Set `android:launchMode="singleTask"` and `android:configChanges="keyboard|keyboardHidden|navigation|orientation|screenSize|screenLayout|smallestScreenSize|uiMode|density"` so HDMI hot-plug, display mode switches, or remote pairing do not recreate the activity and drop an active cast surface.
- Foreground Service (`CastReceiverService`):
  - `android:foregroundServiceType="mediaPlayback|connectedDevice"`
  - **Android 14/15 (`targetSdk >= 34`) Caveat**: Starting a `connectedDevice` foreground service from `BOOT_COMPLETED` is restricted on API 35+ unless exempted or started with permitted types/conditions. Wrap `startForegroundService` in a `try/catch (ForegroundServiceStartNotAllowedException)` and fall back to starting the service when the main Activity launches (or use `mediaPlayback` only when permitted).
- `BroadcastReceiver` registration on API 33+:
  - As seen in the reference APK (`WDirectControlImp`), dynamic `registerReceiver()` calls MUST pass `ContextCompat.RECEIVER_EXPORTED` / `RECEIVER_NOT_EXPORTED` on API 33+ (use `ContextCompat.registerReceiver` to avoid `SecurityException`).

---

## 2. Miracast / Wi-Fi Direct Sink Architecture (Android 7–15)

### 2.1 Lessons from Reference APK (`com.hpplay.component.wifidirect`)
The reference APK implements Wi-Fi Direct (`WDirectControlImp`, `WDirectServerManager`, `WDirectChannelManager`, `WDirectStateListenReceiver`) for P2P transport and highlights several hard-won Android P2P stability rules:
1. **Stale Group / Driver Cleanup Before Starting**: Cheap TV/projector Wi-Fi chipsets (Realtek, MediaTek, Broadcom, Amlogic Wi-Fi modules) frequently return `WifiP2pManager.BUSY (2)` if a previous P2P group or discovery was left dangling. Always execute:
   `stopPeerDiscovery()` → `cancelConnect()` → `clearLocalServices()` → `removeGroup()` → **delay ~800–1000ms** → start sink advertising/discovery.
2. **Channel Auto-Recovery**: Always pass a `WifiP2pManager.ChannelListener` to `WifiP2pManager.initialize()`; on `onChannelDisconnected()`, re-initialize the channel automatically.
3. **5 GHz Channel Preference**: `WDirectUtils` maps Wi-Fi frequencies (2412–2484 MHz ch 1–14; 5180–5240 MHz ch 36–48; 5745–5825 MHz ch 149–165) and prefers non-congested 5 GHz channels to avoid 2.4 GHz Bluetooth/Wi-Fi interference during mirroring.
4. **Broadcasts to Monitor**:
   - `WIFI_P2P_STATE_CHANGED_ACTION` (`EXTRA_WIFI_STATE == WIFI_P2P_STATE_ENABLED`)
   - `WIFI_P2P_PEERS_CHANGED_ACTION`
   - `WIFI_P2P_CONNECTION_CHANGED_ACTION` (inspect `NetworkInfo.isConnected()` + `WifiP2pInfo` via `requestConnectionInfo` and `WifiP2pGroup` via `requestGroupInfo`)
   - `WIFI_P2P_THIS_DEVICE_CHANGED_ACTION` (extract `WifiP2pDevice` for self MAC/name/status)
5. **Hidden Device Name API**: `WifiP2pManager.setDeviceName(Channel, String, ActionListener)` is invoked via reflection so the TV advertises the user-configured MyCasting device name rather than a generic `Android_xxxx` P2P name.

### 2.2 Standard Miracast / Wi-Fi Display (WFD) Sink Stack
*(Note: The reference mobile APK uses Wi-Fi Direct DNS-SD `_lelink._tcp` for proprietary P2P; standard Miracast sinks interoperate with Android "Cast / Wireless Display" and Windows `Win+K` using standard WFA Wi-Fi Display IEs + RTSP.)*

1. **Advertising as a WFD Primary Sink (`WifiP2pWfdInfo`)**:
   - **Android 13+ (API 33+)**: `android.net.wifi.p2p.WifiP2pWfdInfo` and `WifiP2pManager.setWfdInfo(Channel, WifiP2pWfdInfo, ActionListener)` are **public SDK APIs**!
     - `isEnabled = true`
     - `deviceType = WifiP2pWfdInfo.DEVICE_TYPE_PRIMARY_SINK` (`1`)
     - `isSessionAvailable = true`
     - `controlPort = 7236` (standard WFD RTSP control port)
     - `maxThroughput = 50` (Mbps, or 300 on 5 GHz)
   - **Android 7–12 (API 24–32)**: `WifiP2pWfdInfo` and `setWfdInfo` are `@hide` framework APIs. Access via reflection with graceful fallback (note: Android 9+ non-SDK interface restrictions block some hidden methods on strict AOSP/GMS builds; many TV/projector ROMs whitelist WFD or permit `setWfdInfo`, so wrap reflection in `try/catch` and report `ProtocolStatus.Unavailable(reason)` cleanly if blocked rather than crashing).
   - **Device Name Reflection**: `setDeviceName(Channel, String, ActionListener)` is `@hide`; attempt reflection safely and ignore `SecurityException`/`NoSuchMethodException`.
   - **P2P Group Role**: On Miracast, the Source (phone/PC) usually connects via P2P negotiation and may become Group Owner (GO) or Client. Wait for `WIFI_P2P_CONNECTION_CHANGED_ACTION` → `WifiP2pInfo`:
     - If `isGroupOwner == true`: the Sink is GO (`192.168.49.1`); discover peer IP from ARP table (`/proc/net/arp`) or wait for peer info / DHCP lease, then connect TCP RTSP client to `<sourceIp>:<peerControlPort>` (typically `7236`, read from `WifiP2pDevice.wfdInfo.controlPort` if available).
     - If `isGroupOwner == false`: the Source is GO (`wifiP2pInfo.groupOwnerAddress`); connect TCP RTSP client directly to `groupOwnerAddress:7236`.
2. **Miracast RTSP State Machine (TCP port 7236)**:
   - Unlike DLNA/AirPlay where the TV is the server, in **WFA Miracast the Source runs the RTSP server on port 7236 and the Sink initiates the TCP connection** (once P2P link is up) and responds to Source-driven `M1–M4` requests, then issues `M5–M7`:
     - **M1**: Source → Sink `OPTIONS * RTSP/1.0` (`Require: org.wfa.wfd1.0`) → Sink replies `200 OK` with `Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER`.
     - **M2**: Sink → Source `OPTIONS * RTSP/1.0` → Source replies `200 OK`.
     - **M3**: Source → Sink `GET_PARAMETER` requesting `wfd_video_formats`, `wfd_audio_codecs`, `wfd_client_rtp_ports`, `wfd_uibc_capability`, `wfd_coupled_sink`, `wfd_content_protection`.
       - **Low-end TV Compatibility Tip**: Advertise H.264 Constrained Baseline + High Profile up to **1080p30** (or 720p60 / 1080p60 depending on `AppSettings.maxResolution` & hardware capability), **LPCM 48kHz stereo + AAC 48kHz stereo**, `wfd_content_protection: none` (unless HDCP 2.x TEE is explicitly available), and `wfd_client_rtp_ports: RTP/AVP/UDP;unicast <localUdpPort> 0 mode=play` (e.g. UDP port `19000` or ephemeral bound port).
     - **M4**: Source → Sink `SET_PARAMETER` selecting final video/audio format, `wfd_presentation_URL`, and `wfd_client_rtp_ports`.
     - **M5**: Source → Sink `SET_PARAMETER` with `wfd_trigger_method: SETUP`.
     - **M6**: Sink → Source `SETUP <presentation_url> RTSP/1.0` with `Transport: RTP/AVP/UDP;unicast;client_port=<port>` → Source replies with `Session: <id>` and `server_port`.
     - **M7**: Sink → Source `PLAY <presentation_url> RTSP/1.0` → RTP stream begins!
     - **M16 (Keepalive)**: Source sends periodic `GET_PARAMETER` (every ~15–30s); Sink MUST reply `200 OK` promptly or the Source tears down the session.
     - **M8 / Teardown**: Sink sends `TEARDOWN` on user exit or session preemption.
3. **RTP / MPEG-TS Demux Pipeline**:
   - Incoming UDP packets carry **RTP (12-byte header, payload type 33 = MP2T)** encapsulating **188-byte MPEG-TS packets** (typically 7 TS packets = 1316 bytes per UDP datagram).
   - Set UDP `SO_RCVBUF` ≥ 2 MB (prevents kernel packet drops during Wi-Fi bursts on weak TV SoCs).
   - Strip RTP header (checking CSRC count, extension bit, padding bit; track sequence numbers to detect packet loss and trigger error resilience).
   - Lightweight TS demuxer: parse PAT (PID `0x0000`) → PMT → locate Video PID (stream type `0x1B` = H.264, `0x24` = HEVC) and Audio PID (stream type `0x0F` = ADTS AAC, `0x83` = WFD LPCM with 4-byte subheader).
   - Assemble PES packets, extract 90 kHz PTS → convert to microseconds (`pts * 1000 / 90`), feed Annex-B H.264/HEVC directly into `LowLatencyVideoDecoder` and LPCM/AAC into `LowLatencyAudioPlayer`.

---

## 3. AirPlay Receiver Compatibility & Quirks

### 3.1 mDNS Service Advertisement (`_airplay._tcp` & `_raop._tcp`)
Findings from `AirplayBrowse`, `FairplayBrowse`, `MDNSBrowse`, and `SysMDNSBrowse`:

1. **Avoid Broken `NsdManager` Pitfalls**:
   - The reference APK bundles a dedicated Java mDNS stack (`xbill/dnsjava`) because Android `NsdManager` on Android 7–11 has notorious bugs (dropped TXT attributes, stalled advertisements after Wi-Fi sleep, IPv6-first resolution issues).
   - **Recommendation for MyCasting**: Use a lightweight pure-Java mDNS responder (or JmDNS / custom RFC 6762 responder bound directly to the active IPv4 Wi-Fi/Ethernet interface with `MulticastLock`), OR carefully wrap `NsdManager` with periodic re-registration and explicit IPv4 checks. Ensure **IPv4 `A` records** are always advertised, since senders (`AirplayBrowse`, `FairplayBrowse`) strictly filter for IPv4 addresses.

2. **`_airplay._tcp.local.` Record (typically TCP port `7000`)**:
   - **Instance Name**: User-configured device name (e.g., `MyCasting TV`).
   - **CRITICAL Anti-Collision Quirk found in `AirplayBrowse.java`**:
     - Do **NOT** copy the hardcoded open-source UUID `pi=2e388006-13ba-4041-9a67-25dd4a43d536` with `srcvers=220.68`! HappyCast and derivative senders explicitly **blacklist/filter out** that exact `pi`+`srcvers` pair. Always generate a deterministic per-device UUID for `pi` (derived from `ANDROID_ID` or stable preferences) and a valid 6-byte colon-separated MAC for `deviceid` (e.g., `AA:BB:CC:DD:EE:FF`).
   - **Recommended TXT Records**:
     - `deviceid=<XX:XX:XX:XX:XX:XX>` (consistent with `_raop._tcp` prefix!)
     - `features=0x5A7FFFF7,0x1E` (or `0x527FFFF7,0x1E` as observed in `AirplayBrowse` — disables HomeKit bit 46 `1<<46` so iOS/macOS does **not** demand HomeKit MFi pairing! Note `FairplayBrowse` explicitly inspects `FEATURE_HOMEKIT = 70368744177664L = 1L << 46`.)
     - `flags=0x4` (or `0x44` when PIN is disabled; sets system/audio-cable readiness without forcing mandatory HomeKit auth)
     - `model=AppleTV3,2` (widely compatible legacy model string for AirPlay 1 video + mirroring)
     - `pi=<unique-device-uuid>`
     - `pk=<64-hex-char Ed25519 public key>`
     - `srcvers=220.68`
     - `vv=2`

3. **`_raop._tcp.local.` Record (typically TCP port `5000` or `49152` — NOT `7000`)**:
   - **CRITICAL Port Quirk found in `FairplayBrowse.java`**:
     - `FairplayBrowse` explicitly rejects `_raop._tcp` services advertising port `7000` or `52244..52266`! Use a dedicated RTSP/RAOP port such as **`5000`** (or dynamic ephemeral port outside those ranges) for `_raop._tcp`, separate from `_airplay._tcp` on port **`7000`**.
   - **Instance Name Format**: `<12-char uppercase hex MAC without colons>@<DeviceName>` (e.g., `AABBCCDDEEFF@MyCasting TV`). Senders split on `@` (`serviceName.split("@")[1]`).
   - **Recommended TXT Records**:
     - `ch=2`, `cn=0,1,2,3` (PCM, ALAC, AAC, AAC-ELD), `da=true`, `et=0,3,5` (None, FairPlay, FairPlay SAPv2.5), `md=0,1,2`, `pw=false`, `sr=44100`, `ss=16`, `tp=UDP`, `vs=220.68`, `vn=65537`, `am=AppleTV3,2`, `sf=0x4`, `ft=0x5A7FFFF7,0x1E`, `pk=<64-hex Ed25519 pubkey>`.

### 3.2 AirPlay Video / Photo / Audio / Mirroring Endpoints & Pairing Quirks
Verified directly from `AirplayRtspClient` (`rtsp/a.java`), `FPRtspClient` (`rtsp/b.java`), `protocol/a.java`, `protocol/e.java`, and `encrypt/{a,d}.java`:

1. **HTTP AirPlay 1 Media Casting Endpoints (Port `7000`, works cleanly without FairPlay DRM on iOS/macOS)**:
   - `GET /server-info` (XML plist) & `GET /info` (binary plist with `deviceid`, `features`, `model`, `srcvers`, `displays` width/height/refreshRate, `pk`, `vv`).
   - `POST /reverse` (`Upgrade: PTTH/1.0`, `Connection: Upgrade`, `X-Apple-Purpose: event`) → reply `101 Switching Protocols` and hold socket open to push reverse HTTP event notifications (`playing`, `paused`, `loading`, `stopped` XML plists).
   - `POST /play` — body can be **either** `text/parameters` (`Content-Location: <url>\nStart-Position: <0.0..1.0>\n`) **or** `application/x-apple-binary-plist` (`Content-Location`, `Start-Position`). Both formats MUST be supported!
   - `POST /rate?value=0.0` (pause) / `value=1.0` (resume)
   - `POST /scrub?position=<seconds>` (seek) & `GET /scrub` (returns `duration: <f>\nposition: <f>\n`)
   - `POST /stop` (teardown playback)
   - `GET /playback-info` (XML plist returning `duration`, `position`, `rate`, `readyToPlay`, `playbackBufferEmpty`, `playbackLikelyToKeepUp`, `loadedTimeRanges`, `seekableTimeRanges` — iOS polls this every ~1s to update the lock-screen/app scrubber!)
   - `PUT /photo` — raw JPEG/HEIC/PNG image bytes in body (`X-Apple-Transition` optional) → render in photo viewer.
   - `POST /volume?volume=<0.0..1.0>` or `SET_PARAMETER` `volume: <-30.0..0.0 dB>`.

2. **AirPlay Pairing & Mirroring Modes (RTSP over `_raop._tcp` / Port `7000` or `5000`)**:
   - **Pair-Setup & Pair-Verify (Legacy Ed25519/Curve25519 — `encrypt/d.java`)**:
     - `POST /pair-setup`: Client sends 32-byte Ed25519 public key → Server responds with its 32-byte Ed25519 public key.
     - `POST /pair-verify` M1: Client sends `[0x01,0x00,0x00,0x00]` + 32B ephemeral Curve25519 pubkey + 32B Ed25519 pubkey → Server computes Curve25519 shared secret, derives `AES-128-CTR` key/IV via `SHA-512("Pair-Verify-AES-Key" || shared)[0..16]` and `SHA-512("Pair-Verify-AES-IV" || shared)[0..16]`, signs `(serverCurvePub || clientCurvePub)` with Ed25519, encrypts the 64B signature with AES-CTR, returns `serverCurvePub (32B) || encryptedSig (64B)`.
     - `POST /pair-verify` M2: Client sends `[0x00,0x00,0x00,0x00]` + 64B AES-CTR encrypted signature → Server verifies and replies `200 OK`.
   - **HAP / AirPlay 2 Transient/PIN Pairing (`encrypt/a.java`)**:
     - Uses TLV8 over `POST /pair-pin-start`, `POST /pair-setup` (SRP-6a + ChaCha20-Poly1305 with nonces `PS-Msg05`/`PS-Msg06` + HKDF salts `Pair-Setup-Encrypt-Salt`, `Pair-Setup-Controller-Sign-Salt`, `Pair-Setup-Accessory-Sign-Salt`), and `POST /pair-verify` (`PV-Msg02`/`PV-Msg03`, HKDF `Control-Salt` → `Control-Write-Encryption-Key` / `Control-Read-Encryption-Key`).
   - **FairPlay Mirroring Caveat (`POST /fp-setup`)**:
     - Real iOS devices running iOS 9–18 require `POST /fp-setup` (FairPlay v2/v3 key exchange) to derive the 16-byte AES-128 key from the 72-byte `ekey` sent in RTSP `SETUP` (with `et=32`).
     - **Implemented Strategy for MyCasting**:
       - Implement full **AirPlay HTTP Video/Photo casting** (`/server-info`, `/info`, `/reverse`, `/play`, `/scrub`, `/rate`, `/stop`, `/playback-info`, `/photo`), **RAOP Audio streaming** (`ANNOUNCE`, `SETUP`, `RECORD`, `SET_PARAMETER`, `FLUSH`, `TEARDOWN` with unencrypted PCM/ALAC/AAC), and **Ed25519/Curve25519 `/pair-setup` + `/pair-verify` + RTSP mirroring stream framing** (128-byte AirPlay mirror packet header: `payloadSize`, header bytes 4..5 = payload type byte + flags byte — byte 4 is 0 for H.264 AVCC frames (byte 5 = 0x10 marks IDR key frames), 1 = AVCC SPS+PPS config, 2 = heartbeat, 5 = streaming report — `timestamp` NTP 64-bit, converting 4-byte length-prefixed AVCC NALs to Annex-B `00 00 00 01` for `MediaCodec`).
       - FairPlay `/fp-setup` + 72-byte `ekey` decryption is implemented by `AirPlayFairPlayDecryptor`, following UxPlay: selector-2 `FPLY` v2 (clean-room `fairplay_v2.c`) and legacy SAP v3 "PlayFair" (`lib/playfair`). Once decrypted, the 16-byte key is combined with the pair-verify ECDH secret via SHA-512 and fed to the mirror AES-128-CTR key/IV derivation. With the decryptor reporting `isSupported = true`, the `_airplay._tcp` TXT record uses `features=0x5A7FFFF7,0x1E` (Screen Mirroring bits 7/8 + FairPlay bits) and RAOP `et=0,3,5`.
   - **RTSP Mirroring Session Sequence (`rtsp/a.java`, `rtsp/b.java`)**:
     1. `GET /info` (bplist) → return display `width`, `height`, `refreshRate` (e.g., `60` or `1/60.0`—note `LelinkRtspClient` normalizes `< 1.0` via `1.0 / refreshRate`, so returning `60.0` or `0.016666` both work; prefer `60.0` in `displays` dict).
     2. `SETUP` (Phase 1, bplist with `sessionUUID`, `timingPort`, `ekey`/`eiv`) → return bplist with `eventPort` (TCP) and `timingPort` (UDP NTP sync). Note `rtsp/c.java`: some receivers return `RTSP/1.0 200 OK` with `Content-Length: 0` if optional ports are unused.
     3. `RECORD` → `200 OK` (with `Audio-Latency`).
     4. `SETUP` (Video, `streams[0].type = 110`) → return `streams[0].dataPort` (TCP port receiving 128-byte framed H.264 stream).
     5. `SETUP` (Audio, `streams[0].type = 96`, `sr=44100`, `spf=480`, `ct=8` AAC-ELD or `ct=2` ALAC) → return `streams[0].dataPort` (UDP) & `controlPort` (UDP RTCP).
     6. `POST /feedback` every ~2s (keepalive) → MUST respond `RTSP/1.0 200 OK` (`Content-Length: 0`) promptly!
     7. `TEARDOWN` (by stream type `110` / `96` or full session) → release sockets and decoder cleanly.

---

## 4. DLNA / UPnP DMR Compatibility & Real-World App Quirks

Verified directly from `DLNABrowse`, `DLNABrowseController`, `DLNAControllerImp`, `DLNASender`, `UPNPSubscriber`, and `LelinkCompensationByDLNA`:

### 4.1 SSDP Discovery & Device Description XML
- **Multicast**: Listen on `239.255.255.250:1900` (with `MulticastLock` held!) and join multicast on the active IPv4 Wi-Fi/Ethernet `NetworkInterface` (avoid binding only `0.0.0.0` without `joinGroup(group, netIf)` on multi-homed TV boxes).
- **Respond to ALL Common `M-SEARCH` `ST` Targets**:
  - `ssdp:all`
  - `upnp:rootdevice`
  - `uuid:<device-uuid>`
  - `urn:schemas-upnp-org:device:MediaRenderer:1`
  - `urn:schemas-upnp-org:service:AVTransport:1`
  - `urn:schemas-upnp-org:service:RenderingControl:1`
  - `urn:schemas-upnp-org:service:ConnectionManager:1`
- **Periodic `ssdp:alive` NOTIFY** (every ~30–60s, `CACHE-CONTROL: max-age=1800`) and `ssdp:byebye` on clean stop/shutdown.
- **HTTP Description Server Port**: Prefer **port `49152`** (fallback to next free port if occupied), serving `http://<ip>:49152/description.xml` — note `LelinkCompensationByDLNA` literally probes `:49152/description.xml` as a multicast-failure fallback!
- **Required Device XML Fields** (`DLNABrowseController.resolveDevice`):
  - `deviceType`: `urn:schemas-upnp-org:device:MediaRenderer:1`
  - `friendlyName`: User-configured TV name
  - `UDN`: Stable `uuid:<deterministic-uuid>` (must NOT change across restarts, or apps keep duplicate offline entries!)
  - `manufacturer`, `modelName`, `modelDescription`, `modelNumber` (non-empty strings; some apps filter out blank manufacturers)
  - All three SCPD services (`AVTransport:1`, `RenderingControl:1`, `ConnectionManager:1`) with valid `SCPDURL`, `controlURL`, and `eventSubURL`.

### 4.2 Critical SOAP & GENA Compatibility Quirks (Bilibili / iQIYI / Tencent / Youku / YouTube / HappyCast)
1. **`SetAVTransportURI` + `Play` Sequence**:
   - Senders pass `InstanceID=0`, `CurrentURI`, and `CurrentURIMetaData` (DIDL-Lite XML, sometimes empty).
   - **XML Entity Unescaping**: Video CDN URLs (Bilibili, iQIYI, Tencent, YouTube) contain signed query strings with `&amp;` (e.g., `?expires=...&amp;sign=...`). Properly XML-unescape `CurrentURI` once (and trim whitespace), NEVER double-unescape or URL-decode query tokens!
   - **Async Preparation**: `DLNASender` retries `SetAVTransportURI` up to 5 times if it errors or times out, and downgrades `https://` to `http://` on failure! Return SOAP `200 OK` **immediately** after storing/validating the URI and dispatching async playback prep to `UrlMediaPlayer`.
   - **HTTPS + Custom Headers + Redirects**: Chinese video apps serve HTTPS HLS (`.m3u8`), MP4, FLV, and HTTP 302 redirects (sometimes HTTPS→HTTP cross-protocol redirects!). Configure Media3 ExoPlayer's `DefaultHttpDataSource.Factory` with `setAllowCrossProtocolRedirects(true)`, sensible timeouts (15s connect/read), and a desktop/browser-like `User-Agent` (or extract custom headers if present in DIDL-Lite/metadata).
   - **HLS / Range / Bilibili Quirks**: Bilibili and some CDN URLs require `Referer` or reject exotic `User-Agent` strings; standard ExoPlayer/Dalvik UA can fail on certain CDNs—use a clean Mozilla/ExoPlayer UA and support `HLS`, `DASH`, and `Progressive` (MP4/MKV/FLV/TS) media sources automatically even when the URL lacks a `.m3u8`/`.mp4` file extension (sniff content type / fallback to HLS if URL contains `m3u8` or content-type is `application/vnd.apple.mpegurl`).
2. **`GetPositionInfo` Strict Time Format (`DLNASender.java` L140–272)**:
   - Senders parse `RelTime`, `AbsTime`, and `TrackDuration` using `SimpleDateFormat("HH:mm:ss")` (UTC)!
   - **MUST** return zero-padded `HH:mm:ss` (e.g., `00:04:12`), NEVER `null`, empty, or raw milliseconds. Return `00:00:00` while buffering/unknown (never `NOT_IMPLEMENTED` for `RelTime`/`TrackDuration`).
   - Always echo the exact current URL in `<TrackURI>` (XML-escaped) and `<Track>1</Track>`.
3. **`Seek` Unit Handling (`DLNASender.java` L387–396)**:
   - Senders try `Unit="REL_TIME"` first and fall back to `Unit="ABS_TIME"`. **Accept BOTH `REL_TIME` and `ABS_TIME`**, and parse `H:MM:SS`, `HH:MM:SS`, and `HH:MM:SS.mmm` formats.
4. **`GetTransportInfo` Exact State Tokens**:
   - Return uppercase UPnP tokens in `<CurrentTransportState>`: `STOPPED`, `PLAYING`, `PAUSED_PLAYBACK`, `TRANSITIONING`, `NO_MEDIA_PRESENT`; `<CurrentTransportStatus>OK</CurrentTransportStatus>`; `<CurrentSpeed>1</CurrentSpeed>`.
5. **GENA `SUBSCRIBE` / `UNSUBSCRIBE` / `NOTIFY` (`DLNAControllerImp.java` L41–111)**:
   - Many video apps subscribe to `AVTransport` events to detect playback start, pause, completion (for auto-next-episode!), and external stop.
   - Support `SUBSCRIBE` (return `SID: uuid:...`, `TIMEOUT: Second-1800`, and immediately push initial `SEQ: 0` `NOTIFY` to the subscriber's `CALLBACK` URL) and renewal (`SUBSCRIBE` with `SID` header).
   - In every `LastChange` XML payload, include **both** `<TransportState val="PLAYING|PAUSED_PLAYBACK|STOPPED|TRANSITIONING"/>` AND `<AVTransportURI val="..."/>` inside `<InstanceID val="0">...</InstanceID>` (properly XML-escaped inside `<LastChange>`). `DLNAControllerImp` specifically parses `<InstanceID><AVTransportURI val="..."/></InstanceID>` to verify the event belongs to its active cast!
6. **`RenderingControl` Volume & Mute**:
   - Implement `GetVolume`, `SetVolume` (`0..100`), `GetVolumeDBRange` (`MinValue=0`, `MaxValue=100`), `GetMute`, `SetMute` (`0`/`1` and `true`/`false`) for `Channel="Master"`.
   - Map `0..100` cleanly to Android `AudioManager.STREAM_MUSIC` (`0..getStreamMaxVolume`), caching the last logical `0..100` value so discrete step rounding does not make sender volume sliders jump backward.
7. **`ConnectionManager` Protocol Info**:
   - Implement `GetProtocolInfo` returning a broad `Sink` list (`http-get:*:video/mp4:*,http-get:*:video/x-flv:*,http-get:*:video/MP2T:*,http-get:*:video/x-matroska:*,http-get:*:application/vnd.apple.mpegurl:*,http-get:*:application/x-mpegURL:*,http-get:*:audio/mpeg:*,http-get:*:audio/mp4:*,http-get:*:audio/flac:*,http-get:*:image/jpeg:*,http-get:*:image/png:*,http-get:*:image/webp:*,http-get:*:*:*`) and `GetCurrentConnectionIDs` (`0`).

---

## 5. Low-End TV & Projector Decoding / Playback Optimizations

Verified directly from native `liblelink_rabbit.so`, `MirrorPlayer.java`, `DecoderGLSurface.java`, `DeskTopPlayer.java`, `Utils.java`, and `IjkMediaCodecInfo.java`:

### 5.1 Hardware Decoder Selection & SoC Ranking
Low-end TV boxes & projectors run Amlogic (S905/T972/T982), Rockchip (RK3228/RK3318/RK3566), Allwinner (H313/H616/H713), MStar, Realtek (RTD1295/1319), HiSilicon, MediaTek, or Actions Semi SoCs.
- **Explicit HW Preference & SW Exclusion (`IjkMediaCodecInfo`, `Utils.getAVCName`)**:
  - Prioritize hardware decoders: `c2.amlogic.`, `c2.rk.`, `c2.mtk.`, `c2.qti.`, `c2.allwinner.`, `c2.realtek.`, `c2.hisi.`, `c2.exynos.`, `omx.amlogic.`, `omx.rk.`, `omx.allwinner.`, `omx.mtk.`, `omx.ms.`, `omx.hisi.`, `omx.realtek.`, `omx.rtk.`, `omx.qcom.`, `omx.hantro.`, `omx.action.`.
  - Deprioritize software decoders (`OMX.google.*`, `c2.android.*`, `OMX.ffmpeg.*`, `OMX.pv.*`, or `MediaCodecInfo.isSoftwareOnly()` on API 29+) to **fallback-only**; blacklist `OMX.ittiam.*` and `.secure` decoders for cleartext streams.
  - Note: On Android 10+, `c2.android.avc.decoder` is the AOSP software decoder—make sure it is NOT accidentally ranked above vendor OMX/C2 hardware decoders!

### 5.2 Low-Latency `MediaCodec` Configuration (`liblelink_rabbit.so`)
When decoding live mirroring streams (Miracast / AirPlay):
- **Direct Zero-Copy Surface**: Bind `MediaCodec.configure(format, surfaceView.holder.surface, null, 0)` directly to a `SurfaceView` (NOT `TextureView`!) to bypass GPU compositing and save 1–2 frames of latency + ~20–30% GPU/memory bandwidth on Mali-450/G31 projectors.
- **Low-Latency Format Keys** (wrap each optional/vendor key safely or check API level):
  - `MediaFormat.KEY_PRIORITY = 0` (realtime priority, API 23+)
  - `MediaFormat.KEY_OPERATING_RATE = Short.MAX_VALUE` (or target fps × 2, API 23+, try/catch on older TV ROMs that reject extreme operating rates)
  - `MediaFormat.KEY_LOW_LATENCY = 1` (API 30+, `"low-latency"`)
  - Vendor fallback key observed in `liblelink_rabbit.so`: `"vendor.low-latency.enable" = 1` (only apply if `KEY_LOW_LATENCY` unavailable or guarded by safe configure retry without vendor keys!)
  - `MediaFormat.KEY_MAX_INPUT_SIZE` (explicitly set, e.g., `width * height` or `1024 * 1024`, to avoid small default buffers on Allwinner/Amlogic)
- **Explicit `csd-0` / `csd-1` + SPS/PPS/IDR Gate (`DeskTopPlayer.java`, `CodecUtils.java`)**:
  - Drop incoming non-IDR P/B frames until the first SPS (`NAL=7`) + PPS (`NAL=8`) + IDR (`NAL=5`) arrives.
  - If a packet bundles `SPS + PPS + IDR` together, either pass `SPS+PPS` via `BUFFER_FLAG_CODEC_CONFIG` first and then the `IDR` frame, or inject `csd-0`/`csd-1` in `MediaFormat`.
  - Detect mid-stream resolution/orientation changes (new SPS with different dimensions) and cleanly `flush()` / reconfigure `MediaCodec`.

### 5.3 Watchdog, Backpressure Frame-Drop & Automatic Fallback (`liblelink_rabbit.so`)
- **Stall Watchdog**: Track `inputFrameCount - outputFrameCount` and consecutive `INFO_TRY_AGAIN_LATER` counts (as `liblelink_rabbit.so` logs: `"input frame more than output frame too much, decoder error? reset..."`). If a hardware decoder stalls for >1.5s while receiving frames, reset `MediaCodec` and wait for next IDR; if HW fails twice in a row (or throws `CodecException` during `configure`/`start`), automatically fall back to the software decoder (`c2.android.avc.decoder` / `OMX.google.h264.decoder`).
- **Smart Frame Drop Under Backpressure**: In live mirroring (`lowLatencyMode = true`), if the input queue exceeds a small threshold (e.g., >3 frames), drop queued non-IDR P-frames up to the next IDR keyframe rather than letting latency accumulate to multiple seconds. Never drop SPS/PPS or the latest IDR!
- **Surface Lifecycle Resilience**: Always stop/pause feeding before `surfaceDestroyed` completes; if `MediaCodec.setOutputSurface()` fails on Android 7–9 TV ROMs, recreate the codec cleanly on the new `Surface`.

### 5.4 Low-Latency Audio Sync & Memory/GC Hygiene
- **Audio (`AudioTrack` — `liblelink_rabbit.so`)**:
  - Use `AudioTrack.Builder()` with `AudioTrack.PERFORMANCE_MODE_LOW_LATENCY` (API 26+), `USAGE_MEDIA`, `CONTENT_TYPE_MOVIE` (or `MUSIC`).
  - Use `2 × AudioTrack.getMinBufferSize(...)` (capped low, ~40–80ms) instead of huge default buffers.
  - Implement drift/queue bounding: if buffered audio exceeds ~150ms (low-latency mode) or ~500ms (smooth mode), flush/drop oldest audio chunks to stay locked to video rather than accumulating multi-second A/V desync.
- **Zero-Allocation Hot Paths (Critical on 1 GB / 2 GB RAM Projectors)**:
  - Use a bounded `ByteBufferPool` (reusable byte arrays / direct `ByteBuffer`s) in RTP/TS demuxing and AirPlay packet reading so 60fps mirroring produces near-zero GC churn (avoiding 30–100ms Stop-The-World GC stutters on quad-core Cortex-A35/A53 TV chips).
- **Media3 ExoPlayer Low-RAM Tuning (for DLNA & AirPlay URL playback)**:
  - Configure `DefaultLoadControl` with modest buffer caps (e.g., `minBufferMs = 15_000`, `maxBufferMs = 30_000`, `bufferForPlaybackMs = 1_500`, `bufferForPlaybackAfterRebufferMs = 3_000`, `targetBufferBytes = 16 * 1024 * 1024` on low-RAM devices via `ActivityManager.isLowRamDevice`) to prevent OOM kills on 1 GB RAM projectors when playing 4K/1080p HLS streams.
  - Set `RenderersFactory` with `setEnableDecoderFallback(true)` so ExoPlayer automatically recovers from buggy TV HW decoders.

---

## 6. Android TV D-Pad UI/UX & Operational Design

Synthesized from TV receiver troubleshooting workflows in the reference APK (`knowledge_base.md`) and Android TV Leanback best practices:

### 6.1 Global Casting Arbitration
- **Single Active Session Rule**: Starting any new cast (Miracast, DLNA, or AirPlay) automatically and cleanly tears down the previous session (`CastSessionManager` preemption) without forcing the user to pick up the TV remote first.

### 6.2 Standby Home Screen (TV 10-Foot UI, D-Pad First)
- **Dark, high-contrast, projector-friendly palette** (deep slate/charcoal background with crisp typography so it looks sharp even on dim/low-contrast budget LED projectors; respect 5% TV overscan safe margins: ≥48dp horizontal, ≥27dp vertical padding).
- **Primary Information Visible Immediately**:
  - Prominent **Device Name** (e.g., `Living Room TV`) & **Network Status** (Wi-Fi SSID / Ethernet badge, 2.4 GHz vs 5 GHz hint, local IPv4 address).
  - **Protocol Readiness Pills** (live `ProtocolStatus` indicators for **Miracast**, **DLNA**, **AirPlay** — showing `Ready`, `Disabled`, or `Error/Unsupported` with actionable hint).
  - Concise **Quick Connection Guide** cards for Android (Wireless Display / Video App TV icon), iOS (AirPlay / Screen Mirroring), and Windows (`Win+K`).
- **D-Pad Action Bar** (top-right or bottom focusable row, clear focus ring + subtle scale elevation):
  - **One-Click Repair / Refresh Discovery** (restarts mDNS, SSDP, and Wi-Fi Direct cleanly — the #1 TV recovery action observed in HappyCast's TV support flow!).
  - **Settings** (also directly accessible via TV remote `KEYCODE_MENU`).

### 6.3 Settings Screen (D-Pad Navigable List)
Essential TV-side controls surfaced from real-world troubleshooting:
1. **Device Name** (editable via TV soft keyboard / preset suffixes; restarts advertisers on change).
2. **Protocol Toggles**: Enable/Disable Miracast, DLNA, AirPlay independently.
3. **Max Resolution & FPS Cap**: `Auto / 1080p / 720p` and `60fps / 30fps` (crucial for weak projectors to stay smooth!).
4. **Decoding Mode**: Hardware (Default) / Software Fallback toggle.
5. **Mirroring Latency Mode**: Low-Latency (Game/Screen) vs Smooth (Buffered).
6. **Auto-Start Receiver on Boot** toggle.
7. **Diagnostics / About**: Displays SoC/ABI, active HW AVC/HEVC decoders, IPv4, multicast lock state, Wi-Fi Direct capability.

### 6.4 Playback & Mirroring Activity / OSD
- Full-screen edge-to-edge `SurfaceView` (for Miracast/AirPlay mirroring) or Media3 `PlayerView` (`surface_type="surface_view"`, for DLNA/AirPlay URL playback) or `ImageView` (for Photo casting).
- **Auto-Hiding OSD Overlay** (fades out after ~4s; summoned by `DPAD_CENTER` / `ENTER` / `MENU` / `INFO`):
  - Shows protocol badge, sender/title, play/pause + progress bar (for URL playback), or live `StreamStats` HUD toggle (resolution, fps, codec, latency/dropped frames for mirroring).
  - **Remote Key Handling**:
    - `KEYCODE_MEDIA_PLAY_PAUSE` / `DPAD_CENTER`: Play/Pause (URL mode) or toggle OSD (Mirror mode).
    - `KEYCODE_DPAD_LEFT` / `DPAD_RIGHT`: Seek ±10s (URL mode).
    - `KEYCODE_BACK`: First press shows subtle "Press Back again to disconnect" toast (prevents accidental disconnects!), second press within 2s cleanly stops the cast session and returns to standby.
    - `KEYCODE_VOLUME_UP` / `DOWN` / `MUTE`: Standard Android `STREAM_MUSIC` volume + notify DLNA `RenderingControl` state.
