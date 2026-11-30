# 规格：按 HiCar 版本选择音频传输（UDP 通路）+ CLOSE 处理

## 背景与问题

用户手机 HiCar `14.2.0.400`（主版本 14）在 0.0.6 上：能连上、投屏正常，但**没有声音**，点播放/导航几秒后断连，自动重连连不上，只能扫码；语音控制无通路。

已从日志证实根因：

1. 0.0.6 无论手机版本，音频 SETUP 恒用 TCP（`Fillp: 0` + `TCP: 1`）。这台手机**从不回应 SETUP**，1~3 秒后发 `SETUP ... TEARDOWN`，还发 `CLOSE`；我们不处理 `CLOSE`，只回 `TEARDOWN` 的 200。
2. 连续 5 次「SETUP 无应答」触发 0.0.4 加的自动重连，把本来正常的投屏也断掉。
3. 该手机的车机主动回连必然失败（蓝牙 socket 连上但手机不发起握手），只能回二维码。
4. 全程没有麦克风数据会话，语音控制没有音频通路。

参考库（鸿蒙 4.2 实测）的规则：**HiCar 主版本 < 15 直接用 UDP**；TCP 无应答或「应答了却不连数据端口」时，同一次连接内自动转 UDP。

## 目标

- 认证阶段拿到手机 HiCar 版本，逐层传到音频层，**按主版本分流**：`< 15` 直接 UDP，`>= 15` 仍先 TCP。
- 保留 TCP 失败后的兜底：无应答（`TEARDOWN`/`CLOSE` 时）或「应答后 5 秒不连数据端口」累计 2 次 → 同一次连接改用 UDP。
- 车机侧真正支持 UDP 音频：在数据端口 `P` 上绑 UDP 收数据报，`SETUP` 里 `client_port=P--1`，不 `connect`（手机来源端口未知）。
- `CLOSE` 与 `TEARDOWN` 同样处理：回 200，必要时结束对应数据会话。
- 不再让 UDP 数据会话的「无应答」触发整条连接重连（只对 TCP 询问计数）。

## 非目标

- 不移植 `ControlChannelAudio`（声音塞进控制连接的老手机路径）。本机目标手机 `< 15` 已直接走 UDP，不会落到该路径；保留现状：控制连接上的非文本载荷仍按 `UnrecognizedControlPayload` 跳过。
- 不做 UDP 名单的持久化 / 设置页（`udpPhones` 默认空集，预留配置位）。
- 不改编码选择、多声道分流、PCM 判定。

## 版本传递链（精确改动）

```
HiCarAuthSession.onHandshake: root.exactString("version") → PhoneHandshake.version
  → HiCarAuthAction.Succeeded(..., phoneVersion)
  → ReceiverSession.phoneVersion / WirelessReceiverSession.phoneVersion
  → (无线) ControlLink.wifi(..., phoneVersion) → ReceiverSession.phoneVersion
  → Layers.dmsdp(sessionKey, phoneIp, phoneVersion)
  → ReceiverConfig.dmsdpConfig(phoneIp, phoneVersion)
  → DmsdpConfig(phoneVersion = ...)
  → DmsdpSession: speaker.onPeerDevice(deviceId, name, config.phoneVersion)
  → SpeakerSession.peer = PhoneRef(key, name, version)
```

## 行为规格

### 1. 传输方式选择（`SpeakerSession.transport()`）

按顺序：

1. `speaker.transport != AudioTransport.TCP`（调试强制）→ 用配置值。
2. `udpFallback == true` → `UDP`。
3. `peer != null && peer.listedIn(speaker.udpPhones)` → `udpFallback = true`，`UDP`，出 `Note`（带版本）。
4. `peer.version.substringBefore('.').toIntOrNull()` 非空且 `< 15` → `udpFallback = true`，`UDP`，出 `Note`（带版本）。
5. 其余 → `TCP`。

`onOptions` 新建 `Stream` 时用 `transport()`，并输出 `DmsdpAction.OpenAudioListeners(stream.info.transport)`。

### 2. 同一次连接内的兜底（`SpeakerSession.end(stream, reason, nowMillis)`）

- `tcpAsked = stream.info.transport == TCP && !udpFallback && speaker.transport == TCP && stream.port != 0 && stream.data == null`
- 若 `tcpAsked && reason == PEER_TEARDOWN && stream.answer == null`：`udpFallback = true`，出 `AudioEvent.TransportFallback(peer, NO_ANSWER)`。
- 否则若 `tcpAsked && nowMillis != null && stream.acceptedAtMillis >= 0 && nowMillis - acceptedAtMillis >= 5000`：`answeredNoConnect++`，写 `Note`；累计 `>= 2` 时 `udpFallback = true`，出 `TransportFallback(peer, ACCEPTED_NO_CONNECT)`。
- `answeredNoConnect` 只在一次 Dmsdp 连接内有效。

`onSetupAnswer` 收到 200 时记 `stream.acceptedAtMillis = nowMillis`。

### 3. CLOSE

`trigger` 为 `CLOSE` 与 `TEARDOWN` 同样进入 `onTeardown(message, nowMillis)`：校验 CSeq/DataSessionId、回 200、会话号匹配则 `end(..., PEER_TEARDOWN, nowMillis)`。

### 4. UDP 数据端口（session 层）

- 新增 `SessionAction.BindUdp(id, channel, localHost, localPort)`：绑本机地址和端口，不 connect，收任意来源数据报；绑好后 `onListening`，收包 `onDatagram`，失败 `onIoError`。
- `SocketRunner` 实现 `bindUdp`：`DatagramSocket(InetSocketAddress(host, port))`，复用现有 `UdpResource` + `udpLoop` + 线程注册/关闭。
- `ReceiverSession`：
  - 音频端口按 `OpenAudioListeners.transport` 选 `bindUdp(SessionChannel.AUDIO, localIp, P)` 或 `listen(...)`；端口仍取 `20000..59998` 的偶数 `P`。
  - 新增 `audioUdp`、`audioUdpHeard`；`onListening` 对 UDP 音频端点同样交回端口（`audioListenersReady(P)`）。
  - `onDatagram`：保活端点照旧；UDP 音频端点第一个数据报先 `onConnected(DmsdpChannel.AUDIO)`，之后每报 `feed(..., DmsdpChannel.AUDIO, ...)`。
  - `onIoError`：UDP 音频端点收到过数据报后按「数据连接断开」处理；监听阶段失败仍按原有重试/失败逻辑。
  - `closeAudio` 同时关闭 UDP 音频端点。

### 5. 避免 UDP 误触发重连

`SpeakerSession.end` 的 `SetupUnanswered` 计数**仅在 `stream.info.transport == TCP`** 时累加；UDP 无应答不清零、不发事件。其余情形维持 0.0.6 行为。

## 涉及文件

| 文件 | 改动 |
|---|---|
| `core/auth/.../HiCarAuthSession.kt` | `Succeeded` 增加 `phoneVersion: String? = null`；构造时传 `handshake!!.version` |
| `core/dmsdp/.../audio/SpeakerPlan.kt` | `PhoneRef` 增加 `version`、`listEntry`、`listedIn`、`entryOf`、`VERSION_SEPARATOR` |
| `core/dmsdp/.../audio/AudioStream.kt` | 新增 `AudioEvent.TransportFallback(phone, reason)` 与三个原因常量 |
| `core/dmsdp/.../DmsdpConfig.kt` | 新增构造参数 `phoneVersion: String? = null`；`Speaker` 增加 `udpPhones: Set<String>` |
| `core/dmsdp/.../DmsdpOutput.kt` | `OpenAudioListeners` 改为 `class OpenAudioListeners(val transport: AudioTransport)` |
| `core/dmsdp/.../SpeakerSession.kt` | 版本记录、`transport()`、`udpFallback`、`acceptedAtMillis`、`answeredNoConnect`、`end(..., nowMillis)`、`CLOSE`、UDP 下不计数 |
| `core/dmsdp/.../DmsdpSession.kt` | 设备信息事件里把 `config.phoneVersion` 交给 `onPeerDevice` |
| `core/session/.../SessionOutput.kt` | 新增 `SessionAction.BindUdp` |
| `core/session/.../SocketRunner.kt` | 实现 `bindUdp` 分支 |
| `core/session/.../Layers.kt` | `Layers.dmsdp` / `ProductionLayers.dmsdp` 增加 `phoneVersion` 参数并传给 `dmsdpConfig` |
| `core/session/.../ReceiverConfig.kt` | `dmsdpConfig(phoneIp, phoneVersion)`；`Speaker` 构造补 `udpPhones`（默认空） |
| `core/session/.../ControlLink.kt` | 增加 `phoneVersion` 字段；`wifi(...)` 增加可选参数 |
| `core/session/.../ReceiverSession.kt` | 版本字段、UDP 音频端点、`onDatagram`/`onIoError`/`onListening`/`closeAudio`、`layers.dmsdp` 传版本 |
| `core/session/.../WirelessReceiverSession.kt` | 认证成功记 `phoneVersion`；`ControlLink.wifi(..., phoneVersion)` |
| 测试 | `FakeLayers`、`RealLayersFlowTest`、`MicSessionWiringTest`、`AudioSessionTest` 适配签名/构造；新增版本分流、CLOSE、UDP 端点用例 |

## 验证

1. `gradlew :core:dmsdp:test`：现有用例全过；新增：
   - HiCar 14.2.0.400 → SETUP 无 `TCP: 1`（UDP）且 `OpenAudioListeners.transport == UDP`；
   - HiCar 15.x → 仍 TCP；
   - `CLOSE` 回 200 且结束对应会话；
   - TCP 无应答 `TEARDOWN` 后下一次触发用 UDP；
   - UDP 无应答不发 `SetupUnanswered`。
2. `gradlew :core:session:test`：UDP 音频端点用例（`BindUdp`、首报 `onConnected`、后续 feed、错误处理）。
3. `gradlew :app:compileDebugKotlin`（或 `assembleDebug`）通过。
4. 真机（用户 HiCar 14.2）：连接后应看到「HiCar 14.2.0.400 早于 15，数据会话直接用 UDP」，手机连数据端口并出声；播放/导航不再断连。

## 需要确认

- 是否同意按上述范围实施（不含 `ControlChannelAudio` 与 UDP 名单持久化）？
