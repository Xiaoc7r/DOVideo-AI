# 分析质量、故障演练与监控

## 证据与语义

每条结论与结构化段落中的事实条目都要核对声明的时段和来源。使用完整视频段落校验句子及引文边界，检索窗口只用于生成和模型审核。标题建议、导语和脚本（`titles`、`intro`、`script`）单独标注为创作建议。规则检查数字、单位、顺序、否定及部分方向相反的表达。非逐字结论需要 Critic 在同一次响应的 `claimChecks` 中按结论和时间戳给出唯一判定及依据。规则发现的冲突优先于模型认可。缺失或重复的核验记录会触发重试，达到轮数上限的结果保留警告。历史记录没有逐条判定时，界面会区分原 Critic 状态与当前证据评估。

| 返回字段 | 含义 |
| --- | --- |
| `citationMatchRate` | 引文能在对应来源和时段找到的比例 |
| `claimBindingRate` | 有可定位引文且未发现冲突的结论比例，包含待核验的改写 |
| `claimEvidenceSupportRate` | 规范化后与引文一致的结论比例，分母为全部结论 |
| `modelReviewedClaims` | 已经模型逐条核对的改写数量，仍可能误判 |
| `contradictedClaims`、`unverifiedClaims`、`missingClaims` | 冲突、待核验与缺少引文的结论数量 |

[配对数据](../server/src/main/resources/evaluation/claim-pairs.tsv)包含四个模式，每个模式 27 组。每组都有来源、主题、关键词、原文与错误结论。`ClaimCorpusTest` 在每组中分别输入正确原文和错误初稿，固定 Planner、Executor 和 Critic 的模型响应，验证 Agent 循环的接受、退回和第二轮纠正。还单独覆盖了非逐字改写、时间错位、否定词截断及模型错误认可。测试测量控制逻辑，不能据此推算真实用户视频的幻觉率。

另有 [400 组模板边界样本](../server/src/test/resources/evaluation/boundary-pairs.tsv)，覆盖否定、问句、条件、数字和单位等十类情形。在 `server` 执行 `./mvnw -B test -Dtest=ClaimCorpusTest,EvidenceBoundaryTest` 可回归两套配对集。400 组用于确定性规则回归，不计入服务启动评测。

[独立模型评测](../scripts/evaluate-claims.py)默认只检查数据，不启动服务。按类别轮流抽样，`--seed` 默认 19，`--limit` 默认 5，单位是原文组数。默认使用模板边界集，每组判断两条。`--semantic` 改用[独立语义集](../server/src/test/resources/evaluation/semantic-claims.tsv)，涵盖八类语义变化，每组分别判断有依据的改写、与原文矛盾的说法和证据不足的说法。

```bash
python3 scripts/evaluate-claims.py
python3 scripts/evaluate-claims.py --semantic --limit 24
# 仅在确认外发内容和费用后执行，2 组共 6 次推理
python3 scripts/evaluate-claims.py --semantic --live --category 否定 --limit 2
```

`--live` 使用 `SILICONFLOW_API_KEY`、`SILICONFLOW_BASE_URL` 和 `LLM_MODEL`，只向可信端点发送获准外发的脱敏文本。`--pairs` 可替换为相同格式的留出集。输出按类别统计误接收、误拒绝、混淆矛盾与信息不足的次数和用量。误判时以非零码退出。

需要真实推理时，在隔离环境配置模型凭据与单价，设置 `AGENT_EVALUATION_ENABLED=true` 后启动服务。原有 5 个复杂任务和 108 个配对任务会顺序运行，共 113 个。启动参数加 `--extended-evaluation` 后再跑 [12 个多片段任务](../server/src/main/resources/evaluation/extended-video-tasks.json)，总计 125 个。检查模式、非创作事实条目、禁用结论及关键词与对应时间段的引文绑定。每个任务至少要经过计划、生成、审核，重试和检索会额外计费。按 `offline_mode` 查看分模式结果。任一任务未通过时进程启动失败，常规服务应保持评测开关关闭。

## 集成与恢复

在端口空闲的一次性 Linux 环境运行 `bash scripts/stack-test.sh`。依赖 Docker Compose、JDK 21、Node 22.12+、Python 3、OpenSSL、FFmpeg、Tesseract 中英文语言包。使用独立 Compose 项目和临时目录，后端 API 监听 9090，模拟推理服务监听 18997。MySQL、Redis、RocketMQ、MinIO、Qdrant 及媒体工具使用真实实现。ASR、向量生成和对话服务走本机固定响应。首次构建 MinIO 需要联网。

1. 合成带音轨的视频，检查重复分片、合并幂等、播放、下载、转写与 SSE。资料库只有这条记录时，以登录身份预热 4 次，再用 4 个线程请求 `GET /media/list` 共 128 次。每次核对媒体 ID 和返回字段。`BENCH` 输出本机 HTTP 往返的 p50、p95、p99 和吞吐率，包含客户端解析开销。共享运行器上的时间不作为通过条件。
2. 将分析全局与个人容量设为 1，停止 Broker 后提交任务，记录受理耗时。核对第二个目标收到 429 和等待提示，任务列表和 MySQL 只有原来的运行，未登录无法查询。停止后端，核对任务编号保持不变。恢复 Broker 和后端后等待补发。
3. 让 Planner 首次返回有用量回执的空内容，校验重试、累计 Token 和空响应指标。随后在第一轮注入与语音相反的发布决定并让模型返回通过。验证补检、改写、终态、执行轨迹、指标认证、向量入库、反馈、修订、追问和删除。
4. 暂停第二段视频的 ASR，删除视频后释放阻塞。核对运行、检查点、失败记录和清理队列，实测旧 MinIO 播放地址失效和已索引视频的 Qdrant 向量数归零。对照 SSE、状态接口和数据库中的运行 ID。
5. `InfrastructureSmokeTest` 在单独的临时 MySQL 库验证迁移、过期与认领竞争、台账失败回滚、旧消息隔离，另用 FFmpeg 实测时长、流信息、任务超时中止和进程名额回收。

6. `ContextRecoveryTest` 用真实媒体工具检查分支恢复。ASR 和 OCR 分别记录完整性、缺失的分钟或帧时点。无音轨单独处理。残缺结果展示警告，禁止复用作完整上下文或写入正常索引。再次分析时重试缺失分支，更新证据版本并回收被替换的截图。

普通构建与联合测试各自执行[覆盖率检查](../scripts/check-coverage.py)。联合测试把打包前测试和运行中的应用合并到同一份 JaCoCo 报告。两份报告独立计算，不能相加。Actions 上传 `jacoco` 和 `full-stack-coverage`。

| 检查范围 | 普通构建行 / 分支 | 联合测试行 / 分支 |
| --- | --- | --- |
| 整个后端 | 41% / 32% | 74% / 53% |
| `com.example.server.service` 包 | 45% / 35% | 78% / 56% |

### 排队与恢复

提交分析返回 `202` 和 `X-Analysis-Run` 表示运行和起始检查点已在 MySQL 提交。消费者可能尚未收到消息。每分钟的请求限额仍然生效，下面的容量独立计算，包含已经在执行的任务。

| 队列 | 全局上限 | 每人上限 | 消费资源 |
| --- | --- | --- | --- |
| 分析和修订 | `QUEUE_ANALYSIS_TOTAL=128` | `QUEUE_ANALYSIS_USER=6` | 每个实例 `ANALYSIS_WORKER_CONCURRENCY=2` |
| 转写 | `QUEUE_TRANSCRIPTION_TOTAL=64` | `QUEUE_TRANSCRIPTION_USER=4` | 每个实例 `QUEUE_TRANSCRIPTION_WORKERS=2`，取值 1 至 32 |
| 异步链接导入 | `QUEUE_IMPORTS_TOTAL=64` | `QUEUE_IMPORTS_USER=10` | 每个实例最多 2 个下载线程 |

所有写入实例使用相同上限，个人上限不超过全局上限，最小值都是 1。按可接受等待时间和实际处理速率设定上限，降低上限不会删除已受理任务。各队列分别锁定 `queue_admission` 的一行，从实际未完成记录统计占用并在同一个事务中写入。新增入口也要在事务内、第一次普通查询前取得对应锁。转写和导入没有额外的内存等待队列，线程忙时记录留在 MySQL。

- 个人容量已满返回 `429`（业务码 `42901`），全局已满返回 `503`（`50301`）。两者都带 `Retry-After: 15`。等待后可重新确认状态，客户端不要自动重发提交请求。
- 分析、修订、追问及证据检索共享每人 5 次、全局 30 次的 60 秒窗口。Redis 用唯一编号同时预占两份额度，确认队列拒绝或并发重复后只退回本次编号。升级时仍统计未过期的旧计数。额度退还失败会增加 `dovideo_quota_refund_errors_total`，预占额度随原窗口到期释放。提交结果不确定时保守保留额度。
- 投递器每轮结束后等待 500 毫秒，每实例每轮最多尝试 `ANALYSIS_RELAY_BATCH=8` 条，允许 1 至 64。正常流程发布排队事件后将记录置为可投递。若提交后进程崩溃，初始记录 30 秒后可被接手。投递认领有效期为 45 秒，成功后 5 分钟仍未被认领时允许补发。事件发布和发送回执都可能延迟，数据库通过投递版本、执行次数和租约隔离旧写入。
- 首次发送失败即暂停当前批次，其余记录仍可被其他实例认领。失败后按 2、4、8、16、32、60 秒退避，每次增加 0 至 2 秒随机延迟，上限 60 秒。成功后重置。消息可能重复到达，消费端继续按运行编号去重。
- 共享内容被占用时，持久任务等待 8 至 16 秒再投，期间不占用消费者线程、不消耗执行次数，也不延长总时限。检查点、修订计划和队列记录一起提交。修订反馈在提交后单独采样到 Redis，失败时计入 `dovideo_revision_feedback_errors_total`，原任务继续。
- 登录后 `GET /analysis/active-tasks` 只读取当前账号的未完成分析及转写。网页最多保留三条实时连接，多余任务改用一份每 15 秒刷新的快照，切回前台或恢复网络时同步。查看进度不会重复提交。最近五个已结束提示仅在当前页面保留。若后台记录已消失，需打开详情确认结果。
- 先对照 `dovideo_awaiting_consumer`、`dovideo_oldest_wait_seconds`、`dovideo_pending_transcriptions` 和 `dovideo_pending_imports` 确定积压位置。分析等待超过 5 分钟持续 2 分钟会告警。对照 `dovideo_dispatch_errors_total` 和 `dovideo_content_deferrals_total` 区分投递故障与共享内容竞争。单个实例的某一队列 5 分钟内拒绝至少 5 次时检查用户分布和下游耗时，再决定是否扩容。

### 任务与删除的一致性

- 提交接口用 `X-Analysis-Run` 返回运行编号，状态响应和 SSE 带 `runId`。客户端先核对编号再更新序号。修订失败时显示失败状态和带说明的上次成功报告。
- 认领后每 20 秒续约，租约为 90 秒。分析检查点写入与删除在事务内校验媒体和执行轮次。租约失效后允许重投，旧执行者不能覆盖新结果。检查点以 MySQL 为准，Redis 仍用于锁、索引和事件分发。
- 删除先在数据库事务里撤销运行、清理关联记录、登记远端清理。MinIO 帧和 Qdrant 写入预先登记，正常完成或补偿后消账。清理器每 30 秒检查到期记录，未完成写入的保护期为 3 小时，清理失败后延迟 5 分钟重试。远端清理有延迟，删除响应不保证对象当下已不可读。曾启用向量库的环境在清理完成前保持原连接及集合配置。
- 异步 URL 导入用 MySQL 保存任务和上传回执。同一用户的进行中重复链接复用任务。租约 2 分钟，最多尝试 3 次，50 分钟超时。终态清空原始 URL，任务记录从创建起保留 2 小时。队列中可能存在带签名的链接，应限制数据库和备份访问。网页只把已确认的任务编号和起始时间写到 `sessionStorage`，按账号、标签页和后端地址隔离。刷新后沿用原时限。网页与扩展遇到临时查询失败，按 1.5、3、6、12 秒重试进度查询，不重发创建请求。网页可手动重连或停止跟踪，停止跟踪不会撤销服务端任务。

失败台账和删除运行记录共享 MySQL 事务，死信副本发送失败会记日志和计数。未被认领且超过总时限的任务由定时器检查，有运行编号的任务遇到共享内容锁竞争会延后再投。旧消息缺少运行编号时最多等待 30 秒。服务等待上下文锁最多 5 分钟，实际等待受任务剩余时长限制。媒体探测等待进程名额和实际运行共用剩余预算。超时后取消并行分支，等待退出再释放临时空间。故障后先检查消息路由、运行记录与失败台账，确认依赖已恢复再通过管理员入口重放。重复投递仍然可能发生。第三方调用超时后的实际扣费需对照供应商账单。

## 资源与成本

- `MEDIA_MAX_FRAMES` 取 1 至 5000，默认 5000。抽帧分辨率限制在 1920×1080 内，保留宽高比。每个实例按音频每秒 64000 字节和每帧 1 MiB 估算临时占用，至少预留 `MEDIA_TEMP_FREE_MIB`，默认 512 MiB。空间紧张时降低抽帧量，无法容纳一帧时拒绝本次请求。实际文件大小会变化，共享磁盘仍需单独限制容量。
- `AGENT_MAX_ESTIMATED_TOKENS` 默认 50000。配置每百万 Token 输入和输出单价后可设置 `AGENT_MAX_ESTIMATED_COST`，默认 0 表示关闭金额上限。每次对话请求会扣除已用预算并预估输入，单次输出最多 8192 Token。`inputTokensReported` 和 `outputTokensReported` 来自模型返回的用量，缺失时回退到估算并累计 `usageFallbackCalls`。持久分析任务按同一个 `run_id` 累计已入账的对话用量，重投和实例切换时继续扣减。有回执的空响应在重试前计入预算，下一次按剩余额度限制输出。记账失败会中止追加调用。新运行有独立预算，`analysis_latest` 仅保存每个任务最近一次运行。ASR、向量接口以及进程中断前未收到或未能保存的用量仍需和供应商对账。

## 追踪与告警

10 分钟内出现模型记账失败，或至少三次超时未收到回执时，先按运行 ID 核对账单和数据库写入。同期至少三次空回复时，检查模型配置、输出上限以及服务商返回的用量。运行轨迹的 `emptyModelResponses` 只统计已入账的空回复。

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

把[告警规则](../ops/alerts.yml)复制到上述路径，并按实际时限调整积压阈值。进程计数器重启归零，数据库积压和未处理失败为共享值，多实例展示用 `max` 聚合。CI 使用 `promtool` 检查规则并用合成时间序列验证积压持续时间、失败数和投递恢复。规则涵盖采集不可用、投递错误、滞留任务、待处理失败、资源压力、残缺证据、过期事件、租约失效、补偿积压以及孤立检查点和巡检失效。通知路由与接收人由部署环境的 Alertmanager 配置。

## 升级、巡检和回滚

1. 暂停提交，等待旧任务和下载结束，停止旧消费者和定时器。备份 MySQL、MinIO、Qdrant。旧实例没有写入校验，避免与新版本混跑。
2. 由 Flyway 顺序执行 V7 和 V8，新建运行汇总、外部写入登记、导入队列与上传回执。保留原迁移校验和。V9 为 `media_files` 增加 `(user_id, id)` 索引，已有可见等效索引时跳过。MySQL 8 使用在线 DDL，仍需磁盘空间和短时元数据锁，建议避开长事务。升级后用 `SHOW INDEX FROM media_files` 核对列顺序，对代表性账号执行下方查询。若沿用自建索引名，查询提示可能被忽略，需核查实际选用的索引。V10 为运行表增加 `delivery_seq`，V11 创建三条队列锁记录。停止旧版写入端、投递器和消费者后再切换，使用 `SELECT lane FROM queue_admission ORDER BY lane` 确认存在 `analysis`、`imports`、`transcription`。核对版本和存量运行后再启用新消费者，前端和扩展同步升级。
3. 在升级后的快照或只读副本运行 [残留检查 SQL](../scripts/audit-orphans.sql)。结果按类别统计无媒体父记录的数据，并列出过期的外部写入数。清理队列中的记录从孤立计数中排除。旧数据可能没有写入登记，仍需单独核对对象清单和向量集合。该脚本不删除数据。
4. 回滚前重新停写并排空导入和清理任务，核对旧版检查点兼容性。保留新增表和迁移历史。若旧版无法识别新迁移或数据，请在隔离环境恢复同一时间点的数据库与存储备份，核对升级后的新增数据再切流。不要直接删除迁移历史。

### 核对资料库游标查询

把账号和游标替换为测试库中有多页记录的值。观察实际扫描行数、是否有额外排序，并确认结果与去掉提示的版本一致。文件名包含匹配仍可能扫描该用户的多行记录。

```sql
EXPLAIN ANALYZE
SELECT /*+ INDEX(media_files idx_media_user_cursor) */ id, filename, status, cover_url, upload_time
FROM media_files
WHERE user_id = 19 AND id < 82000
ORDER BY id DESC LIMIT 24;
```
