<p align="center">
  <img src="client/public/dovideo.svg" width="96" height="96" alt="DOVideo-AI">
</p>

<h1 align="center">DOVideo-AI</h1>

<p align="center">
  <strong>面向长视频内容理解的 Video Agent</strong><br>
  上传视频，提出分析目标，获得带时间戳证据的结构化结论，并围绕同一视频继续追问。
</p>

<p align="center">
  <a href="https://github.com/Xiaoc7r/DOVideo-AI/stargazers"><img src="https://img.shields.io/github/stars/Xiaoc7r/DOVideo-AI?style=flat-square" alt="GitHub Stars"></a>
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-22c55e?style=flat-square" alt="MIT License"></a>
  <img src="https://img.shields.io/badge/Java-21-E76F00?style=flat-square" alt="Java 21">
  <img src="https://img.shields.io/badge/Spring%20Boot-3.5.9-6DB33F?style=flat-square" alt="Spring Boot 3.5.9">
  <img src="https://img.shields.io/badge/Vue-3-42B883?style=flat-square" alt="Vue 3">
  <img src="https://img.shields.io/badge/LangChain4j-Agent-20232A?style=flat-square" alt="LangChain4j">
</p>

<p align="center">
  <a href="#项目预览">项目预览</a> ·
  <a href="#核心功能">核心功能</a> ·
  <a href="#系统流程">系统流程</a> ·
  <a href="#本地运行">本地运行</a> ·
  <a href="./docs/infistar.md">Infistar 接入</a> ·
  <a href="#赞助">赞助</a>
</p>

---

## 项目预览

<a href="docs/images/analysis-workspace.png"><img src="docs/images/analysis-workspace.png" width="100%" alt="二叉树遍历示例，左侧为原片与五个时间点，右侧为可追问的分析报告"></a>

<table>
  <tr>
    <td width="50%" align="center" valign="top">
      <a href="docs/images/video-library.png"><img src="docs/images/video-library.png" width="100%" alt="视频工作台支持本地上传、链接导入和按文件名搜索"></a><br>
      <b>上传与搜索视频</b>
    </td>
    <td width="50%" align="center" valign="top">
      <a href="docs/images/agent-compose.png"><img src="docs/images/agent-compose.png" width="100%" alt="在学习模式下输入二叉树遍历的分析目标"></a><br>
      <b>选择模式与设定目标</b>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center" valign="top">
      <a href="docs/images/evidence-search.png"><img src="docs/images/evidence-search.png" width="100%" alt="检索遍历，展开 00:24 处的讲解并回看中序遍历"></a><br>
      <b>检索证据与回看原片</b>
    </td>
    <td width="50%" align="center" valign="top">
      <a href="docs/images/agent-details.png"><img src="docs/images/agent-details.png" width="100%" alt="查看示例分析计划、执行轨迹与质量评估"></a><br>
      <b>查看计划、耗时与核验结果</b>
    </td>
  </tr>
</table>

<details>
<summary>查看手机端、首页与登录界面</summary>

<table>
  <tr>
    <td width="33%" align="center" valign="top">
      <a href="docs/images/mobile-library.png"><img src="docs/images/mobile-library.png" width="100%" alt="手机端视频列表及操作入口"></a><br>
      <b>视频资料库</b>
    </td>
    <td width="33%" align="center" valign="top">
      <a href="docs/images/mobile-compose.png"><img src="docs/images/mobile-compose.png" width="100%" alt="手机端分析模式与目标设置"></a><br>
      <b>分析目标</b>
    </td>
    <td width="33%" align="center" valign="top">
      <a href="docs/images/mobile-report.png"><img src="docs/images/mobile-report.png" width="100%" alt="手机端横向时间轴与追问框"></a><br>
      <b>对照原片</b>
    </td>
  </tr>
</table>

<table>
  <tr>
    <td width="50%" align="center" valign="top">
      <a href="docs/images/welcome.png"><img src="docs/images/welcome.png" width="100%" alt="首页可选择视频文件、粘贴链接或直接试读示例报告"></a><br>
      <b>首页与免登录示例</b>
    </td>
    <td width="50%" align="center" valign="top">
      <a href="docs/images/login-register.png"><img src="docs/images/login-register.png" width="100%" alt="登录窗口与注册入口"></a><br>
      <b>登录与注册</b>
    </td>
  </tr>
</table>

</details>

按[前端启动步骤](#4-启动前端)运行后，打开 `http://localhost:5173/?demo` 即可体验内置短片和预设报告

---

## 核心功能

长视频处理天然是**长耗时、高资源消耗、外部调用成本敏感**的场景。DoVideoAI 的设计都围绕这一背景展开，可以概括为四层能力。

### 🎬 可靠的视频任务链路

> 把大文件上传与耗时的视频解析从请求主链路中剥离，提交即返回，不阻塞、不重复烧钱。

- **分片上传 + 断点续传** — 前端按 5 MB 分片，Redis 记录已完成分片，MinIO 保存合并后的视频，弱网中断后可从断点续传。
- **任务恢复** — 在工作台查看后台任务，刷新或切换设备登录后也能找到进行中的分析与转写。按原视频、目标和模式打开进度。链接导入在同一标签页刷新后可继续查询。
- **异步削峰** — 分析受理后返回运行编号，后台分批投递到 RocketMQ。分析、转写、链接导入各有独立的[排队上限](docs/analysis-reliability.md#排队与恢复)，队列满时提示稍后重试。相同内容繁忙时延后投递，给其他视频让出工作线程。
- **成本护栏** — 按用户和全局统计每分钟的 AI 请求，队列满或并发重复提交会退还本次预占额度；ASR 与模型调用采用有限次数的指数退避重试，兜底第三方网络抖动。

### 🧩 时序多模态 VideoContext

> 把语音、画面文字与时间戳融合成一份可检索、可校验的统一上下文。

- **双分支抽取** — FFmpeg 将音频按 60 秒切片，同时通过场景变化检测抽取关键帧，并以 30 秒保底采样避免遗漏静态板书。
- **并行与容错** — ASR 与 OCR 使用独立有界线程池并行执行；相邻画面通过感知哈希去重，单路失败时仍保留另一条有效信息。
- **统一结构** — 语音区间、OCR 文本、关键帧与时间戳被合并为统一的 `VideoSegment`，后续检索与校验不再依赖底层模型格式。

```text
[02:00 - 03:00]
ASR      接下来讲解二叉树的前序遍历
OCR      前序遍历：根节点、左子树、右子树
Evidence frame_000125.jpg
```

### 🔁 有证据约束的 AgentLoop

> 每条结论都必须绑定可在原始视频中核验的时间戳证据，拒绝模型自由发挥。

- **角色分工** — Planner 将用户目标拆成可执行任务，Executor 生成固定结构的结论、证据与建议。
- **闭环校验** — Critic 检查目标覆盖、结构完整性与时间戳证据；不通过时依据缺失内容和时间范围定向重新检索。
- **自动模式路由** — 根据用户目标自动选择通用、学习、审查或创作模式；路由不可用时回退通用模式，不阻断分析任务。
- **四类结构化产物** — 通用模式生成结论与建议，学习模式生成大纲、自测题与易错点，审查模式定位逻辑漏洞与存疑结论，创作模式提取爆点、标题与口播脚本。
- **成本可控** — AgentLoop 最多执行两轮，既允许定向修正，也通过轮次上限约束延迟与 Token 成本。

### 🔍 长视频检索与断点恢复

> 面向数小时长视频的分段检索，以及分阶段可恢复的任务状态机。

- **混合检索** — 每 5 分钟生成片段摘要、关键词与 Embedding，通过关键词匹配与 Qdrant 语义召回选出 TopK 原始证据。
- **优雅降级** — Qdrant 或 Embedding 服务不可用时，退化到本地关键词与已有向量排序，不阻断主分析链路。
- **断点恢复** — Checkpoint 以 MySQL 为恢复真源，Redis 用于协调任务，持久化 `VideoContext`、分块、计划、Critic 状态与最终结果。
- **状态可观测** — 前端通过 SSE 接收任务阶段；失败消息写入独立失败主题与失败任务表，可由管理接口重新投递。

## 系统流程

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户
    participant Web as Vue 工作台
    participant API as Spring Boot API
    participant MQ as RocketMQ
    participant Worker as 分析消费者
    participant Context as VideoContext
    participant Search as Qdrant 检索
    participant Agent as AgentLoop
    participant State as MySQL + Redis

    User->>Web: 上传视频并填写分析目标
    Web->>API: 分片上传与合并
    API->>MQ: 投递视频分析任务
    API-->>Web: 返回 202 Accepted
    MQ->>Worker: 异步消费
    Worker->>State: 查询幂等结果与 Checkpoint

    alt 已存在可恢复结果
        State-->>Worker: 返回最近成功阶段
    else 首次解析
        par 语音分支
            Worker->>Context: FFmpeg 分段 + ASR
        and 视觉分支
            Worker->>Context: 关键帧抽取 + OCR
        end
        Context->>State: 保存时序多模态上下文
    end

    Worker->>Search: 摘要、关键词与 Embedding 混合检索
    Search-->>Agent: 返回相关原始证据
    loop Critic 未通过且未达到两轮
        Agent->>Agent: Planner -> Executor -> Critic
        Agent->>Search: 按反馈定向补充证据
    end
    Agent->>State: 保存结构化结果与 Checkpoint
    Worker-->>Web: SSE 推送阶段与最终结果
    Web-->>User: 展示结论、证据与后续追问
```

## 技术栈

| 层次 | 技术 | 用途 |
| :--- | :--- | :--- |
| Web | Vue 3、Vite、SSE、Marked | 上传、Agent 工作台、实时进度与安全 Markdown 展示 |
| API | Java 21、Spring Boot 3.5.9、Undertow、MyBatis-Plus | 鉴权、媒体管理、任务编排与 REST API |
| 异步与缓存 | RocketMQ 5.3.4、Redis 7.4、Redisson | 异步削峰、状态缓存、限流、锁与消费幂等 |
| 数据与存储 | MySQL 8、MinIO、Qdrant | 业务数据、视频对象、Checkpoint 与向量检索 |
| 视频与 AI | FFmpeg、Tesseract、LangChain4j、DeepSeek、TeleSpeechASR、BGE-M3 | 音视频处理、多模态解析、Agent 推理与 Embedding |
| 部署 | Docker Compose | 本地中间件编排 |

---

## 本地运行

### 环境要求

| 组件 | 要求 | 说明 |
| :--- | :--- | :--- |
| JDK | 21 | 后端运行环境 |
| Node.js | 22.12+ | Vue 与 Vite 构建环境 |
| Docker | Compose v2 | 启动 MySQL、Redis、MinIO、Qdrant 与 RocketMQ |
| FFmpeg | `ffmpeg` 和 `ffprobe` 均可调用 | 音频切分与关键帧抽取 |
| Tesseract | 安装 `chi_sim` 与 `eng` | 中英文关键帧 OCR |
| yt-dlp | 可选 | 仅解析在线视频链接时需要 |

建议先确认命令均可用：

```bash
java -version
node --version
docker compose version
ffmpeg -version
tesseract --version
```

### 1. 准备配置

```bash
cp .env.example .env
```

编辑 `.env`，至少替换数据库、Redis、MinIO、Qdrant 的示例密码并设置 `SILICONFLOW_API_KEY`。全新数据库中 `DB_USERNAME` 与 `MYSQL_APP_USER` 应保持一致；`MYSQL_ROOT_PASSWORD` 仅供数据库初始化使用。密钥只保存在本地 `.env`，不要提交到仓库。

默认 LLM 为 `deepseek-ai/DeepSeek-V3.2`。历史示例模型 `deepseek-ai/DeepSeek-R1-Distill-Qwen-32B` 已被硅基流动禁用，会返回 `Model disabled`。`LLM_TIMEOUT_SECONDS` 默认是 `300`，用于避免长视频证据分析在模型响应尚未返回时过早超时；模型或超时配置变更后需要重启后端。

推理和 Embedding 也可选择 [Infistar 推荐接入配置](docs/infistar.md)。

### 2. 启动中间件

```bash
./scripts/dev-up.sh
```

首次启动会从固定的 MinIO 源码版本构建本地镜像，需要能访问 GitHub 和 Go 模块源。脚本会检查本机命令与版本、校验 Compose 配置，并等待 MySQL、Redis、MinIO、Qdrant 和 RocketMQ 启动。中间件与后端默认只监听 `127.0.0.1`，不会直接暴露到局域网；远程部署时再显式修改 `SERVER_ADDRESS` 并配置反向代理。

设置 `QDRANT_ENABLED=false` 可以跳过向量服务。手工运行 Compose 时，启用向量服务需设置 `QDRANT_API_KEY` 并指定 `--profile vector`。停止时使用相同的 profile。

### 3. 启动后端

升级前备份数据库。空库直接执行 Flyway，已纳管的数据库保留 V1 至 V3 校验和。仅首次接管已确认兼容且没有迁移历史的旧库时，临时启用 `FLYWAY_BASELINE_ON_MIGRATE=true`，迁移后恢复默认值。V4 至 V6 的变更见[审查处理记录](docs/review-2026-12-12.md)。V7、V8 涉及运行记录和导入回执，V9 新增资料库分页索引，V10 和 V11 增加投递版本与队列容量控制。从旧版升级前先暂停旧消费者，按[升级、巡检和回滚说明](docs/analysis-reliability.md#升级巡检和回滚)操作。

```bash
set -a
source .env
set +a

cd server
./mvnw spring-boot:run
```

后端默认地址为 `http://localhost:9090`，启动时会初始化项目所需数据表。另开终端确认服务可用：

```bash
curl http://localhost:9090/health
```

成功时返回 `{"code":0,"message":"success","data":"UP"}`。

### 4. 启动前端

```bash
set -a
source .env
set +a

cd client
npm ci
npm run dev
```

浏览器访问 `http://localhost:5173`。开发环境默认通过 Vite 代理访问后端；后端地址不同时修改 `VITE_DEV_PROXY_TARGET`，前后端分开部署时再设置 `VITE_API_BASE_URL`。

只体验界面时可直接从本节开始，点击首页「体验示例」。内置的一分钟无声短片、报告、检索与追问示例均可在前端独立运行。

### 常见问题

| 现象 | 处理方式 |
| :--- | :--- |
| 后端无法连接 MySQL 或 Redis | 运行 `docker compose --env-file .env ps`，确认服务健康且 `.env` 密码一致 |
| 页面提示无法连接后端 | 先访问 `/health`；再检查 `VITE_DEV_PROXY_TARGET` 或 `VITE_API_BASE_URL` |
| 视频解析提示命令不存在 | 确认 `ffmpeg`、`tesseract` 可在终端执行，必要时配置 `FFMPEG_DIR`、`OCR_COMMAND` |
| AI 接口返回 401 或模型不可用 | 检查 `SILICONFLOW_API_KEY` 与模型名称，修改后重启后端 |
| Maven 提示 `maven-default-http-blocker` | 在 `server` 目录执行 `./mvnw -s .mvn/central-settings.xml spring-boot:run`，临时绕过失效的用户级镜像 |

停止本地中间件：

```bash
docker compose --env-file .env --profile vector down
```

该命令不会删除 `mysql/data`、`redis/data`、`minio/data`、`qdrant/data` 或 RocketMQ 命名卷。需要完全重置时请先备份，再使用 `docker compose --env-file .env down --volumes` 并手动清理这些数据目录。

## 目录结构

```text
DoVideoAI
├── client/              # Vue 3 工作台
├── server/              # Spring Boot API 与 Video Agent
├── extension/           # Chrome 侧栏扩展与回归测试
├── docs/                # 设计、审查报告与项目截图
├── scripts/             # 本地启动脚本
├── rocketmq/            # Broker 配置
├── docker-compose.yml   # 中间件编排
└── .env.example         # 本地配置模板
```

## 性能与开发规范

默认每个后端实例同时处理 2 个分析消息、运行最多 2 个媒体工具进程；FFmpeg 编解码与滤镜、OCR 的线程预算默认为 1。可以在 `.env` 中通过 `ANALYSIS_WORKER_CONCURRENCY`、`MEDIA_MAX_PROCESSES`、`MEDIA_PROCESS_THREADS` 调整。限制作用于单个后端实例，多实例部署需要按总机器容量分配预算。重负载会排队，媒体工具等待超过 30 秒时提示繁忙，不应通过无限提高并发来消除排队。

知识分块与视频预处理分别复用已有检查点。关键帧按视频时长和临时盘可用空间分配。模型请求按剩余预算限制输出，优先按服务商返回的用量估算成本。详见[分析质量、故障演练与监控](docs/analysis-reliability.md)。

Java 使用 Google Java Format，网页与扩展使用 Prettier，CI 检查格式、分层依赖与功能回归。开发命令及目录职责见 [贡献规范](CONTRIBUTING.md)，实测结果和边界见 [性能与代码治理报告](docs/performance-review-2026-11-22.md)。

---

## 赞助

<p align="center">
  <a href="https://mozhenzhen.com/go/dovideo-ai">
    <img src="docs/images/mozhenzhen-dovideo-ai.png" width="48%" alt="DOVideo-AI × 模真真">
  </a>
  <a href="https://www.infistar.cc/register?aff=NQ47XGQE&amp;ref_source=link">
    <img src="docs/images/infistar-dovideo-ai.png" width="48%" alt="DOVideo-AI × Infistar 无限星河AI">
  </a>
</p>

- **[模真真](https://mozhenzhen.com/go/dovideo-ai)** · 对比 AI 模型与 API 价格，查看渠道口碑、模型实测和免费额度。
- **[Infistar 无限星河 AI](https://www.infistar.cc/register?aff=NQ47XGQE&ref_source=link)** · 用一个 API Key 接入多种推理和向量模型。[接入指南](docs/infistar.md)

---

## Star History

<a href="https://www.star-history.com/?repos=Xiaoc7r%2FDOVideo-AI&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=Xiaoc7r/DOVideo-AI&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=Xiaoc7r/DOVideo-AI&type=date&legend=top-left" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=Xiaoc7r/DOVideo-AI&type=date&legend=top-left" />
 </picture>
</a>

## License

本项目基于 [MIT License](LICENSE) 开源。
