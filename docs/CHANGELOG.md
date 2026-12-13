# 变更记录 / Changelog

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
     实测彩色空闲 15–18 fps、重滚动 10–13 fps，无 NACK/关键帧风暴；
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
