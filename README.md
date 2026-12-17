# Pebble 屏幕镜像 / Pebble Screen Mirror

[![Build](https://github.com/dmyn1993/pebble-screen-mirror/actions/workflows/build.yml/badge.svg)](https://github.com/dmyn1993/pebble-screen-mirror/actions/workflows/build.yml)
[![Release](https://img.shields.io/github/v/release/dmyn1993/pebble-screen-mirror)](https://github.com/dmyn1993/pebble-screen-mirror/releases/latest)
[![Pebble Appstore](https://img.shields.io/badge/Pebble%20Appstore-Pebble%20Screen%20Mirror-fc4b4b)](https://apps.repebble.com/006c860afefb4c1395028a61)

把 Android 手机屏幕以 **200×228 黑白 / 彩色画面**镜像到 Pebble Time 2（emery），
并用触摸屏 / 按键反向操作手机。手机端支持两种注入方式：

1. **Shizuku**（shell 权限；Shevery 等兼容实现也可）
2. **无障碍服务**（无需额外授权）

“自动”注入优先用 **Shizuku**，Shizuku 不可用时才降级到无障碍服务。Root 注入已移除。

手机端画面来源支持四种（在应用设置里选择）：

1. **Shizuku 视频（最高帧率，推荐）**：通过 Shizuku 启动 `app_process` helper，
   用隐藏 API 创建镜像虚拟显示，硬件 H.264 编码后经管道回传，App 内硬件解码。
   无 MediaProjection 授权弹窗、无锁屏中断；此模式还支持**手表彩色画面**
   （全帧 16 色 GColor8 调色板 + 每像素 4-bit 索引 + 自适应有序抖动 + RLE/deflate
压缩，参考 OW Camera Remote 的彩色预览思路，并保留 delta tile 传输以维持帧率）。
2. **系统录屏**（MediaProjection）：不需要 Shizuku，但受 OEM ROM 修改影响。
3. **Shizuku 截图**（shell `screencap`；视频/系统录屏都不可用时的兼容兜底）。
4. **盲操模式**（不传输画面，只保留触摸注入，作为最终兜底）。

“自动”在 Shizuku 已授权时优先用 **Shizuku 视频**，否则用系统录屏；视频失败会
自动回退到 Shizuku 截图，再失败且开启了“画面获取失败时自动切换盲操兜底”就进入
盲操模式。应用界面会**跟随手机系统语言自动显示中文或英文**，不需要手动切换。

> **v1.5.0 需要同时升级 APK 和 PBW**：新 PBW 声明 `companionApp` 并启用
> **PebbleKit2**；彩色画面要求 APK 和 PBW 都是 v1.5.0+（协议 v5）。
> v1.4.x PBW 仍能黑白运行，彩色自动回退为黑白；旧 PBW 回退到 Legacy 广播，
> 功能可用但只有约 1–2 fps。

> **直接下载**：最新 APK / PBW 在
> [Releases](https://github.com/dmyn1993/pebble-screen-mirror/releases/latest)。
> 无需自己构建；源码构建见第 3–5 节。

> 帧率受 Pebble 蓝牙 AppMessage 带宽限制：新版 PBW + PebbleKit2 下，静态页面只在
> 内容变化时发送（几乎不占带宽）；滚动/翻页实测约 **14–20 fps**。全屏视频/照片
> 帧每帧变化 tile 多，仍受 8K inbox 与 BLE 带宽限制（约 5–10 fps）；旧 PBW 或官方
> App 不支持 PebbleKit2 时回退到 Legacy 广播，约 **1–2 fps**。

## 图标

![图标设计](docs/images/icon-redesign.png)

统一使用 **“手表 + 手机 + 触摸指针/波纹”** 的视觉语言：手表在左侧、手机在右侧，
手机屏幕上有一个触摸点，表示“用手表触摸/控制手机”。手表菜单图标是 25×25 的
1-bit 版本；Android 自适应图标和通知/控制中心图标使用同一构图。

---

## 1. 架构

```
┌───────────────────────────────────┐
│ Pebble Time 2 (emery)             │
│  Screen Mirror watchapp (C)       │
│  · 1-bit tile 差分 200×228        │
│  · 彩色：16 色调色板 4-bit │
│  · touch_service 原始触摸         │
│  · 上/下键平移、Select 主页       │
└───────────────┬───────────────────┘
                │ AppMessage（8K，二进制 tile）
┌───────────────▼───────────────────┐
│ 官方 Pebble 手机应用               │
│ coredevices.coreapp               │
│  · PBW 声明 companionApp 时启用    │
│    PebbleKit2（并发请求、低延迟）  │
│  · 否则走 Legacy PebbleKit 广播    │
└───────────────┬───────────────────┘
                │ Binder（PebbleKit2）或本机广播（Legacy）
┌───────────────▼───────────────────┐
│ Pebble 屏幕镜像（本项目 APK）      │
│  · 画面来源（自动按优先级回退）：   │
│    Shizuku 视频 → 系统录屏 →       │
│    Shizuku 截图 → 盲操            │
│  · 缩放 / 抖动 / 8×8 tile 差分     │
│  · 彩色调色板量化（仅视频）      │
│  · 背压、关键帧、PebbleKit2 并发   │
│  · 触摸→手机坐标映射               │
│  · 注入：Shizuku → 无障碍（降级）  │
└───────────────────────────────────┘
```

**传输层：PebbleKit2 优先，Legacy 兜底**

新版 PBW（v1.3.0 起）在 `appinfo.json` 的 `companionApp.android.apps` 中列出
`com.pebblemirror.companion`。官方应用看到这个声明后，会为该 watchapp 打开
**PebbleKit2** 会话；本项目实现了对应的 Binder 协议（监听服务 + 发送客户端），
每个请求由官方应用在独立协程处理，因此可以同时有 3 条 AppMessage 在途，避免旧
广播协议“一条消息等一个 BLE ACK（约 0.5 s）”的串行瓶颈。

如果安装的是旧 PBW（未声明 companionApp），官方应用仍走 `PebbleKitClassic`
广播，本项目自动切回 Legacy 广播桥；功能不变，只是帧率回到 1–2 fps。两套传输都
使用同一份 `WatchProtocol` 字典和 tile 协议。

> 早期版本（v1.2.x）曾刻意不声明 `companionApp`，因为当时官方应用的
> PebbleKit2 发送端支持不完整；新官方应用（本机验证 2.1.1.2）已经完整支持
> PebbleKit2 的 AppMessage 双向收发。

---

## 2. 目录

```
pebble-screen-mirror/
├── .github/workflows/        # CI 构建 + tag 自动发布
├── watchapp/                 # Pebble C watchapp + package.json + wscript
│   ├── art/menu_icon.svg
│   ├── resources/images/menu_icon.png
│   ├── src/c/main.c
│   ├── package.json
│   └── wscript
├── android-app/              # Android Studio / Gradle 工程（纯 Java）
│   └── app/src/main/java/com/pebblemirror/companion/
│       ├── capture/          # Shizuku 视频 / 系统录屏 / Shizuku 截图 / 盲操
│       ├── inject/           # Shizuku / 无障碍注入
│       ├── pebble/           # PebbleKit2 Binder + Legacy 广播桥
│       ├── shizuku/          # app_process helper（VirtualDisplay + H.264）
│       └── protocol/         # AppMessage 字典 / tile 协议
│   └── app/src/main/java/io/rebble/pebblekit2/common/  # PebbleKit2 AIDL
├── docs/
│   ├── images/               # README 截图
│   ├── ARCHITECTURE.md
│   ├── PROTOCOL.md
│   └── CHANGELOG.md          # 各版本改动与真机调试清单
├── scripts/
│   ├── build-android.ps1
│   └── build-watchapp.sh
├── tools/
│   ├── generate_test_frame.py
│   └── send_test_frame.py
└── dist/README.md            # Release 产物说明（二进制不提交）
```

上游参考仓库：

- [coredevices/PebbleOS](https://github.com/coredevices/PebbleOS) — 触摸服务、
  `GBitmap` 1-bit 行对齐/位序、AppMessage 上限等。
- [coredevices/mobileapp](https://github.com/coredevices/mobileapp) —
  `PebbleKitClassic` 的广播协议、appinfo 解析、权限行为。
- [coredevices/pebble-watchface-agent-skill](https://github.com/coredevices/pebble-watchface-agent-skill)
  — `pebble build` / 模拟器 / 截图验证流程。

这些上游仓库**不包含在本仓库中**，开发时按需 clone 到 `third_party/` 阅读参考；
它们各自的许可证见对应上游。

---

## 3. 环境要求

### 手表端

- Pebble SDK **4.33.1**、`pebble` tool **5.0.40**。
- Windows 上建议在 **WSL Ubuntu** 中安装 Pebble SDK（官方 SDK 安装器在 Windows
  原生环境下会在创建 venv 时使用 `bin/python` 而失败）。作者也在 Windows 上验证过
  原生构建（pebble-tool 5.0.40 + xPack arm-none-eabi-gcc 14.2.1 + 少量本地补丁），
  仅作为无 WSL 时的备选；CI 使用 Ubuntu。
- 目标平台：`emery`（Pebble Time 2）。代码使用动态尺寸，理论上可扩展到 flint，
  但当前只构建/验证了 emery。
- **PBW 必须与 APK 同版本（v1.5.0+）** 才能启用彩色画面；v1.4.0 及更早的 PBW
  仍可黑白高帧率运行。旧 PBW 会自动回退 Legacy 广播。

### 手机端

- Android **8.0+**（minSdk 26），建议 Android 13+。
- 官方 Pebble 手机应用 **`coredevices.coreapp`**（2.1+ 支持 PebbleKit2），并保持
  手表已配对。使用旧 PBW 时需要官方应用的 Legacy PebbleKit 开启。
- 构建：JDK 17、Android SDK Platform 36、Gradle 8.11.1。

### 权限

- 录屏：MediaProjection（每次开始镜像时系统弹窗确认）。使用“Shizuku 视频”、
  “Shizuku 截图”或“盲操模式”时不需要 MediaProjection 授权。
- 通知：Android 13+ 前台服务通知。
- 操作注入（自动优先 Shizuku，其次无障碍）：
  - Shizuku：安装并启动 Shizuku，授予本应用权限。
  - 无障碍服务：系统设置 → 无障碍 → Pebble 屏幕镜像。
- Shizuku 视频 / 截图：需要 Shizuku 运行并授权本应用。视频模式通过
  `app_process` helper 使用隐藏 DisplayManager API + 硬件 H.264，不弹录屏授权；
  截图模式走 shell `screencap -p`。两者都不需要 MediaProjection。
- PebbleKit2：首次由官方 Pebble App 向本应用发消息时，官方 App 可能弹出权限请求，
  需要允许 “Pebble Screen Mirror” 作为 companion app（只弹一次）。
- 悬浮窗 / 修改系统设置：可选，用于手机端触摸轨迹和保持常亮。
- **LSPosed 不需要**；本项目没有使用 Xposed hook。若以后要做更底层的注入，可以再接入。

---

## 4. 构建

### 4.1 构建 watchapp

在 WSL 中：

```bash
cd watchapp
/opt/pebble-venv/bin/pebble build
# 产物：build/watchapp.pbw
```

如果 `pebble` 已在 PATH：

```bash
pebble build
```

模拟器验证：

```bash
pebble install --emulator emery --vnc
pebble screenshot --emulator emery --vnc --no-open screenshot.png
```

> `--vnc` 让 QEMU 无本地窗口运行；`pebble screenshot` 仍然可以抓到手表画面。

### 4.2 构建 Android APK

```powershell
cd android-app
.\gradlew.bat :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

如果 Gradle 下载依赖需要代理，在 `android-app/gradle.properties` 里加：

```properties
systemProp.http.proxyHost=127.0.0.1
systemProp.http.proxyPort=7892
systemProp.https.proxyHost=127.0.0.1
systemProp.https.proxyPort=7892
```

或者先手动下载 Gradle 8.11.1 并解压，用解压后的 `gradle.bat` 构建。

### 4.3 一键脚本

```powershell
# 只构建 APK
.\scripts\build-android.ps1
```

```bash
# WSL 中构建 watchapp
./scripts/build-watchapp.sh
```

---

## 5. 安装与使用

### 5.1 直接下载（推荐）

从 [最新 Release](https://github.com/dmyn1993/pebble-screen-mirror/releases/latest)
下载：

- `PebbleMirror-vX.Y.Z-debug.apk`（debug 签名，可直接 `adb install`）
- `ScreenMirror-vX.Y.Z.pbw`

```powershell
adb install -r PebbleMirror-vX.Y.Z-debug.apk
```

```bash
pebble install --adb <设备序列号> ScreenMirror-vX.Y.Z.pbw
```

### 5.2 从源码构建后安装

1. 安装 APK：
   ```powershell
   adb install -r android-app\app\build\outputs\apk\debug\app-debug.apk
   ```
2. 安装 watchapp：
   ```bash
   # 手机已用 USB 连接、并已开启 adb 调试时最方便：
   pebble install --adb <设备序列号>

   # 或走局域网
   pebble install --phone <手机局域网 IP>
   # 或
   pebble install --cloudpebble
   ```
   也可以把 `watchapp/build/watchapp.pbw` 通过官方 Pebble 应用的开发者入口安装。
3. 在手表上打开 **Screen Mirror**。它会显示 “Waiting for phone”。
4. 打开手机上的 **Pebble 屏幕镜像**：
   - 建议先点“开启无障碍手势”，在系统设置中启用；
   - 或点“授权 Shizuku”（推荐；自动模式会优先 Shizuku）。
5. 点 **开始镜像**，允许系统录屏。Android 14+ 已请求“整个屏幕”；如果 OEM
   弹窗仍显示“单个应用”，请手动改成“整个屏幕”，否则只能镜像选中的应用。
   应用会同时向官方 Pebble 应用发送
   `com.getpebble.action.app.START`，尝试自动打开手表上的 Screen Mirror；
   如果自动打开失败，可点“在手表上打开 Screen Mirror”重试。
6. 手表上出现手机画面后即可操作。开始镜像时手机前台是本应用，先按手机 Home
   或切换到你想操作的应用，再在手表上操作：
   - **触摸屏**：点按、滑动、画圈/S 形（完整轨迹在松手后回放；长按单独注入）。
   - **上 / 下键**：短按平移视口；长按上键跳到视口顶部，长按下键跳到视口底部
     （仅竖屏视口模式）。
   - **Select**：Android 主页。
   - **双击 Select**：最近任务。
   - **长按 Select**：切换取景方式（竖屏视口 ↔ 整屏缩放）。
   - **返回键**：Android 返回。
   - **长按返回键**：退出 watchapp（系统行为）。
7. 手机端可设置：
   - 画面来源：自动（Shizuku 视频 → 系统录屏/截图 → 盲操）/ 系统录屏 /
     Shizuku 视频 / Shizuku 截图 / 盲操模式
   - 画面获取失败时自动切换盲操兜底（默认开启）
   - 取景：竖屏视口 / 整屏缩放（留黑边）
   - 黑白处理：直接阈值 / Atkinson 抖动（仅黑白模式）
   - 注入方式：自动（优先 Shizuku）/ 无障碍 / Shizuku
   - 没有手动帧率上限：内部始终争取最快帧率，发送端按“最新帧”丢弃旧帧。
   - 彩色画面自动启用：仅当画面来源是 **Shizuku 视频** 且 APK/PBW 为 v1.5.0+。
   注：切换“画面来源”后需要停止并重新开始镜像才生效；界面语言跟随系统语言
   （中文系统显示中文，其他语言显示英文）。
8. 保持常亮：首次使用先点状态卡下面的
   **“允许修改系统设置（保持常亮）”** 授权。镜像期间会把系统息屏时间临时设为
   “永不”，停止镜像（或服务退出）时恢复原值。没有授权时镜像仍能用，但手机可能
   自动息屏，状态卡会提示；授权后重新开始镜像即可生效。
9. 触摸轨迹：镜像时会在 **手机屏幕** 上显示手表的触摸位置和轨迹，手指离开后
   保留约 3 秒再消失。首次使用点状态卡下面的 **“允许显示触摸轨迹（悬浮窗）”**
   授权。镜像帧会在编码前擦掉轨迹区域，所以轨迹只出现在手机屏幕上，不会带到
   手表画面。
10. 停止镜像后，手表 app 会清空最后一帧并回到启动页；连接超时也会回到启动页。
11. 控制中心磁贴：下拉控制中心 → 编辑快捷开关，把“屏幕镜像”拖进去。
    - 未镜像时点一下：打开本应用并弹出系统录屏授权；允许后开始镜像。
    - 已镜像时点一下：立即停止镜像。
    - 未开启镜像时，磁贴不会让应用常驻后台运行。

### 控制中心磁贴会不会让 App 常驻后台？

不会仅因为添加了磁贴而常驻运行：

- `TileService` 只在控制中心面板打开时由 SystemUI 绑定；面板关闭后解除绑定，
  没有常驻的定时器或工作线程。
- 未开启镜像时不会启动 `MirrorService`、前台通知、MediaProjection 或镜像心跳。
- 为了做到这一点，`MirrorController` 的初始化已从 `Application` 移到
  `MainActivity` / `MirrorService`，单纯打开控制中心不会创建镜像控制器。
- 系统可能缓存应用进程，但不会持续执行镜像或轮询任务。
- 真正开始镜像后，Android 要求使用前台服务和常驻通知；停止镜像后前台服务
  和通知都会被移除。

### 首次使用建议

- 先开启无障碍服务，这是最稳定、延迟最低的方式。
- 在竖屏视口模式下，手机屏幕宽度会完整缩放到 200px，文字仍然可读；用上/下键
  平移查看长页面。
- 如果只看整屏概览，切换到“整屏缩放”。

---

## 6. 传输与性能

- 画面：200×228。黑白模式为 1-bit 像素 + 8×8 tile（每 tile 8 字节）。
- 彩色模式（协议 v5）：全帧共用 16 色 GColor8 调色板，每像素 4-bit 索引，
  8×8 tile 32 字节（加 uint16 tile 索引共 34 字节）。调色板从 Pebble 64 色中按
  出现频率选出，只在关键帧时重选；delta 帧沿用同一调色板。
- 彩色映射使用 8×8 Bayer 有序抖动，强度与调色板绑定：选调色板时根据“离调色板
  ≥50 的像素占比”决定轻抖动（±8/255，适合 UI/文字）或强抖动（±24/255，适合
  照片/渐变），delta 帧沿用同一模式。这样 UI 白底/按钮/文字保持干净，照片色带
  被打散成 ow-camera 风格细纹理；强度不逐帧翻转，避免整屏 tile 抖动和关键帧风暴。
- 色彩压缩（v5）：视频/照片页变化 tile 多。若整帧 raw deflate 后能放进一条
  AppMessage（典型 UI 关键帧 24.6KB → 4–7KB），就用 `FRAME_DEFLATE` 单消息发送，
  手表用 tinflate 解压；照片/全屏视频压缩后仍超单消息上限时，回退到按 tile RLE
  分块发送。8K inbox 下 UI 关键帧通常 1 条消息，照片关键帧约 3 条。
- 手机端只发送变化的 tile；静态页面通常每帧仅 0–10 个 tile。彩色自动关键帧只在
  “≥85% tile 变化且距上次关键帧 ≥600ms”时触发，避免视频/转场逐帧重建调色板；
  开始、平移、切换取景、手表请求等强制关键帧不受限制。黑白仍为 60% 阈值。
- 传输层：PebbleKit2 下最多 3 帧在途，并按 8K inbox 做字节预算（在途估算
  ≤ inbox-500B）；大帧自动降为 1 帧在途，关键帧单独发送；等待期间只保留最新一帧。
  实测滚动 **14–20 fps**、单条 ACK 约 35–75 ms；旧 PBW 走 Legacy 广播，约 1–2 fps。
- 1-bit 阈值带 **±6 灰度滞回**，抑制 H.264 文字边缘假变化；彩色模式不使用该滞回，
  而靠确定性抖动 + 85% 阈值/600ms 限流控制关键帧。
- 没有手动帧率上限：采集端内部按 30 fps 目标、发送端按最新帧丢弃（latest-wins），
  不会排队堆积；实际帧率由采集与 BLE 带宽决定。
- 首次连接/切换视口/平移会发送整帧关键帧；稳态滚动期间关键帧为 0。
- 手表端黑白模式有两块 1-bit 位图（约 12KB）；彩色模式额外分配 200×228 8-bit
  GBitmap（约 45.6KB）和 24.6KB 帧缓冲（deflate 解压 / RLE 缓冲共用，tinflate），
  构建 footprint 约 38KB / 128KB，heap 余量充足。
- 触摸轨迹不逐点实时发送：手表在本地记录折线，松手时用一条 `PATH`
  消息发送（最多 256 点、约 1KB），避免每个 MOVE 都占一条 AppMessage。
  回放形状与手表轨迹一致，但注入时机是松手后，不是实时指针。
- 采集：Shizuku 视频 helper 用 **240px 宽**虚拟显示 + 硬件 H.264，App 端硬件解码后
  直接按目标尺寸交付（视口模式 200×434 与源尺寸接近，用轻量双线性缩放，不再每帧
  创建/缩放 Bitmap）；helper 每 100ms 重复上一帧作为静态页兜底。系统录屏/截图仍为
  480px 宽，按需缩放。

---

## 7. 故障排查

### 手表一直显示 “Waiting for phone”

- 手机端是否点了“开始镜像”？
- 官方 Pebble 应用是否在后台且手表已连接？
- **APK 和 PBW 是否都是 v1.3.0+？** 新版 PBW 声明 companionApp 后会改走
  PebbleKit2；若只升级了 PBW 而 APK 还是旧版，官方 App 不会再把经典广播转给旧 APK。
- 若使用旧 PBW，官方应用设置中的 **Legacy PebbleKit** 需要开启，并允许
  Screen Mirror 的 `LegacyPebbleKit` 权限。
- 首次在新 PBW 上启动时，官方 Pebble App 可能弹出 companion 权限请求，请允许。
- 如果 APK 进程被强杀/升级过，官方 App 与监听服务之间的旧 Binder 可能失效；
  重启一次官方 Pebble App 即可重新绑定。
- 看 Android 日志：
  ```powershell
  adb logcat -s PebbleMirrorLegacy PebbleMirrorKit2 PebbleMirrorKit2Listener PebbleMirrorController
  ```
- 看手表日志：
  ```bash
  pebble logs --adb <设备序列号>
  # 或：pebble logs --emulator emery
  ```

### 轨迹回放速度不对

已修复：之前把 Pebble `time_ms()` 返回的“当前秒内 0..999ms”当成单调毫秒，
跨秒时会算出巨大时长，快速画圈也会回放得很慢。现在用
`time() * 1000 + time_ms()` 合成单调毫秒；回放时长就是手表上真实的按下/抬起
时长，快画快放、慢画慢放。

Shizuku（含 Shevery）模式原先还有一个独立问题：路径是逐点调用
`input motionevent`，每个点要启动一个 `app_process`（约 20ms），所以即使
duration 正确，整条轨迹仍会被拉长。现在改用 `PathInjectorMain`：通过一个
`app_process` 进程调用 `InputManagerGlobal.injectInputEvent`，按真实时间
间隔一次注入所有点。实测 32 点、1200ms 的合成路径：`path-ok`，命令总耗时
1480ms（其中约 280ms 是 JVM 启动，轨迹本身 1200ms）。只有 helper 不可用时
才回退到点数较少的 `input motionevent`。

### 快速点按被识别成长按

已修复：手表端用本地按下/抬起时长判断，**<=480ms 且位移小于 8 像素**直接发
`TOUCH_TAP`；更长且不动发 `TOUCH_LONG`；只有明显拖动才发 `PATH` 路径消息。
手机端优先使用触摸消息里的 `DURATION`，不再用两条消息的到达时间差。
重新安装 APK 和 PBW 后再试。

### 有画面但点按没反应

- 手机端状态卡里“操作注入”显示什么？
  - “自动（不可用…）”：授权 Shizuku，或开启无障碍服务。
  - “无障碍（未开启）”：到系统设置里启用本应用的无障碍服务。
  - “Shizuku（未授权）”：点“授权 Shizuku”，在 Shizuku 弹窗里允许。
- 某些安全窗口（银行、DRM 视频）会阻止 MediaProjection 或注入，这是系统限制。

### 录屏弹窗只有“单个应用”

Android 14+ 代码已请求整个屏幕；如果某些 OEM 弹窗仍默认“单个应用”，点开
下拉框改成 **整个屏幕**，否则只会镜像选中的应用，切到别的应用就黑屏/停住。

### 系统录屏失败 / 黑屏 / 被 ROM 改过

- 某些厂商 ROM 会修改系统录屏（MediaProjection）：授权后创建虚拟显示失败、
  一直黑屏、或一开镜像就报“画面获取失败”。
- 首选方案是 **Shizuku 视频**（设置 → 画面来源 → Shizuku 视频，或直接用“自动”）：
  1. 安装并启动 Shizuku（或 Shevery 等兼容实现）；
  2. 在应用里点“授权 Shizuku”，在弹窗中允许；
  3. 点“开始镜像”（不需要录屏授权弹窗）。
- Shizuku 视频通过隐藏 DisplayManager API 直接镜像物理屏幕，不经过 OEM 的
  MediaProjection 实现；通常还能得到比系统录屏更高的帧率。若 helper 启动失败，
  设置里开启“自动”时会继续回退到 Shizuku 截图。
- Shizuku 截图走 shell `screencap -p`，作为视频/系统录屏都不可用时的兼容路径；
  首次会尝试长驻截图流，失败会自动改为逐帧截图。若需要排查，看：
  ```powershell
  adb logcat -s PebbleMirrorShizuku PebbleMirrorVideoCapture PebbleMirrorVideoDecode PebbleMirrorService
  ```

### Shizuku 截图也失败 / 盲操兜底

- 如果 Shizuku 截图也拿不到画面（例如 Shizuku 被系统杀掉、没有 Shizuku 权限、
  ROM 连 shell `screencap` 也限制），且设置里的
  **“画面获取失败时自动切换盲操兜底”** 是打开的，应用会自动进入 **盲操模式**：
  - 不再传输画面，也不需要录屏授权；
  - 手表屏幕显示一张“盲操模式”触摸板（含触摸十字和轨迹）；
  - 整块手表屏幕按比例对应整块手机屏幕，点按/滑动会注入到手机；
  - 手表按键仍然可用：Select 主页、双击 Select 最近任务、返回键 Android 返回；
  - 适合接电话、控制音乐、滑动解锁、简单确认等“看不到画面也能操作”的场景。
- 也可以直接在“画面来源”里选 **盲操模式** 手动使用，作为兜底。
- 盲操模式只需要触摸注入（Shizuku 或无障碍），不需要截图能力。
- 注意：盲操时看不到手机屏幕内容，操作是按比例盲点的，请先在手机上摆好界面
  （例如把要点的按钮放在大致位置），或用明显的大按钮/手势操作。

### 界面语言

- 应用界面自动跟随手机系统语言：中文系统显示中文，其他语言显示英文。
- 如果系统语言是中文但仍显示英文，检查应用是否被系统“按应用设置语言”固定成
  英文（设置 → 应用 → Pebble 屏幕镜像 → 语言），改回“跟随系统”。
- 手表收到的状态文字仍是英文（`Start on phone` / `Mirroring` / `Blind mode`），
  因为 Pebble 系统字体没有中文字形；盲操画面的中文是手机端画成图片发过去的。

### 手表上画面太黑 / 文字糊

- 在“黑白处理”里选 **直接阈值**（默认），它比 Atkinson 更适合文字和 UI。
- 手机使用深色模式时，深色背景会被压成黑色；这是 1-bit 屏幕的固有限制，
  可切到浅色主题或使用“直接阈值”。
- 200px 宽的物理限制决定了小字不可能完全清楚；竖屏视口 + 上/下键平移看局部。

### 镜像时手机还是自动息屏

- 点状态卡下面的 **“允许修改系统设置（保持常亮）”**，在系统设置里给本应用
  打开“允许修改系统设置”，返回后重新开始镜像即可生效。
- 开启后，镜像期间系统息屏时间会变成“永不”，停止镜像或服务退出时恢复原值。
- 如果权限被系统撤销，停止时可能无法恢复；重新授权并打开一次应用即可恢复。
- 手动按电源键锁屏仍会停止 MediaProjection，这是 Android 的限制，不是息屏
  超时能解决的。

### 看不到触摸轨迹

- 轨迹显示在**手机屏幕**上，不在手表上；只在**手表触摸**时出现，直接用手机触摸
  不会显示。
- 需要允许“悬浮窗”权限。点状态卡下面的
  **“允许显示触摸轨迹（悬浮窗）”**，在系统设置里打开后返回应用。
- 悬浮窗只画在手机上；手机编码镜像帧前会按同一轨迹区域做一次擦除/填充，
  所以手表画面不会出现轨迹。
- 如果手机上同样看不到，确认悬浮窗权限已打开，并确认手表触摸注入本身正常。
- 如果完全没有轨迹，确认手机 APK 和手表 PBW 都是同一版本；触摸注入失败时先
  按上面“无法注入触摸”排查。

### 锁屏后镜像自己停了

Android 的隐私策略会在锁屏/灭屏时停止 MediaProjection（一加/ColorOS 上已验证）。
开启上面的“保持常亮”可以避免自动息屏；手动锁屏仍会停止。
重新点“开始镜像”并再次授权即可；锁屏前的最后一帧会留在手表上，不会自动恢复。

### 画面很卡 / 更新很慢

- 确认 APK 和 PBW 都是 v1.5.0+，且官方 App 是 2.1+；旧 PBW 会回退到 Legacy
  广播/黑白模式，只有约 1–2 fps。
- 切换视频时若残留上一帧色块：v1.5.0 已改为整帧原子应用并加帧序/块完整性校验；
  请确认 APK 和 PBW 都是最新 v1.5.0 构建。
- 画面来源优先选“自动”或“Shizuku 视频”；系统录屏失败时也会自动回退。
- 用“直接阈值”而不是 Atkinson（黑白模式），文字更清晰、差分更稳定。
- 彩色模式使用 16 色 4-bit + 自适应抖动；UI 文字/按钮干净，照片/渐变有 ow-camera
  风格细纹理。
- 全屏视频/照片帧每帧变化 tile 多，受蓝牙带宽限制通常约 5–10 fps；避免用镜像看视频。
- 平移视口（UP/DOWN）会因 offset 变化触发一次整帧关键帧，连续按会降低帧率；这是
  当前差分模型的限制。

### 彩色画面不显示 / 只有黑白

- 彩色只在 **画面来源 = Shizuku 视频** 且 **APK/PBW 均为 v1.5.0+** 时启用；
  Shizuku 截图、系统录屏、盲操都保持黑白（减少带宽/兼容旧 PBW）。
- 旧 PBW（v1.4.x 及更早）协议不是 v5，自动保持黑白；升级 PBW 即可。
- 彩色画面使用全帧 16 色调色板 + 每像素 4-bit 索引 + 自适应有序抖动 + deflate/RLE
  压缩；UI/文字颜色更接近手机源画面，渐变有细微抖动纹理。
- 切换取景（整屏缩放 → 竖屏视口）后上下键不能平移：v1.5.0 已修复（返回视口前
  重新计算并下发 `MAX_OFF`）；请确认 APK 和 PBW 都是 v1.5.0+。
- 如果彩色下明显掉帧，确认没有同时运行其他占用 BLE 的应用，或换回黑白（改用
  Shizuku 截图/系统录屏）。

### 安装 PBW 时提示 App install failed / 手表上 watchapp 退不出来

先按手表的**返回键**退出 Screen Mirror（或让它回到表盘），再重新安装。没有手表在手边时，
可以用 `pebble repl` 发送 `AppRunStateStop` 等价停止 watchapp：

```bash
pebble repl --phone <手机局域网 IP>
>>> from uuid import UUID
>>> from libpebble2.protocol.apps import AppRunState, AppRunStateStop
>>> pebble.send_packet(AppRunState(data=AppRunStateStop(uuid=UUID('be518248-51cb-4b4f-aa58-8c4718411da5'))))
```

停止后再执行 `pebble install ...` 即可。`pebble emu-button` 只适用于模拟器，
真机手表按键仍需手动按；上面的 stop 命令只停止 watchapp，不会注入物理按键。

### 构建 watchapp 报 `FileNotFoundError: .../venv/bin/python`

这是 Windows 原生 SDK 安装器的已知问题。请在 WSL 中安装/运行 Pebble SDK。

### Android 构建下载慢

设置 Gradle 代理（见 4.2），或预下载 Gradle 8.11.1 和依赖。首次构建需要下载
AGP、AndroidX、Material、Shizuku 等依赖。

---

## 8. 安全与隐私

- 屏幕画面只在手机本地处理，通过蓝牙发给已配对的手表，不经过网络。
- 手机端不申请 `INTERNET` 权限（当前代码不需要联网）。
- Legacy PebbleKit 广播是本机隐式广播，理论上其他应用可以伪造 `RECEIVE` 广播
  注入触摸；这是旧 PebbleKit 协议本身的限制。请只安装可信应用。
- 无障碍服务只执行手势/全局操作，不读取窗口内容。
- Shizuku 会给予本应用 shell 级注入能力；不使用时请选择“无障碍”模式或撤销授权。
- 录屏内容可能包含密码、验证码等敏感信息，镜像时请注意周围环境。

---

## 9. 已验证 / 未验证

已在开发机上完成：

- watchapp 使用 Pebble SDK 4.33.1 构建成功；
- 在 QEMU `emery` 模拟器中安装、截图，验证启动页、整帧显示、tile 差分、
  配置/滚动条、按键平移；
- Android 工程使用 Gradle 8.11.1 / AGP 8.9.1 / JDK 17 构建成功，
  产物 `android-app/app/build/outputs/apk/debug/app-debug.apk`；
- Android 单元测试 33 项全部通过（帧编码/位序、滞回去噪、tile 分块与
  `KEY_TILE_START` 语义、16 色 4-bit 调色板/抖动编码、ColorTileRle 往返与畸形流、
  v5 deflate/RLE 消息回环、85% 关键帧阈值与 600ms 限流、空帧不消耗帧号、视口映射、
  触摸分类、Legacy JSON 编解码），`:app:lintDebug` 通过。
- v1.2.0：中英文界面、Shizuku 截图画面来源、盲操兜底已在开发机上编译、
  单元测试与 lint 全部通过（详见 [`docs/CHANGELOG.md`](docs/CHANGELOG.md)）。

v1.5.0 改动（本地实现并已在真机验证，发布待确认）：

- 彩色画面从“每 8×8 tile 6 色 + 3-bit”升级为 ow-camera-remote 风格的
  **全帧 16 色 GColor8 调色板 + 每像素 4-bit + 自适应有序抖动**；保留 8×8 delta
  tile，并加入 **deflate 单消息 + RLE 回退** 压缩，提高带宽受限下的帧率；
- 抖动强度与调色板绑定（轻抖动 UI / 强抖动照片），不再逐帧翻转；自动关键帧改为
  ≥85% tile 变化且间隔 ≥600ms，避免滚动/视频逐帧重建调色板；
- 帧率优化：Shizuku 视频采集从 480px 降到 **240px** 并去掉每帧 Bitmap 缩放；
  PebbleKit2 下最多 3 帧在途并按 8K inbox 做字节预算、关键帧单独发送、等待时只留
  最新帧；
- 修复取景方式切换 Bug：从“整屏缩放”切回“竖屏视口”时，手机在发送 CONFIG 之前
  没有重新计算 `MAX_OFF`，手表收到 `max_off=0` 后忽略上下键。现在先
  `updateMaxOffset()` 再 `sendConfig()`；真机日志确认 FIT→VIEWPORT 会下发
  `CONFIG 200x228 max_off=206 mode=0`；
- 修复抖音切换视频时“第二帧随机位置残留上一帧色块/马赛克”：
  - 根因是 v5 的 RLE 回退帧可能跨多条 AppMessage；手表此前逐块写入彩色显示位图，
    若上一帧的 redraw 尚未执行，下一帧的 chunk 会在重绘前改掉部分 tile，屏幕就
    显示两帧混合。第一版 1.5.0 没有 RLE 多块回退，所以当时没有暴露；
  - 现在 RLE 帧先缓冲进 `s_raw_frame`（与 deflate 共用 24.6KB 缓冲），到 `FINAL`
    才一次性写入显示位图并 `layer_mark_dirty`，多块帧对重绘完全原子；
  - 同时补上严格帧序/空洞校验：delta 只接受 `last+1`，乱序/丢帧时拒绝并请求关键帧；
    块偏移连续性、关键帧 725 tile 完整性、800ms 帧停滞超时都会触发关键帧恢复；
    空 delta 帧不再消耗帧号；只有通过校验的消息才能更新调色板；
    pending delta 不再被丢弃（除非被强制关键帧替换，此时同步 `encoder.reset()`）；
  - 抖音快速切换视频压力测试：连续 126 帧应用、0 条 warning/丢帧，截图与暂停帧
    均与手机一致；抽帧比对手机编码侧与手表显示缓冲的 FNV checksum 也一致；
- 协议升级到 **v5**（`KEY_PALETTE`、`HELLO_FLAG_COLOR_4BIT`、`FRAME_DEFLATE` +
  RLE 回退）；新旧 APK/PBW 混合使用时会自动退回黑白，不会误解析；
- 真机验证（OnePlus PKX110 / Android 16 / Pebble Time 2）：
  - 状态卡显示“操作注入：自动（Shizuku）”“画面来源：Shizuku 视频（彩色）”；
  - 手表截图确认：白底/蓝按钮/深色文字干净清楚，不再有每 tile 色块；主屏渐变
    使用强抖动后色带明显平滑；
  - 帧率（5 s 窗口）：App UI 空闲约 9–13 fps（内容变化少时只发变化 tile）；连续
    滚动典型 **17–20 fps**（avgTiles ≈300–336、ACK 66–85 ms），更重的页面约
    9–12 fps（帧更大时自动降为 1 帧在途）；App 切换/抖音刷视频约 12–15 fps；
    滚动期间关键帧 0、无 NACK/丢包；App 切换/转场只触发 1–2 次关键帧；全屏视频
    仍受 BLE 带宽限制（约 5–10 fps）；
  - 取景切换：整屏缩放 `CONFIG max_off=0 mode=1`，切回竖屏视口
    `CONFIG max_off=206 mode=0`，手表恢复平移并显示滚动条；
  - 真机上用手表画路径/触摸时 `watch path ... via Shizuku` 注入正常；
  - 已知取舍：强抖动照片页有细密纹理（类似 ow-camera 预览）；全屏视频帧率受
    8K inbox/BLE 带宽限制。
- 主机编码回环：33 项单测通过（调色板/nibble、RLE 往返/畸形流、v5 deflate/RLE
  消息回环、85% 阈值/600ms 限流、空帧帧号、整屏换色换调色板）；lint 通过。

v1.4.0 改动（本地构建，未上传）：

- 删除 Root 注入及其检测/授权代码，只保留 Shizuku 与无障碍；注入“自动”优先
  Shizuku，不可用时回退无障碍；
- 新增彩色画面：仅 Shizuku 视频 + PBW v1.4.0（协议 v2）；首版 16×16 双色块在真机
  上出现明显马赛克，已改为每 8×8 tile 6 色 + 每像素 3-bit 索引，真机截图确认
  大色块消失；实测彩色空闲 15–19 fps、重滚动 10–13 fps；
- 删除手机端底部“使用说明”卡片、“测试点击屏幕中心”按钮、
  “刷新率上限”设置；
- 真机验证：状态卡显示“操作注入：自动（Shizuku）”、
  “画面来源：Shizuku 视频（彩色）”；手表截图确认彩色显示正常。

v1.3.0 真机联调（OnePlus PKX110 / Android 16 / Pebble Time 2）：

- Shizuku 视频：`app_process` helper 使用隐藏 `DisplayManager.createVirtualDisplay`
  镜像 480×1042 物理屏幕，硬件 H.264 编码、App 内 MediaCodec 解码；
- PebbleKit2：新 PBW 声明 companionApp 后，官方 App 2.1.1.2 成功建立会话并
  把监听事件/手表消息转发到本应用；
- 修复 `KEY_TILE_START` 把“首个变化 tile 的全局索引”当成 chunk 偏移的 bug
  （手表端会误判丢包并每秒请求关键帧）；
- 实测滚动时手表 **5.6–9.0 fps**、单条 ACK 约 35–40 ms、关键帧 0；
  静态页面约 1 fps 且每帧仅 0–5 个 tile（真实变化）；
- 用 `pebble screenshot --adb` 抓取手表画面，确认镜像/设置页/滚动后的画面正确；
- `pebble install --adb` 安装新 PBW 后，APK 自动从 Legacy 切到 PebbleKit2。

v1.2.0 真机联调（OnePlus PKX110 / Android 16，详见 CHANGELOG 的“真机验证记录”）：

- 中文 / 英文界面随系统语言切换正常；
- Shizuku 截图主策略 `screencap -p | base64` 流在两秒内出帧并持续工作；
- 系统录屏正常；锁屏中断录屏后自动回退到 Shizuku 截图
  （`capture fallback 1 -> 2`，前台服务类型从 `mediaProjection` 切到
  `specialUse`），UI 显示“Shizuku 截图（自动）”；
- 盲操模式的合成触摸板、整屏等比触摸映射和 Shizuku 注入已通过伪造
  PebbleKit 广播端到端验证（伪造手表点击成功点中手机“停止镜像”按钮）；
- Shizuku 授权被撤销时，开始镜像会自动改用盲操；
- 停止后服务、通知、采集线程均正常清理。

尚未自动化验证：

- **Shizuku 视频运行中失败 → 截图 → 盲操**：测试机上 Shizuku 以 Root 运行，
  `adb shell` 无法强杀其 root 子进程，未能主动制造该故障；该路径与已验证的
  回退分支共用同一套 `MirrorService.handleSourceFailure()` 逻辑。
- 手表 **物理触摸屏/按键** 的实际手感、画圈/S 形路径（发送代码已通，
  但需要人在手表上画；手机端路径注入已用合成消息验证）；
- Shizuku（Shevery）已验证：32 点/1200ms 合成路径经 `app_process` helper
  返回 `path-ok`，命令总耗时 1480ms。Root 注入已从应用中移除，不再提供该模式。
- 长时间稳定性、不同厂商 ROM 的后台限制；建议首次使用时观察 5–10 分钟。
- 个别 OEM 桌面页（尤其带 3D/玻璃图标的页面）可能被厂商当成安全图层，
  MediaProjection 只能抓到黑块；设置、普通应用和应用抽屉正常。实际使用前
  先打开目标应用即可，这不影响应用内镜像。

---

## 10. 屏幕截图

应用菜单图标（QEMU emery，25×25）：

![应用菜单图标](docs/images/menu-icon.png)

图标源文件是 `watchapp/art/menu_icon.svg`，用 `rsvg-convert -w 25 -h 25`
生成 `watchapp/resources/images/menu_icon.png`，并在 `package.json` 中以
`menuIcon: true` 注册。

启动页（QEMU emery）：

![启动页](docs/images/watch-splash.png)

合成测试画面（200×228，1-bit，验证 tile/位序/滚动条）：

![镜像画面](docs/images/watch-frame.png)

真机画面（OnePlus PKX110 → Pebble Time 2，直接阈值模式）：

![真机镜像](docs/images/watch-real-settings.png)

v1.3.0 真机画面（Shizuku 视频采集 + PebbleKit2 并发传输，`pebble screenshot --adb` 抓取）：

![v1.3.0 真机镜像](docs/images/watch-real-v1.3.0.png)

v1.4.0 彩色画面（Shizuku 视频 + 每 8×8 tile 6 色调色板，无大色块）：

![v1.4.0 彩色真机画面](docs/images/watch-color-v1.4.0.png)

v1.5.0 真机彩色画面（16 色 4-bit 调色板 + 自适应抖动 + deflate/RLE + delta tile）：

![v1.5.0 彩色真机画面](docs/images/watch-color-v1.5.0.png)

v1.5.0 主屏渐变（照片/渐变帧使用强抖动，色带更平滑）：

![v1.5.0 彩色主屏](docs/images/watch-color-v1.5.0-home.png)

v1.5.0 整屏缩放模式（长按 Select 切换；此时 `MAX_OFF=0`，切回竖屏视口后恢复平移）：

![v1.5.0 整屏缩放](docs/images/watch-color-v1.5.0-fit.png)

路径回放验证（合成 32 点圆，手机录屏里可见系统记录的轨迹）：

![路径回放](docs/images/watch-path-test.png)

---

## 11. 自动构建与发布

仓库包含两个 GitHub Actions：

- `.github/workflows/build.yml`：push 到 `main` / PR / 手动触发时，
  构建 watchapp PBW 和 Android debug APK，运行 33 项单测与 lint，上传 artifacts；
- `.github/workflows/release.yml`：推送 `v*` tag 时，重新按 tag 版本构建，
  自动创建 GitHub Release，并附上 APK、PBW 和 `SHA256SUMS.txt`。

发布一个新版本：

```bash
git tag v1.0.0
git push origin v1.0.0
```

版本号会自动传入：

- watchapp 的 `package.json` 版本；
- Android 的 `versionName`（`versionCode` 使用 Actions run number）。

Release 中的 APK 是 **debug 签名**，可直接安装侧载；CI 使用
`android-app/ci/debug.keystore` 这个共享调试 key，保证后续版本可以覆盖安装。
如果之前装的是别的 debug key 签名的 APK，首次切换需要卸载一次。正式发布请
配置自己的 release keystore， **不要**把生产 key 提交到仓库。构建产物同时保留
为 Actions artifacts。

## 12. 许可证

本项目代码由本次会话生成，采用 MIT 许可证（见 `LICENSE`）。上游参考仓库
（PebbleOS、mobileapp、pebble-watchface-agent-skill）不在本仓库中分发，
遵循各自许可证。
