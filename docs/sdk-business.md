# 虎牙 SDK 业务采集与恢复

本文适用于 `io.github.wujiiii:huya-connect-sdk:0.1.4`，使用 JDK 17。自 0.1.4 起支持单路连击还原、支付来源监控、目录类型 3 统一排除、AI 礼物扩展识别、超粉主通知估值及外部权益证据核算。直播订阅仍为匿名只读。SDK 不连接业务数据库，不发送弹幕，不处理金库、导播、租户倍率或平台活动计分。

## 1. 只消费一次

同一个推送先交付 `Message`，随后可能交付一个业务事件或解析错误。默认的 `HuyaListener.onEvent` 将已有事件分派给 `onGift`、`onGuardian`、`onSuperFan`、`onDanmu`、`onLive`、`onEntry` 和 `onDecodeError`。覆写总入口就接管了分派。如果同时需要通用事件和专门回调，在总入口调用一次 `HuyaListener.super.onEvent(event)`。只在一个入口累计同一次推送。

下面的示例可以直接作为 `ReadBusiness.java` 编译。它从已经结束的单个房间录制中读取消息，输出计数，不修改录制或汇总金额。参数依次是录制目录、核实的收礼主播 UID 和可选的额外玩法投入道具 ID。实时接入也可将同一个监听器交给 `HuyaClient.builder(roomId).presenterUid(uid).listener(listener)`。

```java
import dev.huya.connect.sdk.*;
import java.nio.file.Path;
import java.util.*;

public final class ReadBusiness implements HuyaListener {
    final String target;
    final Set<String> inputIds;
    final Map<HuyaValuation.Status, Long> observations = new EnumMap<>(HuyaValuation.Status.class);
    long errors;

    ReadBusiness(String target, Set<String> inputIds) {
        this.target = target;
        this.inputIds = Set.copyOf(inputIds);
    }
    void observe(HuyaEvent.Business event) {
        var value = HuyaValuation.evaluate(event, target, inputIds);
        observations.merge(value.status(), 1L, Long::sum);
    }
    @Override public void onGift(HuyaEvent.Gift gift) { observe(gift); }
    @Override public void onGuardian(HuyaEvent.Guardian guardian) { observe(guardian); }
    @Override public void onSuperFan(HuyaEvent.SuperFan fan) { observe(fan); }
    @Override public void onDecodeError(HuyaEvent.DecodeError error) { errors++; }

    public static void main(String[] args) throws Exception {
        var listener = new ReadBusiness(args[1], new HashSet<>(Arrays.asList(args).subList(2, args.length)));
        long frames = Replay.read(Path.of(args[0]), listener);
        System.out.println("frames=" + frames + " observations=" + listener.observations + " errors=" + listener.errors);
    }
}
```

## 2. 定位、去重及冲突

- `event.position()` 返回 `HuyaPosition(sessionId, rawSequence, itemIndex)`。V1 消息位置为 0。V2 使用原向量的零起点下标，包括未知消息和可以定位的坏项。同一条消息派生的业务事件和错误复用该位置。无法拆开外层帧时，只能报告帧级错误，位置为空。
- `message.payloadSha256()` 针对该条推送的业务载荷，区别于 raw 文件中整帧的校验值。解析错误的 `stage` 区分 FRAME、ITEM、PAYLOAD、BUSINESS。不要从一个坏项推断整帧的其余项无效。
- `businessKey()` 返回 `(huya, presenterUid, uri, messageId)`。缺少目标 UID 或稳定的非零消息 ID 时返回 null。业务系统应在自己的租户范围内使用此键，礼物目录及用户表也应保留平台维度。
- `HuyaMessageKey.compare(a,b)` 将同键同载荷判为 DUPLICATE，同键不同载荷判为 CONFLICT，不同键判为 DISTINCT，任一方没有稳定键则为 UNSTABLE。冲突和不稳定消息保留原文待核，不按昵称、金额、支付编号、连击编号或时间近似合并。工具只比较两个事件，跨进程去重需要持久化键和摘要。
- `onRawFrame` 和 `onEvent` 中的事件对象均保留完整原始位置。跨会话比较用业务键，不能按帧号去重。旧 Demo 缺少会话 ID 时沿用 `legacy`，检查点存储还要绑定输入目录。

## 3. 礼物与时点目录

`6501` 中的 `roomId()` 是采集房间，`protocolRoomId()` 来自 lRoomId，可以为 0。实际收礼归属使用 `presenterUid()`，房主使用 `homeOwnerUid()`。另有收礼人及赠送者昵称、头像、赠言、数量、分组数量、组号、连击序号及状态、连击分值、多人赠送标记、事件类型、业务标志、额外 UID 和扩展业务结构。缺字段保留 null，已出现的空向量与缺失向量分开。原始支付编号为空仍可解析。重复的已知业务字段会保留 Message 并报告业务解析错误。

`gift.catalog()` 携带接收时点的目录版本、接收时间、响应帧序号、整帧 SHA-256、单价原值和类型。状态为 MATCHED、CATALOG_UNAVAILABLE、GIFT_NOT_FOUND 或 INCOMPLETE。只用同一连接内之前已成功接收的完整目录，未成功的刷新不会替换最后的有效版本。重连后重新建立目录。调用方主动查询的最新结果仍可从 `roomInfo()` 获得，不能用它回填历史。

客户端在派发回调前完成匹配。实时录制在 raw 行附加 `catalogSequence`，0 表示尚无已接受的目录。离线回放核对引用，不采用被拒绝或迟到的响应。旧录制和手动 `Recording.recordRaw` 没有此标记时，回放按原始顺序重建可见的有效完整目录，无法还原旧进程的超时决策。单独调用 `Protocol.decode` 没有历史上下文。原有 NDJSON 字段和事件类型保留，派生记录增加 itemIndex、分项摘要和结构化字段，新增 SuperFan 类型。

### 单路连击还原

需要恢复连送数量时，每个租户维护独立的 `HuyaGiftComboTracker`。同一条有序消息流的实时监听、断线重连或 `Replay.read` 都可以使用以下监听器。构造时给定收据容量；以下示例只做内存统计，调用方应另存原始收据和待核原因。

```java
import dev.huya.connect.sdk.*;
import java.math.BigDecimal;

final class ComboListener implements HuyaListener {
    final HuyaGiftComboTracker tracker;
    final String target;
    long quantity;
    long pending;
    BigDecimal mergedYuan = BigDecimal.ZERO;
    BigDecimal receivedYuan = BigDecimal.ZERO;

    ComboListener(String target, int capacity) {
        this.target = target;
        this.tracker = new HuyaGiftComboTracker(capacity);
    }

    @Override public void onGift(HuyaEvent.Gift gift) {
        var update = tracker.accept(gift, target);
        quantity = Math.addExact(quantity, update.quantityDelta());
        mergedYuan = mergedYuan.add(update.valueDeltaYuan());
        var value = update.valuation();
        if (value.status() == HuyaValuation.Status.ELIGIBLE) {
            receivedYuan = receivedYuan.add(value.valueYuan());
        } else if (value.status() == HuyaValuation.Status.PENDING) {
            pending++;
        }
    }
}
```

**合并核算只累计 `valueDeltaYuan()`。** 示例中的 `mergedYuan` 已经包含 `receivedYuan`，两者不可相加。原始 `Gift.count()`、`group()`、`payTotalRaw()` 和录制格式保持不变。独立估值 `HuyaValuation.evaluate` 仍只处理一条广播。数量包含已验证归属的免费礼物和玩法投入，金额继续排除这些项目。

- 按实际主播与非零消息 ID 校验收据，再按采集房间、收礼主播、赠送者、礼物 ID、非零连击编号跟踪组号。连击编号缺失或为零时按本包 `count`。不同消息 ID 的独立礼物即使载荷相同也分别计数。
- 在同一连击的每组件数固定、`count == countByGroup > 0` 且组号为正时，新增数量为 `max(0, group − 之前的最大组号) × countByGroup`。首次以 0 为基准。按最大值计算，晚到的低位组不会让进度后退。若每组件数改变，隔离该连击，连同旧快照一起复核。
- 合并规则假设同一广播覆盖的各组具有相同的支付性质。把已接收组号从小到大排序，起点取 0。相邻端点为 `a`、`b` 时，`a+1` 至 `b` 都采用第 `b` 组的支付性质。第一条已见组号为 5 且付费时，首部 1 至 4 也按第 5 组核算。混合连击中，若第 9 组免费、第 11 组付费且第 10 组未收到，第 10 组随第 11 组计价；第 11 组免费则第 10 组也免费。
- 正额端点必须通过单条验价、匹配接收时目录并具有非空且非零的支付编号，才按 `(b − a − 1) × 第 b 组单条估值` 推算缺口。单条估值已包含每组件数。只有 AI 扩展验价或缺少支付编号时，保留该条已验证金额，缺口件数列入 `unpricedGapQuantity()`。免费、玩法投入覆盖的缺口为 0 元。支付类型仅用于诊断。
- 迟到的第 `n` 组把原区间拆成两段，只有 `a+1` 至 `n` 改按第 `n` 组计价，`n+1` 至 `b` 仍由第 `b` 组覆盖。数量不再增加，金额增量可正、可负、可为零。不要用单条估值状态或数量增量过滤冲回。同一组重复到达不再计价，同键或同组异载荷进入待核。
- `combo()` 是当前累计快照。`totalValueYuan()` 等于已收、首部、内部三项金额之和。持久化时按键覆盖旧快照，不能累加快照。若因中途接入、跨账期、网络缺失导致跳号，广播本身无法证明发生了合并。务必保留推算部分，避免在切日时重复计算首部。最终组未收到时也无法推断尾部。

例如每组 10 件，单价 0.10 元，按实际到达顺序处理。

| 到达组号 | 新增件数 | 单条金额 | 合并金额增量 | 合并累计 |
| --- | ---: | ---: | ---: | ---: |
| 3 付费 | 30 | 1.00 元 | 3.00 元 | 3.00 元 |
| 1 免费，迟到 | 0 | — | −1.00 元 | 2.00 元 |
| 2 付费，迟到 | 0 | 1.00 元 | 0.00 元 | 2.00 元 |
| 2 重复 | 0 | — | 0.00 元 | 2.00 元 |

**保留与恢复。** 容量按已接收的不同收据数计算。状态只按实际到达的组号分配空间。按业务提交进度定期在消费线程调用 `discardBefore(before)`，该操作会扫描保留的收据并按整条连击清理。只有确认更早的连击不再延续时才推进边界；不要在切日、重连或队列满时直接清空。容量耗尽返回 `TRACKER_FULL`，需要保留当前项并在安全释放后按序重试。跟踪器不替代持久化去重。进程重启应从包含仍活跃连击起点的位置回放，重建阶段不重复入账，之后再消费未提交项。若发生业务回滚，也应按已提交收据恢复内存状态。

### AI 工坊礼物

`gift.aiGift()` 从同一条 6501 的 `businessData()` 读取两种 JCE 扩展。类型 15 的 `SendAIPropsExtInfo.sPropsId`、类型 16 的 `NonResourceItemEffect.sPropsId` 与外层礼物 ID 必须一致，两种扩展各出现一次，类型 16 的 `iPropsYb` 必须为正。识别成功时，派生记录增加 `event.aiGift`，保留商品 ID、单价原值、用途类型和创作等级。用途类型与目录的 `iPropsType` 含义不同。不要按 ID 范围、名称或用途类型推断 AI 身份。

没有 AI 身份证据或扩展校验失败时，`aiGift()` 返回 null。进入 AI 校验后，发现 AI 标记但扩展缺失、重复或冲突时，保留原 Gift 供核查，估值为 `PENDING / INVALID_AI_EVIDENCE`。识别出商品后仍要核对本包数量和总额，不能只凭 `aiGift()` 有值就入账。

历史目录状态和 `matchesCatalogPrice()` 的含义不变。目录无该礼物（GIFT_NOT_FOUND）或尚无可用目录（CATALOG_UNAVAILABLE）时，完整 AI 扩展可独立提供单价。目录有条目时仍须通过类型和价格校验。类型 3 优先排除，其他 INCOMPLETE 条目保留待核。目录与扩展同时匹配时只估值一次。

## 4. 标准价值

调用 `HuyaValuation.evaluate(event, targetUid, additionalInputIds)` 得到状态、原因和可空的 `BigDecimal valueYuan`。只有 ELIGIBLE 有值。EXCLUDED 表示明确排除，PENDING 表示证据不足或冲突待核，UNPRICED 表示只采集。调用前先在收据层去重，同键冲突即使单条判断合格也要隔离。这里的数值用于业务判断，无法证明用户现金实付或主播实际到账。

| 类型 | 处理 |
| --- | --- |
| 普通礼物、头条对应的实际礼物、最终送出的奖品 | 匹配收礼 UID、稳定消息 ID、赠送者、有效目录及明确类型 1/2。对正金额校验单价 × 本包数量，匹配后每条取 `payTotalRaw / 100` 一次。零金额排除，缺失、负值、数量异常或价差待核。 |
| AI 礼物 | 同样检查收礼归属、稳定消息 ID、赠送者、玩法投入及正金额。数量为正且 `aiGift().priceRaw() × count == payTotalRaw` 时，按本包总额除以 100 一次，原因为 AI_GIFT_AMOUNT。单价原值 5200、5 件、总额 26000 的一条广播计 260.00 元。 |
| 玩法投入 | 接收时点目录的 `iPropsType=3` 一律返回 `EXCLUDED / GAMEPLAY_INPUT`，金额为 null。即使目录缺价、广播金额为零或含 AI 扩展，仍按类型 3 排除。上上签 20261、吉运签 33373、超粉扭蛋 21499、惊喜礼花 34197、小财神 34253 和调用方指定的投入 ID 独立排除，目录缺失时仍生效。其他未知类型保留待核。 |
| 守护 | 仅 1020001，eNoticeType=0、iOpType=1 或 2，新增天数为正。初爱 0 为 300，超级 2 为 1314，至尊 3 为 9999。按 `标准价 × iOpenDays ÷ 30` 精确计算，先乘后除，不做整数月截断，不按等级差倍增。60 天超级为 2628，15 天至尊为 4999.5。入场排除，未知操作、类型和异常天数待核。 |
| 普通超粉、Plus | 只估算收到的 2001231 主通知，收礼主播匹配、消息 ID 稳定且产品明确时，普通每条 6.00 元、Plus 每条 30.00 元，原因为 SUPER_FAN_STANDARD。未知产品或冲突待核。辅助通知仍为 UNPRICED。 |
| 爵位、其他通知 | 不参与估值。使用礼物券实际送出的礼物仍走 6501。 |

例如，同一用户先送出小财神（34253，类型 3），随后送出财神到（34227，类型 1），两条广播总额原值均为 6600。保留两条收据，排除小财神，仅在财神到通过校验及去重后计入 66.00 元。惊喜礼花（34197）同样按类型 3 排除。不要按时间间隔或同额配对，也不要用投入金额补算未收到的奖励。

`guardian.standardValueYuan()` 只是按产品、操作和天数计算的标准值，也会出现在派生记录中。需要归属与稳定标识判断时必须使用 evaluate。单条礼物估值不补金额，需要合并核算时使用上面的跟踪器。调用方未提供完整玩法投入清单时，目录类型本身不足以保证覆盖所有新活动。

### 免费礼物与支付来源监控

只凭商品名或 `iPayType` 无法区分同款礼物的免费和付费广播。确认入站方向、收礼主播并排除玩法投入后，以本包明确的零金额判定免费，返回 `EXCLUDED / ZERO_AMOUNT`。例如虎粮单价原值 10、一次送 10 件，广播总额为 0 时排除，广播总额为 100 且校验通过时计 1.00 元。不要用目录价补零、乘第二次数量或按支付类型调整汇率。金额缺失或为负时保留待核，无法通过这条广播确认付款币种或折扣明细。

实时客户端用 `client.giftPaymentMetrics()` 读取快照。离线回放可使用同一套统计逻辑。

```java
var tracker = new HuyaGiftPaymentMetrics.Tracker();
Replay.read(directory, tracker);
var payments = tracker.snapshot();
long zeroOnEight = payments.byPayType().get(8L).zero();
long unknown = payments.unknownPayType().total();
long unusual = payments.unexpectedCombinations();
```

已接管回调的消费者可在 `onGift` 中调用一次 `tracker.onGift(gift)`。计数覆盖全部入站 Gift，包括玩法投入和其他主播的礼物，跨重连累积，重复回放也会重复计数。监控未知编码、缺失编码和金额异常时，应保留原始业务收据。按支付来源汇总业绩时，请先做归属检查和业务去重，再仅汇总 `ELIGIBLE` 的 `valueYuan`。

## 5. 超粉与守护权益核算

按 `businessKey()` 与载荷摘要去重，一个公告内的多套展示只计一次。消息 ID 不同、展示内容相同的通知不得只因同名或同文案合并。主通知常缺少用户 UID，仍可估算主播侧标准价值，不能由此推定具体付款人、实付金额、购买月数或订单数。重新处理旧记录时应重新调用 `evaluate`，保留原判断和规则版本，避免重复入账。

`onSuperFan` 中，2001231 按可见文案识别普通或 Plus，多个终端展示版本合并为同一条通知。昵称、图标仅供展示，不反查 UID。10079 是辅助提示，6245 是身份状态，保留操作、类型、标志和到期原值。统计公屏通知时使用 `primaryNotice()`，不要再叠加这两类证据。开通文案可能对应续费，`hint()` 仅表示文字线索。通用富文本、超粉虎粮、关注人数和入场标识不能代替购买证明。

### 暂估与逐笔核算

保留两种结果。原 `evaluate` 给出按主通知计算的标准暂估。`evaluateMembership` 使用调用方已核实并绑定到这一条收据的外部条款。未提供条款时可计价的主通知转为待核。对账表如需用标准价暂估待核项，须分列披露。两项不得相加。

```java
// notice 是收到的 SuperFan 主通知，targetUid 是已经确认的主播 UID。
var estimate = HuyaValuation.evaluate(notice, targetUid);
var pending = HuyaValuation.evaluateMembership(notice, targetUid, null);

// 已核实本条付费 2 个月、赠送 1 个月。应在完成匹配时创建并保存绑定。
var proof = HuyaMembershipEvidence.forNotice(notice,
        new HuyaMembershipEvidence.FanTerm(2, 1));
var replacement = HuyaValuation.evaluateMembership(notice, targetUid, proof);
// 普通超粉 12.00 元，Plus 60.00 元。替换同一笔暂估，重复回放不新增流水。
```

- **暖冬礼包及赠送**。已经确认属于礼包附赠的普通超粉用 `FanTerm(0, 1)`，排除该笔额外估值。礼包本身不另加活动分。实际送出的合格礼物仍按其自身 6501 收据核算。开通或续费文案、到期变化、用户在两分钟内投入 1 元、跨零点或榜单未加分，单独都不能证明礼包来源。不可据此批量剔除。
- **守护**。仅在独立确认价格方案时传入 `GuardianRate`。初爱新客连续包月首开 30 天可传 `INTRODUCTORY`，续费 30 天且确认自动扣款可传 `AUTO_RENEWAL`。操作码只区分开通与续费，不能确认优惠。不要按凌晨时段、等级、到期时间或榜单余分选价。标准档仍用 `STANDARD`。守护入场、人数、特效与状态不另加单。
- **扭蛋 Plus**。先独立核对活动期奖池、获奖人、目标主播、奖品和主通知归属。仅在唯一归属成立时提供 `PlusAwards`。持久化奖项键可使用奖池、平台中奖秒、获奖人、主播与目标、奖品 ID、行内份数及原始区分字段。不能包含轮询时间或快照号。按同一个键在一屏内的实际行数填 `copies`，跨屏重现只保留最大值。不同奖档、行内份数不同须分键。每个奖项只能分配给一笔收据，调用方在租户事务内强制唯一。

```java
// 两次观察同一行，最大同屏重数为 2。另有一份 3 月档。外部已独立核实共 5 个月。
var prizes = new HuyaMembershipEvidence.PlusAwards(java.util.List.of(
        new HuyaMembershipEvidence.PlusAward("row-A", targetUid, winnerUid, 17901, 1, 1),
        new HuyaMembershipEvidence.PlusAward("row-A", targetUid, winnerUid, 17901, 1, 2),
        new HuyaMembershipEvidence.PlusAward("row-B", targetUid, winnerUid, 17903, 1, 1)), 5L);
var matched = HuyaMembershipEvidence.forNotice(plusNotice, prizes);
var value = HuyaValuation.evaluateMembership(plusNotice, targetUid, matched);
// 150.00 元替换原 30.00 元。若之前已计 30.00 元，业务层差额为 +120.00 元。
```

一条主通知对应多项、同屏多份或行内多份时，必须另有同批次的总月数佐证。多项候选仅时间接近、同名、跨产品、旧权益已过期或没有可比前后状态时，保留待核。不可将奖档和反推的月数分别累计，或把总有效期当作本次付款月数。没有主通知时不凭中奖记录补造通知。

SDK 不登录、不访问中奖面板或榜单，不验证外部来源的真实性。调用方负责持久化原始证据、匹配依据和规则版本。重放应复用原绑定并核对收据，不能把别人的条款重新绑定到当前事件。仅在业务事务内按同一稳定键更新，冲突送审。纯赠送撤销暂估，待核保留原始收据，避免把待核当成零元付款。

## 6. 可靠消费与运行指标

消费成功后，在持久化业务效果的同一事务保存检查点。帧内处理完某条业务消息可保存 `gift.position()`，不要在先到的通用 Message 回调中提前确认。整帧消费者可以使用 `onFrameComplete` 提供的 `itemIndex=-1` 位置。下游另有异步队列时，入队并不证明已提交，须由实际写库端推进连续检查点。

```java
long deliveredFrames = Replay.readAfter(directory, committedPosition, listener);
```

该方法校验前缀并重建目录，从检查点后一项开始交付。恢复的首帧若只剩部分项目，会跳过已经交付的原始帧回调、命令和旧项，后续事件仍能通过 raw() 取得原文。返回包含新交付的帧数。错误会话、越界位置、坏分段、无效目录引用均报错。没有检查点时用 Replay.read。离线回调异常直接终止回放。

实时监听器抛错后仍按原有策略隔离故障并继续交付，失败帧和之后的自动整帧确认停止，`checkpointBlocked` 变为 true。告警后从最后已提交位置离线重放，按稳定键与已写记录核对。队列超限、录制失败仍进入 FAILED。受控恢复需要新的客户端和空目录，不能覆盖旧会话。断网期间平台未下发的消息、未打开录制或尚未成功写盘的数据无法通过本地回放补回。

`client.metrics()` 为实例累计的不可变快照。区分入站帧、出站帧、字节、推送、未知 URI、礼物广播、成功投影和失败、守护入场与业务通知、超粉主通知与辅助证据。还包括最近协议响应、心跳、消息和业务时间，任务队列及字节容量、峰值、耗时和溢出，连接重试、断线时长、最近成功目录、刷新统计、已录制帧数、raw 字节和写入故障。时间字符串为 UTC。断线从曾经注册成功的连接丢失算到下一次注册成功或停止，不把首次连接失败当作掉线。最近成功的目录指标跨连接保留供排障，礼物只使用当前连接的目录。

采集 Demo 在 `rooms.<房间号>.sdkMetrics` 中发布该快照。原有 `gifts` 继续表示看到的广播数。检查点被阻断后控制器报告 `checkpoint_blocked_<房间号>`，不会强杀存活进程或跳过用户停止意图。
