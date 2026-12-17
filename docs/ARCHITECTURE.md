# 架构说明

## 1. 组件

### watchapp（C，`watchapp/src/c/main.c`）

- 一个全屏 `Window` + 自绘 `Layer`。
- 两块 `GBitmapFormat1Bit`：
  - `s_staging`：接收中的帧；
  - `s_display`：正在显示的上一个完整帧。
- `app_message_open(app_message_inbox_size_maximum(), ...)`；emery 上 inbox 上限
  是 8K 级（实测 8232），足够一次传 7250 字节整帧 tile 数据。
- `touch_service_subscribe()` 获取原始触摸；只在 window appear/disappear 期间
  订阅，退出时退订。
- 每 3 秒的 `AppTimer` 做两件事：连接超时检测、每 6 秒发 `HELLO`。
- 按键：上/下短按平移视口，长按上/下跳到视口顶/底；Select 单击 Android 主页，
  双击最近任务，长按切换竖屏视口/整屏缩放；返回键发送 Android 返回，
  长按返回键由系统退出 watchapp。
- 手机停止镜像时发送 `STATUS(flags=0)`，手表清空最后一帧并回到启动页；
  连接超时也会回到启动页。
### Android 伴侣应用（`android-app`，纯 Java）

| 类 | 职责 |
|---|---|
| `MirrorApp` | 初始化通知渠道、恢复息屏设置 |
| `MainActivity` | 录屏授权、状态、设置（画面来源/取景/盲操兜底/注入方式）、入口 |
| `MirrorService` | 前台服务；选择并持有画面来源、PebbleKit2/Legacy 传输；负责失败回退链 |
| `ScreenTimeoutManager` | 镜像时临时把系统息屏时间设为“永不”，停止/异常退出后恢复原值 |
| `TouchTrailOverlay` | 手机坐标的触摸轨迹状态，约 3 秒过期 |
| `TouchOverlayController` / `TouchTrailView` | 手机屏幕悬浮窗画轨迹；镜像编码前擦除同一轨迹区域 |
| `CaptureSource` | 画面来源接口：Shizuku 视频 / MediaProjection / Shizuku 截图 / 盲操 |
| `ScreenCapture` | MediaProjection：VirtualDisplay + ImageReader；缩放；回调 ARGB 像素 |
| `ShizukuScreenCapture` | Shizuku 截图：`screencap -p` 流（优先）或逐帧拉取（回退） |
| `BlindCapture` | 盲操兜底：不采集画面，生成 200×228 触摸板图片，触摸映射到整块手机屏幕 |
| `CaptureFrames` | 真实显示尺寸读取、整屏 Bitmap 缩放公共逻辑 |
| `FrameEncoder` | 1-bit 抖动、LSB-first 打包、8×8 tile、帧差分；彩色模式 16 色全局调色板 + 4-bit 像素 + 自适应 Bayer 抖动 |
| `ViewportMapper` | 视口/整屏几何、触摸坐标映射 |
| `MirrorController` | 会话状态、帧发送、触摸手势、心跳、UI 通知、盲操全屏映射 |
| `LegacyPebbleLink` / `PebbleKit2Link` | 两种 `WatchLink` 传输（广播 / Binder 并发） |
| `WatchProtocol` | AppMessage key/kind、tile 分块、彩色 tile/调色板记录、CONFIG/STATUS |
| `WatchValue` | 轻量 AppMessage 值模型 |
| `AccessibilityInjector` / `ShizukuInjector` / `InjectorFactory` | 两种注入方式（AUTO 优先 Shizuku） |
| `PathInjectorMain` | app_process helper：Shizuku 单进程、按真实时长注入路径 |
| `MirrorAccessibilityService` | 可选的无障碍手势服务 |
| `ShizukuCompat` | Shizuku binder/权限/shell 封装（含二进制命令与长驻进程） |
| `TouchGesture` | down/move/up → tap/long-press/swipe（手表已先判 tap/long 时作为回退） |

### 画面采集（`capture/` + `shizuku/`）

- `ShizukuVideoCapture` + `shizuku.ScreenCaptureMain`（app_process helper）：
  隐藏 API 镜像物理屏幕 → 硬件 H.264 编码 → stdout 裸 Annex-B；
  App 侧 `H264AccessUnitParser` 组帧、`H264VideoDecoder` 硬解到
  `ImageReader(YUV_420_888)`，再转 ARGB/缩放；
- `ScreenCapture`（MediaProjection）、`ShizukuScreenCapture`（shell screencap）、
  `BlindCapture`（合成触摸板）作为兼容/兜底来源；
- 所有来源统一实现 `CaptureSource`，由 `MirrorService` 维护回退链。

### 传输（`pebble/`）

- `WatchLink` 接口：`PebbleKit2Link`（并发，Binder）与 `LegacyPebbleLink`
  （串行，本机广播）两种实现；`MirrorController` 按会话状态自动选择；
- `PebbleKit2ListenerService` + `PebbleKit2Client`：PebbleKit2 Binder 两端；
- `WatchProtocol` / `FrameEncoder`：AppMessage 字典与 tile 差分/抖动。

## 2. 数据流

```
CaptureSource（自动优先级）
  ├─ ShizukuVideoCapture：app_process helper（240px 宽）→ 隐藏 DisplayManager 镜像
  │     → 硬件 H.264 → App 内 MediaCodec 解码 → ImageReader → ARGB
  │     → 轻量双线性缩放/拷贝到 watchW×scaledH（视口 200×434）
  ├─ ScreenCapture：MediaProjection → ImageReader (480×H) → Bitmap
  ├─ ShizukuScreenCapture：Shizuku shell `screencap -p | base64` 文本流
  │     → 解码 PNG → Bitmap（失败时逐帧 `screencap -p` 拉取）
  └─ BlindCapture：不采集；生成 200×228 触摸板 Bitmap（含触摸点/轨迹）
  → （其他来源）createScaledBitmap (watchW × scaledH，竖屏视口下 200×434)
  → int[] ARGB
  → MirrorController.onScaledFrame
  → FrameEncoder.encode
       ├─ 黑白：灰度 / 抖动 / LSB-first 打包
       ├─ 彩色：全帧 16 色 GColor8 调色板（关键帧重选）+ 4-bit 像素 + 调色板绑定的 Bayer 抖动
       └─ 与上一帧比较，生成 changed tiles
  → WatchProtocol.frameMessages（彩色 v5：单消息 raw deflate，超限回退 RLE 分块）
  → WatchLink（PebbleKit2 并发 / Legacy 广播）
  → 官方 Pebble 应用
  → AppMessage
  → 手表：黑白 staging/display 1-bit；彩色先缓冲到 24,650B 原始帧缓冲（deflate 用
      tinflate 解压，RLE 按偏移写入），`FINAL` 时一次性应用全部 tile 后重绘（原子帧）
```

失败回退链（`MirrorService.chooseFallback`）：

```
Shizuku 视频失败 → Shizuku 截图失败 → 盲操（盲操兜底开启时）
系统录屏失败 ──(AUTO 且 Shizuku 可用)──→ Shizuku 视频/截图 → 盲操兜底
```

盲操模式没有画面，但继续通过 PebbleKit 发送 `CONFIG/STATUS`（`flags=1`）让手表保持
连接；手表触摸仍然走 `TOUCH/PATH/PREVIEW`，映射为“整块手表屏幕 = 整块手机屏幕”。
`BlindCapture` 生成一张 200×228 的合成图（盲操模式标题、三等分参考线、触摸十字和
轨迹），通过原有的 `KIND_FRAME` 通道发送，所以 **watchapp 不需要升级**。

反向：

```
手表触摸 / 按键
  → AppMessage
  → 官方应用 PebbleKitClassic
  → RECEIVE 广播
  → LegacyPebbleLink
  → MirrorController.onWatchMessage
       ├─ HELLO → 配置/心跳
       ├─ TOUCH → TouchGesture → 坐标映射 → 注入
       ├─ PATH → 完整轨迹注入
       ├─ PREVIEW → TouchTrailOverlay → 手机悬浮窗（编码前擦除轨迹区域）
       ├─ PAN → 重编码当前缓存帧
       ├─ KEY → 注入返回/主页/最近任务
       └─ REQUEST → 强制关键帧
  → ACK 广播
  → 官方应用 → 手表
```

## 3. 传输层：PebbleKit2（首选）与 Legacy 广播（兜底）

v1.2.x 为了避免官方应用里 PebbleKit2 发送端支持不完整，watchapp 故意不声明
`companionApp`，只走 PebbleKit Classic。v1.3.0 起官方应用（`coredevices.coreapp`
2.1+）已完整支持 PebbleKit2 双向 AppMessage，因此改为：

- **watchapp `package.json` 声明 `pebble.companionApp.android.apps`**，构建时 SDK
  会把该字段原样写进 `appinfo.json`；
- 官方应用检测到该声明后，为该 watchapp 创建 `PebbleKit2` 会话；
- Android 端实现 PebbleKit2 的 Binder 两端：
  - `PebbleKit2ListenerService`：实现
    `io.rebble.pebblekit2.common.UniversalRequestResponse` AIDL，接收官方应用的
    “app opened/closed” 与手表 AppMessage，并回 `ReceiveResult.ACK/NACK`；
  - `PebbleKit2Client`：绑定官方应用的
    `io.rebble.pebblekit2.SEND_DATA_TO_WATCH` 服务，发送
    `SEND_DATA_TO_WATCH` / `START_APP` 请求；
  - 协议格式是 `Bundle`（键如 `ACTION`、`WATCHAPP_UUID`、`DATA_DICTIONARY`、
    `TRANSMISSION_RESULTS`），字典值以 `<key>_TYPE` / `<key>_VALUE` 编码。
- 官方应用对每个 Binder 请求 `coroutineScope.launch` 处理，因此多条 AppMessage
  可以同时在途；Android 端最多保留 3 帧在途，并按 8K inbox 字节预算控制并发（见 5.1）。

手表帧状态机（v1.5.0）：delta 只接受 `lastCompleted+1` 且无未完成帧；关键帧自包含
可跨空洞；块偏移必须连续；关键帧必须覆盖 725 tile；800ms 帧停滞请求关键帧；
只有通过校验的消息才覆盖调色板。彩色帧的 tile 只在 `FINAL` 一次性写入显示位图，
避免多块 RLE 帧在重绘时混入上一帧残块。
- 如果安装的是旧 PBW（没有 `companionApp`），官方应用仍走 Legacy 广播；
  本应用检测不到 PebbleKit2 会话时自动使用 `LegacyPebbleLink`，功能不变。

`KEY_TILE_START` 的语义是**帧内 chunk 偏移**（首个 chunk 为 0），不是 tile 全局
索引；手表端用它判断首个 chunk 是否丢失。旧实现误填全局索引，会导致手表端每帧
误判丢包并请求关键帧，v1.3.0 已修复（见 PROTOCOL §3）。v5 单消息 deflate 帧固定
为 0；RLE 回退帧为本块首记录在帧内的序号。

`MirrorController.setSettings()` 在切换取景/设置时会先重算 `updateMaxOffset()` 再
`sendConfig()`。此前先发 CONFIG 再重算，从 FIT 切回 VIEWPORT 时会下发
`max_off=0`，导致手表上下键无法平移；该 Bug 在 v1.5.0 修复（真机确认返回视口后
`CONFIG max_off=206 mode=0`）。

### PKJS

不使用。watchapp 不需要配置页/JS 逻辑，直接走 companion app。

## 4. 线程模型

| 线程 | 工作 |
|---|---|
| Android main | `MirrorController` 状态、编码/发送调度、UI 回调、广播接收 |
| `pebble-mirror-capture` HandlerThread | MediaProjection ImageReader 回调、Bitmap 转换、缩放 |
| `pebble-shizuku-capture` HandlerThread | Shizuku 截图策略切换、看门狗、逐帧拉取调度 |
| `pebble-shizuku-stream` 线程 | 读取 `screencap -p \| base64` 文本流并解码 |
| `pebble-shizuku-pull` 线程池 | 逐帧 `screencap -p` 二进制拉取回退 |
| `pebble-video-helper` 线程 | 读取 H.264 helper stdout、增量 Annex-B 组帧 |
| `pebble-h264-decode` HandlerThread | MediaCodec 解码 + ImageReader YUV→ARGB |
| `pebble-blind-capture` HandlerThread | 合成触摸板图片的绘制与回调 |
| `PebbleMirrorShizuku` 单线程池 | Shizuku shell 命令串行执行 |
| 无障碍主线程 | `dispatchGesture` / `performGlobalAction` |

- `onScaledFrame` 在采集线程把 `int[]` 的所有权交给 controller（每次采集新数组），
  避免大数组拷贝。
- `LegacyPebbleLink` 的队列和 `pending` 都在 main 线程访问；`FrameJob` 串行发完
  一条消息等 ACK 再发下一条。
- 编码仍在 main 线程执行；彩色模式每帧做一次像素到 64 色 GColor8 的直方图、
  再按 16 色最近邻映射 + 8×8 有序抖动（约 45k×16 次比较；抖动模式在选调色板时
  决定并复用，不再逐帧统计）。帧编码实测约 2–8 ms。发送侧再对本帧做 raw deflate
  （或 RLE 回退）并计算消息/字节预算，开销约 1–3 ms。实际帧率由采集与 BLE 带宽
  决定（实测滚动 14–20 fps）。

## 5. 带宽/内存预算

- 单帧原始 1-bit：`ceil(200/8) * 228 = 5700` 字节。
- tile 形式：`25 * 29 * 8 = 5800` 字节（最后一 tile 行有 4 行 padding）。
- 关键帧消息：7250 字节 DATA + 字典开销，仍在 8K 内；小 inbox 时按上限分块。
- 手表黑 bitmap：两块 1-bit（约 12.8KB）。
- 彩色模式额外：200×228 8-bit GBitmap（约 45.6KB）+ 24,650B 原始帧缓冲（deflate
  解压与 RLE 原子缓冲共用）+ tinflate；构建 footprint 约 38KB / 128KB，heap 仍有
  约 93KB 余量。
- 彩色 tile 原始记录：uint16 索引 + 32 字节 4-bit 像素 = 34 字节；每块消息另带
  16 字节调色板。整帧 725 tile ≈ 24.7KB；v5 经 deflate 后 UI 关键帧 4–7KB（1 条
  AppMessage），滚动 delta 2–4KB（1 条）；照片/视频帧超单消息上限时走 RLE 分块
  （约 3 条）。
- 手机缩放图：200×434×4 ≈ 348KB；Shizuku 视频解码缓冲 240×521×4 ≈ 500KB，无每帧
  Bitmap 分配；其他采集源仍按 480px 宽处理。
- 帧差分后，静态页面通常 0–10 tile；滚动/翻页时发送较多 tile；全屏视频受带宽限制。

## 5.1 并发与背压（v1.3.0）

- PebbleKit2 链路最多 3 帧在途（`MirrorController.maxFramesInFlight`）；
  Legacy 链路仍为 1 帧，因为官方应用的广播收集器串行处理；
- 采集端最多保留“最新一帧”（latest-wins），发送慢时直接丢旧帧；
- Shizuku 视频输入侧维护 AU 解析缓冲；解码器输入队列超过 60 个非关键帧时丢弃；
- 不再提供手动帧率上限：采集端按 30 fps 目标、发送端按最新帧丢弃；实际帧率由 BLE 带宽与官方应用决定。
- 彩色帧不再全局串行：按 8K inbox 做字节预算（在途估算 ≤ inbox-500B），小/中帧
  最多 3 帧并发，大帧自动降为 1 帧，关键帧仅在无在途帧时独占发送；等待时只保留
  最新 pending 帧且**不丢弃已编码的 delta**（除非被强制关键帧替换，此时 reset
  编码器）；黑白仍最多 3 帧。手表严格帧序校验会拒绝乱序 delta 并请求关键帧。
- 彩色调色板与抖动模式仅在关键帧重选；delta 帧沿用，且抖动确定性，静态 tile
  不会因量化噪声反复变化。自动关键帧受“≥85% tile 变化 + ≥600ms 间隔”限制，
  强制关键帧（开始/平移/取景/请求）不受限。
- 采集侧：Shizuku helper 240px 宽 + 100ms 重复帧兜底；解码后直接缩放/拷贝，
  去掉每帧 Bitmap 创建与缩放，滚动时采集可达 ~19–20 fps。

## 6. 权限、画面来源与注入

画面来源（`MirrorService` 选择，失败自动回退；可在应用设置“画面来源”里固定）：

```
CaptureSource
  ├─ ScreenCapture：MediaProjection（每次开始镜像时系统授权）
  │    前台服务类型：mediaProjection
  ├─ ShizukuScreenCapture：Shizuku shell 截屏，不需要 MediaProjection 授权
  │    前台服务类型：specialUse（Android 14+）
  │    主策略：一条长驻 shell 循环 `screencap -p | base64`，按行读帧
  │    回退：逐帧 `screencap -p` 读二进制 PNG（约每帧一次进程启动）
  └─ BlindCapture：不采集，只保留注入（盲操兜底）
```

- Shizuku 截图用于系统录屏被 OEM ROM 修改/阻止、或系统录屏授权后拿不到画面的
  设备。它把 PNG 经 Shizuku 的 shell 管道传回应用；应用解码、缩放成手表画面。
  读取不到画面超过 8 秒会切换逐帧拉取，再失败才上报错误并进入回退链。
- 盲操模式下前台服务不申请 MediaProjection，避免系统收回录屏类型的前台服务；
  Android 14+ 使用 `specialUse` 前台服务类型（manifest 里声明 subtype）。
- 不需要 root；盲操只需要 Shizuku 或无障碍注入。

注入：

```
InjectorFactory.create(settings.injector)
  ├─ AUTO：Shizuku 可用则 Shizuku，否则无障碍
  ├─ Shizuku：Shizuku.newProcess("sh -c input ...")
  └─ 无障碍：MirrorAccessibilityService.dispatchGesture / performGlobalAction
```

- 自动模式优先 Shizuku（路径注入更完整）；Shizuku 不可用时回退无障碍，
  无需额外授权也能操作。
- Shizuku：点击/按键仍用 `input`；路径用 `PathInjectorMain` 通过
  `app_process` 以 Shizuku shell 身份运行，在**一个进程**里用
  `InputManagerGlobal.injectInputEvent` 按真实时间间隔注入所有点。避免每个点
  启动一个 `input` 进程（约 20ms/点）导致回放变慢；helper 不可用时才回退到
  限制点数的 `input motionevent`。
- 触摸首先由手表用本地时长/位移分类：快速点击直接发 `TAP`，长按发 `LONG`，
  明显拖动则在松手时把整条折线放进一条 `PATH` 消息；手机端不依赖 AppMessage
  到达时间差，避免帧传输繁忙时把快速点击误判成长按。
- `TouchGesture` 回退分类为 tap（<14px 且 <500ms）、long-press（<14px 且
  ≥500ms）、swipe（其余）。长按用 700ms 的 `input swipe x y x y 700` 或 700ms
  的无障碍 stroke 重放。
- 路径是“松手后回放完整折线”（最多 256 个点），不是实时指针；无障碍模式一条
  `GestureDescription` 连续重放，能保留圆圈/S 形。Shizuku 的
  `PathInjectorMain` 也用一个 `app_process` 进程按 `DURATION` 分段时间注入，
  不再受逐点 shell 启动开销影响；`input motionevent` 只作为兼容回退。

## 7. 本地化

- 手机端 UI 文案全部放在资源里：`res/values/strings.xml` 是英文默认值，
  `res/values-zh/strings.xml` 是简体中文。Android 会随系统语言自动选资源，
  无需应用内切换开关。
- 手表收到的 `STATUS/CONFIG` 文本保持 ASCII（`Start on phone` / `Mirroring` /
  `Blind mode` / `Capture error`），因为 Pebble 系统字体没有 CJK 字形；
  盲操模式的合成画面在手机端绘制，可以正常显示中文。
- 日志、AppMessage 键值等非 UI 文本不参与本地化。

## 8. 可扩展点

- 支持 `flint`（144×168）只需在 `package.json` 的 `targetPlatforms` 增加
  `"flint"`；C 代码已用动态宽高，触摸 API 在 flint 上也可用。
- 支持横屏/折叠屏：`ScreenCapture` 已监听 `DisplayListener` 并在旋转后重建
  VirtualDisplay；需要真机验证。
- 实时拖动：见 6。
- 更高帧率：把编码移出 main 线程；在 AppMessage 之外考虑 DataLogging（仅手表→
  手机，不适合画面）。
- 颜色：v1.5.0 起使用全帧 16 色 4-bit 调色板 + 调色板绑定抖动 + delta tile +
  单消息 deflate/RLE（仅 Shizuku 视频 + PBW 协议 v5），参考 OW Camera Remote 的
  彩色预览思路。进一步提高清晰度可换成更大调色板或整帧无损压缩，但会增加带宽、
  降低帧率；全屏视频是当前 BLE 带宽的主要瓶颈。
