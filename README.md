# PureCast

[![License: CC BY-NC-SA 4.0](https://img.shields.io/badge/License-CC%20BY--NC--SA%204.0-lightgrey.svg)](LICENSE)

轻量级、低延迟的开源 Android TV / 投影仪多协议无线投屏套件，包含 **电视/投影仪接收端（PureCast）** 与配套的 **Android 手机镜像发送端（PureCast Sender）**。专为 1–2 GB 内存的中低配电视、机顶盒和投影仪硬件优化，无广告、无闭源 SDK 依赖。

---

## 核心特性

### 多协议无线投屏接收（`:app` · PureCast）

| 协议 | 支持设备 / 场景 | 支持能力 | 默认端口 |
| :--- | :--- | :--- | :--- |
| **AirPlay** | iPhone / iPad / Mac | 视频推送、照片投屏、RAOP 音频、屏幕镜像（支持 FairPlay v2 / PlayFair 解密） | TCP `7000`（AirPlay）<br>TCP `5000`（RAOP） |
| **DLNA / UPnP DMR** | B站、爱奇艺、腾讯视频、优酷、YouTube 等 App | 视频 / 音频推送、播放控制、进度拖动、音量调节、GENA 状态事件 | TCP `49152`<br>UDP `1900`（SSDP） |
| **乐播 Lelink v1** | 支持乐播投屏的手机客户端及视频 App | 音视频/图片推送、反向状态通道、屏幕镜像（H.264 + AAC-ELD 音频） | TCP `52245`<br>UDP `25353` |
| **Miracast** | Android 无线投屏、Windows (`Win + K`) | Wi-Fi Direct 点对点直连画面与声音（RTSP + RTP/MPEG-TS）* | TCP `7236`（WFD RTSP） |
| **PureCast 镜像（备用）** | Android 手机 + `PureCast Sender` | Wi-Fi 低延迟纯画面直连 + 手机蓝牙直出音频 + 电视端音画同步微调 | TCP `7237`<br>UDP `7238` |

> \* **Miracast 说明**：Android 10 及以上系统限制普通第三方应用注册 Wi-Fi Display Sink，开启 Miracast 需将 PureCast 安装为系统/特权应用或通过 Root / ADB 授予 `CONFIGURE_WIFI_DISPLAY` / `OVERRIDE_WIFI_CONFIG` 权限。普通安装下不影响 AirPlay、DLNA、乐播与 PureCast 镜像使用。

### 手机镜像发送端（`:sender` · PureCast Sender）

当其他协议不可用或希望获得更灵活的画质与音频体验时，可使用配套发送端：

- **Wi-Fi 传画面 + 蓝牙传声音**：仅通过局域网 TCP 传输硬件编码的 H.264 画面，声音由手机蓝牙（A2DP）直连投影仪或音箱，规避 Android DRM / 游戏音频采集限制，同时降低延迟与 CPU 占用。
- **双层局域网自动发现**：同时支持 mDNS (`_mycasting._tcp.`) 与 UDP 广播发现（端口 `7238`），亦支持手动输入 `IP[:端口]` 连接。
- **灵活画质配置**：
  - 分辨率：`720p` / `1080p` / `2K (1440p)`
  - 帧率：`30 FPS` / `60 FPS`
  - 码率：`4 Mbps` / `8 Mbps` / `16 Mbps` / `25 Mbps`
- **实时状态监控**：展示帧率、实时码率、Wi-Fi RTT 延迟、分辨率及当前蓝牙音频输出状态。

### 针对低配电视与投影仪的专项优化

- **零拷贝视频渲染**：使用 `SurfaceView` 直出 `MediaCodec` 硬件解码画面，避免 `TextureView` 二次拷贝；支持低延迟参数并在不支持的芯片上自动降级容错。
- **极低内存与 GC 控制**：内置 8 MB 上限的分桶 `ByteBufferPool` 复用帧缓冲；Media3 ExoPlayer 缓冲上限控制在 12 MB，适配 1–2 GB RAM 设备。
- **低延迟音频与蓝牙同步**：音频通道采用低延迟 `AudioTrack` 与漂移修剪环形缓冲；使用 PureCast 镜像配蓝牙音箱时，可在电视端动态调节 `0–500 ms`（步进 `20 ms`）的视频同步延迟。
- **电视遥控器友好体验**：高对比度暗色大屏界面、5% 过扫描安全边距、支持开机自启、一键修复网络/服务与实时性能监控 HUD。

---

## 下载与安装

前往本仓库的 [Releases](../../releases) 页面下载最新安装包：

- **电视 / 投影仪（接收端）**：安装 `PureCast-Receiver-<version>.apk`
- **Android 手机（发送端，可选）**：安装 `PureCast-Sender-<version>.apk`

> 支持系统版本：**Android 7.0+（API 24–37）**。使用前请确保手机与电视/投影仪连接在同一局域网（Wi-Fi 或有线网络），并授予必要的本地网络 / 通知权限。

### 电视遥控器快捷操作

| 场景 | 按键 | 功能 |
| :--- | :--- | :--- |
| 待机首页 | `MENU`（菜单键） | 打开设置弹窗（设备名称、协议开关、最大分辨率/帧率、硬解偏好、开机自启等） |
| 推送视频播放 | `OK` / `◀ ▶` / `▲ ▼` | 播放暂停 / 快进快退 10 秒 / 调节音量 |
| PureCast 镜像 | `◀ ▶` | 实时微调蓝牙音画同步延迟（±20 ms） |
| 投屏播放中 | `INFO`（信息键） | 显示 / 隐藏实时性能监控 HUD（FPS、码率、编码格式、硬/软解、丢帧、延迟） |
| 投屏中 / 待机页 | 连按两次 `BACK` | 退出当前投屏 / 退出应用 |

---

## 项目结构

```text
MyCasting/
├── app/                          # PureCast 电视/投影仪接收端 (com.hinnka.mycasting)
│   └── src/main/java/com/hinnka/mycasting/
│       ├── core/                 # 会话仲裁 (CastSessionManager)、媒体管线、设置、网络工具
│       ├── protocol/
│       │   ├── airplay/          # AirPlay HTTP/RTSP/RAOP、mDNS、FairPlay 解密
│       │   ├── dlna/             # DLNA/UPnP SSDP、SOAP 控制、GENA 事件
│       │   ├── lelink/           # 乐播 Lelink v1 发现、推送、镜像与 AAC-ELD 音频
│       │   ├── miracast/         # Wi-Fi Direct Sink、WFD RTSP、RTP/MPEG-TS 解复用
│       │   └── lanmirror/        # PureCast 局域网镜像接收端与蓝牙同步帧控
│       ├── service/              # 前台保活服务 (CastReceiverService) 与开机自启
│       └── ui/                   # TV D-pad 待机页、全屏播放/镜像页、设置与 OSD HUD
├── sender/                       # PureCast Sender 手机发送端 (com.hinnka.mycasting.sender)
│   └── src/main/java/com/hinnka/mycasting/sender/
│       ├── discovery/            # mDNS + UDP 广播双层发现
│       ├── stream/               # MediaProjection 硬件编码器与 TCP 帧流客户端
│       ├── audio/                # 蓝牙 / 有线音频状态检测
│       └── ui/                   # 发送端主界面与画质参数控制
├── docs/                         # 架构设计与协议规范文档
│   ├── architecture.md           # 整体架构与模块契约
│   ├── lan-mirror-protocol.md    # PureCast 局域网镜像二进制帧协议规范 (v1)
│   └── lelink-protocol.md        # 乐播 Lelink v1 协议实现说明
└── .github/workflows/
    └── release.yml               # GitHub Actions 自动测试、编译双端 APK 并发布 Release
```

---

## 本地构建与开发

### 环境要求

- **JDK**：JDK 25（项目通过 `gradle/gradle-daemon-jvm.properties` 指定）
- **Android SDK**：`compileSdk 37`（Android 17），`minSdk 24`
- **Gradle**：内置 Gradle Wrapper (`9.6.0`) 与 AGP `9.5.3`

### 常用命令

```bash
# 运行接收端与发送端单元测试
./gradlew :app:testDebugUnitTest :sender:testDebugUnitTest

# 编译 Debug APK
./gradlew :app:assembleDebug :sender:assembleDebug

# 编译 Release APK（支持自定义版本号）
./gradlew :app:assembleRelease :sender:assembleRelease \
  -PVERSION_NAME=1.0.0 \
  -PVERSION_CODE=10000
```

---

## 技术文档与致谢

- 架构与协议文档：
  - [架构设计与模块契约](docs/architecture.md)
  - [PureCast 局域网镜像协议规范 (v1)](docs/lan-mirror-protocol.md)
  - [乐播 Lelink v1 实现说明](docs/lelink-protocol.md)
- 协议参考与开源致谢：
  - AirPlay FairPlay 纯 Kotlin 实现移植自 [UxPlay](https://github.com/FDH2/UxPlay)（PlayFair GPL-3.0 / FairPlay v2 LGPL-2.1）。

---

## 许可证

本项目原创内容采用 **[CC BY-NC-SA 4.0（署名-非商业性使用-相同方式共享 4.0 国际）](LICENSE)** 协议发布：

- **允许**：个人学习、研究、非商业用途的分享与修改（需保留署名，且修改后的衍生作品须以相同协议分发）。
- **禁止**：未经授权的任何形式商业使用（包括但不限于商业分发、收费打包、嵌入商业产品或提供商业服务）。

第三方移植代码及开源依赖的许可证声明详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
