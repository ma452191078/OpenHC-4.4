# 任务：按 HiCar 版本选择音频传输（UDP 通路）+ CLOSE 处理

依赖顺序执行；每步完成后编译对应模块，最后统一跑测试。

## T1 dmsdp 音频模型

- [x] `SpeakerPlan.kt`：`PhoneRef` 增加 `val version: String? = null`、`listEntry`（`key@version`，版本空则仅 key）、`listedIn(entries)`（`listEntry` 或 `key` 命中）、`entryOf(entry, key)`、`VERSION_SEPARATOR = "@"`。
- [x] `AudioStream.kt`：在 `AudioEvent` 增加
      `class TransportFallback(val phone: PhoneRef?, val reason: String = NO_ANSWER)`，
      常量 `NO_ANSWER` / `ACCEPTED_NO_CONNECT` / `CONTROL_INSTEAD`（只用前两个）。
- [x] `DmsdpConfig.kt`：构造参数增加 `val phoneVersion: String? = null`（放文件分享之后即可，有默认值）；
      `Speaker` 构造增加 `udpPhones: Set<String> = emptySet()`、只读字段 `udpPhones`、`toString` 追加数量。

## T2 SpeakerSession 版本分流与 CLOSE

- [x] 字段：`udpFallback`、`answeredNoConnect`；`Stream` 增加 `acceptedAtMillis = -1L`。
- [x] `onPeerDevice(deviceId, name, version = null)` → `PhoneRef(key, name?.take(40), version?.take(32))`。
- [x] 新增 `transport()`，规则见 spec §1；`onOptions` 用它，并输出 `DmsdpAction.OpenAudioListeners(transport)`。
- [x] `onSetupAnswer`：200 时记 `acceptedAtMillis`。
- [x] `end(stream, reason, nowMillis: Long?)`：实现 spec §2 的 `tcpAsked` 判定与两种兜底；
      调用点改为 `end(..., nowMillis)`（`listenersFailed` 传 null）。
- [x] `onTeardown(message, nowMillis)`；`onRequest` 里 `TRIGGER_CLOSE` 与 `TRIGGER_TEARDOWN` 同分支；
      常量 `TRIGGER_CLOSE = "CLOSE"`。
- [x] `end` 中 `SetupUnanswered` 仅在 `stream.info.transport == TCP` 时累加。

## T3 dmsdp 会话接线

- [x] `DmsdpOutput.kt`：`OpenAudioListeners` 改为 `class OpenAudioListeners(val transport: AudioTransport)`。
- [x] `DmsdpSession.kt`：`speaker?.onPeerDevice(event.deviceId, name, config.phoneVersion)`。
- [x] 适配 `core/dmsdp` 测试中的 `OpenAudioListeners` 构造（如涉及）。

## T4 session 层 UDP 音频

- [x] `SessionOutput.kt`：新增 `class BindUdp(id, channel, localHost, localPort)`（语义见 spec §4）。
- [x] `SocketRunner.kt`：`execute` 增加 `BindUdp -> bindUdp(action)`；实现与参考库一致（`DatagramSocket(InetSocketAddress(host, port))`、`UdpResource`、`udpLoop`、`register`）。
- [x] `ReceiverSession.kt`：
  - [x] 字段 `audioUdp`、`audioUdpHeard`；
  - [x] `onListening` 判断改为 `ep.kind == LISTENER || (ep.kind == UDP && ep === audioListener)`；
  - [x] `openAudioListeners(udp: Boolean, out)`；`tryAudioPorts` 按 `audioUdp` 选 `bindUdp` / `listen`；
  - [x] `onDatagram`：`ep === audioListener && ep.kind == UDP` 分支（首报 `onConnected`，然后 `feed`）；
  - [x] `onIoError` 的 connection 判定加入 `(ep === audioListener && ep.kind == UDP && audioUdpHeard)`；
  - [x] `closeAudio` 重置 `audioUdp`/`audioUdpHeard`；
  - [x] `DmsdpAction.OpenAudioListeners -> openAudioListeners(o.transport == AudioTransport.UDP, out)`。

## T5 版本从认证传到设备会话

- [x] `HiCarAuthSession.kt`：`Succeeded` 增加 `phoneVersion: String? = null`；`onHiChain` 构造时传 `handshake!!.version`。
- [x] `ReceiverSession.kt`：`phoneVersion` 字段（初值 `link.phoneVersion`）；认证 `Succeeded` 时更新；`layers.dmsdp(key, remoteHost, phoneVersion)`。
- [x] `Layers.kt`：接口与 `ProductionLayers` 的 `dmsdp` 增加 `phoneVersion` 参数。
- [x] `ReceiverConfig.kt`：`dmsdpConfig(phoneIp, phoneVersion = null)` 传入 `phoneVersion`；`Speaker` 构造补 `udpPhones`（沿用 `AudioSettings` 默认空，不新增配置项）。
- [x] `ControlLink.kt`：增加 `val phoneVersion: String?`；`wifi(localIp, sessionKey, phoneVersion = null)`。
- [x] `WirelessReceiverSession.kt`：认证成功记 `phoneVersion`；`ControlLink.wifi(net.localIp, key, phoneVersion)`。
- [x] `core/session` 测试的 `dmsdp` 覆盖签名同步。

## T6 测试与验证

- [x] `core/dmsdp` 新增用例（放 `SpeakerSessionTest`）：
      版本 14.2.0.400 → UDP SETUP 且 `OpenAudioListeners.transport == UDP`；
      版本 15.0.0.0 → TCP；`CLOSE` 回 200 且会话结束；TCP 无应答 TEARDOWN 后下一次触发 UDP；UDP 无应答无 `SetupUnanswered`。
- [x] `core/session` 新增/调整用例：`BindUdp` 绑定、首个数据报触发 `onConnected`、后续 feed、错误处理。
- [x] 运行：`gradlew :core:dmsdp:test`、`gradlew :core:session:test`、`gradlew :app:compileDebugKotlin`。
- [x] 报告结果；由用户决定是否发布 0.0.7。
