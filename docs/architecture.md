# MyCasting Architecture & Phase 2 Implementation Contract

MyCasting (`com.hinnka.mycasting`) is a lightweight, open-source Android TV and projector wireless casting receiver supporting **Miracast (Wi-Fi Direct Sink)**, **DLNA / UPnP DMR**, **AirPlay** (video, photo, audio, and screen mirroring), **Lebo Lelink v1** (discovery, media push, reverse status and screen mirroring), and the MyCasting LAN mirror, engineered specifically for smooth, low-latency playback on low-to-mid-end Android TV/projector hardware (API 24–37, 1–2 GB RAM). See [lelink-protocol.md](lelink-protocol.md) for the Lelink implementation and limits.

---

## 1. High-Level Module & Package Map

```
app/src/main/java/com/hinnka/mycasting/
├── MyCastingApplication.kt          # Application entry point + onTrimMemory -> ByteBufferPool trim
├── core/                            # [Phase 1 - Architect OWNED, frozen contracts]
│   ├── CastAppContainer.kt          # Lightweight zero-reflection service locator
│   ├── model/
│   │   ├── CastProtocol.kt          # MIRACAST, DLNA, AIRPLAY
│   │   ├── ProtocolStatus.kt        # ProtocolState + ProtocolStatus
│   │   ├── PlaybackState.kt         # PlaybackStatus + PlaybackState
│   │   ├── MediaSource.kt           # UrlMedia, RawStreamMedia, PhotoMedia, VideoCodec, AudioCodec
│   │   ├── StreamStats.kt           # Live FPS, bitrate, codec, droppedFrames, latencyMs, underruns
│   │   ├── CastSession.kt           # Active session metadata, mediaSource, playbackState, streamStats
│   │   ├── ReceiverState.kt         # Single StateFlow UI/service snapshot
│   │   ├── AppSettings.kt           # User settings + ResolutionPreset (720p / 1080p / 4K)
│   │   └── PlaybackCommand.kt       # Play, Pause, Stop, SeekTo, SetVolume, SetMute, SetPlaybackSpeed, RequestKeyFrame
│   ├── settings/
│   │   └── SettingsRepository.kt    # SharedPreferences-backed reactive StateFlow<AppSettings>
│   ├── bus/
│   │   ├── CastSessionManager.kt    # Single source of truth, conflict arbitration, command routing
│   │   ├── ProtocolReceiver.kt      # Protocol lifecycle & control contract
│   │   ├── ProtocolReceiverFactory.kt # Factory interface for zero-conflict registration
│   │   ├── ProtocolRegistry.kt      # Wires DLNA, AirPlay, Miracast factories into CastReceiverService
│   │   └── StubProtocolReceiver.kt  # Phase 1 compile-time no-op stub
│   ├── network/
│   │   └── NetworkHelper.kt         # IPv4/P2P discovery, stable MAC/UUID, Wake/Wifi/Multicast locks, NSD
│   └── media/
│       ├── ByteBufferPool.kt        # Bounded bucketed buffer pool (8 MB cap) to eliminate GC pauses
│       ├── LowLatencyVideoDecoder.kt# Async MediaCodec H.264/HEVC -> Surface zero-copy decoder
│       ├── LowLatencyAudioPlayer.kt # Low-latency AudioTrack + AAC-LC/ELD decoder + drift-trimmed ring buffer
│       ├── UrlMediaPlayer.kt        # Low-memory Media3 ExoPlayer (12 MB cap, HTTP/HLS/DASH + headers)
│       └── MediaPipelineHost.kt     # Coordinates shared Surface, decoders, UrlMediaPlayer, and session events
├── service/                         # [Phase 1 - Architect OWNED]
│   ├── CastReceiverService.kt       # Foreground service owning all ProtocolReceivers & locks
│   └── BootReceiver.kt              # Auto-start receiver on BOOT_COMPLETED / QUICKBOOT_POWERON
├── protocol/
│   ├── dlna/                        # [Phase 2 - DLNA Worker ONLY]
│   │   └── DlnaProtocolFactory.kt   # Replace factory return value with real DlnaReceiver
│   ├── airplay/                     # [Phase 2 - AirPlay Worker ONLY]
│   │   └── AirPlayProtocolFactory.kt# Replace factory return value with real AirPlayReceiver
│   ├── miracast/                    # [Phase 2 - Miracast Worker ONLY]
│   │   └── MiracastProtocolFactory.kt # Replace factory return value with real MiracastReceiver
│   └── lelink/                      # Lebo Lelink v1 receiver (UDP/mDNS, HTTP, RTSP/mirror, AAC-ELD)
└── ui/                              # [Phase 2 - UI Worker ONLY]
    └── MainActivity.kt              # Replace stub with full TV D-pad standby, playback/mirroring, photo & settings UI
```

---

## 2. Phase 2 Strict File Ownership Boundaries

To allow all four Phase 2 workers to implement in parallel with **zero merge/file conflicts**:

| Phase 2 Worker | Exclusive Owned Paths | Must NOT Edit |
|---|---|---|
| **DLNA Worker** | `app/src/main/java/com/hinnka/mycasting/protocol/dlna/**`<br>`app/src/test/java/com/hinnka/mycasting/protocol/dlna/**` | `core/**`, `service/**`, `ui/**`, `protocol/airplay/**`, `protocol/miracast/**`, Gradle, Manifest |
| **AirPlay Worker** | `app/src/main/java/com/hinnka/mycasting/protocol/airplay/**`<br>`app/src/test/java/com/hinnka/mycasting/protocol/airplay/**` | `core/**`, `service/**`, `ui/**`, `protocol/dlna/**`, `protocol/miracast/**`, Gradle, Manifest |
| **Miracast Worker** | `app/src/main/java/com/hinnka/mycasting/protocol/miracast/**`<br>`app/src/test/java/com/hinnka/mycasting/protocol/miracast/**` | `core/**`, `service/**`, `ui/**`, `protocol/dlna/**`, `protocol/airplay/**`, Gradle, Manifest |
| **UI Worker** | `app/src/main/java/com/hinnka/mycasting/ui/**`<br>`app/src/main/res/**` (layouts, drawables, values, anim)<br>`app/src/test/java/com/hinnka/mycasting/ui/**` | `core/**`, `service/**`, `protocol/**`, Gradle, Manifest |

> **Integration rule:** `CastReceiverService` automatically instantiates `DlnaProtocolFactory`, `AirPlayProtocolFactory`, and `MiracastProtocolFactory` via `ProtocolRegistry`. Each protocol worker simply replaces the `create(...)` return value inside its own `*ProtocolFactory.kt` with its concrete `ProtocolReceiver` implementation.

---

## 3. Core Contracts & Data Flow

### 3.1 Protocol Registration & Lifecycle (`ProtocolReceiver`)
Each protocol receiver receives `(context, sessionManager, networkHelper, mediaPipeline)` from its factory:
- `start(settings: AppSettings)`: Bind server sockets / multicast listeners / P2P sink, publish `ProtocolStatus(state = ProtocolState.READY, port = ...)`. Must be idempotent.
- `stop()`: Close sockets, unregister mDNS/SSDP/P2P advertisements, disconnect active clients, publish `ProtocolStatus(state = ProtocolState.DISABLED)`.
- `onSettingsChanged(settings: AppSettings)`: Called when `deviceName`, `maxResolution`, `maxFps`, or decode settings change while running.
- `onNetworkChanged(ipAddress: String?)`: Called by `CastReceiverService` whenever Wi-Fi/Ethernet IP changes so protocols can re-advertise with the new IP.
- `handleCommand(command: PlaybackCommand): Boolean`: Invoked for active sessions (e.g., `RequestKeyFrame` for Miracast RTSP IDR request, or remote control commands).
- `disconnectActiveClient()`: Invoked when another protocol preempts the active session ("last cast wins") or when the user stops casting via TV remote.

### 3.2 Session Lifecycle & Conflict Arbitration (`CastSessionManager`)
- **Starting a session:** Call `sessionManager.startSession(CastSession(...))`.
  - Automatically preempts any existing session and asynchronously calls `disconnectActiveClient()` on the previous protocol receiver.
  - Triggers `MediaPipelineHost` automatically:
    - `MediaSource.UrlMedia` -> configures and starts `UrlMediaPlayer` (Media3 ExoPlayer) on the attached `Surface` and publishes `PlaybackState` updates every 500 ms.
    - `MediaSource.RawStreamMedia` -> configures and starts `LowLatencyVideoDecoder` (bound to the attached `Surface`) and `LowLatencyAudioPlayer`.
    - `MediaSource.PhotoMedia` -> stops video/audio pipelines so the UI displays the image.
- **Updating media within a session:** Call `sessionManager.updateMediaSource(sessionId, newSource)` (e.g., DLNA `SetAVTransportURI` or AirPlay photo slideshow).
- **Ending a session:** Call `sessionManager.endSession(sessionId)`. Safe against race conditions: if a newer session already preempted `sessionId`, `endSession` is a no-op.
- **Querying live playback state (DLNA SOAP / AirPlay `/playback-info`):**
  Read `sessionManager.state.value.activeSession?.playbackState` (`status`, `positionMs`, `durationMs`, `bufferedPositionMs`, `volume`, `muted`, `playbackSpeed`).
- **Sending playback commands from protocols or TV remote:**
  Call `sessionManager.dispatchCommand(command)` (`Play`, `Pause`, `SeekTo(ms)`, `SetVolume(0f..1f)`, `SetMute(bool)`, `SetPlaybackSpeed(float)`, `Stop`). `MediaPipelineHost` handles these locally on `UrlMediaPlayer` / `LowLatencyAudioPlayer` and updates `PlaybackState` automatically.

### 3.3 Raw Mirroring Video & Audio Pipe (`MediaPipelineHost`)
For Miracast (RTP / MPEG-TS) and AirPlay screen mirroring (H.264 + AAC-ELD/ALAC/PCM):
1. Start a session with `MediaSource.RawStreamMedia(videoCodec, width, height, fps, audioCodec, audioSampleRate, audioChannels, lowLatency)`.
2. For each video access unit, call:
   ```kotlin
   mediaPipeline.submitVideoAccessUnit(
       data = bytes,
       offset = offset,
       length = length,
       ptsUs = ptsUs,
       isAvcc = false, // true for AirPlay 4-byte length-prefixed AVCC; false for Miracast Annex-B
   )
   ```
   `LowLatencyVideoDecoder` handles AVCC-to-Annex-B conversion, SPS/PPS/VPS caching, IDR recovery, bounded backpressure frame dropping, hardware-to-software fallback, and 1 Hz `StreamStats` publishing automatically.
3. For audio frames:
   - Raw 16-bit PCM: `mediaPipeline.submitAudioPcm(bytes, offset, length)`
   - Compressed AAC-LC / AAC-ELD: `mediaPipeline.submitAudioCompressed(bytes, offset, length, ptsUs)`
   - Audio-only mode (e.g. AirPlay RAOP music without video): start session with `RawStreamMedia` or call `mediaPipeline.configureAudioOnly(codec, sampleRate, channels, asc)`.

### 3.4 UI Integration (`MainActivity` & `ui/`)
1. Obtain shared singletons via `val container = CastAppContainer.get(this)`.
2. Start `CastReceiverService.start(this)` on launch.
3. Observe `container.sessionManager.state: StateFlow<ReceiverState>`:
   - `activeSession == null` -> Render **Standby Dashboard** (device name, IPv4, network name, protocol badges for Miracast/DLNA/AirPlay, D-pad Settings button).
   - `activeSession.mediaSource is UrlMedia || RawStreamMedia` -> Show fullscreen **`SurfaceView`** (keep screen on with `FLAG_KEEP_SCREEN_ON`), attach/detach surface via:
     ```kotlin
     override fun surfaceCreated(holder: SurfaceHolder) {
         container.mediaPipeline.attachSurface(holder.surface)
     }
     override fun surfaceDestroyed(holder: SurfaceHolder) {
         container.mediaPipeline.detachSurface(holder.surface)
     }
     ```
     Observe `container.mediaPipeline.videoSize` to preserve aspect ratio cleanly.
   - `activeSession.mediaSource is PhotoMedia` -> Decode `imageBytes` or fetch `imageUrl` (with `headers`) using `BitmapFactory` downsampled to display bounds and render in fullscreen `ImageView`.
4. Overlay auto-hiding **Playback OSD** showing client name, protocol badge, progress/seek bar (for `UrlMedia`), and live `StreamStats` (FPS, resolution, bitrate, codec, HW/SW, dropped frames, latency) toggleable via TV remote OK/Menu/Info keys.
5. **Settings Screen:** Read/write `container.settingsRepository.settings` via `settingsRepository.update { ... }`. `CastReceiverService` reacts immediately.

---

## 4. Low-End TV & Projector Performance Design

- **Zero-Copy Video Rendering:** `LowLatencyVideoDecoder` renders directly to `SurfaceView`'s `Surface` on an `URGENT_DISPLAY` `HandlerThread` without `TextureView` GPU composition copies or CPU readback.
- **Hardware Decoder Preference + Fallback:** Prefers non-software `MediaCodec` decoders, applies API 30+ `KEY_LOW_LATENCY`, `KEY_PRIORITY = 0`, and `KEY_OPERATING_RATE` with automatic fallback to minimal format and software decoding if a budget TV SoC rejects hints or throws `CodecException`.
- **GC Pause Elimination:** `ByteBufferPool` reuses power-of-two buffers capped at **8 MB** and trims/clears on `onTrimMemory`.
- **Low-RAM URL Streaming:** `UrlMediaPlayer` constrains Media3 `DefaultLoadControl` to a **12 MB** buffer cap (`5s` min / `20s` max / `1.5s` playback start) with decoder fallback enabled.
- **Tight A/V Sync Audio:** `LowLatencyAudioPlayer` uses `AudioTrack.PERFORMANCE_MODE_LOW_LATENCY` (API 26+) and a bounded circular ring buffer (~180 ms cap) that trims clock drift cleanly on frame boundaries.
- **Zero Heavy Dependencies:** Only AndroidX AppCompat/ConstraintLayout/RecyclerView/Lifecycle, Coroutines, Media3 ExoPlayer (core + HLS + DASH, no bloated UI), and JmDNS (`org.jmdns:jmdns:3.5.9`).

---

## 5. Available Libraries for Phase 2 Workers

Already configured in `gradle/libs.versions.toml` and `app/build.gradle.kts`:
- `kotlinx-coroutines-android` (`1.9.0`) & `kotlinx-coroutines-test`
- `androidx.media3:media3-exoplayer`, `media3-exoplayer-hls`, `media3-exoplayer-dash`, `media3-common` (`1.5.1`)
- `org.jmdns:jmdns` (`3.5.9`) — reliable mDNS/DNS-SD responder for AirPlay `_airplay._tcp` and `_raop._tcp` with full TXT record control across all Android TV versions
- `androidx.appcompat`, `androidx.constraintlayout`, `androidx.recyclerview`, `com.google.android.material`, `androidx.lifecycle`

**FairPlay implementation provenance:** no new Gradle dependency or NDK build was added. `PlayFairCrypto` / `PlayFairGarble` / `PlayFairTables` are pure-Kotlin ports of UxPlay's GPL-3.0 PlayFair library (`lib/playfair`), and `FairPlayV2Crypto` ports UxPlay's LGPL-2.1 `lib/fairplay_v2/fairplay_v2.c` (snapshot `026f9ba0a59d41002958e32f594c50d4be12c687`). Their outputs are pinned to C-generated reference vectors in `PlayFairCryptoTest`, `FairPlayV2CryptoTest` and `FairPlayDecryptorTest`.

---

## 6. Reference Compatibility Requirements for Phase 2 Workers

Incorporated from [reference-analysis.md](reference-analysis.md) (`com.hpplay.happycast` clean-room protocol & hardware study):

### 6.1 DLNA / UPnP DMR Worker (`protocol.dlna`)
- **Port & Discovery**: Bind HTTP description/SOAP server to port **`49152`** (fallback to ephemeral if busy) serving `/description.xml` (senders probe `:49152/description.xml` when multicast fails). Join SSDP multicast `239.255.255.250:1900` on `networkHelper.getActiveNetworkInterface()` and respond to all standard `ST` targets (`ssdp:all`, `upnp:rootdevice`, `uuid:<udn>`, `MediaRenderer:1`, `AVTransport:1`, `RenderingControl:1`, `ConnectionManager:1`). Use `networkHelper.getDeviceUuid()` for a stable `UDN`.
- **Fast `SetAVTransportURI`**: XML-unescape `CurrentURI` once (preserve query signatures!), return SOAP `200 OK` immediately, and start `MediaSource.UrlMedia` asynchronously so video apps (Bilibili/iQIYI/Tencent/YouTube) do not time out or downgrade HTTPS→HTTP.
- **Strict Time Formatting**: Return zero-padded UTC `HH:mm:ss` (`00:00:00` when buffering/unknown) for `RelTime`, `AbsTime`, and `TrackDuration` in `GetPositionInfo`. Accept both `REL_TIME` and `ABS_TIME` in `Seek`.
- **GENA Events (`SUBSCRIBE`/`NOTIFY`)**: Support `AVTransport` subscriptions and include both `<TransportState val="..."/>` and `<AVTransportURI val="..."/>` inside `<InstanceID val="0">` in `LastChange` XML payloads.
- **RenderingControl & ConnectionManager**: Implement `GetVolume`/`SetVolume` (`0..100` mapped cleanly with logical cache), `GetMute`/`SetMute`, `GetVolumeDBRange`, and broad `GetProtocolInfo` sink MIME list.

### 6.2 AirPlay Worker (`protocol.airplay`)
- **mDNS Advertisement (Use JmDNS bound to `networkHelper.getLocalIpv4Address()`)**:
  - `_airplay._tcp.local.` on TCP port **`7000`**: use `networkHelper.getDeviceUuid()` for `pi` (NEVER copy `2e388006-13ba-4041-9a67-25dd4a43d536`), `deviceid = networkHelper.getDeviceMacAddress()`, `features = 0x5A7FFFF7,0x1E` (omits HomeKit bit 46 so clients do not require HomeKit MFi pairing), `flags = 0x4`, `model = AppleTV3,2`, `srcvers = 220.68`, `vv = 2`, `pk = <64-hex Ed25519 pubkey>`.
  - `_raop._tcp.local.` on separate TCP port **`5000`** (NEVER `7000` or `52244..52266`!): instance name `<networkHelper.getDeviceMacCompact()>@<deviceName>`.
- **HTTP Media & Photo Endpoints (Port `7000`)**: Implement `/server-info`, `/info`, `/reverse` (`101 Switching Protocols` PTTH event channel), `POST /play` (support **both** `text/parameters` and binary plist bodies!), `/rate`, `GET/POST /scrub`, `/stop`, `/playback-info` (XML plist backed by `sessionManager.state`), `PUT /photo`, `/volume`.
- **Pairing, RAOP Audio & Mirroring**: Implement Ed25519/Curve25519 `/pair-setup` & `/pair-verify`, RTSP `SETUP`/`RECORD`/`TEARDOWN` + `POST /feedback` keepalives, 128-byte AirPlay mirror video framing (`mediaPipeline.submitVideoAccessUnit(..., isAvcc = true)`), and RAOP/mirroring audio (`PCM` / `AAC-ELD` / `ALAC`). FairPlay `/fp-setup` + `ekey` decryption is implemented by `AirPlayFairPlayDecryptor` (UxPlay-compatible selector-2 FairPlay v2 and legacy SAP v3 PlayFair), and mDNS advertises the Screen Mirroring capability bits (7/8) together with the FairPlay feature bits.

### 6.3 Miracast / Wi-Fi Direct Worker (`protocol.miracast`)
- **Stale P2P Cleanup**: Before advertising, execute `stopPeerDiscovery()` → `cancelConnect()` → `clearLocalServices()` → `removeGroup()` → ~800 ms delay to avoid `WifiP2pManager.BUSY` on cheap TV Wi-Fi drivers. Register `ChannelListener` for automatic channel recovery and use `ContextCompat.registerReceiver` with `RECEIVER_EXPORTED`/`RECEIVER_NOT_EXPORTED` on API 33+.
- **WFD Primary Sink Info**: Use public `WifiP2pWfdInfo` + `WifiP2pManager.setWfdInfo` on API 33+ (`DEVICE_TYPE_PRIMARY_SINK`, control port `7236`, session available), and guarded reflection fallback on API 24–32 (reporting clean `ProtocolState.ERROR` / unavailable detail if restricted on non-WFD ROMs).
- **RTSP Sink Client (TCP 7236) & RTP/MPEG-TS Pipeline**: Connect RTSP client to Source:7236 upon P2P connection, complete WFD M1–M7 + periodic M16 keepalive (`wfd_video_formats` honoring `AppSettings.maxResolution` & `maxFps`, `wfd_audio_codecs` LPCM+AAC, `wfd_content_protection: none`), receive UDP RTP/MPEG-TS (`SO_RCVBUF >= 2 MB`), demux PAT/PMT/PES (H.264 `0x1B`, HEVC `0x24`, ADTS AAC `0x0F`, WFD LPCM `0x83`), and push directly to `mediaPipeline.submitVideoAccessUnit(..., isAvcc = false)` and `mediaPipeline.submitAudioPcm` / `submitAudioCompressed`.

### 6.4 TV D-Pad UI Worker (`ui` & `res`)
- **Standby Dashboard**: Projector-friendly dark high-contrast palette respecting 5% overscan margins (`>= 48dp` horizontal, `>= 27dp` vertical); prominent Device Name, IPv4, network badge, live `ProtocolStatus` pills, Quick Guide cards, **One-Click Repair** button (`CastReceiverService.restartProtocols(this)`), and **Settings** button (`KEYCODE_MENU` shortcut).
- **Fullscreen Playback / Mirroring / Photo View**: Uses `SurfaceView` (zero-copy) bound to `mediaPipeline.attachSurface`/`detachSurface`, auto-aspect-ratio via `mediaPipeline.videoSize`, `FLAG_KEEP_SCREEN_ON`, auto-hiding OSD (4s timeout) with `StreamStats` HUD toggle, D-pad Left/Right ±10s seek for `UrlMedia`, and **double-Back within 2s** to stop active session (`sessionManager.stopActiveSession()`).
- **Settings Screen**: D-pad list editing `SettingsRepository` (Device Name, protocol toggles, max resolution & FPS cap, HW/SW decode preference, low-latency mode, auto-start on boot, and device diagnostics).
