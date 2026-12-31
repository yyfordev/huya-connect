# Huya Connect 0.1.3 发布说明

- 源码仓库为 [yyfordev/huya-connect](https://github.com/yyfordev/huya-connect)，标签为 [v0.1.3](https://github.com/yyfordev/huya-connect/tree/v0.1.3)。沿用原 Maven 命名空间和 Java 包名。
- 父 POM 为 `io.github.wujiiii:huya-connect-parent:0.1.3`，SDK 为 [io.github.wujiiii:huya-connect-sdk:0.1.3](https://central.sonatype.com/artifact/io.github.wujiiii/huya-connect-sdk/0.1.3)。业务项目只需要声明 SDK。
- 发行制品包括父 POM、SDK POM、二进制 JAR、源码 JAR、Javadoc JAR、签名及校验文件。两个 Demo 仅提供源码。许可证为 [Apache-2.0](../LICENSE)。

## 维护者检查

1. 根 POM 的 version、SCM 标签、各子模块 parent、独立示例和 README 必须指向同一正式版本。Central 已发布的版本不可覆盖。
2. 在干净的发布副本执行 `mvn -B verify`、`tests/collector-demo-selfcheck.ps1` 和 `tests/collector-runtime-selfcheck.ps1`。全仓验证需要预装旧 Demo 依赖。仅验证 SDK 用 `mvn -B -pl sdk -am verify`。
3. 在发布副本执行 `mvn -B -pl sdk -am -Pcentral clean verify`，生成源码和 Javadoc 并签名。检查 JAR 内的协议资源、许可证和五个制品的签名。仅在发布副本使用 clean，以免清除本机 target 中的历史资料。
4. 通过 Central Portal 的用户管理模式上传经过检查的发行包，或在已配置 Maven 的发布机使用 `mvn -B -pl sdk -am -Pcentral clean deploy`。二选一，避免重复上传。使用本机的 central 服务配置及签名密钥，凭据、密钥和部署记录不得进入公开仓库。
5. 等待 Central 校验通过后确认发布。将一致的公开源码提交和附注标签推送到 GitHub，发布版本说明。公开仓库排除录制、原始观众样本、运行快照和私有研究目录。单独构建不会升级或启动采集进程。

## 从公开仓库验收

把 [独立示例](../examples/quickstart) 复制到仓库外，指定一个新的 Maven 本地缓存目录。不要先执行本地 install。用 Maven 输出核对父 POM、SDK POM 和 JAR 的下载来源，再核对运行结果。

```powershell
$cache = Join-Path ([IO.Path]::GetTempPath()) ("huya-central-" + [guid]::NewGuid().ToString("N"))
mvn -B -U "-Dmaven.repo.local=$cache" compile exec:java
```

成功时示例打印 `OK frames=1 items=2 resumed=1`。检查 Central 下载的制品与发布包的 SHA-256 一致。Central 搜索页和外部 Javadoc 镜像可能晚于制品下载地址更新。
