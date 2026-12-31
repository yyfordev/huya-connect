# 源码示例和 Windows 采集器

使用 JDK 17、Maven 和 PowerShell 7，在仓库根目录执行。只需要 Maven 依赖时请先看[快速开始](../README.md)。下面的房间命令会访问虎牙，离线验收可直接执行 `mvn -f examples/quickstart/pom.xml compile exec:java`。

## 单房间 SDK 示例

```powershell
# 独立SDK示例：省略OutputDirectory则不写盘；DurationSeconds=0持续运行
.\run-sdk.ps1 -Room 1995 -PresenterUid 2272316519 -DurationSeconds 120 -OutputDirectory captures/sdk-session
# 527988 的历史下播页曾指向其他 UID，显式固定已核实的目标
.\run-sdk.ps1 -Room 527988 -PresenterUid 1199568157971 -DurationSeconds 120
.\run-sdk.ps1 -ReplayDirectory captures/sdk-session
```

示例支持 Ctrl+C；开启录制时也可在录制目录创建 `STOP` 文件。相对输出路径按仓库根目录解析。新 SDK 示例和旧 Demo 的运行脚本彼此独立。

## 持续采集两个指定房间

`collector-demo` 是单独依赖SDK的Java应用，固定采集1995（主播UID `2272316519`）和527988（童锦程【798】，主播UID `1199568157971`）。798是标识，不作为房间号发起连接。示例使用固定目标，不会将推荐页中的其他主播设为目标。

在本仓库根目录使用PowerShell：

```powershell
# 构建并后台启动；重复start返回已有实例，不重复采集
.\collector-demo.ps1 start
# 查看状态、即时健康检查（失败时退出码2）
.\collector-demo.ps1 status
.\collector-demo.ps1 healthcheck
# 运行一次每小时监测使用的检查，保存记录并按条件恢复意外退出
.\collector-demo.ps1 monitor
# 为已有采集附加独立守护，不重启采集；start也会自动附加
.\collector-demo.ps1 watchdog
# 正常停止并保留停止意图，每小时监测不会重新拉起
.\collector-demo.ps1 stop
```

默认目录为 `captures/sdk-demo-independent`，可用 `-DataDirectory` 指定独立目录。原 `captures/sdk-demo` 在重叠采集验证后退役，保留历史文件和STOP标志，不再作为默认启动或监测目录。启动通过Windows WMI独立入口创建隐藏宿主，并验证进程不属于Windows Job；单纯隐藏窗口不足以脱离启动宿主的生命周期。独立运行包使Maven后续构建或清理不影响已启动进程。SDK负责网络保活、重连和所有原始报文录制；应用每2秒更新原子状态快照，并持有目录进程锁防止重复写入。创建根目录的 `STOP` 文件也可以请求正常停止；显式再次执行 `start` 会清除旧停止标志并创建新会话。

0.1.3 每次人工启动都让 Maven 在同一次构建中把运行依赖写入新目录。脚本按父 POM 版本选取宿主 JAR，检查 SDK、宿主和 Jackson 的类与制品信息，拒绝混版、重复和缺包。自动恢复只复用原部署的同版宿主与 SDK，不升级运行包。恢复过程会在获取启动锁后和准备好运行包后复查停止意图，绝不清除全局停止文件。宿主创建客户端前也会检查该文件。

单房间停采时，在数据根目录写入 `STOP-527988` 或 `STOP-1995`。宿主关闭对应房间，后续启动会跳过该房间，监测也会跳过其数据增长检查。全局 `start` 保留这些标记。恢复单房间需移除对应标记并重新启动宿主。

0.1.3 提供两项不连接直播间的控制脚本测试。

```powershell
.\tests\collector-demo-selfcheck.ps1
.\tests\collector-runtime-selfcheck.ps1
```


状态文件替换遇到Windows文件占用时，先在1秒内重试；仍被拒绝则保留上次完整状态、记录警告并在下一轮继续发布，不再因此关闭两个房间。持续失败仍由监测的 `stale_status` 告警；恢复后公布 `statusWriteFailures` 和最近失败时间。原始录制失败、SDK致命错误和磁盘不足仍停止采集，不按网络故障重试。

```text
captures/sdk-demo-independent/
  status.json                  当前进程身份、固定目标、注册状态、协议/写盘时间和计数
  monitor-last-check.json      最近一次监测、同会话增量、恢复动作及通知类型
  launch.json                 已部署运行包位置和启动进程信息
  watchdog.json               独立守护的身份、心跳和恢复次数
  watchdog-events.ndjson      退出、已观察退出码及恢复事件
  supervisor/<启动标识>/     守护代码快照及日志
  diagnostics/               重启前状态和诊断，不覆盖旧raw
  collector.lock              Java实例持有的目录锁
  runtime/<启动标识>/          独立JAR和stdout/stderr日志
  runs/<UTC时间-随机标识>/
    1995/raw-*.ndjson          完整原文，按64MiB分段
    1995/events.ndjson         派生协议和业务事件
    1995/recording-summary.json 录制关闭时写入的分段数和记录数
    527988/raw-*.ndjson
    527988/events.ndjson
    527988/recording-summary.json
```

目录名时间为UTC；每条记录保留UTC时间。状态只含运行指标，不包含弹幕、昵称或原始载荷。`gifts`等计数表示观察到的广播次数，不自动业务去重，不是购买笔数或收益。原始和派生文件会持续增长，不自动删除历史数据。

健康检查同时验证PID、创建时间、Java入口和数据目录身份、两房间核心注册RUNNING、100秒内有效协议响应与SDK完成写入的回调，以及实际打开文件句柄读出的文件字节数。Windows上写入中的文件，其目录枚举大小和修改时间可能滞后，不能据此误报零字节；PowerShell解析状态时也会保留UTC时间字符串，避免UTC时间被当作本地时间。监测按同会话比较文件字节增长；没有弹幕或下播不影响20/21保活健康判断。解析错误单列数据质量信息。

磁盘低于2GiB警告，低于512MiB或任一SDK出现致命错误时停止当前Demo，不删除原文。独立守护每2秒检查，仅在进程已意外退出、没有主动停止标志/原因、没有明确SDK或存储致命错误且磁盘足够时，复用已部署运行包恢复；不自动编译当前源代码，也不依赖Codex打开。活进程失联、身份不明或停止超时需要处理，控制脚本不会按名称批量结束Java或强制删除数据。SIGINT/JVM正常关闭保守记录为 `shutdown_signal` 并尊重停止；没有安装开机启动服务。

监测命令每次执行一次检查。如需定期检查，可用 Windows 任务计划程序调度它。SDK 故障和磁盘不足需要分别排查。检查点被阻断时请保留原文，按[消费恢复说明](sdk-business.md)处理。

## 旧版 OrdinaryRoad 示例

这是一个**只读**的 Java demo：不需要虎牙账号 Cookie 或开放平台 `appId`，连接指定房间并保存匿名 WebSocket 收到的应用数据帧，同时把已认识的弹幕、礼物和其他命令写成便于查看的 JSON Lines 文件。旧版依赖 OrdinaryRoad 的 live-chat-client-huya 1.2.0。如果本地 Maven 仓库尚无该依赖，请使用 `-ReferenceProject` 指向对应的 OrdinaryRoad 源码目录。

### 运行

确认参考依赖后，在 PowerShell 中运行以下命令。

```powershell
.\run.ps1 -Room 1995
```

默认持续运行，输出目录会打印在终端，通常是 `captures/1995-<UTC时间>`。也可以指定输出和运行时长：

```powershell
.\run.ps1 -Room 1995 -OutputDirectory captures/my-session -DurationSeconds 120
```

在前台按 `Ctrl+C` 停止。后台运行时，在采集目录创建名为 `STOP` 的空文件，程序会在约一秒内结束：

```powershell
New-Item -ItemType File -Path 'captures/my-session/STOP'
```

`run.ps1` 在本机 Maven 仓库缺少参考项目依赖时，会先安装其虎牙模块；该项目的 Javadoc 含非标准 `@date` 标签，因此安装时跳过 Javadoc 生成。采集程序不会发送弹幕或礼物。

### 输出

| 文件 | 内容 |
| --- | --- |
| `raw-0001.ndjson`、`raw-0002.ndjson`… | 到达应用解码器前和客户端写出的 WebSocket 数据帧。载荷以 Base64 保存，含时间、房间号、连续序号、`direction`（`in` / `out`）、帧类型、字节数。原始帧按约 64 MiB 分文件。 |
| `events.ndjson` | 已解析的弹幕、礼物、其他命令、未知命令、解码错误、连接及会话事件。`rawSequence` 指向事件生成时最后保存的原始帧。 |
| `headline-board.ndjson` | 可选的“上头条”留言板只读快照。每行含查询时间、已解析的留言 ID、正文和支付原值，以及完整 WUP 请求/响应的 Base64。需单独运行 `run-board.ps1`。 |
| `recovered-gifts.ndjson` | 对旧版采集中的 `decode_error` 原始帧补做基础礼物解析；使用 `run-recover.ps1` 生成，不覆盖原始文件。 |

原始帧能用于日后补充未知消息协议；`events.ndjson` 中的 `payTotalRaw` 只是协议原值，**不是主播实际收入**。当前参考项目只对普通弹幕和 `6501` 送礼消息提供明确解析，守护、贵族购买和“上头条”付费留言仍需要进一步分析原始数据与实播样本。`unknown_command` 不意味着数据丢失，其对应原始帧已保存。参考项目在部分礼物帧上会发生 Tars 字段类型不匹配；demo 对此尝试只读取稳定的基础礼物字段，并将结果写成 `gift_recovered`（`decodeMode: partial`）。仍无法恢复的帧会写成 `decode_error`，完整 Base64 始终保留。

文件会包含观众昵称、弹幕等公开房间互动信息，且持续运行会增长磁盘占用。`captures/` 已被 Git 忽略；分享数据前可先压缩所需会话目录并检查是否需要去标识化。新会话请使用新的输出目录。

### “上头条”留言板快照

网页 WebSocket 的 `2001314` 只提示留言板发生变化，不直接包含留言正文。可在**另一个终端**用同一房间和采集目录运行辅助查询，示例每 15 秒抓取一次：

```powershell
.\run-board.ps1 -Room 527988 -OutputDirectory captures/my-session -DurationSeconds 3600 -IntervalSeconds 15
```

每次快照都会保留完整 WUP 响应，以便重新解析；同一 `messageId` 会在展示期内重复出现，分析时应按 ID 去重。这个辅助查询依据第三方公开协议实现推导，和 WebSocket 采集一样需要真实房间样本验证。当前请求每次最多读取留言板前 10 条，不应把快照条数当作房间历史留言总数。

### 恢复旧采集中的礼物

旧版会话中的 `decode_error` 仍可从原始帧恢复基础礼物字段。对**已结束**的采集目录运行：

```powershell
.\run-recover.ps1 -CaptureDirectory captures/old-session
```

结果写到 `recovered-gifts.ndjson`，仅包含部分可读字段；与 `events.ndjson` 中的 `gift` 合并分析时，按 `rawSequence` 去重。新的修复版采集会直接把容错结果写为 `gift_recovered`，无需再执行这一步。

### 初步核对

```powershell
$events = Get-Content 'captures/my-session/events.ndjson' | ConvertFrom-Json
$events | Group-Object type | Select-Object Name,Count
$events | Where-Object type -eq 'gift' | Group-Object { $_.data.giftName } | Select-Object Name,Count
```
