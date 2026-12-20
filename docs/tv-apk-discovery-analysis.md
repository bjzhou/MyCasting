# TV Casting APK Discovery Analysis: Why Lebo TV (`lbtp_8.20.76_dangbei.apk`) Appears in Android System Cast on Android 14

> **Scope & Clean-Room Notice**
> This document is a pure clean-room protocol and platform analysis of `lbtp_8.20.76_dangbei.apk` (`com.hpplay.happyplay.aw` v8.20.76, Dangbei TV distribution of 乐播投屏 TV 端) contrasted against MyCasting (`com.hinnka.mycasting`). All inspection artifacts were kept strictly outside the repository. No proprietary binaries, keys, certificates, or source code are included or copied into MyCasting.

---

## Executive Summary (TL;DR)

1. **`lbtp_8.20.76_dangbei.apk` does NOT use Miracast on Android 14—and does NOT bypass `CONFIGURE_WIFI_DISPLAY`.**
   - It does **not** declare `android.permission.CONFIGURE_WIFI_DISPLAY` or `android.permission.OVERRIDE_WIFI_CONFIG`.
   - It has **no `android:sharedUserId`** and is signed with a normal third-party release certificate (`OU=深圳乐播科技有限公司`), not a platform key.
   - Across all 3 DEX files (`classes.dex`–`classes3.dex`) and all 44 native `.so` libraries, there are **zero** calls to `setWfdInfo()` / `setWFDInfo()` or `WifiP2pWfdInfo`.
   - `BuFeature.isMiraCastEnable()` and `BuFeature.isSupportMiracast()` are **hardcoded to return `false` (`0`)**, and `MiracastImpl` is not even bundled in the APK.
2. **Why Chinese Android phones' built-in "系统投屏" (System Cast) STILL discover Lebo TV over LAN:**
   - Mainstream Chinese Android phone ROMs (**Xiaomi MIUI/HyperOS**, **OPPO/OnePlus/Realme ColorOS**, **vivo/iQOO OriginOS**) pre-integrate **Lebo's proprietary Lelink sender SDK** directly inside their OS System Cast service.
   - `lbtp_8.20.76_dangbei.apk` advertises **`_leboremote._tcp.local.`** over standard unprivileged LAN **mDNS (`224.0.0.251:5353`)** via an embedded C/C++ Apple `mDNSPosix` stack inside `liblelink.so`, backed by `<LELINKFT>` metadata embedded inside its DLNA XML (`/dlna/Render/dmr_extra.xml`) and optional subnet UDP broadcast fallback. None of these require privileged Android permissions.
   - Lebo's own bundled `assets/tutorial_config.json` confirms this: it instructs Xiaomi, OPPO, vivo, Samsung, and Apple users to use built-in System Cast / Control Center over the same Wi-Fi, while instructing **"其他安卓" (Pixel / AOSP / non-partner Android)** users to **install and open the Lebo mobile app** rather than Android System Cast.
3. **Why MyCasting's DLNA + AirPlay did NOT appear in the user's Android System Cast:**
   - **Miracast** is blocked for all non-system apps on Android 13/14+ because `WifiP2pManager.setWfdInfo()` enforces `android.permission.CONFIGURE_WIFI_DISPLAY` (`signature|privileged`).
   - **AirPlay** (`_airplay._tcp.` / `_raop._tcp.`) is Apple-only and ignored by Android System Cast.
   - **DLNA (`MediaRenderer:1`)** is a **URL/media-push** protocol used by video apps (Bilibili, iQIYI, Tencent, Youku, VLC, BubbleUPnP), **not** a screen-mirroring protocol scanned by OS System Cast menus.
   - MyCasting intentionally does **not** advertise Lebo's closed-source proprietary Lelink protocol (`_leboremote._tcp.`), which requires proprietary cryptographic handshake/encryption (`PostLelinkPairVerify`, `LELINK-VERIFY_ATV-KEY`, `LELINK-MIRROR-VIDEO-KEY`) and commercial licensing.

---

## 1. Manifest, Permissions & Privilege Analysis

Extracted directly from `AndroidManifest.xml` (`aapt2 dump badging/permissions/xmltree` and `apktool d`) and `apksigner verify --print-certs`:

### 1.1 Identity & Signing

| Property | Value in `lbtp_8.20.76_dangbei.apk` | Comparison with MyCasting |
|---|---|---|
| **Package Name** | `com.hpplay.happyplay.aw` | `com.hinnka.mycasting` |
| **Version** | `8.20.76` (`versionCode=808082076`) | Open-source TV receiver |
| **SDK Targets** | `minSdkVersion=16`, `targetSdkVersion=34`, `compileSdkVersion=34` | `minSdk=24`, `targetSdk=37` |
| **`android:sharedUserId`** | **None (absent)** | None |
| **Signing Certificate** | Standard 3rd-party release key (`OU=深圳乐播科技有限公司`, `O=乐播`, `ST=广东`, `C=中国`) | Standard app signing key |
| **Channel Metadata** | `<meta-data android:name="APK_NUMBER" android:value="060060Fcomhpplayhappyplaycibn"/>` | N/A |

### 1.2 Permissions Matrix

| Permission | Declared in `lbtp_8.20.76_dangbei.apk`? | Protection / Android 14 User-Install Status |
|---|---|---|
| `android.permission.CONFIGURE_WIFI_DISPLAY` | **NO (Absent)** | `signature\|privileged` — **Not requested, not used** |
| `android.permission.OVERRIDE_WIFI_CONFIG` | **NO (Absent)** | `signature\|privileged` — **Not requested, not used** |
| `android.permission.NEARBY_WIFI_DEVICES` | **Yes** | Runtime (API 33+, used for Wi-Fi state / optional P2P) |
| `android.permission.ACCESS_FINE_LOCATION` | **Yes** | Runtime (legacy Wi-Fi SSID / pre-API 33 P2P) |
| `android.permission.INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE` | **Yes** | Normal (TCP/UDP/HTTP/RTSP/mDNS/SSDP) |
| `android.permission.ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` | **Yes** | Normal |
| `android.permission.CHANGE_WIFI_MULTICAST_STATE` | **Yes** | Normal (required for `MulticastLock` on mDNS/SSDP) |
| `android.permission.FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | **Yes** | Normal / FGS type `connectedDevice` (`0x10`) |
| `android.permission.BLUETOOTH`, `BLUETOOTH_ADMIN` | **Yes** | Legacy BLE proximity advertising |
| `android.permission.WAKE_LOCK`, `MODIFY_AUDIO_SETTINGS`, `RECEIVE_BOOT_COMPLETED` | **Yes** | Normal |
| `android.uid.system.permission.INSTALL_PACKAGES`, `droidlogic.permission.SYSTEM_CONTROL`, `com.mstar.android.permissionn.ACCESS_TV_DATA`, `MOUNT_UNMOUNT_FILESYSTEMS`, `READ_LOGS`, `ANDROID.PERMISSION.HARDWARE_TEST` | **Yes** (legacy/OEM leftovers) | **Denied / no-op** on non-system installs; none enable Miracast/WFD. (Note even the typo `permissionn` in the MStar permission.) |

### 1.3 Key Services, Receivers & OEM Whitelist Assessment

- **Core Casting Service**: `com.hpplay.happyplay.aw.AirPlayService` (`exported="true"`, `foregroundServiceType="connectedDevice"`, action `android.intent.action.START_LEBO_SERVICE`).
- **Support Services**: `RemoteService` (`:remote`), `RedirectService`, `JobHandlerService`, `com.hpplay.sdk.sink.business.DaemonService`, `com.netease.nimlib.service.NimService` (`:core`, cloud/IM signaling).
- **Broadcast Receivers**: `BootReceiver` (`BOOT_COMPLETED`, `com.sharp.screen.on`, `com.sharp.rapid.on`), `FunBootReceiver`, `com.hpplay.happyplay.bootBroadcast`, `PresentReceiver`, `AppAddReceiver`, and LeTV intermodal login/pay receivers.
- **TV-Side OEM Whitelist / Privilege Dependency**: **None.** `lbtp_8.20.76_dangbei.apk` runs as an unprivileged third-party app on Android 14 TVs/projectors. Its discovery advantage comes from **phone-side OEM SDK pre-integration**, not TV-side system privileges.

---

## 2. How `lbtp_8.20.76_dangbei.apk` Advertises Itself (Java/DEX + Native `.so` Evidence)

All core LAN discovery and streaming engines live in native **`lib/armeabi-v7a/liblelink.so` (7.65 MB)**, invoked from Java via `com.hpplay.sdk.sink.protocol.Bridge` (`_initServer`, `_startServer`, `_publishService`).

### 2.1 Lelink (乐播私有协议) — Primary Android System Cast Discovery Vector

`liblelink.so` embeds **Apple mDNSResponder (`mDNSPosix`)** directly in C/C++ (source path string: `.../SDK/android/sink/base/mDNS/mDNSPosix/mDNSUNP.c`), binding directly to multicast **`224.0.0.251:5353`** rather than relying on Android's `NsdManager`.

1. **Exact mDNS Service Types Registered by `liblelink.so`** (verified from `liblelink.so` string table & `Bridge.smali` line 2317):
   - **`_leboremote._tcp.local.`** — Lelink discovery service (set via `InParameters.regType = "_leboremote._tcp."` in `Bridge.smali` and registered via `DNSServiceRegister`).
   - **`_airplay._tcp.local.`** — Apple AirPlay video/photo/mirroring service.
   - **`_raop._tcp.local.`** — Apple RAOP audio/mirroring service.
   - *(No `_googlecast._tcp`, `_castplus._tcp`, `_miplay._tcp`, or other mDNS service types exist in `liblelink.so` or DEX.)*

2. **Lelink TXT Record & Port Structure**:
   In `liblelink.so` (`updateLelinkServiceInfo`), the `_leboremote._tcp.` TXT record carries a JSON-formatted capability/endpoint descriptor containing:
   ```text
   "port", "version", "w", "h", "raop", "airplay", "remote", "lelinkport",
   "devicemac", "mirror", "channel", "feature", "lebofeature", "packagename",
   "u", "ver", "appinfo", "vv", "htv", "atv", "etv", "hmd", "hstv", "a",
   "tunnels", "drainage", "bitmap", "lebdle", "omd", "devicename"
   ```
   - **Ports observed in DEX & `liblelink.so`**:
     - **mDNS**: UDP `5353` (`224.0.0.251`).
     - **SSDP / DLNA**: UDP `1900` (`239.255.255.250`, plus IPv6 `[ff02::c]:1900` / `[ff05::c]:1900`) and HTTP **`49152`** (`http://<ip>:49152`).
     - **Lelink / Cast Primary TCP Port**: Preferred constant `0xcc15` = **`52245`** (in `Bridge.smali` line 3631, or dynamically allocated via `PortManager` / `BuPreference.getServerPorts()`).
     - **AirPlay Mirroring / HTTP**: TCP **`7100`** (and dynamic RAOP/event/timing ports).
     - **BDLE Extension Port**: Dynamic TCP port advertised via `BDLEPORT: <port>` and `lebdle` TXT key.
     - **UDP Broadcast Discovery Fallback**: `liblelink.so` supports `SO_BROADCAST` / directed subnet broadcast (`Bridge._addBroadcastIp`, `Bridge._setDrectionUseBroadcast`, `LBDMRender::Broadcast`, `sendBroadcast`) for LAN environments where routers block multicast.
     - **Wi-Fi Direct DNS-SD (`_lelink._tcp`)**: `WDirectServerManager.smali` defines `WifiP2pDnsSdServiceInfo.newInstance(mName, "_lelink._tcp", mTxtRecord)` with `WDirectProtocolServer` on port `0xbeec` (`48876`), though it is unused in the default sink startup path.
     - **BLE Proximity**: `com.hpplay.ble.DiscoveryAdvertiseManager` / `AdvertiseManager` uses BLE manufacturer ID `0x4c42` (ASCII `"LB"`) for proximity discovery with Lebo-enabled senders.

3. **Confirmation of Built-in Chinese Android Phone ROM Integration**:
   - Industry documentation and Lebo's own bundled **`assets/tutorial_config.json`** (`pages.help-mirror`) directly confirm which phones discover `lbtp_8.20.76_dangbei.apk` from their OS System Cast menu over the same Wi-Fi LAN:

   | Phone Brand / OS | System Cast Entry (`tutorial_config.json`) | Underlying Discovery Mechanism |
   |---|---|---|
   | **Xiaomi / Redmi** (MIUI / HyperOS) | 控制中心 → **「投屏」** | Built-in **Lelink client SDK** (`_leboremote._tcp.` / `<LELINKFT>`) + optional Xiaomi DLNA `RController` |
   | **OPPO / OnePlus / Realme** (ColorOS) | 控制中心 → **「手机投屏」** | Built-in **Lelink client SDK** (`_leboremote._tcp.` / `<LELINKFT>`) |
   | **vivo / iQOO** (OriginOS) | 控制中心 → **「智慧投屏」** | Built-in **Lelink client SDK** (`_leboremote._tcp.` / `<LELINKFT>`) |
   | **Samsung** (China One UI) | 控制中心 → **「Smart View」** | China ROM Smart View LAN receiver compatibility (DLNA / Lelink-compatible LAN discovery) |
   | **Apple** (iOS / iPadOS) | 控制中心 → **「屏幕镜像」** | **AirPlay** (`_airplay._tcp.` + `_raop._tcp.`) |
   | **Other Android** (Pixel, AOSP, international ROMs, non-partner devices) | `mirror-other` → **"在手机上打开「乐播投屏」App"** | **Does NOT work via Android System Cast**; requires Lebo's mobile app! |

   *(Note: Huawei/Honor is not even listed in `help-mirror`'s direct System Cast menu because Huawei's native Cast+ protocol is separate from Lelink, though some older EMUI/HarmonyOS builds can still push media via DLNA or use Lebo's mobile app.)*

---

### 2.2 Miracast / Wi-Fi Direct (`setWFDInfo` / `setWfdInfo`) Findings

**Finding: `lbtp_8.20.76_dangbei.apk` completely disables Miracast and NEVER calls `setWFDInfo` / `setWfdInfo`.**

Concrete evidence from decompiled smali & native binaries:
1. **Zero WFD API references**: Exhaustive scan of `classes.dex`, `classes2.dex`, `classes3.dex`, and all 44 `.so` libraries returned **0 occurrences** of `setWfdInfo`, `setWFDInfo`, `WifiP2pWfdInfo`, `CONFIGURE_WIFI_DISPLAY`, or `wfd_video_formats`.
2. **Hardcoded disabled in `smali/com/hpplay/sdk/sink/adapter/BuFeature.smali`**:
   - `BuFeature.isMiraCastEnable()` (lines 7012–7033): unconditionally logs `"isMiraCastEnable : 0"` and returns `false` (`const/4 v0, 0x0`).
   - `BuFeature.isSupportMiracast()` (lines 8002–8010): unconditionally returns `false` (`const/4 v0, 0x0`).
3. **Short-circuited in `smali/com/hpplay/sdk/sink/service/LelinkCastImpl.smali`**:
   - `openMiracast()` (lines 6178–6205): calls `BuFeature.isMiraCastEnable()`, immediately sees `false`, and returns `0` without starting anything.
4. **Implementation not even bundled**:
   - `MiracastEntrance.smali` delegates to a dynamic plugin proxy (`PLUGIN_MIRROR`, plugin ID `"9"`), which `smali/a4/e.smali` (line 774) would dynamically load as `"com.hpplay.sdk.sink.mirror.miracast.MiracastImpl"`. That class **does not exist** anywhere in this APK (it is only packaged for OEM pre-installed/platform-signed TV builds where Miracast has system privilege).
5. **Wi-Fi Direct (`WDirectServerManager.smali`) is Lelink-only, not Miracast**:
   - `WDirectServerManager` only uses public `WifiP2pManager` APIs (`createGroup()`, `addLocalService()` with `_lelink._tcp`, and reflection `setDeviceName()`), which do **not** require `CONFIGURE_WIFI_DISPLAY` and do **not** advertise WFA Miracast WFD Information Elements.

**Conclusion on Android 14 Miracast**: Even commercial Lebo TV (`com.hpplay.happyplay.aw`) cannot obtain `CONFIGURE_WIFI_DISPLAY` as a regular third-party APK on Android 14, and does not use any Dangbei/Android TV vendor API to work around it. It simply disables Miracast completely and relies on Lelink + AirPlay + DLNA over LAN.

---

### 2.3 Other System Cast Protocols & DLNA Tweaks

| Protocol | Present in `lbtp_8.20.76_dangbei.apk`? | Concrete Evidence |
|---|---|---|
| **Google Cast (`_googlecast._tcp`)** | **No** | 0 hits in DEX and all 44 `.so` files |
| **Huawei Cast+ (`_castplus`)** | **No** | 0 hits in DEX and all 44 `.so` files |
| **Xiaomi MiPlay / Milink** | **No** | 0 hits in DEX and all 44 `.so` files |
| **OPPO/vivo HeyTap / Carlink** | **No** | Only a `ktv.heytap.tv` app string; OPPO/vivo use built-in Lelink SDK |
| **Samsung SmartView (proprietary)** | **No** | 0 hits in DEX and all 44 `.so` files |
| **AirPlay (`_airplay._tcp.` / `_raop._tcp.`)** | **Yes** | Native `liblelink.so` via embedded `mDNSPosix` (iOS/macOS only) |
| **DLNA / UPnP `MediaRenderer:1`** | **Yes (with 3 extensions)** | Native `liblelink.so` (`libupnp`: `ssdp_device.c`, `ssdp_server.c`) — details below |
| **Cloud/LAN RTC Mirroring** | **Yes** | `libjingle_peerconnection_so.so`, `libnertc_sdk.so`, `libtrtc.so`, `LertcMdnsHost` (for QR/PIN-code & Lebo App mirroring) |

#### Notable DLNA / SSDP Extensions Found in `liblelink.so`:
1. **Embedded Lelink Pivot (`<LELINKFT>`)**:
   `liblelink.so` serves `/dlna/Render/dmr_extra.xml` and embeds:
   ```xml
   <root xmlns="urn:schemas-upnp-org:device-1-0"><LELINKFT>{ "deviceip": "%s",%s}</LELINKFT><UID>%s</UID></root>
   ```
   This lets Lelink-capable phone System Cast clients (Xiaomi/OPPO/vivo) discover the Lelink port/capabilities via SSDP/HTTP `:49152` even when LAN mDNS (`224.0.0.251:5353`) is dropped by a router.
2. **BDLE Extension (`BDLE+DLNA/1.1` / `BDLEPORT`)**:
   Advertises `HTTP/1.0 BDLE+DLNA/1.1` and `BDLEPORT: <port>` (a Chinese video-app DLNA extension carrying app/session metadata via JSON, used by video apps rather than OS screen mirroring).
3. **Conditional Xiaomi `RController:1` Service**:
   In `Bridge.smali` (lines 2796–2838), **only** when running on a Xiaomi TV (`manufacturer == "xiaomi"`) with cloud flag `dlnaMiEnable != 0`, `InParameters.dlnaManufacturer` is set to `1`, causing `liblelink.so` (`RegisterDMRender xiaomi module`) to append `urn:mi-com:service:RController:1` and `<av:X_RController_DeviceInfo xmlns:av="urn:mi-com:av">...http://%s:6095/...</av:X_RController_DeviceInfo>` to the `MediaRenderer:1` XML. (Inactive on Dangbei/non-Xiaomi projectors.)
4. **Standard DLNA DMR-1.50 Header**:
   Includes `<dlna:X_DLNADOC xmlns:dlna="urn:schemas-dlna-org:device-1-0">DMR-1.50</dlna:X_DLNADOC>` — which **MyCasting already implements** in `DlnaXmlUtils.kt` line 378!

---

## 3. Why MyCasting's DLNA + AirPlay Did NOT Appear in Android Phone System Cast

### 3.1 Side-by-Side Broadcast Comparison

| Discovery Channel | `lbtp_8.20.76_dangbei.apk` (Lebo TV) | `MyCasting` (Current Implementation) | Discovered by Android Phone "系统投屏"? |
|---|---|---|---|
| **Miracast WFD Sink (`setWfdInfo`)** | **Disabled** (hardcoded `false`, not bundled) | Attempted in `WifiP2pSinkController.kt`, **blocked by Android 14** (`CONFIGURE_WIFI_DISPLAY` denied) | Would be **Yes** on Android 7–12 / privileged ROMs; **Blocked** for all non-system apps on Android 14 |
| **Lelink mDNS (`_leboremote._tcp.local.`) + `<LELINKFT>`** | **Active** (embedded `mDNSPosix` + DLNA XML) | **Not implemented** (closed-source proprietary protocol + crypto) | **Yes** — on Xiaomi/OPPO/vivo/OnePlus/iQOO China ROMs (built-in Lelink SDK) |
| **AirPlay mDNS (`_airplay._tcp.local.` :7000 & `_raop._tcp.local.` :5000)** | **Active** (embedded `mDNSPosix`) | **Active** (`AirPlayMdnsAdvertiser.kt` via JmDNS) | **No** — Android System Cast never scans AirPlay (iOS/macOS only) |
| **DLNA / UPnP DMR (`MediaRenderer:1`, SSDP `239.255.255.250:1900`, HTTP `:49152/description.xml`)** | **Active** (`libupnp`, `DMR-1.50`, + `<LELINKFT>` / `BDLE`) | **Active** (`SsdpServer.kt` + `DlnaHttpServer.kt` + `DlnaXmlUtils.kt` with `DMR-1.50`) | **No (for OS Screen Mirroring)** — DLNA is URL-push, discovered by **Android video apps** (Bilibili, iQIYI, Tencent, Youku, BubbleUPnP, VLC) & some OEM Gallery/Video apps, not OS full-screen mirroring |
| **Google Cast (`_googlecast._tcp.`)** | **Not implemented** | **Not implemented** | **No** — requires Google Cast CA-signed hardware attestation certificate |

### 3.2 Root Cause Summary

MyCasting's DLNA (`SsdpServer.kt`, `DlnaXmlUtils.kt`, `DlnaHttpServer.kt`) and AirPlay (`AirPlayMdnsAdvertiser.kt`) stacks are **correctly broadcasting standard open protocols**. They did not appear in the Android phone's **System Cast ("系统投屏")** menu for three structural platform reasons:

1. **Android 14 blocks third-party Miracast Sinks** via `signature|privileged` `CONFIGURE_WIFI_DISPLAY`. Neither MyCasting nor Lebo TV can register a Miracast WFD Sink on unrooted stock Android 14.
2. **Chinese Android phone System Cast menus bypass Miracast by embedding Lebo's proprietary Lelink SDK** (`_leboremote._tcp.`). Without Lelink's proprietary protocol and authentication keys, a third-party receiver cannot complete Lelink pairing/mirroring.
3. **Standard DLNA `MediaRenderer:1` is for video-app URL casting, not OS screen mirroring**, and **AirPlay is ignored by Android OS**.

---

## 4. Clean-Room & Open Options for MyCasting on Android Phones

### 4.1 Recommended Clean-Room Roadmap (Ranked by Practical Value)

| Priority | Option | Works on Stock Android 14 TV? | Phone-Side Requirement | Supported Use Cases | Notes |
|---|---|---|---|---|---|
| **P0 (Now)** | **Polish DLNA + Graceful Android 14 Miracast UX** | **Yes** | **None** (any video app: Bilibili, iQIYI, Tencent, Youku, Jellyfin, VLC, BubbleUPnP) | Online video / local video / music / photo casting | Add optional subnet UDP broadcast (`SO_BROADCAST`) fallback in `SsdpServer.kt` if a router drops multicast; downgrade Android 14 `CONFIGURE_WIFI_DISPLAY` failure from a red error to an informative `OS Restricted` pill explaining that video-app DLNA casting is ready and Miracast requires Android ≤12 or system privilege. |
| **P1 (Best Open Full-Screen Android Mirroring)** | **Open-Source Companion Sender (`MyCasting Sender`)** using Android `MediaProjection` + `MediaCodec` H.264/HEVC + mDNS `_mycasting._tcp.local.` + RTP/UDP or RTSP/TCP | **Yes (Android 7–16+)** | Tiny (~2 MB) open-source companion APK on phone | **Low-latency full-screen Android mirroring (60fps + audio)** on **ALL** Android phones (Xiaomi, OPPO, vivo, Huawei, Samsung, Pixel) | Feeds directly into MyCasting's existing `MediaPipelineHost` (`LowLatencyVideoDecoder` + `LowLatencyAudioPlayer`) with zero proprietary keys, zero root, and sub-50 ms LAN latency. |
| **P2 (Zero-Install Phone Media + Laptop Mirroring)** | **Built-in Local Web Cast Portal (QR Code on TV Standby → `http://<tv-ip>:8080`)** | **Yes** | **Zero install** (phone or laptop browser) | **Phones**: instant local photo/video upload & URL casting; **Laptops (Win/Mac/Linux)**: zero-install browser tab/screen mirroring via WebRTC (`getDisplayMedia`) | Note: Mobile Chrome on Android does not expose `getDisplayMedia()` for full-screen capture, so browser mirroring works for desktop/laptop browsers while mobile browsers get instant media/URL casting. |
| **P3 (Interoperate with Existing Open Apps)** | **Standard Open Stream Sink (RTSP / RTP / SRT / HTTP MJPEG Receiver)** | **Yes** | Existing free/open Android apps (`ScreenStream`, `Larix`, `scrcpy`-over-LAN, `OBS`) | Full-screen mirroring without maintaining a custom phone app | Lightweight receiver adapter feeding `MediaPipelineHost`. |
| **P4 (Power Users / Custom Firmware)** | **Keep Existing `MiracastReceiver` for Android ≤12 & Rooted/Privileged TVs** | Rooted / `/system/priv-app` only | **None** (native Android System Cast + Windows `Win+K`) | Native Miracast WFD mirroring | Document optional `/system/priv-app` + `privapp-permissions` XML deployment for rooted Android 14 boxes/projectors. |

### 4.2 Explicitly Rejected (Non-Viable / Non-Clean-Room) Paths

- **Do NOT spoof Lelink (`_leboremote._tcp.`)**: Merely advertising `_leboremote._tcp.` would cause Xiaomi/OPPO/vivo phones to list MyCasting in System Cast, **but connection/mirroring will immediately fail** during Lelink's proprietary cryptographic verification (`PostLelinkPairVerify` / `LELINK-VERIFY_ATV-KEY` / `LELINK-MIRROR-VIDEO-KEY`), and implementing proprietary protocol secrets violates clean-room boundaries.
- **Do NOT spoof Google Cast (`_googlecast._tcp.`)**: Google Play Services senders enforce TLS device attestation against Google's private Cast Root CA (`DEVICE_AUTH_CHALLENGE`) and reject unsigned receivers.
- **Do NOT attempt to bypass `CONFIGURE_WIFI_DISPLAY` on stock Android 14**: The check is enforced inside `system_server` (`WifiP2pServiceImpl.enforceConfigureWifiDisplayPermission()`) and cannot be bypassed by any unprivileged app.
