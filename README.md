# Huya Connect SDK

Java 17 的虎牙公开直播间只读客户端。可以接收弹幕、礼物、守护、超粉和开播通知，查询房间指标，录制原始消息并从检查点回放。一个客户端对应一个房间。默认不写盘，不需要账号 Cookie、浏览器或视频播放器。

**0.1.4** · [Maven Central](https://central.sonatype.com/artifact/io.github.wujiiii/huya-connect-sdk/0.1.4) · [API 参考](docs/sdk-api.md) · [Javadoc](https://javadoc.io/doc/io.github.wujiiii/huya-connect-sdk/0.1.4/index.html) · [发行说明](https://github.com/yyfordev/huya-connect/releases/tag/v0.1.4) · [Apache-2.0](LICENSE)

## 引入依赖

使用 JDK 17 或更高版本。Maven Central 坐标为 `io.github.wujiiii:huya-connect-sdk:0.1.4`，Java 包名为 `dev.huya.connect.sdk`。HTTP 和 WebSocket 使用 JDK，运行时第三方依赖仅为 Jackson。无需安装 OrdinaryRoad 或配置日志绑定。

### Maven

```xml
<dependency>
    <groupId>io.github.wujiiii</groupId>
    <artifactId>huya-connect-sdk</artifactId>
    <version>0.1.4</version>
</dependency>
```

### Gradle Kotlin DSL

```kotlin
repositories { mavenCentral() }
dependencies { implementation("io.github.wujiiii:huya-connect-sdk:0.1.4") }
```

## 用一分钟验证依赖

[独立 Maven 示例](examples/quickstart/pom.xml) 直接依赖 Central 制品。它把一条合成礼物和一条守护通知放进同一帧，临时录制后离线回放，再从第一条消息后恢复。首次运行 Maven 需要联网下载依赖，示例不会连接直播间。

在仓库根目录执行以下命令，也可以只复制 `examples/quickstart` 目录，在其中运行 `mvn compile exec:java`。

```shell
mvn -f examples/quickstart/pom.xml compile exec:java
```

看到 `OK frames=1 items=2 resumed=1` 即表示类型回调、玩法投入排除、守护证据核算和帧内恢复成功。[示例源码](examples/quickstart/src/main/java/example/Quickstart.java) 使用公开 API，可直接调试。

## 接收实时礼物

下例会访问虎牙，运行 60 秒后关闭。将 `WatchRoom.java` 放在已添加依赖的项目中，运行时依次传入房间号和**已核实的主播 UID**。如果需要等待下播中的主播开播，请务必提供 UID。

```java
import dev.huya.connect.sdk.*;
import java.util.concurrent.TimeUnit;

public final class WatchRoom {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Usage: WatchRoom ROOM PRESENTER_UID");
        String roomId = args[0], uid = args[1];
        var listener = new HuyaListener() {
            @Override public void onGift(HuyaEvent.Gift gift) {
                if (!uid.equals(gift.presenterUid())) return;
                System.out.printf("gift=%s count=%s raw=%s index=%d%n",
                        gift.giftId(), gift.count(), gift.payTotalRaw(), gift.itemIndex());
            }
            @Override public void onDecodeError(HuyaEvent.DecodeError error) {
                System.err.println("Decode stage " + error.stage());
            }
            @Override public void onError(Throwable error) {
                System.err.println(error.getClass().getSimpleName());
            }
        };
        try (var client = HuyaClient.builder(roomId).presenterUid(uid).listener(listener).build()) {
            client.start().get(60, TimeUnit.SECONDS);
            var fans = client.refreshFanClubMembers().get(15, TimeUnit.SECONDS);
            if (fans.successful()) System.out.println("Fan club members " + fans.value());
            TimeUnit.SECONDS.sleep(60);
            System.out.println(client.metrics());
        }
    }
}
```

`start()` 在核心组注册完成时返回成功，房间查询随后独立完成。调用方等待超时后，客户端仍可能重试，使用 try-with-resources 可以确保退出时关闭。回调按房间顺序执行，请将耗时工作交给有容量限制的业务队列。

## 从 0.1.3 升级

1. 将依赖升级到 `0.1.4`，检查对 `HuyaValuation.Reason` 的穷举分支。旧版超粉只采集，新版 `evaluate` 会给主通知提供标准暂估。需要逐笔核验时使用 `evaluateMembership`。
2. 历史回放请保留原判断并按收据键更新。类型 3、免费礼物及已知玩法投入统一排除。AI 扩展验价通过后可在目录缺失时估值。
3. 单路连击还原需要显式复用 `HuyaGiftComboTracker`。使用带符号的金额增量时，避免叠加原来的单条金额。

### 从 0.1.2 或更早版本升级时还需注意

1. 将依赖版本改为 `0.1.4`。只传房间号时，自动解析会拒绝下播、回放、重定向和身份冲突页面。已有明确目标的应用请使用 `presenterUid`。
2. 现有 `onEvent` 覆写继续接管总入口。希望使用专用回调时，可以移除总入口，或在其中调用一次 `HuyaListener.super.onEvent(event)`。同一推送的 `Message` 与业务事件只统计一次。
3. 以 `sessionId + rawSequence + itemIndex` 定位原文。一个帧可包含多条礼物。跨会话比较使用业务键和单条载荷摘要，不按帧号或连击号去重。
4. 读取 NDJSON 时允许新增字段与 `SuperFan` 类型，保留完整分段及关闭时的摘要文件。新版会拒绝缺段、重复序号及会话混入。旧版无摘要的完整录制仍可读。
5. 单条入站消息上限为 64 MiB，JCE 解析上限为 16 MiB。默认回调队列最多等待 256 个任务，排队和执行中的载荷合计受 128 MiB 预算约束。超限进入 `FAILED`，应先排查阻塞再从已提交位置恢复。

## 按任务查阅

| 目标 | 入口 |
| --- | --- |
| 查方法、参数、返回值和异常 | [Java API 参考](docs/sdk-api.md) |
| 连接、重连、异步查询、限额与录制 | [客户端使用指南](docs/sdk-client.md) |
| 礼物归属、守护天数、超粉、目录与幂等处理 | [业务采集与恢复](docs/sdk-business.md) |
| 单路连击的数量还原、迟到回填和缺口估值 | [HuyaGiftComboTracker](docs/sdk-business.md#单路连击还原) |
| 运行脚本、Windows 双房间 Demo、旧版工具 | [示例与运行维护](docs/sdk-demos.md) |
| 查看验证范围和资源开销 | [业务验收](docs/sdk-business-validation.md) · [大消息测试](docs/sdk-resources.md) · [房间查询验证](docs/sdk-room-queries.md) |
| 从源码打包 | [发布流程](docs/publishing.md) |

## 从源码构建

在根目录执行 `mvn -pl sdk -am verify` 可独立验证并打包 SDK。需要本地安装父 POM 和 SDK 时使用 `mvn -pl sdk -am install`。全仓 `mvn verify` 还会构建两个 Demo，其中 `legacy-demo` 需要原有 OrdinaryRoad 依赖。

## 使用边界

请遵守平台规则及隐私要求。原始录制可能包含观众资料，分享前应脱敏。断线期间未收到的消息无法靠本地回放补齐。SDK 不发送弹幕或礼物，不执行自动入账。协议金额与业务标准价值均不能证明实际付款或主播结算。

**0.1.4 核算规则**　`HuyaValuation.evaluate` 排除目录类型 3、已知玩法投入和零金额礼物，单独核算实际送出的奖励。普通和 AI 礼物通过验价后统一按 `payTotalRaw ÷ 100` 计入一次。`iPayType` 仅用于统计与异常监控，可通过 `client.giftPaymentMetrics()` 查看。普通超粉和 Plus 主通知分别按 6 元和 30 元暂估。

需要区分赠送、付费月数、扭蛋奖档和守护优惠时，用 `HuyaValuation.evaluateMembership` 结合逐笔核实的外部证据重新估值。缺证待核，按同一收据替换原估值。SDK 不自动查询中奖记录或榜单。详见[权益核算与去重](docs/sdk-business.md#5-超粉与守护权益核算)。

单路采集可在 `onGift` 中复用一个 `HuyaGiftComboTracker`，分别累计 `quantityDelta()` 和带符号的 `valueDeltaYuan()`。首部和内部缺口按组号顺序中紧随其后的广播核算，迟到的广播可以冲回此前估值。`valuation().valueYuan()` 仍只含已收到的单条金额，不能与合并增量叠加。
