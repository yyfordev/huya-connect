# 连接、查询与录制

[快速开始](../README.md) · [API 索引](sdk-api.md) · [业务事件与恢复](sdk-business.md)

## 房间身份与生命周期

一个实例负责一个房间；多个房间创建多个实例。`start()` 幂等，首次核心组 ACK=0 才完成；网络错误会在后台退避重试，调用方的 `get` 超时不会自动关闭客户端。客户端关闭后不能重启，未完成的启动请求会异常结束。`status()` 返回不可变状态快照；启动 future 的用户续接任务在公共异步线程执行，不阻塞协议保活。

房间号和主播 UID 是不同标识。显式指定 `presenterUid` 时，SDK 信任调用方已核实的 UID 并直接订阅。长期跟踪指定主播、下播等待和回放期间请采用这种方式。SDK 不内置房间映射。

仅传房间号时，0.1.3 只接受未发生重定向、明确开播且非回放的公开页面。资料、房间和播放器中的房间号必须一致，资料和播放器中的主播 UID、房间与播放器中的有效场次 ID 也须分别一致。推荐、信息缺失或冲突时不订阅，客户端报告错误并退避重试，`start()` 会继续等待。成功后 UID 在实例内固定。网页内部一致性只能确认当次页面指向的主播，无法证明历史上该房间一直属于某个特定主播。

`onRawFrame` 提供完整 WS 应用消息；`onEvent` 提供命令、消息、快照、常用业务模型和解析错误。每个推送先交付一个 `HuyaEvent.Message`，识别出常用业务后再交付一个对应的 `Business` 事件，两者代表同一个推送，不能一起重复计数。统一消息包含 URI、分组、messageId、载荷 Base64、通用 JCE 和已知字段；`raw()` 包含时间、连接、会话与原始序号。

常用模型为 `Danmu`、`Gift`、`Entry`、`Guardian`、`SuperFan`、`Live`。可以直接覆写 `onGift`、`onGuardian` 或 `onSuperFan`。覆写总入口 `onEvent` 后，如需继续分派，调用一次 `HuyaListener.super.onEvent(event)`。其余 URI 和未知命令也会交付。缺失金额与数量保留 null。用户、房间和消息 ID 按无符号十进制字符串表示，`Gift.giftId()` 沿用可空 Long。原始 JCE 保持有符号整数，具名的 `lPayTotal` 可读取完整 64 位数值。

URI 3102 的消息体使用 JSON，SDK在统一 `Message` 中将它命名为 `SubscribeCountNotice`，`fields()` 提供 `pid`（主播UID字符串）和 `subscribe_count`（关注人数整数），`jce()` 为空。它不是礼物、付费订阅或收益消息。这里只为该已核对URI选择JSON解析，其它URI仍沿用JCE；缺字段、非法数值、重复JSON键、尾随内容或超出资源限制仍报告错误并保留原始载荷。

核心组和辅助组分别按请求 ID 确认。核心组注册完成后自动查询活动横幅（请求100）和全量资源目录（请求101），结果以独立 `Snapshot` 事件交付，包含请求标识、函数名、返回码（若结构含该字段）、WUP头、属性和响应 JCE。辅助组注册失败独立报告；它的 ACK 不代表核心组成功。重连会重新注册与初始化，不补发离线期间的历史消息。

## 回调、错误和停止

### 重连诊断（0.1.2新增）

`HuyaListener.onConnectionDiagnostic(HuyaConnectionDiagnostic)`，每次自动重连交付一次脱敏诊断：房间/主播UID、旧连接ID、ISO-8601 UTC时间、零起点端点序号、触发阶段、可空WebSocket关闭码、最多8层异常类型、最近有效协议响应/20→21保活响应距故障的毫秒数及重试等待毫秒数。未收到保活响应时对应间隔为null。端点序号对应配置顺序，默认0为 `wsapi.huya.com`、1为 `cdnws.api.huya.com`；每次连接尝试轮换端点，稳定运行后的退避重置不再影响轮换。

```java
@Override public void onConnectionDiagnostic(HuyaConnectionDiagnostic diagnostic) {
    System.out.println(diagnostic); // 仅脱敏元数据；不要在这里输出原始报文
}
```

诊断不含连接URL、查询参数、异常消息原文或服务器关闭原因原文。`onError`保留真实异常的cause，应用自行处理时应脱敏。该回调使用既有顺序回调队列，应快速返回。Collector Demo每2秒发布的 `status.json` 在各房间的 `connectionDiagnostics` 中保留最近32次诊断，即使恢复RUNNING仍保留，超出32次淘汰最旧项；它是当前进程的有界诊断窗口，不是跨进程永久审计日志。进程在下一次状态写盘前退出时，最新记录可能尚未落盘。

该回调与端点轮换修复自 **0.1.2** 提供，0.1.1及之前版本不包含。构建不会替换独立运行包；正在运行的采集需后续安排升级才会获得这些诊断。重连仍无法补发断线期间的历史消息，也不能保证消除服务端断开或网络故障。

回调按房间顺序在该实例的独立线程执行；保活、注册和重连不等待业务回调。默认缓冲256个交付任务，可用 `callbackCapacity(int)` 调整。回调应快速返回，耗时业务应自行交给业务队列。回调抛出的异常交给 `onError`，后续事件继续交付；`onError` 自身抛错会被隔离，避免递归。

### 消息与回调资源限制（0.1.3）

每个客户端独立设置。下例使用默认值，按实际流量分配内存，不预先占用所列容量。

```java
try (HuyaClient client = HuyaClient.builder(roomId)
        .presenterUid(verifiedPresenterUid)
        .maxMessageBytes(64 * 1024 * 1024)
        .callbackCapacity(256)
        .callbackByteCapacity(128L * 1024 * 1024)
        .listener(listener)
        .build()) {
    client.start().get(60, TimeUnit.SECONDS);
    // 在此处保持业务进程运行，退出 try 块会关闭客户端。
}
```

- `maxMessageBytes(int)` 限制单条入站消息，范围为 1 字节至 64 MiB。分片合计，文本按 UTF-8 字节计数。超过限制会停止实例，不交付截断消息。完成组装、超限和断线时都会释放分片数组。
- `callbackCapacity(int)` 限制等待执行的任务数。每条消息的原始帧和派生事件共用一个任务。状态和错误通知也占用任务名额。
- `callbackByteCapacity(long)` 额外限制排队中和执行中的原始载荷总字节数，入站和出站共同计数，一条消息只计算一次。回调结束或抛错后归还预算。Base64 文本、派生对象、组装中的分片和调用方自行保留的引用另占内存。配置时应给保活、查询和业务峰值留出余量。

任一回调限制超出时实例进入 `FAILED`。录制已开启时，触发回调溢出的完整帧和派生事件在入队前已写盘。离线回放不使用异步回调预算，仍可读取 64 MiB 的原始消息。资源对比和复测方法见[离线资源测试](sdk-resources.md)。

缓冲溢出或录制失败会停止当前实例，状态变为 `FAILED`，不静默丢弃后继续假装健康。队列已有回调排空后交付最终错误和状态；业务回调一直阻塞时，最终通知也会等待，`status()` 可立即查看故障。`close()` 幂等，关闭网络与录制，并在非回调线程最多等待5秒排空回调；回调中关闭不会等待自身。所有自有线程均为后台线程，业务进程需要自行保持运行。

网络断连、核心注册拒绝或30秒未确认、90秒无有效协议响应会重试；30秒保活，两个公开端点轮换，指数退避最多60秒并附加少量抖动。SDK 不开放任意协议发送接口。

## 可选录制和离线回放

builder 增加 `.recording(Path.of("captures/new-session"))` 即可录制。必须使用空目录，已有会话不会被覆盖。`raw-*.ndjson` 按64 MiB分段，每行保留完整 Base64、SHA-256、字节数、会话、连接和序号；`events.ndjson` 中派生事件引用相同原始序号。原文写入并 flush 后才解码，派生记录完成后才交付回调。flush 不等于断电持久保证。为限制异常报文资源，WS应用消息最多64 MiB，JCE派生解析最多16 MiB、32层、10万个容器项、25万个节点；超出WS上限明确失败，超出解析上限仍保留已接收原文并交付解析错误。

```java
long frames = Replay.read(Path.of("captures/new-session"), listener);
```

回放同步运行在调用方线程，支持 SDK 新格式和旧 Demo 的 `raw-*.ndjson`；核对已有字节数和哈希，不访问网络、不修改输入。回放中的回调异常直接终止回放并报告异常，不使用实时客户端的异步隔离策略。`out` 原文记录提交发送的应用载荷；发送失败另行报告，不证明服务器已收到。原始文件可能包含公开观众资料，分享前另做脱敏。

0.1.3 流式写入原文和事件，按数字排序分段，在交付第一条记录前检查分段从 1 开始且连续、不重复。回放按 JSON 字段读取，每行在交付前检查房间、会话、从 1 递增的原始序号及载荷证据，重连允许更换连接 ID。完整的 64 MiB 二进制消息可以回放，超出 JCE 上限仍会收到原文和解析错误。旧版和新版 NDJSON 的字段保持不变。新版原文把 `byteLength` 放在 `base64` 前面，读取方应按字段名取值。

录制关闭时生成 `recording-summary.json`，包含 `segments` 和 `frames`。保留该文件可以检测尾段或尾行整体缺失。旧录制或异常中断可能没有摘要，回放仍检查现存数据，无法证明末尾完整。截取的会话片段若缺首段或起始序号不为 1，完整回放会报错。逐行检查失败前可能已有回调，业务应在 `Replay.read` 成功返回后再确认整批导入。

旧 Demo 若将消息拆成 `ContinuationWebSocketFrame` 保存，其旧格式没有记录结束碎片标志，无法可靠重组；回放仍交付每段原文并明确报告解析限制。新 SDK 在接收端先组装完整消息，不受此旧格式限制。

## 房间数据查询

以下片段使用已核实的主播 UID 和监听器，giftId 为十进制字符串。需要导入 dev.huya.connect.sdk 包下的类型以及 java.util.concurrent.TimeUnit。

核心组注册成功后，SDK自动执行以下查询；每次重连重新查询。`start()`仍只等待核心组注册，不等待这些查询完成。

| 方法 | 结果口径 |
| --- | --- |
| `refreshFanClubMembers()` | `getFansScoreRankPanel.lTotalFansNum`：主播粉丝团成员总数，不是榜单长度或在线人数 |
| `refreshGuardianCount()` | `getGuardianCount.iCount`：当前有效守护总数，后续URI6249以iCount整体替换，不累加开通通知 |
| `refreshFollowerCount()` | 匿名只读HTTP关注人数查询，不等待URI3102；后续3102整体替换缓存 |
| `refreshLiveStatus()` | `getLivingInfo`：直播/未播/未知、回放标记、场次ID及开播时间原值 |
| `refreshGiftCatalog()` | 复用`getResourceInfo`完整资源响应，解析礼物ID、iPropsType、名称和目录价格原值；不重复发初始化目录请求 |

这些方法均返回`CompletableFuture<HuyaQueryResult<T>>`，同一连接上同类查询同时进行时复用在途请求。默认10秒超时，可用builder的`queryTimeout(Duration)`调整；查询失败不会导致SDK为了查询而重连，也不会阻塞实时接收。future续接任务不在SDK保活/控制线程完成，但耗时业务仍应自行使用业务执行器。

```java
try (HuyaClient client = HuyaClient.builder(roomId)
        .presenterUid(verifiedPresenterUid)
        .listener(listener)
        .queryTimeout(java.time.Duration.ofSeconds(10))
        .build()) {
    client.start().get(60, TimeUnit.SECONDS);

    var fans = client.refreshFanClubMembers().get(15, TimeUnit.SECONDS);
    if (fans.successful()) {
        Long memberCount = fans.value(); // 真实0保留为0；失败/缺字段不填0
        System.out.println(memberCount);
    } else {
        System.err.println(fans.outcome() + ": " + fans.detail());
    }

    var guardians = client.refreshGuardianCount().get(15, TimeUnit.SECONDS);
    var followers = client.refreshFollowerCount().get(15, TimeUnit.SECONDS);
    if (guardians.successful()) System.out.println("当前守护总数：" + guardians.value());
    if (followers.successful()) System.out.println("关注总人数：" + followers.value());

    var live = client.refreshLiveStatus().get(15, TimeUnit.SECONDS);
    if (live.successful()) {
        System.out.println(live.value().state()); // LIVE / OFFLINE / UNKNOWN
        System.out.println(live.value().replay()); // true / false / null
        System.out.println(live.value().liveId()); // 十进制字符串；离线可能为"0"
        System.out.println(live.value().startTimeEpochSeconds()); // 原始整数秒，缺失为null
    }

    var directory = client.refreshGiftCatalog().get(15, TimeUnit.SECONDS);
    if (directory.successful()) {
        HuyaRoomInfo.GiftItem gift = directory.value().gifts().get(giftId);
        Integer propsType = gift == null ? null : gift.iPropsType(); // 未知不能当作类型0
        System.out.println(propsType);
        System.out.println(directory.receivedAt());
        System.out.println(directory.responseSha256());
        // directory.evidence()为原始HuyaEvent.Snapshot，保留请求ID、完整响应及raw()
    }
}
```

`roomInfo()`返回最近观察的不可变快照，包括`fanClubMembers`、`guardianCount`、`followerCount`、`liveStatus`和`giftCatalog`，各项均为`HuyaQueryResult`。新建、断连、重连及关闭时清为明确未知，避免把旧连接的数据当作新状态。

每个结果包含`presenterUid`、`connectionId`、`requestId`、`requestedAt`、`receivedAt`、`outcome`、`value`、`detail`、`responseSha256`和`evidence`。`SUCCESS`表示该查询值可读取；`UNKNOWN`或`FAILED`的value为null。尚无响应时receivedAt为null；requestedAt仍保留实际请求发起时间。未连接或已关闭时主动刷新直接返回UNKNOWN，不悬挂。HTTP关注数保留响应字节SHA-256，evidence为空；WUP查询保留原Snapshot。推送更新的requestId为空，evidence为原Message。

直播查询的`LiveInfo`中，`state`为`LIVE/OFFLINE/UNKNOWN`，`replay`为独立可空标志。回放不报告为LIVE；缺回放标记且协议表示正在播时，state为UNKNOWN。`liveId`保持十进制字符串，`startTimeEpochSeconds`保持协议整数秒；离线响应中的`"0"`场次ID和0开播时间原值不伪装成有效新场次，缺字段为null。实时开/下播仍读取既有Live事件的`message().fields()`，不增加重复业务事件。该查询缓存通过启动、重连或主动刷新更新。

旧连接的迟到WUP/HTTP响应不能更新新连接缓存；查询超时后的迟到响应不覆盖结果。在途查询之前已经发起、但之后收到更新的关注/守护推送时，该查询的迟到结果仍可供其future读取，但不覆盖较新的推送缓存。

目录只接受 `iRetCode=0` 且 `iAllResource=1` 的完整响应。礼物 ID 使用十进制字符串，iPropsType 缺失时为 null。保留每个礼物的原始 JCE 字段以及整份响应证据和哈希。查历史礼物时使用 `gift.catalog()`。超粉只观察已收到的通知，不查询个人订单。

## 协议来源与边界

实现参考研究项目2026-11-03的纯WS链路，随包固化 `schemas.json` 中133个 URI 和767个结构的字段映射；来源已发布脚本 SHA-256 为 `90777c1fb1fac341329b8fe596348aecc8a4ba1a8baf4be76d8d6cd1fc760372`。映射包含字段名、tag和种类，嵌套对象仍保留通用 JCE，并不声称767个结构都有完整递归业务模型。协议标识 `webh5&2611021517&websocket` 来自同批证据。编码测试与保存的官方codec样本逐字节比较；运行不读取研究项目文件。

`payTotalRaw`、数量和支付类型均为协议原值。采集层交付所有观察，调用方可显式使用 `HuyaMessageKey.compare` 和 `HuyaValuation.evaluate` 辅助判断。标准价值不能证明实际付款或主播结算，SDK 不执行入账或平台活动计分。不得将统一消息与业务事件重复累加。公开协议可能变化，平台未下发和断网期间的消息不保证完整或可补齐。
