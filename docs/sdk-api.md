# Java API 参考 · 0.1.4

包名 `dev.huya.connect.sdk` · [引入与示例](../README.md) · [完整 Javadoc](https://javadoc.io/doc/io.github.wujiiii/huya-connect-sdk/0.1.4/index.html) · [业务口径](sdk-business.md)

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
| `giftPaymentMetrics()` | `HuyaGiftPaymentMetrics` | 实例累计的入站礼物支付来源与金额异常快照，在业务回调前按已解析的 Gift 计数。 |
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
| `onSuperFan` | HuyaEvent.SuperFan | 主通知、补充提示或状态证据。仅主通知参与 0.1.4 的标准估值。 |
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
| `Gift.aiGift()` | 返回 `HuyaAiGift` 或 null。含十进制商品 ID `propsId()`、正单价原值 `priceRaw()`、可空用途类型 `propsUseTypeRaw()` 和可空创作等级 `createLevelRaw()`。原始扩展仍在 `businessData()`。 |
| `HuyaCatalogMatch` | status、catalogVersion、catalogReceivedAt、catalogResponseSha256、catalogSequence、priceRaw、propsTypeRaw。价量校验为 null 表示缺少比较条件。 |
| `Guardian` | presenterUid、presenterName、presenterAvatar、guardianUid、guardianName、guardianAvatar、levelRaw、previousLevelRaw、nobleLevelRaw、noticeTypeRaw、operationTypeRaw、operation()、guardTypeRaw、guardName、gameId、openDays、commemorateDayRaw、endTimeRaw、accompanyDays、standardValueYuan() |
| `SuperFan` | presenterUid、userUid、product、hint、operationTypeRaw、varietyRaw、flagRaw、expiresAtRaw、displayName、displayIcon、primaryNotice()。昵称和图标只能用于展示。 |

`HuyaMessageKey.compare(a, b)` 按主播、平台、URI、非零消息 ID 和载荷摘要给出 DISTINCT、DUPLICATE、CONFLICT 或 UNSTABLE。SDK 不持久化去重表。业务落库应增加租户范围。

`HuyaValuation.evaluate(event, targetUid, inputGiftIds)` 返回 status、reason 和可空的 valueYuan。两参数重载没有额外玩法投入 ID。使用 `ELIGIBLE` 数值前仍需验证收据是否已经处理。其他状态为 EXCLUDED、PENDING 或 UNPRICED。具体条件和目录关联见[业务采集与恢复](sdk-business.md)。

0.1.4 的两个重载均将接收时点目录中 `propsTypeRaw() == 3` 的目标礼物判为 `EXCLUDED / GAMEPLAY_INPUT`，`valueYuan` 为 null。原 Gift 和目录证据仍会交付。此规则只看礼物目录的 `iPropsType`，不按支付类型、AI 用途类型或守护档位判断。

玩法投入优先排除。其余目标礼物的 `payTotalRaw == 0` 返回 `EXCLUDED / ZERO_AMOUNT`，即使缺少赠送者、商品或稳定消息 ID。缺失金额和负金额待核。通过校验的普通礼物和 AI 礼物都只取 `BigDecimal.valueOf(payTotalRaw, 2)` 一次，`payTypeRaw` 缺失或出现新值不改变结果。

`HuyaGiftPaymentMetrics.byPayType()` 返回固定键 0、2、7、8、10、11 的不可变 `Map<Long, Counts>`。`missingPayType()`、`unknownPayType()` 也返回 Counts。每组提供 `positive()`、`zero()`、`missing()`、`negative()`、`total()`，单位均为广播条数。`lastUnknownPayType()` 返回最近出现的新码，未出现时为 null。`unexpectedCombinations()` 统计类型 0 出现正金额、类型 2/7/10/11 出现零金额的次数。类型 8 允许两种情况。所有监控计数均在业务去重和估值前产生。

0.1.4 新增 `AI_GIFT_AMOUNT`、`INVALID_AI_EVIDENCE`、`SUPER_FAN_STANDARD` 和下方权益核算原因。AI 礼物仍只产生一条 Gift。普通超粉和 Plus 主通知每条分别按 6.00 元和 30.00 元估值。10079、6245 保持 `UNPRICED / SUPER_FAN`。从 0.1.3 升级时，使用穷举 switch 的调用方需处理新增原因。

### HuyaMembershipEvidence

`HuyaValuation.evaluateMembership(event, targetUid, evidence)` 返回同一条收据的完整替换值，类型仍为 `HuyaValuation`。仅用于 SuperFan 与 Guardian。普通礼物继续用 `evaluate` 或连击跟踪器。两种估值均无外部 I/O、无去重历史。

| 传入对象或条件 | 结果 |
| --- | --- |
| `HuyaMembershipEvidence.forNotice(event, terms)` | 在匹配时保存观察房间、`businessKey()`、单项载荷 SHA-256 及条款。可通过同名 record 构造器从持久化字段还原。 |
| 证据为 null、条款为 null、空奖项或缺少多奖佐证 | 原先可计价的主通知返回 `PENDING / MEMBERSHIP_UNCONFIRMED`。 |
| 房间、键或摘要不符 | `PENDING / RECEIPT_CONFLICT`。原本的其他主播、入场、弱标识、未知产品或辅助通知分类仍优先。 |
| `FanTerm(long paidMonths, long bonusMonths)` | 付费月数乘标准月价，原因 `SUPER_FAN_PAID_MONTHS`。纯赠送返回 `EXCLUDED / SUPER_FAN_BONUS`。 |
| `GuardianRate.STANDARD` | 按原产品标准及天数返回 `GUARDIAN_STANDARD`。 |
| `GuardianRate.INTRODUCTORY`、`GuardianRate.AUTO_RENEWAL` | 分别限 30 天初爱开通和续费，返回 188.00 元或 268.00 元，原因 `GUARDIAN_INTRODUCTORY` 或 `GUARDIAN_AUTO_RENEWAL`。 |
| `PlusAwards(List<PlusAward> rows, Long confirmedMonths)` | 已唯一匹配的单份可传 null。多份须独立确认批次总月数且与计算一致。成功返回 `PLUS_AWARD_MONTHS`，按 30 元乘权益月数估值。 |
| `PlusAward(String awardKey, String presenterUid, String userUid, int awardId, int quantity, int copies)` | 奖池 179。奖项 17901、17903、17906、17912 依次为 1、3、6、12 月。每个键取同屏最大重数 `copies`，乘行内份数 `quantity` 和月档。 |
| 产品不匹配、月份无效、奖项冲突、同批用户不同、佐证不符 | `PENDING / INVALID_MEMBERSHIP_EVIDENCE`。奖项数量运算溢出为 `PENDING / QUANTITY_OVERFLOW`。 |

表中类型均在 `HuyaMembershipEvidence` 下。只在 `ELIGIBLE` 时读取金额。奖项估值没有证明用户支付了对应金额。见[权益核算示例](sdk-business.md#5-超粉与守护权益核算)。

### HuyaGiftComboTracker

| 接口 | 约定 |
| --- | --- |
| `new HuyaGiftComboTracker(int capacity)` | 容量为保留的不同收据数上限，必须为正。按租户隔离实例。没有后台线程，不持有 Gift 或原帧。 |
| `accept(gift, targetUid)`、`accept(gift, targetUid, inputGiftIds)` | 输入单个 `HuyaEvent.Gift`，返回不可变 `Result`。同一实例串行更新。两参数版本不额外排除业务指定 ID。 |
| `Result.quantityDelta()`、`valuation()` | 分别为可累加的件数增量和本次单条收据估值。仅 `ELIGIBLE` 有单条金额。 |
| `Result.valueDeltaYuan()` | 合并口径的金额增量，包含本次单条金额与缺口调整，单位为元。可能为负，重复或被拒绝时为 0。按返回结果直接累加，即使件数增量为 0 或本次广播免费也要处理。 |
| `Result.combo()`、`backfill()` | 非连击和被拒绝的广播无快照。先前缺失的低位组首次到达时 `backfill()` 为 true。 |
| `Snapshot.key()` | `Key(roomId, presenterUid, senderUid, giftId, comboSequenceId)`。会话或连接变化不会单独重置同一实例的状态。 |
| `Snapshot.countByGroup()`、`minGroup()`、`maxGroup()`、`observedGroups()` | 每组件数、已见最小及最大组号、实收的不同组号数。 |
| `totalQuantity()`、`observedQuantity()`、`leadingMissingQuantity()`、`internalMissingQuantity()` | 依次为推算累计件数、已见件数、首部和内部缺件。后三者之和等于第一项。 |
| `Snapshot.observedValueYuan()` | 已收且通过验价的不同组的单条金额合计。 |
| `Snapshot.leadingGapValueYuan()`、`internalGapValueYuan()` | 分别为首部和内部的合并推算金额。缺位按组号顺序中下一条已收广播的支付性质及验价结果独立核算。 |
| `Snapshot.estimatedGapValueYuan()` | 首部及内部推算金额之和。无正额推算时为 null。 |
| `Snapshot.unpricedGapQuantity()` | 已有正额广播但该段缺少足够证据推算的缺口件数。不含已知免费或玩法排除的件数。 |
| `Snapshot.totalValueYuan()` | 已收金额加首部、内部推算金额。按连击键覆盖旧快照，不能逐行累加。 |
| `size()`、`discardBefore(Instant before)` | 查询保留收据数；按已提交边界清除更早的独立收据及整条已结束的连击，返回释放收据数。边界不得回退。 |

跟踪器另外使用以下 `HuyaValuation.Reason`。被拒绝时数量增量为 0，金额为 null，最大组号不变。

| 状态 | 原因 |
| --- | --- |
| EXCLUDED | `DUPLICATE`，同一业务键或同一连击组号的载荷已见。 |
| PENDING | `RECEIPT_CONFLICT`，同键或同组异载荷。`INVALID_COMBO`，数量、组号或组内件数异常。`GROUP_SIZE_CHANGED`，同一连击每组件数变化，后续该键也隔离待核。`QUANTITY_OVERFLOW`，累计数量超出 long。 |
| PENDING | `TRACKER_FULL`，容量不足，保留原文等待释放空间后重试。`BEFORE_WATERMARK`，早于已清理边界。 |

单条估值原有的归属、身份、目录和金额检查仍生效。无稳定业务键的消息不能安全去重。使用示例、原始字段和估值约束见[单路连击还原](sdk-business.md#单路连击还原)。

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
