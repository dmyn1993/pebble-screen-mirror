# 变更记录 / Changelog

## v1.5.0（本地实现并已在真机验证，versionCode 8；发布待确认）

本次目标是参考 [OW Camera Remote](https://github.com/jamsinclair/ow-camera-remote)
的彩色预览方案，解决 v1.4 彩色画面仍偏“色块/马赛克”的问题；真机首轮反馈帧率偏低，
因此又做了采集/压缩/流水线优化，并修复了取景方式切换后无法平移的 Bug。

1. **彩色画面重做：16 色 4-bit + 自适应有序抖动**
   - 不再为每个 8×8 tile 单独量化 6 色；改为整帧共用一个 **16 色 GColor8 调色板**
     （从 Pebble 64 色中按出现频率选出），每像素 **4-bit** 索引，一个 8×8 tile
     32 字节（加 uint16 索引共 34 字节）。
   - 抖动强度与调色板绑定：选调色板时根据“离调色板 ≥50 的像素占比”决定轻抖动
     （±8/255，UI/文字）或强抖动（±24/255，照片/渐变），delta 帧沿用同一模式。
     第一版曾逐帧重算抖动，far-pixel 比例在阈值附近抖动时整屏 tile 会大面积翻转，
     导致滚动时关键帧风暴；绑定到调色板后消失。
   - 自动关键帧改为 **≥85% tile 变化且距上次关键帧 ≥600ms**；普通滚动变更大量
     tile 时仍走 delta，视频/转场不会逐帧重建调色板；强制关键帧（开始、平移、
     取景切换、手表请求）不受限。黑白仍保持 60% 阈值。
   - 参考 OW Camera Remote 的“16 色 + 4-bit + 抖动 + deflate”思路；实现了单消息
     raw deflate + 手表 tinflate 解压，超出单消息上限时回退到 RLE 分块。RLE/
     deflate 代码与 watchapp 解码为独立实现（tinflate 为第三方库，见
     `THIRD_PARTY_NOTICES.md`）。

2. **帧率优化**
   - 采集：Shizuku 视频虚拟显示从 480px 降到 **240px** 宽，去掉每帧
     `Bitmap.createBitmap/createScaledBitmap/getPixels`；解码后的 ARGB 直接
     双线性缩放到目标尺寸（视口模式 200×434 通常与源尺寸一致，仅做拷贝）。helper
     每 100ms 重复上一帧，静态页也能持续交付最新帧。实测滚动时采集 ~19–20 fps。
   - 压缩：v5 彩色帧整帧 raw deflate；UI 关键帧约 24.6KB → 4–7KB（1 条消息，
     原 4 条）；滚动 delta 约 13–19KB → 2–4KB（1 条消息）；照片/视频帧压缩后仍超
     单消息上限时回退到按 tile RLE 分块。
   - 流水线：PebbleKit2 下最多 3 帧在途，并按 8K inbox 做字节预算（在途估算
     ≤ inbox-500B）；大帧降为 1 帧在途，关键帧单独发送；等待期间只保留最新一帧
     （不再发送陈旧 pending 帧）。
   - 结果：滚动 **17.8–20.4 fps**（avgTiles ≈300–330、ACK 66–77 ms，原 10–12）；
     重滚动 14–20 fps（原 5–10）；App 切换关键帧次数明显减少；无 NACK/丢包。

3. **修复：整屏缩放 → 竖屏视口后上下键无法平移**
   - 原因：`MirrorController.setSettings()` 在发送 CONFIG 前没有重新计算视口
     `maxOffset`；从 FIT 切回 VIEWPORT 时沿用 FIT 的 `maxOffset=0`，手表收到
     `max_off=0`，`pan_to()` 直接忽略上下键。
   - 修复：在 `updateMaxOffset()` 之后再 `sendConfig()`；真机日志确认 FIT 下发
     `CONFIG 200x228 max_off=0 mode=1`，切回视口下发
     `CONFIG 200x228 max_off=206 mode=0`，手表恢复平移/滚动条。

4. **修复：抖音切换视频时残留上一帧色块（马赛克）**
   - 现象：刷抖音切换视频时，新视频的随机位置残留上一帧的块；v1.5.0 首版没有
     （当时没有 RLE 多块回退），提高帧率引入 RLE 回退 + 并发后出现，之后的帧序
     校验只减轻未根除。
   - 根因一（主因）：RLE 回退帧可跨 2–3 条 AppMessage，手表此前逐块把 tile 写入
     彩色显示位图；上一帧 `layer_mark_dirty` 的重绘如果尚未执行，下一帧的 chunk
     会先改掉部分 tile，重绘时屏幕就出现“新帧 + 旧帧残块”。首版关键帧/增量都是
     固定 34B 记录且串行，未暴露该问题。
   - 根因二：编码后未发送的 pending delta 可能被新帧替换，但编码器 diff 基已前移；
     以及缺失帧/乱序帧/中间 chunk 丢失时手表没有严格的基帧校验，可能把 delta 应用
     在错误基帧上，残留到下一次关键帧。
   - 修复：
     - RLE 回退帧先写入 24,650B 的 `s_raw_frame`（与 deflate 共用），到 `FINAL`
       才一次性应用全部 tile 并 `layer_mark_dirty`；deflate 帧同样在 `FINAL` 应用，
       所有彩色帧对重绘都是原子的；
     - 手表严格帧序：delta 只接受 `last+1` 且当前无未完成帧；关键帧自包含可跨空洞
       接受；块偏移必须连续；关键帧必须覆盖全部 725 tile；800ms 帧停滞超时请求
       关键帧；旧/重复/乱序块直接丢弃或触发恢复；
     - 空 delta 帧不消耗帧号（否则 `last+1` 会被误判为空洞）；只有通过校验的消息
       才覆盖调色板；
     - pending delta 不再被替换丢弃（若被强制关键帧替换，同步 `encoder.reset()`，
       让新关键帧独立重置手表基帧）；强制关键帧等待在途帧清空后单独发送；
     - 链路/采集重置时同步 reset 编码器，避免 diff 基与手表状态脱节。
   - 真机压力验证：抖音连续快速切换 8+ 次，手表连续应用 126 帧，0 条 warning/丢帧；
     暂停帧截图与手机画面一致；抽帧比对手机编码侧 FNV checksum 与手表显示缓冲
     checksum 全部一致（诊断代码验证后已移除）。

5. **协议升级到 v5 + 兼容**
   - `PROTO_VERSION` 4 → 5；`KEY_PALETTE`（key 20，16 字节 GColor8）不变；新增
     `FRAME_DEFLATE`（frame flags bit2）：
     - 若整帧 deflate 后 ≤ 单消息预算：`DATA` = raw deflate 流（解压后为固定
       `uint16 index + 32B` 记录），`KEY_TILE_COUNT` = 记录数；手表 inflate 后应用；
     - 否则：`DATA` = RLE 记录流（`uint16 index + RLE(32B)`），按消息预算分块，
       `KEY_TILE_START` = 本块记录偏移、`KEY_TILE_COUNT` = 本块记录数。
   - 彩色能力位仍为 `HELLO_FLAG_COLOR_4BIT`（bit2）；旧 PBW（≤1.4.0）不发送
     bit2/协议 <5，新旧混合自动退回黑白；旧 APK（≤1.4.0）看不到旧 bit1，也自动
     黑白，不会误解析彩色记录。黑白 1-bit 协议不变。
   - 第一版 v3（固定 34B 彩色记录）和 v4（RLE）均为本地开发中间格式，未发布；
     v1.4.0 正式版使用协议 v2。

6. **构建 / 测试**
   - watchapp `PROTO_VERSION=5`，内嵌 tinflate；`package.json` 版本 1.5.0；
     APK `versionName 1.5.0`、`versionCode 8`；
   - 单元测试 **33 项**通过（16 色 4-bit 调色板/抖动、ColorTileRle 往返与畸形流、
     v5 deflate/RLE 消息回环、85% 关键帧阈值与 600ms 限流、空帧不消耗帧号、
     整屏换色换调色板、tile 分块/`KEY_TILE_START`、视口映射、触摸分类、Legacy
     编解码）；lint 通过；PBW 构建 footprint 约 38KB / 128KB。

### 真机验证（OnePlus PKX110 / Android 16 / Pebble Time 2）

- 安装 v1.5.0 APK + PBW；状态卡显示“操作注入：自动（Shizuku）”“画面来源：
  Shizuku 视频（彩色）”。手表截图：`docs/images/watch-color-v1.5.0.png`（App UI）、
  `docs/images/watch-color-v1.5.0-home.png`（主屏渐变）、
  `docs/images/watch-color-v1.5.0-fit.png`（整屏缩放）。
- 画质：白底/蓝按钮/深色文字干净清楚，无 v1.4 的 per-tile 色块与文字彩色描边；
  主屏渐变在强抖动下色带平滑（细密 dither 纹理，类似 ow-camera 预览）。
- 帧率（5 s 窗口，PebbleKit2）：App UI 空闲 9.2–13.4 fps（只发变化 tile，含
  状态栏变化）；连续滚动典型 **17.2 fps @336 tile**（另一窗口 11.6 fps @165 tile，
  ACK 64–85 ms，keyframes=0），更重页面约 9–12 fps（帧更大时自动降为 1 帧在途）；
  抖音刷视频约 12–15 fps；全屏视频/照片仍受 BLE 带宽限制约 5–10 fps。
- 抖音切换视频压力：连续应用 126 帧，0 条 warning/丢帧；暂停帧截图与手机一致；
  手机编码侧与手表显示缓冲的 FNV checksum 抽样全部一致（诊断代码已移除）。
- 取景切换：FIT 日志 `CONFIG 200x228 max_off=0 mode=1`，切回视口日志
  `CONFIG 200x228 max_off=206 mode=0`；手表显示滚动条，上下键平移恢复。
- 触摸：真机上用手表画路径时日志 `watch path ... via Shizuku` 注入正常。
- 无 NACK/丢包；混合旧版（APK 1.4.0 + 新 PBW / 新 APK + PBW 1.4.0）按 flag
  自动黑白，本次未单独做交叉真机回归。

### 待确认

- 发布（v1.5.0 tag / GitHub Release / Appstore 更新）需要用户确认后再执行。

---

## v1.4.0（本地构建，versionCode 7；等待用户确认后再上传）

1. **注入方式精简：只保留 Shizuku 与无障碍**
   - 删除 Root 注入（`ShellInjector` 的 root 分支、`su` 探测/授权、`INJECTOR_ROOT`、
     Root 相关 UI/字符串/文档）；`ShellInjector` 重命名为 `ShizukuInjector`；
   - 注入“自动”改为 **优先 Shizuku，Shizuku 不可用再降级无障碍**；
   - 画面来源“自动”保持优先 Shizuku 视频（失败→Shizuku 截图→系统录屏→盲操）。

2. **新增手表彩色画面（仅 Shizuku 视频模式 + PBW 协议 v2）**
   - 第一版（16×16 双色块）真机出现明显马赛克，已改为**每个 8×8 tile 独立
     6 色 GColor8 调色板 + 每像素 3-bit 索引**；颜色细节到像素级，不再有
     16×16 大色块；
   - 彩色 tile 记录直接嵌入 `KIND_FRAME`（每 tile 2B 索引 + 6B 调色板 +
     24B 索引 = 32B），不再使用独立的 `KIND_COLOR` 消息；
   - 手表启动时分配 200×228 `GBitmapFormat8Bit`，HELLO 通过 `KEY_FLAGS`
     上报彩色能力；手机只在能力可用时启用彩色；
   - 彩色帧串行发送（最多 1 帧在途），避免 8K inbox 被多条大消息挤爆；
     实测彩色空闲 15–19 fps、重滚动 10–13 fps，无 NACK/关键帧风暴；
   - 旧 PBW（协议 v1）或非 Shizuku 视频来源自动保持黑白，不需要额外设置。

3. **UI/设置精简**
   - 删除手机 App 底部“使用说明”卡片；
   - 删除“测试点击屏幕中心”按钮及 `injectTestTap`；
   - 删除“刷新率上限”设置；采集端内部按 30 fps 目标、发送端 latest-wins，
     始终争取当前链路最高帧率；
   - 设置页仍保留：画面来源、盲操兜底、取景、黑白处理、注入方式。

4. **PBW / 版本**
   - watchapp `PROTO_VERSION` 1 → 2，`package.json` 版本 1.4.0；
   - APK `versionName 1.4.0`、`versionCode 7`；
   - 单元测试新增彩色 tile 编码/分块回归测试，共 25 项通过；lint 通过。

### 真机验证（OnePlus PKX110 / Android 16 / Pebble Time 2）

- 状态卡显示“操作注入：自动（Shizuku）”“画面来源：Shizuku 视频（彩色）”；
- `pebble install --adb` 安装 v1.4.0 PBW 后，`pebble screenshot --adb` 抓取到
  彩色画面（蓝色标题栏/按钮、灰白内容区），确认 8-bit 彩色渲染正常；
- 彩色滚动帧率 12.8/10.0 fps（两窗口，重滚动），空闲 15–18 fps；无 NACK；
- 彩色真机截图中，16×16 马赛克已消失，文字/按钮/图标颜色接近手机源画面；
- 删除 Root/说明/测试按钮/帧率设置后，真机 UI 截图确认不再出现；
- 旧 PBW（v1.3.0，协议 v1）自动黑白运行，说明兼容回退正常。

### 待用户确认

- 本次修改**仅在本地构建/提交**，尚未 push 到 GitHub；等用户同意后再推送并发布。

---

## v1.3.0（本地构建，versionCode 6）

本次的目标是“帧率优先”：把画面采集和手表传输两条链路都换成低延迟方案，
同时保持旧 PBW / 旧官方应用的兼容回退。

1. **最高帧率采集：Shizuku 视频（新增）**
   - Android 端通过 Shizuku 启动 `app_process` helper；
   - helper 用隐藏 API `DisplayManager.createVirtualDisplay(...displayIdToMirror...)`
     镜像物理屏幕（Android 14+；旧 ROM 回退 `SurfaceControl`），输出到硬件
     MediaCodec H.264 编码器，裸 Annex-B 经管道回传；
   - App 内用硬件 MediaCodec 解码到 `ImageReader`（显式
     `COLOR_FormatYUV420Flexible`，规避 Android 16 / 一加上的
     `ImageReader$SurfaceImage.nativeCreatePlanes` 原生崩溃）；
   - `H264AccessUnitParser` 增量解析 Annex-B、按 `first_mb_in_slice==0` 组帧；
   - 解码分辨率变化（旋转）时自动重建解码器；镜像尺寸按 32 对齐，避免
     `ImageReader` 平面越界。
   - 采集顺序/回退：Shizuku 视频 → Shizuku 截图 → 盲操；“自动”在 Shizuku
     可用时优先视频，否则系统录屏。

2. **高帧率传输：PebbleKit2（新 PBW 必须）**
   - watchapp `package.json` 增加
     `pebble.companionApp.android.apps = [com.pebblemirror.companion]`，PBW 版本
     1.3.0；官方 Pebble App（`coredevices.coreapp` 2.1+）据此启用 PebbleKit2；
   - Android 端实现 PebbleKit2 Binder 两端（监听服务 + 发送客户端），
     纯 Java，无新增 Maven 依赖；
   - 最多 3 帧在途；单条 AppMessage ACK 从约 0.5 s 降到约 35–40 ms；
   - 旧 PBW 自动回退 Legacy 广播（约 1–2 fps），功能不受影响。

3. **关键协议修复**
   - `KEY_TILE_START` 改为帧内 chunk 偏移（首个 chunk 为 0）。旧实现填 tile
     全局索引，导致手表端每秒误判丢包并请求关键帧，是此前“关键帧轰炸”的根因；
   - 阈值抖动增加 ±6 灰度滞回，抑制 H.264 有损压缩在文字边缘产生的假变化；
   - 传输层抽象为 `WatchLink`，支持并发/串行两种实现。

4. **帧率与设置**
   - 刷新率上限新增 8 / 10 / 15 fps；默认仍为 2 fps；
   - 手机端按最新帧丢弃（latest-wins），不排队；
   - 设置文案/中英文资源同步更新。

### 构建产物

- APK：`android-app/app/build/outputs/apk/debug/app-debug.apk`
  （本工作区副本：`dist/PebbleMirror-v1.3.0-debug.apk`）
- PBW：`watchapp/build/watchapp.pbw`（本工作区副本：
  `dist/ScreenMirror-v1.3.0.pbw`）
- 版本：`versionName 1.3.0`、`versionCode 6`；PBW `versionLabel 1.3.0`
- APK：7,258,615 字节，SHA-256 `6041AA3A8181427E00D483B7E551E92BCEE3E133F116AD8BB5D2D0FE0A740AE3`
  （本地构建；CI 重新构建后哈希可能不同）
- PBW：13,358 字节，SHA-256 `D15A6EF5CBA245A496F86A0C5267C0571E9473D26E099F50956F3A1565571778`
  （本地 Windows 构建；CI Linux 构建因内嵌时间戳哈希会不同）
- 单元测试 23 项通过；lint 通过（0 error）。

### 真机验证记录（OnePlus PKX110 / Android 16 / Pebble Time 2）

- Shizuku 视频：helper 镜像 480×1042，编码/解码启动约 0.4 s，首帧正常；
- PebbleKit2：`pebble install --adb` 安装新 PBW 后官方 App 2.1.1.2 建立会话，
  手表消息经监听服务送达；首次可能需要在官方 App 允许 companion 权限；
- 修复 `KEY_TILE_START` 前：手表每秒请求关键帧，滚动约 3.8 fps；
  修复后：**滚动 5.6–9.0 fps、关键帧 0、ACK 35–40 ms**，静态页面每帧仅 0–5 个
  tile；
- `pebble screenshot --adb` 抓取手表画面，确认设置页/滚动内容显示正确；
- 旧 PBW 回退（Legacy 广播）仍可工作（约 1–2 fps）。

### 已知限制

- 蓝牙 AppMessage 带宽仍是最终上限，视频播放不适合；
- 手表物理触摸手感、长时间稳定性、不同 ROM 的 Shizuku 视频兼容性仍需更多设备验证。

---


## v1.2.0（本地构建，versionCode 5）

本次修改对应三个需求：

1. **手机端中英文界面，跟随系统语言**
   - 默认资源 `res/values/strings.xml` 改为英文；
   - 新增 `res/values-zh/strings.xml` 简体中文；
   - 界面文案、无障碍服务说明、通知、Toast、注入方式描述全部资源化；
   - 不需要应用内语言开关：中文系统显示中文，其他语言显示英文。

2. **新增 Shizuku 屏幕截图（画面来源）**
   - 设置新增“画面来源”：自动 / 系统录屏 / Shizuku 截图 / 盲操模式；
   - Shizuku 截图走 shell `screencap -p`，不需要 MediaProjection 录屏授权，
     适用于系统录屏被 OEM ROM 修改/阻止的设备；
   - 主策略：一条长驻 shell 循环 `screencap -p | base64`，按行读 PNG 流；
     2 帧空数据 / 8 秒无首帧 / 进程退出时自动切换“逐帧拉取”回退；
   - 逐帧拉取：每帧一个 `screencap -p` 进程读取二进制 PNG；
   - 两种策略都失败才上报截图失败，交给回退链处理；
   - Android 14+ 前台服务类型使用 `specialUse`（不需要录屏授权）。

3. **盲操兜底**
   - 设置新增开关“画面获取失败时自动切换盲操兜底”（默认开启）；
   - 回退链：自动模式下 系统录屏 → Shizuku 截图 → 盲操；
     手动选 Shizuku 截图时 Shizuku 截图 → 盲操；
   - 盲操模式不采集画面、不申请 MediaProjection，只保留触摸注入；
   - 手表收到一张手机端绘制的 200×228 合成“触摸板”图（标题、三等分参考线、
     触摸十字与轨迹），整块手表屏幕按比例对应整块手机屏幕；
   - 手表按键仍可用（Select 主页、双击 Select 最近任务、返回键返回）；
   - **watchapp 协议未改，不需要重新安装 PBW**。

其他：

- `MirrorController` 增加画面来源状态、盲操全屏映射、盲操触摸预览；
- `MirrorService` 重写为“画面来源选择 + 失败回退链 + 前台服务类型切换”；
- 文档：根 `README.md`、`android-app/README.md`、`docs/ARCHITECTURE.md`；
- App 版本号 1.1.2 (4) → 1.2.0 (5)。

### 构建产物

- APK：`android-app/app/build/outputs/apk/debug/app-debug.apk`
  （本工作区副本：`dist/PebbleMirror-v1.2.0-debug.apk`）
- 版本：`versionName 1.2.0`、`versionCode 5`
- 大小：7,227,435 字节（约 6.9 MiB）
- SHA-256：`9654F432D589967B098A4F6CF19814DE0B6A9C21DBC0494B7C394878CE35A57D`
- SIGNING：`ci/debug.keystore`（debug 签名，可 `adb install -r` 覆盖安装）
- 本次 **watchapp / PBW 没有任何改动**，不需要重新安装手表端。
- 构建/单测/lint 已通过：Gradle 8.11.1 + AGP 8.9.1 + JDK 21（source 17），
  `:app:assembleDebug`、`:app:testDebugUnitTest`（20 项）、`:app:lintDebug`
  成功（lint 仅 1 个既有 deprecation error，`abortOnError=false`）。

### 真机 adb 调试清单

```powershell
# 1) 设备
adb devices

# 2) 安装（覆盖旧版）
adb install -r dist\PebbleMirror-v1.2.0-debug.apk

# 3) 看日志（按需组合）
adb logcat -s PebbleMirrorService PebbleMirrorController PebbleMirrorCapture `
    PebbleMirrorShizuku PebbleMirrorBlind PebbleMirrorShell PebbleMirrorLegacy

# 4) 语言：切系统语言（或按应用设置语言）→ 重新打开 App，确认中/英文切换
```

建议按顺序验证：

1. **语言**：中文系统 → 中文界面；切英文 → 英文界面。
2. **Shizuku 截图**：启动 Shizuku 并授权本应用 → 设置“画面来源”= Shizuku 截图
   → 开始镜像（不应弹录屏授权）→ 手表应出现画面。日志关键字：
   `PebbleMirrorShizuku` 的 `streaming capture started` / `pull mode`。
3. **回退链**：设置“画面来源”= 自动 → 正常录屏；若录屏失败，日志
   `PebbleMirrorService` 显示 `capture fallback 1 -> 2`（→ Shizuku）和
   `2 -> 3`（→ 盲操）；开启盲操兜底时应最终进入盲操而不再停住。
4. **盲操**：直接选“画面来源”= 盲操模式 → 开始镜像 → 手表应显示
   “盲操模式”触摸板；点按/滑动应注入手机；手表按键仍生效。
   盲操下触摸按“手表整屏 = 手机整屏”等比映射，先摆好手机界面再操作。
5. **停止**：停止镜像后手表回到启动页、息屏时间恢复、触摸轨迹浮层消失。

### 真机验证记录（2026-12-08）

测试机：OnePlus PKX110（Android 16 / SDK 36，1080×2344），系统语言
`zh-Hans-CN`；ShizukuX 13.7 以 Root 运行；官方 Pebble 应用 + 手表已连接。

| 项目 | 结果 |
|---|---|
| 中文界面 | ✅ 系统中文 → 全中文界面 |
| 英文界面 | ✅ `cmd locale set-app-locales ... en-US` → 全英文界面；重置后跟随系统 |
| Shizuku 截图（主策略） | ✅ `streaming capture started (fps=2)`，约 0.4s 后首帧 `1080x2344`，持续流式出帧 |
| 系统录屏（MediaProjection） | ✅ `MediaProjection capture started 480x1042`，首帧正常，FGS 类型 `0x20` |
| 运行时回退 系统录屏 → Shizuku | ✅ 锁屏中断 MediaProjection 后：`capture fallback 1 -> 2` → Shizuku 流启动并出帧；前台服务类型成功从 `mediaProjection` 切到 `specialUse`；UI 显示“Shizuku 截图（自动）” |
| 盲操模式 | ✅ 合成触摸板帧 `200x228` 送达；伪造手表 TAP `(100,103)` → 手机 `(542,1063)` 并成功经 Shizuku 注入（点中“停止镜像”按钮，服务停止） |
| 普通（视口）触摸映射 | ✅ 伪造手表 TAP `(100,196)` → 手机 `(540,1058)`，`inject tap with Shizuku` 44ms 完成 |
| Shizuku 未授权 → 盲操 | ✅ 在 ShizukuX 里撤销授权后开始镜像：`requested=3 firstKind=3`，直接进入盲操并出帧；随后在应用内点“授权 Shizuku”可弹窗重新“始终允许” |
| 停止清理 | ✅ 服务/前台通知/采集线程均退出，UI 回到“未开始”，手表收到 `Start on phone` |

调试中发现并修复的问题：

1. **系统录屏路径崩溃**：旧实现先创建 MediaProjection 再在 `startSource()`
   里清理旧画面源，导致刚创建好的 projection 被立即 `stop()`，随后
   `startForeground(MEDIA_PROJECTION)` 被系统以
   `requires ... android:project_media` 拒绝。已改为：先停掉旧画面源，再
   消费一次性录屏授权 token，并缓存前台服务类型避免重复 `startForeground`。
2. **Shizuku 授权按钮打不开管理器**：ShizukuX/Shizuku 的管理器包名是
   `moe.shizuku.privileged.api`（原代码只尝试 `moe.shizuku.manager`）。已改为
   依次尝试两个包名。
3. 新增了便于真机排查的日志：`mirror start requested/firstKind`、
   `starting capture source kind`、`first capture frame ...`、
   `first Shizuku frame ...`、`MediaProjection capture started`、
   `blind frame ...`、`watch tap x,y -> phone x,y`。

本次未能安全复现的路径：

- **Shizuku 截图运行中失败 → 盲操**（看门狗 8s/12s 判定）：测试机上
  Shizuku 以 Root 运行，`adb shell` 无法强杀其 root 子进程，故未主动制造
  该故障。其回退处理与上面已验证的 `1 -> 2` 走同一个
  `MirrorService.handleSourceFailure()`/`chooseFallback()` 分支。
- 手表实体触摸屏/按键的实际手感（需要人在手表上操作）；本次通过伪造
  PebbleKit 广播验证了手表→手机方向的消息与注入链路。

### 已知限制

- 盲操看不到手机内容，只能按位置盲点；适合接电话、控制音乐、翻页、简单确认。
- 手表状态文字仍为 ASCII（Pebble 字体无中文字形），手机界面才是本地化的。
- Shizuku 截图频率受 `screencap` PNG 编码与 AppMessage 带宽限制，通常 1–2 fps。
- 部分 ROM 对 shell `screencap` 也有限制；此时回退链会进入盲操。
- 手动切换“画面来源”后需停止并重新开始镜像才生效。
