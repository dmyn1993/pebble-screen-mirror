# 变更记录 / Changelog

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
