# 虎牙 SDK 业务采集与恢复

适用于正式版 `io.github.wujiiii:huya-connect-sdk:0.1.3`，JDK 17。直播订阅仍为匿名只读。SDK 不连接业务数据库，不发送弹幕，不处理金库、导播、租户倍率或平台活动计分。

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

## 4. 标准价值

调用 `HuyaValuation.evaluate(event, targetUid, additionalInputIds)` 得到状态、原因和可空的 `BigDecimal valueYuan`。只有 ELIGIBLE 有值。EXCLUDED 表示明确排除，PENDING 表示证据不足或冲突待核，UNPRICED 表示只采集。调用前先在收据层去重，同键冲突即使单条判断合格也要隔离。这里的数值用于业务判断，无法证明用户现金实付或主播实际到账。

| 类型 | 处理 |
| --- | --- |
| 普通礼物、头条对应的实际礼物、最终送出的奖品 | 匹配收礼 UID、稳定消息 ID、赠送者、有效目录及明确类型 1/2。对正金额校验单价 × 本包数量，匹配后每条取 `payTotalRaw / 100` 一次。零金额排除，缺失、负值、数量异常或价差待核。 |
| 玩法投入 | 已确认的上上签 20261、吉运签 33373 以及调用方提供的额外投入 ID 全部排除。调用方按事件时点维护其余产品清单。未知类型和类型 3 不自动计价。不要将活动投入、中奖展示、背包到账和最终送礼四次累计。 |
| 守护 | 仅 1020001，eNoticeType=0、iOpType=1 或 2，新增天数为正。初爱 0 为 300，超级 2 为 1314，至尊 3 为 9999。按 `标准价 × iOpenDays ÷ 30` 精确计算，先乘后除，不做整数月截断，不按等级差倍增。60 天超级为 2628，15 天至尊为 4999.5。入场排除，未知操作、类型和异常天数待核。 |
| 普通超粉、Plus | 所有来源均为 UNPRICED，不推测付费月数、赠送月份或实付金额。 |
| 爵位、其他通知 | 不参与估值。使用礼物券实际送出的礼物仍走 6501。 |

`guardian.standardValueYuan()` 只是按产品、操作和天数计算的标准值，也会出现在派生记录中。需要归属与稳定标识判断时必须使用 evaluate。礼物判断不依据特定活动计划，不用组号、连击最大值或目录价格补齐金额。调用方未提供完整玩法投入清单时，目录类型本身不足以保证覆盖所有新活动。

## 5. 超粉证据

`onSuperFan` 中，2001231 按可见文案识别普通或 Plus，多个终端展示版本合并为同一条通知。昵称、图标仅供展示，不反查 UID。10079 是辅助提示，6245 是身份状态，保留操作、类型、标志和到期原值。统计公屏通知时使用 `primaryNotice()`，不要再叠加这两类证据。开通文案可能对应续费，`hint()` 仅表示文字线索。通用富文本、超粉虎粮、关注人数和入场标识不能代替购买证明。

## 6. 可靠消费与运行指标

消费成功后，在持久化业务效果的同一事务保存检查点。帧内处理完某条业务消息可保存 `gift.position()`，不要在先到的通用 Message 回调中提前确认。整帧消费者可以使用 `onFrameComplete` 提供的 `itemIndex=-1` 位置。下游另有异步队列时，入队并不证明已提交，须由实际写库端推进连续检查点。

```java
long deliveredFrames = Replay.readAfter(directory, committedPosition, listener);
```

该方法校验前缀并重建目录，从检查点后一项开始交付。恢复的首帧若只剩部分项目，会跳过已经交付的原始帧回调、命令和旧项，后续事件仍能通过 raw() 取得原文。返回包含新交付的帧数。错误会话、越界位置、坏分段、无效目录引用均报错。没有检查点时用 Replay.read。离线回调异常直接终止回放。

实时监听器抛错后仍按原有策略隔离故障并继续交付，失败帧和之后的自动整帧确认停止，`checkpointBlocked` 变为 true。告警后从最后已提交位置离线重放，按稳定键与已写记录核对。队列超限、录制失败仍进入 FAILED。受控恢复需要新的客户端和空目录，不能覆盖旧会话。断网期间平台未下发的消息、未打开录制或尚未成功写盘的数据无法通过本地回放补回。

`client.metrics()` 为实例累计的不可变快照。区分入站帧、出站帧、字节、推送、未知 URI、礼物广播、成功投影和失败、守护入场与业务通知、超粉主通知与辅助证据。还包括最近协议响应、心跳、消息和业务时间，任务队列及字节容量、峰值、耗时和溢出，连接重试、断线时长、最近成功目录、刷新统计、已录制帧数、raw 字节和写入故障。时间字符串为 UTC。断线从曾经注册成功的连接丢失算到下一次注册成功或停止，不把首次连接失败当作掉线。最近成功的目录指标跨连接保留供排障，礼物只使用当前连接的目录。

采集 Demo 在 `rooms.<房间号>.sdkMetrics` 中发布该快照。原有 `gifts` 继续表示看到的广播数。检查点被阻断后控制器报告 `checkpoint_blocked_<房间号>`，不会强杀存活进程或跳过用户停止意图。
