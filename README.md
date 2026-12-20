# 智屏投射双端投屏方案 (SmartCast QR Dual-App)

免 Root、无需系统签名的 **Android TV + Android 手机双端局域网扫码投屏**解决方案，包含两个独立模块：
- **`:tv`** (`tv/build/outputs/apk/debug/tv-debug.apk`)：**智屏投射 TV**（扫码直连接收端 + DLNA DMR + 自动去黑边全屏播放）
- **`:phone`** (`phone/build/outputs/apk/debug/phone-debug.apk`)：**智屏发送端**（ZXing 扫码 + 手动输入回退 + `MediaProjection` + `MediaCodec` H.264 硬件编码推流）

---

## 核心特性

1. **TV 端 (`:tv`)**
   - 启动即在首页展示高清 **ZXing 二维码**，编码：`smartcast://pair?host=<IP>&port=<端口>&token=<6位配对码>&name=<设备名>`。
   - **低延迟 TCP 接收端**：验证配对码，接收手机端实时发送的横竖屏元数据（`TYPE_METADATA`）、SPS/PPS（`TYPE_H264_CONFIG`）与 H.264 帧（`TYPE_H264_FRAME`），由 `MediaCodec` 直接硬件解码至 `TextureView`。
   - **动态横竖屏自适应 + 自动去黑边**：根据实时宽高比消除拉伸变形，并结合 `BlackBarDetector`（亮度、方差、亮点像素保护 + 3 帧防抖 + EMA 平滑）自动裁剪上下/左右黑边。
   - 遥控器一键切换模式：**自动去黑边（全屏） / 原始比例 / 强制铺满**。
   - 完整保留 **DLNA / UPnP DMR** 与两个内置黑边演示按钮。

2. **手机端 (`:phone`)**
   - 使用轻量级 `com.journeyapps:zxing-android-embedded:4.3.0` 扫码（无需 Google Play Services / Firebase）。
   - 支持手动填写 **IP / 端口 / 6 位配对码** 作为无摄像头回退。
   - 基于 `ForegroundService` (`foregroundServiceType="mediaProjection"`) 适配 Android 10–14。
   - 通过 `DisplayManager.DisplayListener` 监听横竖屏切换，自动重构 `MediaCodec` 编码分辨率并通知电视端动态调整画面。

3. **Binary TCP 协议 (`StreamProtocol.kt`)**
   - 大端序 10 字节帧头：`magic (0x53435456, 4B)` + `version (0x01, 1B)` + `packetType (1B)` + `payloadLength (4B)`。
   - 包类型：`AUTH (0x01)`、`AUTH_OK (0x02)`、`AUTH_ERR (0x03)`、`METADATA (0x04)`、`H264_CONFIG (0x05)`、`H264_FRAME (0x06)`、`STOP (0x07)`、`PING (0x08)`、`PONG (0x09)`。

---

## GitHub Actions 一键编译双端 APK

项目根目录已修复 `.github/workflows/build-apk.yml`：
- `actions/checkout@v6`
- `actions/setup-java@v5` (`temurin` JDK 17)
- `android-actions/setup-android@v4` (`packages: 'platform-tools'`)
- `gradle/actions/setup-gradle@v4` (Gradle 8.7)
- 执行：`gradle :tv:assembleDebug :phone:assembleDebug --stacktrace`
- 输出两个独立下载产物：`SmartCast-TV-debug-apk` 和 `SmartCast-Phone-debug-apk`。

本地命令行编译同样只需：
```bash
gradle :tv:assembleDebug :phone:assembleDebug
```
