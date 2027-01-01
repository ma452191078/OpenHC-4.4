# HiCar 媒体与导航信息获取实现说明

> 适用版本：OpenHC 0.1.0 起（对应代码已合入 `main`）。
> 实机验证环境：华为 Mate 80（`VYG-AL00`，系统 `OpenHarmony-7.0.0.130` / API 26 / 用户版本 7.1），HiCar 手机 App 版本 `15.2.0.255`，车型身份 `modelId="000480"`（`fullModel` / `RequestCaller` 为 `00048000`）。有线、无线投屏均适用（两者在 DMSDP 建立后共用同一套 `ReceiverSession` / `DmsdpSession` 逻辑）。

## 1. 核心结论与整体架构

在新版本鸿蒙手机上，**515（媒体元数据）和 517（导航元数据）不再通过 DMSDP 加密控制通道的 `$` 设备记录（`sendData(type=515/517)`）下发**，而是改走手机 `managementsdk` 内部的独立 TCP 通道 **`SocketDataChannel`**：

- **角色关系**：手机是 TCP **服务端**（动态监听一个端口），**车机是 TCP 客户端**（主动发起连接）。
- **端口发现**：手机通过 DMSDP 控制通道发送 `module=1, type=17`（硬件管理协议）的 JSON 报文 `{"cmdId":"5","port":<端口>}` 把端口通告给车机。
- **前提条件**：车机仍需在 DMSDP 加密会话建立后主动发送 **`type=514` 能力查询请求**；若手机弹出元数据隐私授权（融合桌面下以 `type=531` 弹窗元数据发给车机），车机必须回 `MessageDataResp`，否则手机侧分发器不会启动。
- **线上格式关键点**：`SocketDataChannel` 的 8 字节帧头（`type` 与 `len`）是**小端序（LE32）**，载荷用 **AES-128-GCM** 加密（密钥即 16 字节 DMSDP 会话密钥），**每条 515 / 517 都必须回确认包（ACK）**。

同时，OpenHC 保留了 DMSDP `$` 设备记录通道上的 515 / 517 处理分支，因此新旧手机实现均可兼容。

### 1.1 端到端时序

```
车机 (OpenHC)                                                     手机 (HiCar / managementsdk)
     |                                                                   |
     |  1. DMSDP 加密协商完成（SessionEvent.DeviceSessionReady）           |
     |--- type=514 (module=1) ------------------------------------------>|
     |    {"RequestAAData":7,"RequestCaller":"00048000",                 |
     |     "isRequestAllAudio":true}                                     |
     |    （0s / 2s / 5s 三次尝试，收到应答即停）                           |
     |                                                                   |
     |<-- type=514 (ResponseAAData: MEDIA/CALL/NAVIGATION) ---------------|
     |<-- (如有授权弹窗) type=531 MessageData ----------------------------|
     |--- type=531 MessageDataResp（按钮布尔位） ------------------------>|
     |                                                                   |
     |  2. 手机绑定本地 TCP 监听端口（如 39102 / 50844）                    |
     |<-- module=1, type=17: {"cmdId":"5","port":39102} -----------------|
     |                                                                   |
     |  3. 车机解析端口，作为 TCP 客户端主动连接 phoneHost:39102             |
     |========== TCP Connect (DmsdpChannel.METADATA) =====================>|
     |                                                                   |
     |<-- 加密帧 type=515 (MediaData 曲目信息 / ElapsedTime 每秒进度) ------|
     |--- 同一元数据 TCP 回 type=515 {"MediaDataResp":{"RespCode":100000}} >|
     |                                                                   |
     |<-- 加密帧 type=517 (navData 转向/距离/终点，状态变化时推送) ----------|
     |--- 同一元数据 TCP 回 type=517 {"NavigationDataResp":{"RespCode":100000}} |
```

## 2. dataType / 管理类型编号对照

业务元数据使用 `module=1`（`MODULE_MANAGEMENT`，官方 `CarAdapter.sendData(1, ...)` 一致）；`SocketDataChannel` 内部帧不依赖 module，分派只看帧头 `type`。

| type 值 | 名称 / 常量 | 方向 | 作用与说明 |
| --- | --- | --- | --- |
| `17` | `TYPE_MANAGEMENT`（DMSDP 管理记录） | 双向 | 在 `module=1` 上承载：`cmdId="5"` 通告元数据 TCP 端口；`cmdId="1"/"2"` 硬件摘要与网络信息查询；文件分享协议复用。 |
| `502` | `TYPE_AA_BRAND_ICON` | 手机→车机 | 手机要车机品牌图标，车机原样回 PNG 二进制。 |
| `503` | `navFocus` 焦点状态 | 双向 | **只是导航/媒体音频焦点状态（如 `HICAR` / `HICAR_STOP`），不是转向路线内容**，不要与 517 混淆。 |
| `514` | `TYPE_AA_METADATA_ABILITY` | 车机→手机请求 / 手机→车机应答 | 元数据能力查询与应答（`RequestAAData` / `ResponseAAData`）。 |
| `515` | `TYPE_AA_MEDIA_METADATA` | 手机→车机 | 媒体元数据：完整曲目 `MediaData` 或进度 `ElapsedTime`。车机须逐条回 `MediaDataResp`。 |
| `517` | `TYPE_AA_NAVIGATION_METADATA` | 手机→车机 | 导航元数据：`navData` 转向、道路、剩余距离、终点等。车机须逐条回 `NavigationDataResp`。 |
| `531` | `TYPE_AA_MESSAGE_METADATA` | 手机→车机 | 消息元数据（融合桌面下手机发来的隐私授权弹窗），车机回 `MessageDataResp`。 |

## 3. 第一步：请求元数据能力（514）

代码位置：
- 有线：`app/src/main/kotlin/io/github/gcbond/openhc/connection/ConnectionController.kt`
- 无线：`app/src/main/kotlin/io/github/gcbond/openhc/wireless/WirelessController.kt`

### 3.1 触发时机与报文

收到 `SessionEvent.DeviceSessionReady`（DMSDP 控制通道已完成加密协商）时调用 `requestHiCarMetadata(current)`：

- 发送函数：`session.sendDeviceData(module, 514, request)`，固定 `HICAR_METADATA_MODULES = longArrayOf(1L)`（`module=1`），走加密的 DMSDP 控制连接。
- 请求正文（UTF-8 JSON）：

```json
{"RequestAAData":7,"RequestCaller":"00048000","isRequestAllAudio":true}
```

参数含义：
- `RequestAAData = 7`：请求开启元数据类型组合（手机侧打印 `needMetaDataAbility : 7`，应答覆盖 `MEDIA`、`CALL`、`NAVIGATION`）。
- `RequestCaller`：8 位车型编号（`config.host.fullModel` / `current.identity.host.fullModel`），取自内置车型身份配置。
- `isRequestAllAudio = true`：请求播控中心全部音频源元数据（HarmonyOS 5.0+ 支持），避免只拿部分白名单 App 的数据。

### 3.2 重发策略

- `HICAR_METADATA_DELAYS_MS = longArrayOf(0L, 2_000L, 5_000L)`：触发后第 0 秒、第 2 秒、第 5 秒各发一次（共最多 3 轮）。
- 停止条件：收到 `SessionEvent.MetadataCapability`（即 514 应答）后 `current.metadataGranted = true`，后续延迟任务直接跳过；连接开始拆除（`tearingDown` / `finished`）或已不是当前 `Attempt` 时也不再发。
- 为什么重发：实测 DMSDP 刚切加密时第一发有时手机不响应，隔 2s / 5s 补发可稳定拿到应答。
- 日志：每次发送打印 `请求 HiCar 元数据能力（module=1 type=514，第 N 次），原文=...`。

### 3.3 514 应答处理

手机应答 JSON 形如：

```json
{"ResponseAAData":{"MEDIA":true,"CALL":true,"NAVIGATION":true}}
```

处理链路：
`DmsdpSession`（`record.type == 514`）→ `DmsdpEvent.MetadataCapability(module, data)` → `SessionEvent.MetadataCapability` → 控制器置 `metadataGranted = true` 并调用 `OpenHcApp.hicarMedia.onCapability(json)`。

`HiCarMediaWatcher.onCapability` 解析 `ResponseAAData` 中的 `MEDIA` / `CALL` / `NAVIGATION` 布尔值，以 tag `OpenHC-HiCarMedia` 输出 `HiCar 元数据能力：媒体=true，通话=true，导航=true，原文=...`。

## 4. 配套处理：531 授权弹窗与 type=17 管理消息

### 4.1 消息元数据 531（`HiCarMetadataPrompt`）

融合桌面模式下，手机不弹系统权限框，而是把需要车机显示的授权弹窗通过 `type=531` 发过来（`{"MessageData":{...}}`）。**车机如果不回包，手机会一直阻塞等待用户授权结果，后续媒体/导航分发不会启动**（手机侧表现为弹窗超时或授权未通过）。

- 解析类：`app/src/main/kotlin/io/github/gcbond/openhc/hicar/HiCarMessageCodec.kt`（`HiCarMessageData`）
  - 读取字段：`Id`、`Type`、`Title`、`MainText`、`SubText` 以及 `Button1` / `Button2` / `Button3`（按钮文本 `BtnText`、样式 `BtnType == "emphasize"`）。
- 交互类：`app/src/main/kotlin/io/github/gcbond/openhc/hicar/HiCarMetadataPrompt.kt`（注册为 `Application.ActivityLifecycleCallbacks`）
  - App 界面在前台：弹出原生 `AlertDialog` 展示按钮，点击哪个按钮就回哪个；用户点右上角叉号/返回取消时优先回 `Button2`（取消），没有则回默认按钮。
  - 界面不在前台或弹窗异常：不空等，直接按默认确认按钮（优先 `emphasize` 按钮）自动回包并记日志。
- 回包正文（`type=531`、原 `module` 经 DMSDP 控制连接发回）：

```json
{"MessageDataResp":{"RespCode":100000,"Id":<Id>,"Type":<Type>,"Button1":true,"Button2":false,"Button3":false}}
```

### 4.2 管理消息 `module=1, type=17` 的分派顺序

代码位置：`DmsdpSession.kt` 中 `record.module == MODULE_MANAGEMENT && record.type == TYPE_MANAGEMENT` 分支，严格按以下优先级处理：

1. **元数据端口通告（`cmdId="5"`）**：先由 `MetadataSocketChannel.parsePort(record.data)` 尝试解析；成功则走 `onMetadataPortAnnounced(port)`，不再进入文件分享分支。
2. **文件分享模式**：若配置了 `DmsdpConfig.fileShare`（默认 `null`，未开启），交给 `IncomingFileTransfer.onManagement`。
3. **默认硬件/网络查询（`cmdId="1"/"2"`）**：交给 `HardwareManagementReply`（`HardwareManagementReply.kt`）：
   - `cmdId="1"`（含 1 字节 ASCII `'1'` 即 `0x31` 或 `0x01`）回一次 `{"cmdId":"1","version":"3.0","hash":"<SHA-256 大写 hex>"}`。
   - `cmdId="2"`（含 `0x32`/`0x02`）回一次 `{"cmdId":"2","version":"4.0","info":{"carIp":...,"phoneIp":...}}`。
   - 每个会话对同一命令只回一次（手机常把 1 字节和 JSON 两种格式各发一遍）；已识别但已回过的重复报文静默忽略，不再刷 `UnhandledDeviceData`。
   - 这样既不应开启文件接收能力，又能避免手机因收不到 type=17 应答而高频重试刷屏。

## 5. 独立元数据通道 `SocketDataChannel`（515/517 主传输通道）

核心代码：
- 帧编解码与端口解析：`core/dmsdp/src/main/kotlin/io/github/gcbond/openhc/core/dmsdp/MetadataSocketChannel.kt`
- 状态机、重试与分派：`core/dmsdp/src/main/kotlin/io/github/gcbond/openhc/core/dmsdp/DmsdpSession.kt`
- TCP socket 创建与字节 I/O 挂接：`core/session/src/main/kotlin/io/github/gcbond/openhc/core/session/ReceiverSession.kt`（通道枚举 `SessionChannel.METADATA` ↔ `DmsdpChannel.METADATA`）

### 5.1 端口通告解析

`MetadataSocketChannel.parsePort(text: ByteArray)` 规则：
- 去掉首尾空白与控制字符（含尾部 `\u0000`）后按 JSON 解析，非法 JSON 返回 `null`。
- `cmdId` 字段（`JsonPrimitive.content`）必须等于 `"5"`。
- 端口号兼容两种位置：顶层 `port` 字段，或嵌套在 `info` 对象里的 `port`；兼容字符串 `"39102"` 或数字 `39102`。
- 端口必须为 `1..65535` 的整数，否则视为非端口通告返回 `null`。

### 5.2 TCP 建连目标 IP 与端口

在 `ReceiverSession` 收到 `DmsdpAction.Connect(DmsdpChannel.METADATA, port)` 时：
- **目标 IP（`phoneHost`）**：优先取 DMSDP 控制连接的对端地址 `dmsdpControl?.remoteHost ?: dmsdpConn?.remoteHost`（即当前手机在 HiCar 网络上的实际 IP，例如无线热点下 `192.168.43.2`），**不是**写死 `config.phoneIp`，因此有线和无线都能正确指向手机。
- **目标端口**：`cmdId=5` 通告的 `port`。
- 若当前还没有手机对端地址，打印诊断 `还没有手机对端地址，忽略元数据通道连接请求` 并忽略本次连接。

### 5.3 状态机与自动重连

`DmsdpSession` 内维护 `MetadataState { IDLE, CONNECTING, OPEN }`、`metadataPort` 与 `metadataRetryAt`：

| 场景 | 行为 |
| --- | --- |
| 收到端口通告，当前为 `IDLE` | 记录 `metadataPort`，进入 `CONNECTING`，清空半包缓存，输出 `DmsdpAction.Connect(METADATA, port)`。 |
| 收到相同端口的重复通告（`metadataState != IDLE`） | **直接忽略**，不重复建连（避免手机端出现多条并发连入导致旧连接被顶掉）。 |
| 收到不同端口的新通告（手机重建了监听） | 先关闭旧的 `METADATA` socket、回 `IDLE` 并清缓存，再连新端口。 |
| TCP 连接成功（`onConnected(METADATA)`） | 置为 `OPEN`，清 `metadataRetryAt` 与半包缓存。 |
| 连接失败、`onClosed(METADATA)`、IO 异常或帧解码异常 | 关闭 `METADATA` socket，状态回 `IDLE` 并重置缓存，设置 `metadataRetryAt = nowMillis + METADATA_RETRY_DELAY_MS`（**3000 ms**）。在 `onTick(nowMillis)` 到点后自动重新发起 TCP 连接（原端口仍有效，无需手机重新通告）。 |
| HiCar 会话结束/拆除 | `ReceiverSession.closeMetadata(out)` 一并关闭元数据连接，不再重试。 |

**故障隔离原则**：元数据 socket 的连接异常、断开或帧解密/长度异常**只关闭并重连这一条 `METADATA` socket**，通过 `DmsdpEvent.MetadataSocketNote`（映射到 session `Diagnostic` 诊断日志）记录，绝不会触发 `finish(EndReason...)` 把 DMSDP 控制连接和投屏视频一起断掉。

### 5.4 线上帧格式（实测确认）

> **重要坑点（小端序 vs 大端序）**：参考旧 Java SDK `HardwareManagerImpl` / `CommonUtils` 时，`intToFourByte` 是大端（BE32）；但在鸿蒙新版本手机 HiCar App（ArkTS 实现 `com.huawei.hmos.hicar`）中，`SocketDataChannel` **线上实际是小端序（LE32）**。
> 实测真机首帧头 8 字节：`03 02 00 00 B2 32 04 00 2A AD A5 EB ...`：
> - `03 02 00 00` → LE32 = `0x00000203` = **515**（若误按 BE32 会读成 `50462720`）。
> - `B2 32 04 00` → LE32 = `0x000432B2` = **274,098**（加密载荷长度，含专辑封面的大 JSON）。
> - 第 8 字节起 `2A AD A5 ...` 为 12 字节随机 IV。

一帧字节布局如下：

```
 偏移 0..3    偏移 4..7      偏移 8..19           偏移 20 .. 末尾
+-----------+--------------+---------------------+----------------------------------+
| type(LE32)|  len (LE32)  | IV（12 字节随机数） | AES-128-GCM 密文 + 16 字节认证标签 |
+-----------+--------------+---------------------+----------------------------------+
                 |  len = 12 + 密文长度 + 16  =  IV + 密文 + tag 的总字节数（不含 8 字节帧头）
```

参数细节：
- 加密算法：`AES/GCM/NoPadding`，密钥为 **16 字节 DMSDP 会话密钥**（`DmsdpSession` 的 `sessionKey`），密钥算法 `AES`。
- GCM 参数：`GCMParameterSpec(128, iv)`，认证标签 `128 bit`（16 字节），IV 固定 `12` 字节。
- 加密时（车机回 ACK 给手机）：`cipher.init(Cipher.ENCRYPT_MODE, key)` 由系统自动生成 12 字节随机 IV，取 `iv + cipher.doFinal(plain)` 拼成载荷。
- 单帧合法长度：
  - `type > 0`
  - `bodyLen` 最小为 `MIN_BODY_BYTES = 12 + 16 = 28`（至少装得下 IV 和 tag）
  - `bodyLen` 最大为 `MAX_BODY_BYTES = 10 * 1024 * 1024`（与官方 `SocketDataChannel.ILLEGAL_LENGTH = 10MB` 一致——带封面大图/高清专辑封面的曲目 JSON 单帧可达约 270 KB 以上，上限必须放大到 MB 级）
- 接收缓冲上限：`MAX_BUFFER_BYTES = 10MB + 64KB`，超限抛 `DecodeException`。
- **半包与粘包处理**：`MetadataSocketChannel.feed(data, offset, length)` 将新字节追加到内部 `pending` 缓存尾部；循环检查是否凑齐 `8 + bodyLen` 字节，未凑齐则保留在 `pending` 里等下一次 TCP 回调（半包不丢数据），凑齐则就地解密出 `Decoded(type, plain)` 并前移游标，最后把剩余尾部复制回 `pending`。

### 5.5 逐条确认（ACK）——必须实现

在 `DmsdpSession.feedMetadata` 中，每解密出一条 515 或 517 帧，**立即通过同一条元数据 TCP socket（`DmsdpChannel.METADATA`）回一条加密确认帧**：

- 515 确认正文（UTF-8）：

```json
{"MediaDataResp":{"RespCode":100000}}
```

- 517 确认正文（UTF-8）：

```json
{"NavigationDataResp":{"RespCode":100000}}
```

- 封装方式：与手机发来的帧完全一致（`MetadataSocketChannel.encode(type, plain)`，即 LE32 的 `type=515/517` + LE32 的 `len` + 12 字节新随机 IV + AES-128-GCM 密文/tag）。
- 若车机不回 ACK，华为协议实现会判定车机未消费，后续推送会被限流或停止。

### 5.6 帧分派（`feedMetadata`）

解密后按帧头 `type` 分派（都向上抛出 `module` 记为 `MODULE_MANAGEMENT` 即 `1L` 的事件）：

| `type` | 处理动作 | 输出到上层的事件 |
| --- | --- | --- |
| `515` | 同一 `METADATA` socket 回加密 `MediaDataResp` | `DmsdpEvent.MediaMetadata(1L, body)` → `SessionEvent.MediaMetadata(1L, json)` |
| `517` | 同一 `METADATA` socket 回加密 `NavigationDataResp` | `DmsdpEvent.NavigationMetadata(1L, body)` → `SessionEvent.NavigationMetadata(1L, json)` |
| `514` | 不额外回 ACK | `DmsdpEvent.MetadataCapability(1L, body)` → `SessionEvent.MetadataCapability` |
| `531` | 不自动回包（交 UI 层） | `DmsdpEvent.MessageMetadata(1L, body)` → `SessionEvent.MessageMetadata` |
| 其它 | 不丢包，透传记录 | `DmsdpEvent.UnhandledDeviceData(1L, type, body)` |

同时保留 DMSDP `$` 设备记录通道的兼容处理：若手机走旧路径在加密控制连接上发 `record.type == 515/517`，同样立即按原 `record.module` 在控制通道回 `MEDIA_METADATA_ACK` / `NAVIGATION_METADATA_ACK` 并抛出同名 `MediaMetadata` / `NavigationMetadata` 事件。

## 6. 媒体信息（515）解析与数据流向

### 6.1 上层事件链

```
MetadataSocketChannel 解密出明文 JSON
  → DmsdpEvent.MediaMetadata(module, ByteArray)
  → ReceiverSession 映射为 SessionEvent.MediaMetadata(module, String)
  → ConnectionController / WirelessController 的 when 分支
  → OpenHcApp.hicarMedia.onMetadata(event.json)   （HiCarMediaWatcher）
```

`HiCarMediaWatcher` 位置：`app/src/main/kotlin/io/github/gcbond/openhc/dim/HiCarMediaWatcher.kt`。解析前统一 `json.trimEnd('\u0000')` 去掉可能的尾部 NUL 填充。

### 6.2 两类 515 报文格式

**（A）完整曲目信息 `MediaData`**（切歌、播放/暂停等状态变化时手机推送）：

```json
{
  "MediaData": {
    "Name": "如果这就是爱情",
    "Artist": "张靓颖",
    "AlbumName": "我相信",
    "TotalTime": 283,
    "ElapsedTime": 27,
    "Status": 3
  }
}
```

代码实际读取的字段（`HiCarMediaWatcher.onMetadata`）：

| JSON 字段 | 类型 | 车机解析规则 | 内部存储字段 |
| --- | --- | --- | --- |
| `Name` | string | 去首尾空格，非空才更新歌名 | `title: String` |
| `Artist` | string | 歌手名（可为空字符串） | `artist: String` |
| `AlbumName` | string | 专辑名（可为空字符串） | `album: String` |
| `TotalTime` | int | **单位：秒**，`coerceAtLeast(0) * 1000L` 转成毫秒 | `durationMs: Long` |
| `ElapsedTime` | int | **单位：秒**，`coerceAtLeast(0) * 1000L` 转成毫秒 | `positionMs: Long` |
| `Status` | int | `Status in 3..5`（3 播放 / 4 快进 / 5 快退）或 `Status == 6`（缓冲）视为 `playing = true`；其余视为暂停/停止 | `playing: Boolean` |

`MediaData` 处理后会打一行日志（tag `OpenHC-HiCarMedia`）：

```
HiCar 曲目：<title> - <artist>（<album>），时长 <durationMs>ms，播放=<playing>
```

**（B）每秒播放进度 `ElapsedTime`**（播放中手机约每 1 秒推送一次）：

```json
{"ElapsedTime":28}
```

- 只更新 `positionMs = elapsed * 1000L`，不重复刷新歌手/专辑。
- 若当前已有非空歌名（`title.isNotBlank()`），调用 `dim.updateProgress(positionMs)` 轻量更新进度条。

### 6.3 媒体数据最终去向

`HiCarMediaWatcher.push()` 把数据组装成 `DimMediaInfo` 交给 `OpenHcApp.dimMedia`（`DimMediaClient`）：

- `title` / `artist` / `album` / `durationMs` / `positionMs` / `playing`
- `mediaType = DimMediaInfo.MEDIA_TYPE_ONLINE`（值 `6`，仪表上显示「在线」，因为 HiCar 音源来自手机在线音乐）
- `coverPath = null`（当前曲目解析未把专辑封面落盘，封面字段存在 `MediaData` 内但本类未提取）

## 7. 导航信息（517）解析与数据流向

### 7.1 手机侧推送条件

- 手机上必须**真正开始路线导航**（花瓣地图、高德地图、百度地图实测在真实路线导航时都会推）。只打开地图浏览界面而未开始导航时，不会有 517 转向数据。
- 手机 App 在路线规划页/导航中首次生成数据时发 `type = "create"`，路线/剩余距离变化时持续发 `update`（实测约每秒一次），退出导航或结束路线时发 `type = "remove"`。
- 不同地图厂商的 `NaviTurnMode` 编码风格和图标格式存在差异（如高德与百度的字段编码不同），解析时按字符串/原值处理，不要假设所有厂商枚举完全一致。

### 7.2 517 JSON 格式与字段解析

外层结构：

```json
{
  "type": "update",
  "navData": {
    "CurrentRoadName": "无名道路",
    "RoadName": "进入无名道路",
    "Distance": 625,
    "NaviTurnMode": "03E7",
    "ToDistance": 83800,
    "RemainingTime": 67,
    "DestLocation": "中国兰陵压油沟风景区"
  }
}
```

代码解析位置：`HiCarMediaWatcher.onNavigation(json)`：

| JSON 字段 | 位置 | 含义 | 代码读取方式 |
| --- | --- | --- | --- |
| `type` | 外层 | 状态类型：`create`（创建）/ `update`（更新）/ `remove`（移除） | `obj.optString("type")` |
| `navData` | 外层 | 导航详情对象；为 `null`（如部分 `remove` 报文）时只打印 `HiCar 导航状态：<type>` | `obj.optJSONObject("navData")` |
| `CurrentRoadName` | `navData` | 当前所在道路名称 | `nav.optString("CurrentRoadName")` |
| `RoadName` | `navData` | 下一步提示/下一条道路描述（如 `进入无名道路`、`请行驶到地下停车场出口`） | `nav.optString("RoadName")` |
| `Distance` | `navData` | 距下一步转向点的距离（**米**），缺省打印 `-1` | `nav.optInt("Distance", -1)` |
| `NaviTurnMode` | `navData` | 转向模式编码（字符串或数字原值，如 `03E7` / `1`） | `nav.optString("NaviTurnMode")` |
| `ToDistance` | `navData` | 到终点剩余距离（**米**） | `nav.optInt("ToDistance", -1)` |
| `RemainingTime` | `navData` | 剩余时间（代码日志按**分钟**展示，如 `67分`） | `nav.optInt("RemainingTime", -1)` |
| `DestLocation` | `navData` | 目的地名称 | `nav.optString("DestLocation")` |

当前数据流向：
`SessionEvent.NavigationMetadata` → `ConnectionController` / `WirelessController` → `HiCarMediaWatcher.onNavigation`，输出格式化日志（tag `OpenHC-HiCarMedia`）：

```
HiCar 导航：update｜当前道路=无名道路｜下一步=进入无名道路 625m｜转向=03E7｜剩余=83800m/67分｜终点=中国兰陵压油沟风景区
```

同时 `SessionEvent.NavigationMetadata` 已作为独立会话事件暴露在所有会话监听方可用；如需把导航投到仪表卡片，只需在对应消费者里订阅该事件并读取 `navData` 字段即可（协议接收、ACK 与 JSON 传递已打通）。

## 8. 代码文件索引

| 模块 | 文件 | 职责 |
| --- | --- | --- |
| DMSDP | `core/dmsdp/.../MetadataSocketChannel.kt` | `cmdId="5"` 端口解析、`SocketDataChannel` 小端帧头拼装/解析、半包缓存、AES-128-GCM 加解密 |
| DMSDP | `core/dmsdp/.../DmsdpSession.kt` | 514/515/517/531/17 分派、`metadata` 状态机与 3s 重连、515/517 自动 ACK |
| DMSDP | `core/dmsdp/.../HardwareManagementReply.kt` | 未开文件分享时 `type=17` 的 `cmdId=1/2` 标准应答（每会话一次） |
| DMSDP | `core/dmsdp/.../DmsdpOutput.kt` | `DmsdpChannel.METADATA`、`DmsdpEvent.MetadataSocketNote`、`MediaMetadata`、`NavigationMetadata` 等定义 |
| Session | `core/session/.../ReceiverSession.kt` | 元数据 TCP socket 创建（对端取 `dmsdpControl/dmsdpConn.remoteHost`）、I/O 读写转发、错误隔离（不结束投屏） |
| Session | `core/session/.../SessionOutput.kt` | `SessionChannel.METADATA`、`SessionEvent.MediaMetadata` / `NavigationMetadata` / `MessageMetadata` / `MetadataCapability` 定义 |
| App 有线/无线 | `ConnectionController.kt` / `WirelessController.kt` | `DeviceSessionReady` 触发 514（0/2/5s 三次）、514/515/517 事件转交 `hicarMedia`、531 弹窗回包接线 |
| App 业务 | `dim/HiCarMediaWatcher.kt` | 514 能力、515 曲目与进度、517 导航 JSON 解析，媒体信息推给仪表盘 `DimMediaClient` |
| App 弹窗 | `hicar/HiCarMessageCodec.kt`、`hicar/HiCarMetadataPrompt.kt` | 531 弹窗解析、`MessageDataResp` 生成、前台原生弹窗与后台默认确认 |

## 9. 诊断与排错指南

### 9.1 车机诊断日志关键词

- `请求 HiCar 元数据能力（module=1 type=514...），原文=...`：确认车机已发出 514 及实际正文。
- `HiCar 元数据能力：媒体=true...`（tag `OpenHC-HiCarMedia`）：手机已回 514 权限。
- `元数据通道：手机通告元数据端口 <port>，车机发起 TCP 连接`：收到 `cmdId=5` 并开始连接。
- `元数据通道：已连上手机元数据服务端口（<port>），等待 515/517 推送`：TCP 握手成功。
- `元数据 socket 读到 <N> 字节（第 X 次）：<hex>`：原始字节观察（当前前 10 次读取必打，之后每 5 秒一条，首 16 字节 hex，用于直接核对帧头字节序与长度）。
- `元数据通道：解析本次 ... 得 N 帧，剩余缓存 ... 字节`：帧组装/解密计数（N 帧、剩余缓存 0 为正常）。
- `元数据帧解析失败（...），关闭并在 3 秒后重连`：帧头长度非法或 GCM tag 认证失败（优先怀疑字节序或会话密钥不匹配）。
- `HiCar 曲目：...` / `HiCar 导航：...`（tag `OpenHC-HiCarMedia`）：业务 JSON 已成功解密并解析。

### 9.2 手机 hilog 对照关键词（用 `hdc shell hilog` 抓取）

`hdc.exe` 位置（Windows 开发机）：`D:\huaweisdk\command-line-tools\sdk\default\openharmony\toolchains\hdc.exe`（不在 PATH 中）。
可直接按表达式过滤避免全量日志刷屏：
`hdc shell hilog -e SocketDataChannel` 或结合 `Metadata_` 查看。

关键日志与含义：
- `Metadata_MetaDataAbilityImpl: car request metadata 514 : ...` → `needMetaDataAbility : 7`：手机收到并解析了车机 514 请求。
- `no need to show metadata auth dialog`：无需弹授权框（权限已允许）。
- `Metadata_MediaMetaDataClient: updateMediaData bundleName: ..., name: <歌名>`：手机读取到了音乐曲目；`init mediaMetaDataShareOper success`：媒体分发初始化成功。
- `Metadata_NavigationMetaDataClient: send navi data to car create/update ...`：手机生成了导航数据（注意：退出导航的 `remove` 只代表状态同步，不能当成有路线导航）。
- `SocketDataChannel: sendData type : 515` / `type : 517`：手机尝试发送帧。
  - 若紧跟 `W SocketDataChannel: socket not connected, add message to queue`：车机还没连上手机通告的元数据端口（检查车机是否处理 `cmdId=5` 并主动 TCP 连接）。
  - 若出现 `send data error. Code is 2303207, message is Socket not connected`（伴随 netstack `errno:107`）且重复刷同一 socket fd：手机 ArkTS 层仍握着一条**已被对端断开但手机尚未释放句柄**的旧 TCP socket（常伴随 `server already connected`——第二条新连接被手机拒绝）。此时**最干净的恢复方式**是先完全断开 HiCar 再重连（让手机释放旧 socket 后重建监听），并确保车机端使用**小端 LE32 帧头**不要因误读帧头主动断开重连。
- `SocketDataChannel release`：手机正常关闭元数据服务（如用户主动断开 HiCar），车机日志此时出现「元数据 Socket 未连上或已断开」属于正常收尾。

## 10. 单元测试覆盖

- `core/dmsdp/src/test/kotlin/io/github/gcbond/openhc/core/dmsdp/MetadataSocketChannelTest.kt`：
  - LE32 帧头编解码对称性与真实首帧头字节核对、跨 feed 半包与粘包拼装、坏帧（长度越界/负长度）拒绝；
  - `cmdId="5"` 端口解析（字符串/数字端口、非 5 的 cmdId、非法端口忽略）、同一端口重复通告忽略、515/517 自动 ACK 走 `METADATA` socket、3 秒定时重连触发。
- `core/dmsdp/src/test/kotlin/io/github/gcbond/openhc/core/dmsdp/ControlSessionTest.kt`：
  - 531 原样抛出事件且不自动回包；未开文件分享时 `type=17` 的 `cmdId=1/2` 回包与未识别命令交给 `UnhandledDeviceData`。
- `app/src/test/kotlin/io/github/gcbond/openhc/hicar/HiCarMessageCodecTest.kt`：
  - 531 `MessageData` 按钮解析、`MessageDataResp` 各按钮布尔位与 `Id/Type` 回显、取消/默认按钮选择规则。
