# 第三方代码与许可证说明 / Third-party notices

本项目以 **MIT** 许可证发布（见 `LICENSE`）。以下代码/协议来源于第三方项目，
按各自的许可证使用：

## scrcpy（Apache License 2.0）

- 来源：https://github.com/Genymobile/scrcpy
- 使用位置：
  - `android-app/app/src/main/java/com/pebblemirror/companion/shizuku/DisplayCaptureCompat.java`
    （隐藏 `DisplayManager` / `SurfaceControl` 反射封装，改编自 scrcpy
    `wrappers/DisplayManager.java`、`wrappers/SurfaceControl.java`）
  - `android-app/app/src/main/java/com/pebblemirror/companion/shizuku/ScreenCaptureMain.java`
    （VirtualDisplay 镜像 + MediaCodec H.264 编码的 app_process helper，参考
    scrcpy `server` 的 `ScreenCapture` / `SurfaceEncoder` 设计）
- 上游代码版权归 Genymobile 及 scrcpy 贡献者所有，按 Apache-2.0 使用。

## PebbleKitAndroid2（Apache License 2.0）

- 来源：https://github.com/pebble-dev/PebbleKitAndroid2
- 使用位置：
  - `android-app/app/src/main/java/io/rebble/pebblekit2/common/UniversalRequestResponse.java`
  - `android-app/app/src/main/java/io/rebble/pebblekit2/common/SendDataCallback.java`
    （AIDL 生成的 Java 接口，复制自 `common` 模块）
  - `android-app/app/src/main/java/com/pebblemirror/companion/pebble/PebbleKit2Client.java`
    与 `PebbleKit2ListenerService.java`（Bundle 字典编解码与 Binder 请求流程，
    按上游 `PebbleDictionarySerialization.kt`、`UniversalRequestResponseSuspending`
    /`BasePebbleListenerService` 的协议移植为 Java）
- 上游代码版权归 Pebble/Rebble 及贡献者所有，按 Apache-2.0 使用。

## Pebble 相关协议/文档

- Pebble 手表协议、`appinfo.json`、AppMessage 格式参考
  [coredevices/PebbleOS](https://github.com/coredevices/PebbleOS) 与
  [coredevices/mobileapp](https://github.com/coredevices/mobileapp)；
  仅作为协议参考，未复制其代码。
- Pebble、Pebble Time 是 Pebble/Rebble 的商标；本项目为独立第三方项目，
  与 Pebble/Rebble 官方无隶属关系。

## AndroidX / Material / Shizuku

通过 Maven 依赖引入，各自遵循其开源许可证：
- AndroidX / Material Components：Apache-2.0
- Shizuku API：Apache-2.0（`dev.rikka.shizuku`）
