# Pebble 屏幕镜像 Android 应用 / Pebble Screen Mirror (Android)

纯 Java Android 应用。界面跟随手机系统语言自动显示中文或英文
（`values/strings.xml` 英文默认，`values-zh/strings.xml` 简体中文）。

核心入口：

- `MainActivity`：录屏授权、状态、设置（画面来源 / 盲操兜底 / 注入方式）、
  Shizuku / 无障碍入口。
- `MirrorService`：前台服务，选择并持有画面来源、`LegacyPebbleLink`，负责
  系统录屏 → Shizuku 截图 → 盲操的失败回退链。
- `MirrorController`：会话状态、帧编码/发送调度、触摸映射（含盲操全屏映射）。
- `LegacyPebbleLink`：与官方 Pebble 应用的 PebbleKit Classic 广播桥。

画面来源（`capture` 包）：

| 类 | 说明 |
|---|---|
| `ScreenCapture` | 系统录屏（MediaProjection + VirtualDisplay） |
| `ShizukuScreenCapture` | Shizuku shell `screencap -p` 截图；长驻文本流优先，逐帧拉取回退 |
| `BlindCapture` | 盲操兜底；不采集画面，生成 200×228 触摸板图，触摸映射到整块手机屏幕 |

设置里的“画面来源”可选：自动 / 系统录屏 / Shizuku 截图 / 盲操模式。开启
“画面获取失败时自动切换盲操兜底”后，两种截图方式都失败会自动进入盲操模式，
只保留触摸注入。**watchapp 不需要升级**，盲操画面复用原有帧通道。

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

`applicationId` 是 `com.pebblemirror.companion`。官方 Pebble 应用通过
PebbleKit Classic 广播通信，不依赖 watchapp 的 `companionApp` 声明；因此改包名
不需要改 watchapp。但 `MirrorController.WATCHAPP_UUID` 必须与
`watchapp/package.json` 的 `uuid` 保持一致。

## 官方 Pebble 应用

- 包名：`coredevices.coreapp`（`LegacyPebbleLink.PEBBLE_APP_PACKAGE`）。
- 需要开启 **Legacy PebbleKit**（默认开启）。
- 如果官方应用开启了实验性插件，可能需要在应用详情页允许 Screen Mirror 的
  `LegacyPebbleKit` 权限。

## 权限

- 画面来源为“系统录屏/自动”时：MediaProjection（每次开始镜像时系统授权）
- 前台服务 / 通知（Android 13+；Android 14+ 盲操/Shizuku 截图使用 `specialUse`）
- Shizuku：注入和 Shizuku 截图都会用到（需要 Shizuku 运行且授权本应用）
- 可选：无障碍服务（注入）、Root（注入）、悬浮窗（触摸轨迹）、修改系统设置（保持常亮）

无障碍服务只执行手势和全局操作，不读取窗口内容。

## 调试日志

```powershell
adb logcat -s PebbleMirrorService PebbleMirrorController PebbleMirrorCapture PebbleMirrorShizuku PebbleMirrorBlind PebbleMirrorLegacy PebbleMirrorShell
```

- `PebbleMirrorShizuku`：截图流/逐帧拉取、看门狗与回退原因
- `PebbleMirrorBlind`：盲操合成画面
- `PebbleMirrorService`：画面来源切换与回退链
