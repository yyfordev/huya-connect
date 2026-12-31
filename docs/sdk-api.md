# Java API 参考 · 0.1.3

包名 `dev.huya.connect.sdk` · [引入与示例](../README.md) · [完整 Javadoc](https://javadoc.io/doc/io.github.wujiiii/huya-connect-sdk/0.1.3/index.html) · [业务口径](sdk-business.md)

## 1. HuyaClient 与 Builder

`HuyaClient.builder(String roomId)` 接受 1 至 19 位、首位非零的十进制房间号。Builder 的配置在构建时复制，之后修改 Builder 不会改变已有客户端。数字或容量不符合约束时抛出 `IllegalArgumentException`。禁止为空的引用传入 null 可能抛出 `NullPointerException`。

| Builder 方法 | 默认值 | 作用 |
| --- | --- | --- |
| `presenterUid(String uid)` | 自动解析 | 显式 UID 必须为正的有符号 64 位十进制数。指定时信任调用方的核实结果，不再查询网页。 |
| `listener(HuyaListener listener)` | 空监听器 | 注册一组回调。一个房间一条顺序回调线程。 |
| `recording(Path directory)` | 关闭 | 创建目录或使用空目录。开启后 raw 先于解析落盘。 |
| `queryTimeout(Duration timeout)` | 10 秒 | 单项房间查询的超时，换算后至少为 1 毫秒。 |
| `maxMessageBytes(int bytes)` | 67,108,864 | 入站消息的分片合计，含上下界 1 到 64 MiB。文本按 UTF-8 算。 |
| `callbackCapacity(int tasks)` | 256 | 等待执行的回调任务数，最小为 1。 |
| `callbackByteCapacity(long bytes)` | 134,217,728 | 排队及执行中的双向载荷字节预算，最小为 1。各条推送共享所属帧的预算。 |
| `build()` | — | 创建未启动的客户端。录制目录不可用时抛出 IOException。 |

| 客户端方法 | 返回类型 | 行为 |
| --- | --- | --- |
| `start()` | `CompletableFuture<Void>` | 幂等启动。首次核心组注册成功后完成，不等待目录和指标。启动完成前关闭会使等待失败。 |
| `status()` | `HuyaStatus` | 状态、房间、主播、当前连接、状态变更时间和说明。 |
| `roomInfo()` | `HuyaRoomInfo` | 当前连接的查询快照，未查到的值为 UNKNOWN。 |
| `metrics()` | `HuyaClientMetrics` | 实例累计指标，在回调阻塞时也能从业务线程查询。 |
| `close()` | `void` | 幂等释放。非回调线程最多等待 5 秒排空回调。关闭后请创建新实例。 |

正常连接依次进入 `NEW → CONNECTING → REGISTERING → RUNNING`。网络或注册异常会进入 `BACKOFF` 后重试。资源溢出、录制失败会进入 `FAILED`，主动关闭会进入 `CLOSED`。两者均为终态。使用有超时的等待时，请同时决定超时后是否关闭客户端。

## 2. 主动查询与快照

每个刷新方法返回 `CompletableFuture<HuyaQueryResult<T>>`。同一连接同类请求复用在途结果。先检查 `successful()`，失败时读取 `outcome()` 和 `detail()`。成功返回的零值与失败时的 null 含义不同。

| 方法 | 快照字段 | T | 更新方式 |
| --- | --- | --- | --- |
| `refreshFanClubMembers()` | `fanClubMembers()` | Long | 粉丝团总人数，独立于榜单条数 |
| `refreshGuardianCount()` | `guardianCount()` | Long | 查询后由 6249 整体替换 |
| `refreshFollowerCount()` | `followerCount()` | Long | HTTP 查询后由 3102 整体替换 |
| `refreshLiveStatus()` | `liveStatus()` | HuyaRoomInfo.LiveInfo | 查询刷新，实时变化另见 onLive |
| `refreshGiftCatalog()` | `giftCatalog()` | HuyaRoomInfo.GiftCatalog | 完整资源响应，按十进制字符串礼物 ID 索引 |

`HuyaQueryResult` 还提供 `presenterUid`、`connectionId`、`requestId`、`requestedAt`、`receivedAt`、`responseSha256` 和 `evidence`。未收到响应时没有接收时间。HTTP 结果提供摘要，WUP 结果保留 Snapshot，推送更新保留 Message。连接切换时清空当前查询结果，历史礼物仍保留原匹配信息。

`LiveInfo.state()` 返回 LIVE、OFFLINE 或 UNKNOWN。回放不会报告为 LIVE。另读可空的 `replay()`、`liveId()` 和 `startTimeEpochSeconds()`，离线场次及起始时间可能为零。查询示例见[客户端指南](sdk-client.md)。

## 3. HuyaListener 回调

完整应用帧依次进入 `onRawFrame`、零个或多个 `onEvent` 和成功后的 `onFrameComplete`。若使用默认 `onEvent`，专用回调由它分派。一次推送对应一条 Message 和至多一种业务模型。业务转换失败时保留通用消息及错误。

| 方法 | 类型 | 消费约定 |
| --- | --- | --- |
| `onRawFrame` | RawFrame | 完整应用消息，含出站记录。读取方向后再统计。 |
| `onEvent` | HuyaEvent | 包含 Command、Snapshot、Message、业务事件及 DecodeError。 |
| `onGift` | HuyaEvent.Gift | 6501。按收礼主播和稳定键判断，不额外累计其 Message。 |
| `onGuardian` | HuyaEvent.Guardian | 1020001。区分开通、续费、入场和未知。 |
| `onSuperFan` | HuyaEvent.SuperFan | 展示、补充提示或状态证据，不推测价格。 |
| `onDanmu` / `onEntry` | Danmu / Entry | 弹幕或入场，注意观众隐私。 |
| `onLive` | Live | 开播或下播通知。当前场次、回放标志可检查底层字段。 |
| `onDecodeError` | DecodeError | 检查 stage、uri、itemIndex、reason，再用 raw() 追溯。 |
| `onFrameComplete` | HuyaPosition | 本帧同步回调成功后发出。异步转交业务队列时，持久化由真正提交事务的一端确认。 |
| `onStatus` / `onConnectionDiagnostic` | HuyaStatus / HuyaConnectionDiagnostic | 连接状态和脱敏重试信息。端点从 0 编号，等待和间隔均为毫秒。 |
| `onError` | Throwable | 实时错误。不要直接公开异常消息、连接 URL 或载荷。 |

实时回调抛错由 SDK 隔离，回放回调抛错会直接终止回放。实时帧回调失败时，该帧和之后帧的自动完成通知停止，`checkpointBlocked()` 变为 true。

## 4. 事件字段、金额和幂等

`RawFrame` 记录 roomId、sessionId、connectionId、sequence、receivedAt、direction、frameType、base64。调用 `payload()` 可获取新解码的字节数组。每个事件都可用 `raw()` 回到所在帧。帧级事件没有帧内位置，`position()` 返回 null。

| 数据 | 主要字段与方法 |
| --- | --- |
| `Message` | uri、group、messageId、name、payloadBase64、payloadSha256、itemIndex、jce、fields、decodeError、hasStableMessageId() |
| `Business` | message()、roomId()、presenterUid()、businessKey()、position()。主体或稳定 ID 缺失时业务键可为空。 |
| `Gift` 归属 | protocolRoomId、homeOwnerUid、presenterUid、presenterName、presenterAvatar、senderUid、senderName、senderAvatar、sendContent |
| `Gift` 数量与支付 | giftId、giftName、count、countByGroup、group、comboSequenceId、comboStatusRaw、comboScoreRaw、payId、payTypeRaw、payTotalRaw、hasCombo()、hasPayId() |
| `Gift` 扩展 | multiSendRaw、eventTypeRaw、businessRaw、extraUids、businessData、catalog()、matchesCatalogPrice() |
| `HuyaCatalogMatch` | status、catalogVersion、catalogReceivedAt、catalogResponseSha256、catalogSequence、priceRaw、propsTypeRaw。价量校验为 null 表示缺少比较条件。 |
| `Guardian` | presenterUid、presenterName、presenterAvatar、guardianUid、guardianName、guardianAvatar、levelRaw、previousLevelRaw、nobleLevelRaw、noticeTypeRaw、operationTypeRaw、operation()、guardTypeRaw、guardName、gameId、openDays、commemorateDayRaw、endTimeRaw、accompanyDays、standardValueYuan() |
| `SuperFan` | presenterUid、userUid、product、hint、operationTypeRaw、varietyRaw、flagRaw、expiresAtRaw、displayName、displayIcon、primaryNotice()。昵称和图标只能用于展示。 |

`HuyaMessageKey.compare(a, b)` 按主播、平台、URI、非零消息 ID 和载荷摘要给出 DISTINCT、DUPLICATE、CONFLICT 或 UNSTABLE。SDK 不保存跨会话的去重表。业务落库应增加租户范围。

`HuyaValuation.evaluate(event, targetUid, inputGiftIds)` 返回 status、reason 和可空的 valueYuan。两参数重载没有额外玩法投入 ID。使用 `ELIGIBLE` 数值前仍需验证收据是否已经处理。其他状态为 EXCLUDED、PENDING 或 UNPRICED。具体条件和目录关联见[业务采集与恢复](sdk-business.md)。

## 5. 录制与检查点

- `Recording(Path)` 和 `Recording(Path, long segmentLimit)` 创建追加式录制。优先使用 Builder 自动录制。手工调用时先 `recordRaw(frame)` 再 `recordEvent(event)`，序号从 1 开始。关闭后写入摘要。目录非空或写入失败会抛出 IOException。
- `Protocol.decode(frame)` 对一个独立应用消息进行解码，返回有序的事件列表，不访问网络或历史目录。需要原始字段时使用 `Jce.decode(bytes)` 与 `Jce.find(fields, tag)`。JCE 不合法会抛出 IllegalArgumentException，协议层会将此类失败转换为 DecodeError。
- `Replay.read(dir, listener)` 读取一个房间、一个会话的全部原文。`Replay.readAfter(dir, checkpoint, listener)` 接收可空的 HuyaPosition，校验前缀并重建目录，从已确认位置之后恢复。均返回交付的帧数，不是礼物数。
- `new HuyaPosition(sessionId, rawSequence, itemIndex)` 的帧序号从 1 开始，帧内下标从 0 开始。`HuyaPosition.afterFrame(frame)` 使用 -1 表示已完成整帧。数据库提交成功前不要推进检查点。
- 读取失败、分段缺失、序号冲突、摘要或检查点不匹配会抛出 IOException。出错前可能已有成功回调，重试需保证幂等。

## 6. 运行排障

| 观察 | 优先核对 |
| --- | --- |
| 长时间未进入 RUNNING | 房间和主播 UID、重定向、回放状态、onConnectionDiagnostic 的 trigger 和 retryDelayMillis。 |
| 礼物条数与预期不同 | 对比 giftMessagesReceived、giftEventsDecoded、giftDecodeFailures，区分同帧多条消息和重复回调。 |
| 目录缺失或价差 | 检查 gift.catalog() 的状态与版本，结合 catalogSuccesses 和 catalogFailures，保留当时的证据。 |
| 回调积压或 FAILED | 查看 callbackQueueSize、callbackBytes、对应的峰值和两类溢出计数，检查 recordingFailures 和磁盘。 |
| 检查点停止推进 | 检查 callbackFailures 和 checkpointBlocked，修复业务异常后从最后一次成功提交的位置回放。 |
| 重连后存在缺口 | 对照 disconnects、currentDisconnectMillis、totalDisconnectMillis 和最后有效时间。SDK 不补发离线期间消息。 |

所有指标均为单实例累计或瞬时值。队列字节按原始消息计，不代表堆内存占用。更多约束见 [HuyaClientMetrics 源码](../sdk/src/main/java/dev/huya/connect/sdk/HuyaClientMetrics.java)。
