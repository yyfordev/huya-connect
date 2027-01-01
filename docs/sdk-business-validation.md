# 业务采集离线验收

## 0.1.4 业务规则回归

执行 `mvn -B -pl sdk -am verify`，使用合成事件和本地协议测试，不连接直播间。

| 范围 | 回归测试 |
| --- | --- |
| 目录与 AI 扩展、免费礼物、支付来源监控 | [AiGiftTest](../sdk/src/test/java/dev/huya/connect/sdk/AiGiftTest.java)、[GiftPaymentTest](../sdk/src/test/java/dev/huya/connect/sdk/GiftPaymentTest.java) |
| 单路连击、首部和内部缺组、混合计价、迟到回填、容量限制 | [GiftComboTest](../sdk/src/test/java/dev/huya/connect/sdk/GiftComboTest.java) |
| 超粉标准估值、赠月、扭蛋奖档重数、守护费率与证据冲突 | [BusinessTest](../sdk/src/test/java/dev/huya/connect/sdk/BusinessTest.java)、[MembershipValuationTest](../sdk/src/test/java/dev/huya/connect/sdk/MembershipValuationTest.java) |

具体计价条件见[业务与恢复](sdk-business.md)。下文保留 0.1.3 的历史测试与资源数据。

## 0.1.3 历史验收

2026-12-31，Windows 11、Temurin 17.0.18、Jackson 2.17.2。使用工作区开发源码的隔离副本。未订阅真实直播间，未启动正式采集或连接业务数据库。

## 回归范围

| 验收项 | 覆盖证据 |
| --- | --- |
| 定位和消费 | [BusinessTest](../sdk/src/test/java/dev/huya/connect/sdk/BusinessTest.java) 检查 V1、同帧五礼物、混合 URI、坏项、缺失与零 ID、重复与冲突、原始载荷 SHA-256、64 位字段、类型专用回调和帧内断点。 |
| 业务标准价值 | 同一测试覆盖 30、60、90、15 天，等级不变、入场、未知操作、异常天数、三种守护、普通超粉和 Plus 不计价、玩法投入排除、额外 ID、冲突字段隔离。 |
| 目录与恢复 | [CatalogDeliveryTest](../sdk/src/test/java/dev/huya/connect/sdk/CatalogDeliveryTest.java) 用本机 RFC6455 服务模拟阻塞回调、刷新、未请求的响应、无效目录、换连接、十连送、零金额及价格异常。检查已录制的受理顺序、跨段恢复、失败后不越过检查点。 |
| 健康指标 | [ClientTest](../sdk/src/test/java/dev/huya/connect/sdk/ClientTest.java) 和 [ResourceLimitsTest](../sdk/src/test/java/dev/huya/connect/sdk/ResourceLimitsTest.java) 检查重连、断线时间、录制失败、回调异常与两种溢出。控制器自检检查指标透传及停止保护。 |

在额外的临时重复运行中，本机连接失败测试通过 18 次，阻塞回调与目录刷新测试通过 8 次。原断线测试在对端发完 ACK 后直接关闭连接，有时先触发关闭码 1006，而关闭回调本身不提供异常链。用已关闭的本机监听端点稳定触发连接失败，正常关闭码仍由单独测试覆盖。

## 本地历史证据

仅在内存中处理本机保留的样本，仓库不包含观众资料。以下统计与合成单元测试分开。

- 从旧礼物目录的 38 份代表性 wireFields 还原 JCE 业务载荷，38 份均匹配留存的载荷 SHA-256。套入测试推送信封后，均通过新 Gift 字段检查。这些是每种礼物的代表样本，不代表全量历史消息。
- 对 4 份留存的 2001231 业务载荷进行离线解码，识别出 3 条普通超粉、1 条 Plus，均未定价。10079 和 6245 的结构化分支使用合成回归样本，不声称所有客户端文案都能识别。
- 单份留存的 getResourceInfo 完整响应解析出 711 项。使用 60 条初爱和 2 条超级守护历史匿名记录的类型、操作、天数重建合成通知，标准值合计 20628 元。原始守护帧未逐条重放。至尊、超出 30 天和非整月按合成样本验证，不代表当次实付。

## 资源变化

对照使用 0.1.3 开发期间加入业务模型前后的两份源码。每个场景每组 3 个独立 JVM，轮换执行顺序，使用 `-Xms32m -Xmx1024m -XX:+UseG1GC`。下表给出中位数，左为改动前，右为改动后。详见 [42 条样本](sdk-business-resources.csv)。

| 负载 | 进程峰值 MiB | 经过时间 ms | CPU 时间 ms |
| --- | ---: | ---: | ---: |
| 5,000 个礼物录制 | 159.9 → 167.9 | 1026 → 986 | 3843 → 3781 |
| 5,000 个礼物回放 | 129.0 → 129.7 | 602 → 485 | 2140 → 1734 |
| 4 KiB × 1,000 普通命令录制 | 88.3 → 89.1 | 473 → 462 | 1406 → 1250 |
| 4 KiB × 1,000 普通命令回放 | 88.8 → 91.0 | 384 → 357 | 1031 → 1031 |
| 64 MiB 单帧录制 | 360.5 → 360.0 | 850 → 841 | 1437 → 1375 |
| 64 MiB 单帧回放 | 390.9 → 395.3 | 642 → 642 | 1000 → 1015 |
| 64 MiB 本地 WebSocket 分片接收并录制 | 448.9 → 449.3 | 864 → 882 | 2921 → 2765 |

礼物场景使用 1,000 帧，每帧 4 KiB、5 条不同 ID 的 6501 推送。录制和回放都断言 5,000 条 Gift，发送端构造及序列化也计入录制时间。字段扩充后，这批派生事件文件从 57,291,823 增至 60,661,823 字节，约增加 5.9%。64 MiB 场景仍验证原文保留和预期的 16 MiB JCE 上限，连接打开时 GC 后已用堆中位数为 7.2 → 7.3 MiB。短测受文件缓存、JIT 和机器负载影响，不能据此承诺生产吞吐量或长期内存上限。

复测可用 PowerShell 7 运行下面两条命令。本机源码基线保存在 Git 忽略的 `target/sdk-business-baseline-20261231`，根目录执行 Maven clean 会清除该目录。其他机器可替换成含 `sdk/src/main` 的相同版本源码副本。两组输出文件包含合成数据，应预留约 2 GiB 空间。

```powershell
.\tests\sdk-resources.ps1 -GiftOnly -BaselineDirectory .\target\sdk-business-baseline-20261231 -Runs 3
.\tests\sdk-resources.ps1 -BaselineDirectory .\target\sdk-business-baseline-20261231 -Runs 3
```
