# Pebble 屏幕镜像 Android 应用 / Pebble Screen Mirror (Android)

纯 Java Android 应用。界面跟随手机系统语言自动显示中文或英文
（`values/strings.xml` 英文默认，`values-zh/strings.xml` 简体中文）。

核心入口：

- `MainActivity`：录屏授权、状态、设置（画面来源 / 盲操兜底 / 注入方式）、
  Shizuku / 无障碍入口。
- `MirrorService`：前台服务，选择并持有画面来源、PebbleKit2/Legacy 传输，负责
  Shizuku 视频 → Shizuku 截图 → 系统录屏 → 盲操的失败回退链。
- `MirrorController`：会话状态、帧编码/发送调度、彩色能力协商、触摸映射
  （含盲操全屏映射）。
- `PebbleKit2Link` / `LegacyPebbleLink`：分别走 PebbleKit2 Binder 与本机广播；
  PBW 声明 `companionApp` 且官方应用支持时自动使用前者。

画面来源（`capture` 包）：

| 类 | 说明 |
|---|---|
| `ShizukuVideoCapture` | 最高帧率：Shizuku `app_process` helper 创建 240px 宽镜像 VirtualDisplay + 硬件 H.264，App 内 MediaCodec 解码并直接缩放；配合 v1.5.0 PBW 支持彩色 |
| `ScreenCapture` | 系统录屏（MediaProjection + VirtualDisplay） |
| `ShizukuScreenCapture` | Shizuku shell `screencap -p` 截图；长驻文本流优先，逐帧拉取回退 |
| `BlindCapture` | 盲操兜底；不采集画面，生成 200×228 触摸板图，触摸映射到整块手机屏幕 |

设置里的“画面来源”可选：自动 / 系统录屏 / Shizuku 视频 / Shizuku 截图 / 盲操模式。
“自动”在 Shizuku 可用时优先 Shizuku 视频，失败回退 Shizuku 截图/系统录屏；
开启“画面获取失败时自动切换盲操兜底”后，全部失败会进入盲操模式。

彩色画面仅在 **Shizuku 视频 + APK/PBW v1.5.0（协议 v5）** 下启用：手机端为
整帧选择 16 色 GColor8 调色板（关键帧重选），每像素 4-bit 索引 + 与调色板绑定的
8×8 有序抖动（UI 轻、照片强），按 8×8 delta tile 发送；v5 对彩色帧做单消息
raw deflate（超限回退 RLE 分块），手表按调色板展开为 8-bit GBitmap 像素。
其他来源/旧 PBW 保持黑白。
没有手动帧率上限，内部始终按最高帧率 latest-wins 处理；PebbleKit2 下按 8K inbox
做在途字节预算（最多 3 帧并发，大帧/关键帧自动串行）。

## 构建

```powershell
cd android-app
.\gradlew.bat :app:assembleDebug
```

或使用仓库根目录的 `scripts/build-android.ps1`。

环境：JDK 17+、Android SDK Platform 36、Build-Tools 36.0.0、Gradle 8.11.1。

如果 Gradle/依赖下载失败，可在 `android-app/gradle.properties` 里加代理：

```properties
systemProp.http.proxyHost=127.0.0.1
systemProp.http.proxyPort=7892
systemProp.https.proxyHost=127.0.0.1
systemProp.https.proxyPort=7892
```

## 安装

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

## 包名

`applicationId` 是 `com.pebblemirror.companion`。改包名时必须同步修改
`watchapp/package.json` 里的 `pebble.companionApp.android.apps[].package`，
否则官方应用不会启用 PebbleKit2；`MirrorController.WATCHAPP_UUID` 也必须与
`watchapp/package.json` 的 `uuid` 保持一致。

## 官方 Pebble 应用

- 包名：`coredevices.coreapp`。
- 2.1+ 支持 PebbleKit2：安装声明了 `companionApp` 的新 PBW 后自动使用；
  首次可能需要在官方应用允许 companion 权限。
- 使用旧 PBW 时走 Legacy PebbleKit 广播，需要开启 **LegacyPebbleKit**。

## 权限

- 画面来源为系统录屏时：MediaProjection（每次开始镜像时系统授权）
- 前台服务 / 通知（Android 13+；Android 14+ 盲操/Shizuku 模式使用 `specialUse`）
- Shizuku：视频/截图采集和注入优先使用（需要 Shizuku 运行且授权本应用）
- 可选：无障碍服务（Shizuku 不可用时的注入回退）、悬浮窗（触摸轨迹）、
  修改系统设置（保持常亮）
- Root 注入已移除，不再申请/探测 `su`。

无障碍服务只执行手势和全局操作，不读取窗口内容。

## 调试日志

```powershell
adb logcat -s PebbleMirrorService PebbleMirrorController PebbleMirrorCapture PebbleMirrorShizuku PebbleMirrorVideoCapture PebbleMirrorVideoDecode PebbleMirrorBlind PebbleMirrorLegacy PebbleMirrorKit2 PebbleMirrorKit2Listener
```

- `PebbleMirrorShizuku`：截图流/逐帧拉取、看门狗与回退原因
- `PebbleMirrorVideoCapture` / `PebbleMirrorVideoDecode`：H.264 helper/解码器状态
- `PebbleMirrorBlind`：盲操合成画面
- `PebbleMirrorKit2`：PebbleKit2 会话、发送失败与颜色能力
- `PebbleMirrorService`：画面来源切换与回退链
