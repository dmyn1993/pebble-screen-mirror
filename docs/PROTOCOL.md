# 通信协议

watchapp 与 Android 伴侣应用通过 **AppMessage** 通信，中间由官方 Pebble 应用的
`PebbleKitClassic` 广播桥转发。所有 key 都是数字，C 端和 Java 端直接使用同一组
常量（`watchapp/src/c/main.c` 与 `WatchProtocol.java`）。

## 1. AppMessage keys

| Key | 名称 | 类型 | 方向 | 说明 |
|---:|---|---|---|---|
| 1 | `KIND` | uint8 | 双向 | 消息类型 |
| 2 | `SEQ` | uint16 | 表→手机 | 会话 ID（每次 watchapp 启动变化） |
| 3 | `FRAME` | uint16 | 手机→表 | 帧号 |
| 4 | `TILE_START` | uint16 | 手机→表 | 本块在帧内的起始偏移（chunk 偏移，首块为 0） |
| 5 | `TILE_COUNT` | uint16 | 手机→表 | 本块 tile 数 |
| 6 | `FLAGS` | uint8 | 双向 | 帧标志 / 镜像状态 |
| 7 | `DATA` | bytes | 手机→表 | tile 记录 |
| 8 | `CMD` | uint8 | 双向 | 触摸动作 / 按键 / 请求 |
| 9 | `X` | uint16 | 双向 | 触摸 x |
| 10 | `Y` | uint16 | 双向 | 触摸 y / 平移偏移 |
| 11 | `WIDTH` | uint16 | 双向 | 手表宽 / 配置宽 |
| 12 | `HEIGHT` | uint16 | 双向 | 手表高 / 配置高 |
| 13 | `MAX_OFF` | uint16 | 手机→表 | 视口最大平移量（缩放像素） |
| 14 | `MODE` | uint8 | 手机→表 | 0=竖屏视口，1=整屏缩放 |
| 15 | `TEXT` | string | 手机→表 | 英文状态文字（Pebble 字体不支持中文） |
| 16 | `VERSION` | uint16 | 表→手机 | 协议版本（当前 3） |
| 17 | `MAX_INBOX` | uint32 | 表→手机 | watchapp 的 AppMessage inbox 上限 |
| 18 | `DURATION` | uint16 | 表→手机 | 触摸持续时间（毫秒；`UP`/`PATH` 时携带） |
| 19 | `POINT_COUNT` | uint16 | 表→手机 | `PATH` 的点数 |
| 20 | `PALETTE` | bytes(16) | 手机→表 | 彩色帧的 16 色 GColor8 调色板（协议 v3+；每条彩色 FRAME 都携带） |

## 2. 消息类型

### 表 → 手机

| KIND | 名称 | 字段 | 说明 |
|---:|---|---|---|
| 10 | `HELLO` | `SEQ`, `WIDTH`, `HEIGHT`, `VERSION`, `MAX_INBOX`, `FLAGS` | 启动/每 6 秒发送一次；`SEQ` 是本次启动的会话 ID；`FLAGS` bit2 = 支持 16 色 4-bit 彩色 + v5 压缩 |
| 11 | `TOUCH` | `CMD`, `X`, `Y`, `DURATION` | `CMD`: 1=down, 2=move, 3=up, 4=tap, 5=long；`DURATION` 仅 `up` 时携带 |
| 12 | `PAN` | `Y` | 请求手机把视口平移到 `Y`（缩放像素） |
| 13 | `KEY` | `CMD` | 1=返回, 2=主页, 3=最近任务 |
| 14 | `REQUEST` | `CMD` | `CMD=1` 请求关键帧 |
| 15 | `PATH` | `POINT_COUNT`, `DURATION`, `DATA` | 完整触摸折线；`DATA` 为 `count` 个 `uint16 x, uint16 y`（小端） |
| 16 | `MODE` | `CMD` | 请求切换取景：0=竖屏视口，1=整屏缩放（长按 Select） |
| 17 | `PREVIEW` | `CMD`, `X`, `Y` | 触摸预览（不注入）；`CMD`: 1=down, 2=move, 3=up；手机把它画进镜像帧 |

### 按键映射

- 上/下短按：`PAN` 步进 24；
- 长按上/下：`PAN` 到 0 / `MAX_OFF`（仅竖屏视口模式）；
- Select 单击：`KEY` `CMD=2`（Android 主页）；
- Select 双击：`KEY` `CMD=3`（最近任务）；
- Select 长按：`MODE` 切换 0/1；
- 返回：`KEY` `CMD=1`。

### 触摸轨迹

`PREVIEW` 只用于视觉反馈，不触发触摸注入；真正的手势仍由 `TAP` / `LONG` /
`PATH` 完成。手表在按下、移动（约 50ms 节流）和抬起时发 `PREVIEW`，手机把坐标
映射到手机屏幕后，用悬浮窗在**手机屏幕**上画黑边白点/白色轨迹；编码镜像帧前
会擦除同一轨迹区域，避免轨迹出现在手表上。最后一个点保留约 3 秒。

### 手机 → 表

| KIND | 名称 | 字段 | 说明 |
|---:|---|---|---|
| 1 | `CONFIG` | `WIDTH`, `HEIGHT`, `MAX_OFF`, `MODE`, `FLAGS`, `TEXT` | 屏幕尺寸、视口、镜像状态；收到后手表重置帧号并请求关键帧 |
| 2 | `FRAME` | `FRAME`, `TILE_START`, `TILE_COUNT`, `FLAGS`, `DATA`, `PALETTE`（彩色） | 一帧的一部分 |
| 3 | `STATUS` | `FLAGS`, `TEXT` | 心跳/状态；`FLAGS` bit0=正在镜像 |

`CONFIG` / `STATUS` 的 `FLAGS` bit0 表示手机端是否正在采集。`FRAME` 的 `FLAGS`：

- bit0 `FINAL`：本帧最后一块，手表把 staging 位图复制到显示位图并重绘。
- bit1 `KEYFRAME`：本帧是关键帧，手表清空 staging 后应用所有 tile。

`STATUS` 的 `FLAGS` bit0 变成 0 时，手表清空最后一帧并回到启动页。手机停止镜像时
会在关闭 `LegacyPebbleLink` 之前直接广播一次 `STATUS(flags=0)`，避免队列清空
导致这条消息丢失；正常心跳仍走带 ACK 的队列。

## 3. 帧与 tile

> **v1.3.0 修正**：`KEY_TILE_START`（key 4）是**帧内 chunk 偏移**：第一块为 0，
> 后续块为前面所有块的 tile 数之和。它**不是** tile 的全局索引；每个 tile 记录里
> 已经带 16 位 tile 索引。手表端在收到新帧时用 `start != 0` 判断“首块丢失”，
> 旧实现填全局索引会触发每秒一次的关键帧请求。

- 画布：`WIDTH × HEIGHT`，1-bit；0=黑，1=白。
- 8×8 tile：每 tile 8 字节，每字节是一行 8 个像素。
- **位序是 LSB-first**：字节 bit0 是最左边像素，bit7 是最右边。这一点由 PebbleOS
  的 1-bit 合成代码决定，和常见的 PNG/MSB 顺序相反。
- tile 索引：`index = tile_y * tiles_x + tile_x`，`tiles_x = ceil(WIDTH/8)`。
- 一帧的 `DATA` 是若干条记录：

```
uint16 little-endian tile_index
uint8  row0
uint8  row1
...
uint8  row7
```

共 10 字节/记录。

手表端 `GBitmapFormat1Bit` 的行 stride 会按 4 字节对齐；例如 200px 宽时
`gbitmap_get_bytes_per_row()` 返回 28（25 字节有效 + 3 字节 padding）。C 端用
stride 写入，而不是假设 `WIDTH/8`。

## 4. 分块与关键帧

- 黑白帧：8K 手机（手表报告 `MAX_INBOX` ≈ 8200）下，一帧 725 个 tile 直接放进
  **一条** AppMessage（约 7.25KB），避免分块乱序/丢首块。
- 彩色帧：每 tile 34 字节，关键帧 725 tile ≈ 24.7KB，按 8K inbox 自动分成 4 条
  AppMessage；每条都带 16 字节调色板。增量帧只发变化的 tile，通常 1 条消息。
- 小 inbox 时按 `MAX_INBOX - 320` 字节分块，手机端保证同一条帧的消息按顺序发送；
  手表若发现某帧不是从 `TILE_START=0` 开始，会丢弃并回 `REQUEST` 要求新关键帧。
- 只有最后一条带 `FINAL`；只有第一条带 `KEYFRAME`。
- 手机端维护上一帧的 1-bit 画布，只发送变化的 tile。变化超过 60%、切换视口、
  切换模式、手表请求关键帧时发送整帧。
- 手表端在 `FINAL` 前只写 staging，不重绘；如果一帧丢了 `FINAL`，下一次
  `CONFIG` 或关键帧会恢复。

## 5. 触摸坐标

- 手表发送的是 **手表屏幕坐标**（0..199, 0..227）。
- 手机端根据当前缩放/视口把它映射到手机原生坐标：
  - 竖屏视口：`scale = watchW / phoneW`；
    `phoneX = watchX / scale`，`phoneY = (offset + watchY) / scale`。
  - 整屏缩放：`scale = min(watchW/phoneW, watchH/phoneH)`，
    先减去黑边再除以 `scale`。
- **快速点按和长按由手表本地分类**（用触摸按下/抬起时间，不依赖消息到达时间）：
  - `duration <= 480ms` 且位移 < 8 手表像素 → 直接发 `TOUCH_TAP`；
  - 更长且几乎不动 → 直接发 `TOUCH_LONG`（用按下点坐标）；
  - 有明显位移 → 松手时发一条 `PATH`，`DATA` 是完整折线（最多 256 点），
    手机端用这些点构建一条连续的 `GestureDescription`，画圈/S 形不会退化成直线。
  这样 BLE/帧传输再忙，也不会把快速点按误判成长按。
- `TOUCH_UP` 带 `DURATION`，手机优先用它，而不是用两条消息的到达时间差。
- 手机端把 down/move/up 归类为 tap / long-press / swipe，然后用无障碍、
  Shizuku 或无障碍注入。

## 6. Legacy PebbleKit JSON

官方应用的 `PebbleKitClassic` 使用旧的 PebbleKit JSON 数组格式。手机端把它放在
`msg_data` extra 里：

```json
[
  {"key":1,"type":"uint","length":1,"value":2},
  {"key":3,"type":"uint","length":2,"value":10},
  {"key":7,"type":"bytes","length":0,"value":"AAEC..."}
]
```

- `type`: `"uint"` / `"int"` / `"bytes"` / `"string"`
- `length`: 整数的字节宽度（1/2/4）；bytes/string 为 0
- `value`: bytes 为 Base64（带 padding），string 为原文，整数为数字

广播：

| 方向 | Action | extras |
|---|---|---|
| 手机 → 官方应用 | `com.getpebble.action.app.SEND` | `uuid`, `transaction_id`, `msg_data` |
| 官方应用 → 手机 | `com.getpebble.action.app.RECEIVE` | `uuid`, `transaction_id`, `msg_data` |
| 手机 → 官方应用 | `com.getpebble.action.app.ACK` / `NACK` | `transaction_id` |
| 官方应用 → 手机 | `com.getpebble.action.app.RECEIVE_ACK` / `RECEIVE_NACK` | `transaction_id` |

`transaction_id` 是 0..255 的整数，每条 SEND 分配一个；手机端等待对应的
`RECEIVE_ACK`/`RECEIVE_NACK` 后再发送下一条。超时 10 秒。

另外，手机端可以用以下广播让官方应用打开/关闭 watchapp（幂等）：

| Action | extras | 说明 |
|---|---|---|
| `com.getpebble.action.app.START` | `uuid` | 打开 Screen Mirror |
| `com.getpebble.action.app.STOP` | `uuid` | 关闭 Screen Mirror |

`MirrorService` 在开始镜像时会发一次 START；界面上的“在手表上打开 Screen Mirror”
按钮也会发。

## 7. 心跳与超时

- 手表每 6 秒发一次 `HELLO`，让后启动的手机应用能发现它，也让手机判断
  watchapp 是否还开着。
- 手机每 5 秒发一次 `STATUS`（链路空闲时），手表 9 秒收不到任何消息就显示
  连接断开。
- 手机 12 秒收不到手表任何消息就认为 watchapp 已关闭。

## 8. 版本兼容

- **PBW 1.5.0+**：HELLO 中 `PROTO_VERSION=5`，`KEY_FLAGS` bit2
  （`HELLO_FLAG_COLOR_4BIT`）表示支持 16 色 4-bit 彩色 + v5 压缩；官方 App 走 PebbleKit2。
- **APK 1.5.0 + PBW 1.4.0**（协议 v2）：HELLO 只有旧 bit1 能力位，新 APK 视为
  不支持彩色，自动使用黑白；黑白画面正常。
- **APK 1.4.0 + PBW 1.5.0**：新 PBW 不发送旧 bit1，旧 APK 自动走黑白；黑白画面正常，
  不会误解析 v5 彩色记录。
- **PBW 1.3.0**（协议 v1）及更早：只有 1-bit；新 APK 自动使用黑白。旧 PBW 或官方
  App 不支持 PebbleKit2 时回退 Legacy 广播，帧率约 1–2 fps。
- **APK < 1.3.0 + PBW 1.5.0**：官方 App 不再向旧 APK 转发 Legacy 广播，必须同时升级 APK。
- 协议 v1 的 tile/key 编号在 v2–v5 中保持不变；v2 增加每 tile 6 色彩色，v3/v4 是
  未发布的本地中间格式（固定 34B 彩色记录 / RLE），v5 增加 `FRAME_DEFLATE` 单消息
  deflate + RLE 回退；`KEY_PALETTE`（key 20）自 v3 起使用。

## 9. 传输层（v1.3.0+）

同一套 AppMessage 字典有两种手机→手表传输：

1. **PebbleKit2（首选）**：PBW 的 `appinfo.json` 声明
   `companionApp.android.apps = [{package: com.pebblemirror.companion}]` 后，
   官方应用为 watchapp 建立 PebbleKit2 会话。Android 端通过 Binder 协议
   （`UniversalRequestResponse` AIDL、Bundle 字典）发送；官方应用并发处理，
   手机端最多 3 帧在途，并按 8K inbox 做字节预算（见 §10）。
2. **Legacy PebbleKit 广播**：`com.getpebble.action.app.SEND` /
   `RECEIVE_ACK`，一条消息等一个 ACK；旧 PBW 或官方应用未识别 companionApp
   时自动使用。

两者发送的 AppMessage 内容完全相同，watchapp 不需要区分。

## 10. 彩色 tile 协议（协议 v5，仅 Shizuku 视频）

- 手表在启动时分配 200×228 `GBitmapFormat8Bit`；分配成功后 HELLO 的
  `KEY_FLAGS` bit2（`HELLO_FLAG_COLOR_4BIT`）置位。手机只在
  `PROTO_VERSION >= 5`、该能力位为真且画面来源是 Shizuku 视频时启用彩色。
- 手机 CONFIG 的 `KEY_FLAGS` bit1 = 彩色模式；bit0 仍是 mirroring。
- 彩色帧使用**全帧共用的 16 色调色板** + 每像素 4-bit 索引；调色板从 Pebble
  GColor8 的 64 色中按出现频率选出，只在关键帧时重选，delta 帧沿用同一调色板。
- 每块 `FRAME` 消息携带 `PALETTE`（16 字节 GColor8，`PALETTE[slot]` = GColor8）和
  `DATA`；`FRAME` flags：`FRAME_FINAL=1`、`FRAME_KEYFRAME=2`、`FRAME_DEFLATE=4`。
- 像素打包：一个 8×8 tile 的 64 个像素按行优先 `p = row*8 + col`；`p` 为偶数时
  索引在高 4 位，奇数时在低 4 位，共 32 字节。

### 10.1 两种 `DATA` 编码（v5）

**A. 单消息 raw deflate（`FRAME_DEFLATE` 置位）** —— 绝大多数 UI 帧：

1. 先把本帧所有记录拼成 raw 流：每条记录 `uint16 tileIndex (LE) + 32B pixels`
   （共 34 字节）；关键帧 725 条 = 24,650 字节。
2. 用 raw deflate（无 zlib 头）压缩。若压缩结果 ≤ 单消息预算
   `min(8000, maxInbox-320)`（8200 inbox → 7880 字节），发送**一条** `FRAME`：
   - `TILE_START=0`，`TILE_COUNT` = 本帧记录数，flags = `FINAL | KEYFRAME? | DEFLATE`。
3. 手表收到后用 tinflate 解压到 `s_raw_frame`（`725×34=24,650` 字节），校验长度
   与 `TILE_COUNT×34` 一致；到 `FINAL` 时一次性把全部记录 `apply_color_tile` 并
   `layer_mark_dirty`。失败/长度不符则 `REQUEST` 关键帧。
4. 典型大小：UI 关键帧 24.6KB → 4–7KB（1 条消息，原 v3 需 4 条）；滚动 delta
   13–19KB → 2–4KB（1 条消息）。

**B. RLE 分块回退（`FRAME_DEFLATE` 未置位）** —— 照片/全屏视频帧压缩后仍超单消息：

1. 每条记录编码为 `uint16 tileIndex (LE) + RLE(32B pixels)`；RLE 控制字节：
   - `0x80 | (n-1)`：重复下一个字节 `n` 次（1..128）；
   - `n-1`：原样拷贝后续 `n` 个字节（1..128）。
   32 字节最坏编码 33 字节（+3%），UI 纯色/文字 tile 通常只占 2–10 字节。
2. 按单消息预算顺序切块；每块 `TILE_START` = 本块首记录在帧内的序号，
   `TILE_COUNT` = 本块记录数；首块置 `FRAME_KEYFRAME`，末块置 `FRAME_FINAL`。
3. 手表顺序 RLE 解码每条记录，**先写入 `s_raw_frame` 的固定记录区**（按
   `start*34` 偏移），不立即改显示位图；到 `FINAL` 时校验后一次性应用全部记录并
   `layer_mark_dirty`。这样多块 RLE 帧对重绘是原子的，不会出现“新帧 + 旧帧残块”。
   首块丢失、块偏移不连续、记录截断、RLE 越界、关键帧未覆盖 725 tile 或 800ms
   帧停滞都会 `REQUEST` 关键帧；旧/重复/乱序块被丢弃或触发恢复。
4. 典型：照片/主屏关键帧 16–21KB → 约 3 条消息；比 v3 的 4 条略快。

### 10.2 调色板、抖动与关键帧

- 手机端映射时使用 8×8 Bayer 有序抖动，强度与调色板绑定：选调色板时统计“离
  调色板 ≥50 的像素占比”，≤20% 用轻偏移（±8/255），否则用强偏移（±24/255）。
  delta 帧沿用同一模式；调色板内的精确颜色不会因抖动改变。与 Floyd–Steinberg
  不同，抖动是确定性的，未变化 tile 字节一致，因此可继续用 delta 传输。
- 关键帧触发：
  - 强制：首次、`forceKeyframe`（开始/平移/切换取景/几何变化/手表 `REQUEST`）；
  - 自动：≥85% tile 变化**且**距上次关键帧 ≥600ms；否则走 delta 并沿用旧调色板。
    该限流避免全屏视频/转场逐帧重建调色板（v3 曾因此出现关键帧风暴）。
- 关键帧包含全部 725 tile，并重新选择调色板与抖动模式；新调色板对整帧一致生效。
- 手表帧状态机：
  - delta 帧只接受 `lastCompleted+1` 且当前没有未完成帧；乱序/空洞 delta 拒绝并
    `REQUEST` 关键帧；
  - 关键帧自包含（725 tile），可跨空洞接受；若在旧帧未完成时到达，旧帧被放弃；
  - 块偏移必须等于 `expectedStart`；关键帧结束时 `expectedStart` 必须为 725；
  - 每收到一块重置 800ms 停滞定时器；超时仍未 `FINAL` 则请求关键帧；
  - 只有通过校验的消息才更新 `s_color_palette`；
  - 显示位图只在 `FINAL` 被整体更新（deflate 与 RLE 共用 `s_raw_frame` 缓冲）。
- 手表按 `palette[index]` 展开成 GColor8，写入 8-bit display 位图；不需要 mask/
  staging；彩色帧先缓冲到 24,650B 的 `s_raw_frame`，`FINAL` 时一次性应用。

### 10.3 传输节奏

- 彩色帧在 PebbleKit2 上最多 3 帧在途，同时维护在途字节估算（`encodedFrameBytes`
  + 每条消息约 128B 字典/调色板开销）；预算为 `maxInbox - 500` 字节（8200 → 7700）。
- 关键帧要求当前 `sendsInFlight == 0` 才发送（大帧独占 inbox）；非关键帧只有在
  “无在途帧”或“在途估算 + 本帧估算 ≤ 预算”时发送。大帧因此自动降为 1 帧在途，
  小/中帧可 2–3 帧并发。
- 暂时发不出的帧只保留一个 pending；等待期间新采集帧只在 `latestPixels` 合并，
  **pending delta 不丢弃、不被替换**（避免编码器 diff 基前移而手表没收到该帧）。
  只有强制关键帧可以替换 pending：此时同步 `encoder.reset()`，新关键帧自包含，
  手表重置基帧。强制关键帧等待在途帧清空后单独发送。Legacy 广播仍严格串行。
- 旧 PBW（协议 v1/v2）不发送 bit2，手机自动使用 1-bit tile 格式；黑白协议不变。

### 设计来源

16 色 4-bit + 抖动 + 调色板量化 + deflate 压缩的思路参考了
[OW Camera Remote](https://github.com/jamsinclair/ow-camera-remote)（MIT）。
本项目把 4-bit 像素放进 8×8 delta tile，并用“单消息 deflate + RLE 回退”适配
镜像的 8K AppMessage inbox；`FrameEncoder`、`ColorTileRle`、协议与手表端解码为
独立实现，未复制 OW Camera Remote 的 Java/C 业务代码。手表端 deflate 解压使用
从该仓库 `lib/tinflate` 复制的 tinflate 库（zlib 风格许可，见
`THIRD_PARTY_NOTICES.md` 与 `watchapp/src/c/tinflate.*`）。
