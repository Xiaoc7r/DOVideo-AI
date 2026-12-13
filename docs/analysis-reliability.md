# 分析质量、故障演练与监控

## 证据与语义

每个结论先匹配同一时间段内声明的 ASR 或 OCR 原文。规则检查数字、单位、顺序、否定及部分方向相反的表达。非逐字结论需要 Critic 在同一次响应的 `claimChecks` 中按结论和时间戳给出唯一判定及依据。规则发现的冲突优先于模型认可。缺失或重复的核验记录会触发重试，达到轮数上限的结果保留警告。历史记录没有逐条判定时，界面会区分原 Critic 状态与当前证据评估。

| 返回字段 | 含义 |
| --- | --- |
| `citationMatchRate` | 引文能在对应来源和时段找到的比例 |
| `claimBindingRate` | 有可定位引文且未发现冲突的结论比例，包含待核验的改写 |
| `claimEvidenceSupportRate` | 规范化后与引文一致的结论比例，分母为全部结论 |
| `modelReviewedClaims` | 已经模型逐条核对的改写数量，仍可能误判 |
| `contradictedClaims`、`unverifiedClaims`、`missingClaims` | 冲突、待核验与缺少引文的结论数量 |

[配对数据](../server/src/main/resources/evaluation/claim-pairs.tsv)包含四个模式，每个模式 27 组。每组都有来源、主题、关键词、原文与错误结论。`ClaimCorpusTest` 在每组中分别输入正确原文和错误初稿，固定 Planner、Executor 和 Critic 的模型响应，验证 Agent 循环的接受、退回和第二轮纠正。还单独覆盖了非逐字改写、时间错位、否定词截断及模型错误认可。测试测量控制逻辑，不能据此推算真实用户视频的幻觉率。

在 `server` 目录执行 `./mvnw -B test -Dtest=ClaimCorpusTest` 可单独回归。需要真实推理时，在隔离环境配置模型凭据与单价，设置 `AGENT_EVALUATION_ENABLED=true` 后启动服务。原有 5 个复杂任务和 108 个配对任务会顺序运行，共 113 个。每个任务至少要经过计划、生成、审核，重试和检索会额外计费。按 `offline_mode` 查看分模式结果。任一任务未通过时进程启动失败，常规服务应保持评测开关关闭。

## 集成与恢复

在端口空闲的一次性 Linux 环境运行 `bash scripts/stack-test.sh`。依赖 Docker Compose、JDK 21、Node 22.12+、Python 3、OpenSSL、FFmpeg、Tesseract 中英文语言包。使用独立 Compose 项目和临时目录，后端 API 监听 9090，模拟推理服务监听 18997。MySQL、Redis、RocketMQ、MinIO、Qdrant 及媒体工具使用真实实现。ASR、向量生成和对话服务走本机固定响应。首次构建 MinIO 需要联网。

1. 合成带音轨的视频，检查重复分片、合并幂等、播放、下载、转写与 SSE。
2. 停止 Broker 后提交任务，确认 MySQL 持有一条待投递记录。停止后端，核对任务编号保持不变。恢复 Broker 和后端后等待补发。
3. 在第一轮注入与语音相反的发布决定并让模型返回通过。验证补检、改写、终态、执行轨迹、指标认证、向量入库、反馈、修订、追问和删除。
4. `InfrastructureSmokeTest` 在单独的临时 MySQL 库验证迁移、过期与认领竞争、台账失败回滚、旧消息隔离，另用 FFmpeg 实测时长、流信息、任务超时中止和进程名额回收。

普通构建的后端和业务层行覆盖率下限为 35% 和 40%。联合测试把打包前测试和运行中的应用合并到同一份 JaCoCo 报告，下限为 67% 和 70%。两份报告独立计算，不能相加。Actions 上传 `jacoco` 和 `full-stack-coverage`。

运行中任务以 `run_id` 标识。失败台账和删除运行记录共享 MySQL 事务，死信副本发送失败会记日志和计数。未被认领且超过总时限的任务由定时器检查，消费者等待共享内容锁最多 30 秒，服务等待上下文锁最多 5 分钟，两者都受任务剩余时长限制。媒体探测等待进程名额和实际运行共用剩余预算。超时后取消并行分支，等待退出再释放临时空间。故障后先检查消息路由、运行记录与失败台账，确认依赖已恢复再通过管理员入口重放。重复投递仍然可能发生。第三方调用超时后的实际扣费需对照供应商账单。

## 资源与成本

- `MEDIA_MAX_FRAMES` 取 1 至 5000，默认 5000。抽帧分辨率限制在 1920×1080 内，保留宽高比。每个实例按音频每秒 64000 字节和每帧 1 MiB 估算临时占用，至少预留 `MEDIA_TEMP_FREE_MIB`，默认 512 MiB。空间紧张时降低抽帧量，无法容纳一帧时拒绝本次请求。实际文件大小会变化，共享磁盘仍需单独限制容量。
- `AGENT_MAX_ESTIMATED_TOKENS` 默认 50000。配置每百万 Token 输入和输出单价后可设置 `AGENT_MAX_ESTIMATED_COST`，默认 0 表示关闭金额上限。每次对话请求会扣除已用预算并预估输入，单次输出最多 8192 Token。`inputTokensReported` 和 `outputTokensReported` 来自模型返回的用量，缺失时回退到估算并累计 `usageFallbackCalls`。控制范围是单次 Agent 执行，不包括 ASR、向量接口、跨实例费用或失败请求的未知账单。

## 追踪与告警

请求可携带 W3C `traceparent` 版本 00。服务把上下文写入响应头、持久任务、消息和线程池，结构化日志提供父子 span 及耗时。在 `/analysis/agent-trace` 结果中用 `distributedTraceId` 关联同一请求，原 `traceId` 继续标识每次 Agent 执行。当前使用日志追踪，无需部署独立的追踪收集器。

默认关闭指标。启用时设置 `METRICS_ENABLED=true` 和单独生成的 `METRICS_TOKEN`，例如使用 `openssl rand -hex 32`。在采集端以只读文件提供同一令牌。跨主机采集请配置 TLS 和访问限制。以下示例用于同机采集。

```yaml
rule_files:
  - /etc/prometheus/alerts.yml
scrape_configs:
  - job_name: dovideo
    metrics_path: /ops/metrics
    authorization:
      type: Bearer
      credentials_file: /etc/prometheus/secrets/dovideo-token
    static_configs:
      - targets: ['127.0.0.1:9090']
```

把[告警规则](../ops/alerts.yml)复制到上述路径，并按实际时限调整积压阈值。进程计数器重启归零，数据库积压和未处理失败为共享值，多实例展示用 `max` 聚合。CI 使用 `promtool` 检查规则并用合成时间序列验证积压持续时间、失败数和投递恢复。规则涵盖采集不可用、投递错误、滞留任务、待处理失败和资源压力。通知路由与接收人由部署环境的 Alertmanager 配置。

## 回滚

本次没有新数据库迁移。先暂停新任务并让在途任务结束，再回退前后端与编排文件。保留 MySQL 和对象存储卷。若旧版 MinIO 镜像不可拉取，保留当前已构建的本地镜像。回退前备份检查点并确认旧版能读取带逐条核验记录的 JSON。
