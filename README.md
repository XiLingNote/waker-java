<div align="center">

# Waker Java

**面向企业级生产环境的主动式数字员工平台（Enterprise Proactive Digital Employee Platform）**

基于 **Java 21 虚拟线程** · **AgentScope Java 2.0.5** · **Spring Boot 3.5** · **React 19** 构建

简体中文 | [English](./README_EN.md)

[![Java](https://img.shields.io/badge/Java-21%20Virtual%20Threads-orange?style=flat-square&logo=openjdk)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-brightgreen?style=flat-square&logo=springboot)](https://spring.io/projects/spring-boot)
[![AgentScope](https://img.shields.io/badge/AgentScope%20Java-2.0.5-blue?style=flat-square)](https://github.com/agentscope-ai/agentscope-java)
[![React](https://img.shields.io/badge/React-19%20%2B%20Tailwind%20v4-61DAFB?style=flat-square&logo=react)](https://react.dev/)
[![Docker](https://img.shields.io/badge/Docker-ARM64%20%2F%20AMD64-2496ED?style=flat-square&logo=docker)](./deploy/docker-compose.yml)
[![License](https://img.shields.io/badge/License-Apache%202.0-yellow?style=flat-square)](./LICENSE)

<br/>

> **从“被动问答机器人”迈向“主动值守、可控审批、多员工协同”的企业级 AI 劳动力平台。**
>
> 打通 **外部信号感知 → 0-Token 去重与价值裁判 → 主动简报与 IM 推送 → AG-UI / IM 对话唤醒 → 高危工具 HITL 挂起审批 → 多员工防自审 DAG 协同** 完整生产闭环。

<br/>

<img src="docs/images/01-dashboard-light.png" alt="Waker Java 控制台总览（浅色模式）" width="100%" />

<details>
<summary>🌙 点击查看深色模式（Dark Mode）与研究工作台双模式预览</summary>
<br/>
<img src="docs/images/02-dashboard-dark.png" alt="Waker Java 控制台总览（深色模式）" width="100%" />
<br/><br/>
<img src="docs/images/03-research-workbench.png" alt="Waker Java 深度研究工作台" width="100%" />
</details>

</div>

---

## ✨ 为什么选择 Waker Java？

大多数开源 Agent 框架停留在“单轮对话 / Demo 级脚本”阶段，很难直接承接企业生产环境的 **高并发治理、安全可控、持续值守与跨系统协同**。**Waker Java** 立足 Java 企业级工程实践，深度集成 `agentscope-java`（`HarnessAgent`、`AgentStateStore`、AG-UI、MCP），提供开箱即用的企业级数字员工全生命周期底座：

- 🧭 **双工作台无缝切换**：同时提供 **AgentScope 数字员工控制台**（治理、运维、审批、协同）与 **DeerFlow 风格深度研究工作台**（多步推理、Artifact 产物实时预览、`/goal` & `/compact` 斜杠指令、批处理与侧边追问）。
- 🔔 **主动式事件感知引擎**：内置 `SignalWatcher`（RSS / Atom、Git Releases & Commits、Web 页面 Diff、签名 Webhook）与 `Cron / Once` 定时调度器，采用 **Content-Hash 0-Token 去重 + SSRF 防护 + RelevanceGate 价值打分**，过滤噪声并生成主动简报，支持一键唤醒对话与 IM 主动触达。
- 🛡️ **高危工具 HITL（Human-in-the-Loop）人工审批门禁**：基于 AgentScope `PostReasoningEvent.stopAgent()` 拦截 `bash`、`shell`、`write_file`、`delete_file` 等敏感工具调用，挂起上下文至 Redis `AgentStateStore`，经人工审批通过后以原 `sessionId` 恢复推理闭环（内置 CAS 防重放保护与过期自动扫描）。
- 🔀 **多员工 DAG 协同与防自审交叉复核**：基于 JDK 21 虚拟线程实现拓扑分层并行调度；硬性禁止“自己审自己”（`reviewer == assignee` 直接拦截返回 `409`），以独立 `reviewSessionId` 执行交叉打分复核并留存完整交接账本与时间线。
- 🧠 **企业知识库 + DeerMem 长期记忆 + 22 个内置 Skills + MCP 生态**：支持项目级全局指令、文档书架与回收站、5 层可插拔知识库（Project 文档 / RAGFlow / LightRAG）、半衰期长期记忆、防 ZipSlip 技能包热安装及 MCP 工具服务池。
- 📱 **原生多平台 IM 与个人助手双向打通（钉钉 Stream / 飞书长连接 / 微信 iLink / 个人钉钉 DWS & 个人飞书 Lark）**：无需公网回调即可接入钉钉 Stream、飞书 WebSocket 长连接与微信 iLink 长轮询，凭据采用 **AES-256-GCM** 落盘加密；内置统一个人 IM 助手面板，支持个人钉钉（DWS）指定群监控分析、私聊转发、命令风险分级与个人飞书（`lark-cli`）草稿审批 / 白名单代复。
- ⚡ **生产级工程护栏与高可用底座**：前后台 LLM 算力优先级隔离（`PriorityLlmLimiter`）、LiteLLM 兼容与瞬态故障自动降级、Redis 分布式租约协调（`ClusterLeaseCoordinator`）与跨实例防爆破共享（`LoginThrottle`）、可插拔对象存储 SPI（`WorkspaceStorageBackend`）、Token 与缓存命中率监控看板、ARM64 低内存容器编排（2GB 内存即可流畅部署）。

---

## 🖼️ 核心功能与界面一览

### 1. 实时流式 AG-UI 对话台 & 深度研究工作台
支持多数字员工切换、绑定项目上下文、AG-UI SSE 流式输出、一键 AI 提示词润色、工作区 Artifact 产物预览与只读快照分享；切换至研究工作台后，更支持结构化研究模板、多模态视觉、上下文容量可视化及 Diff 对比。

| AG-UI 实时流式对话台 | 深度研究与 Artifact 工作台 |
| :---: | :---: |
| <img src="docs/images/04-agui-chat.png" alt="AG-UI 对话台" /> | <img src="docs/images/03-research-workbench.png" alt="研究工作台" /> |

### 2. 数字员工全生命周期管理 & 多员工 DAG 协同
为不同岗位配置独立人设（System Prompt）、模型策略、最大步数、工具白名单（`allowed_tools`）、HITL 拦截清单（`interrupt_on`）以及挂载的 Skills；支持可视化编排多员工拓扑 DAG 任务与独立交叉审校。

| 数字员工岗位与权限治理 | 多员工 DAG 协同与独立交叉复核（100/100 审校闭环） |
| :---: | :---: |
| <img src="docs/images/06-digital-employees.png" alt="数字员工管理" /> | <img src="docs/images/09-teams-dag.png" alt="多员工 DAG 协同" /> |

### 3. 高危工具 HITL 审批中心 & 主动感知与简报
高危操作自动拦截挂起并进入待审队列（展示完整工具调用参数与风险级别）；信号感知中心支持配置多类型外部信息源与定时巡检模板，自动沉淀主动简报。

| 高危工具 HITL 审批门禁 | 主动感知信号源、RelevanceGate 与定时调度器 |
| :---: | :---: |
| <img src="docs/images/08-hitl-approvals.png" alt="HITL 审批中心" /> | <img src="docs/images/07-proactive-signals.png" alt="主动感知与简报" /> |

### 4. 项目工作区与书架 & 技能库 / MCP 生态
每个项目拥有独立的全局指令、书架文档（SHA-256 去重与回收站 30 天保留）、项目长期记忆和关联会话；内置 21 个渐进式加载 Skills 与可视化 MCP 服务器健康探测管理。

| 项目工作区、知识文档与回收站 | 22 个内置 Skills 渐进技能库 |
| :---: | :---: |
| <img src="docs/images/05-projects-workspace.png" alt="项目工作区" /> | <img src="docs/images/10-skills-catalog.png" alt="Skills 技能库" /> |

| MCP 工具服务池与健康探测 | Token 用量与缓存命中率监控看板 |
| :---: | :---: |
| <img src="docs/images/11-mcp-servers.png" alt="MCP 工具服务" /> | <img src="docs/images/12-token-usage.png" alt="Token 用量看板" /> |

### 5. 多平台 IM 渠道与个人助手（钉钉 / 飞书 / 微信）& 只读对话公开分享
可视化配置钉钉 Stream、飞书长连接、微信 iLink 扫码登录，以及统一个人 IM 助手（个人钉钉 DWS 群监控私聊转发 + 个人飞书 `lark-cli` 草稿审批代答）；支持将任意研究或协作会话生成带有效期的只读公开快照链接，方便团队异步传阅。

| 系统设置、多平台 IM 渠道与个人助手治理 | 只读对话快照公开分享页 (`/share/:token`) |
| :---: | :---: |
| <img src="docs/images/13-im-channels.png" alt="IM 渠道与系统设置" /> | <img src="docs/images/14-public-share.png" alt="公开只读分享" /> |

---

## 🏗️ 系统架构

### 四层解耦架构

```mermaid
flowchart TB
    subgraph L1["L1: 交互与触发层 (Entry & Triggers)"]
        Web["React 19 双工作台控制台 (AG-UI / Research)"]
        IM["钉钉 Stream / 飞书长连接 / 微信 iLink / 个人 DWS & Lark"]
        Watcher["SignalWatcher (RSS / Git / Web Diff / Webhook)"]
        Cron["TaskScheduler (Cron / Interval / Once)"]
    end

    subgraph L2["L2: 网关与业务控制面 (Control Plane)"]
        AGUI["AG-UI SSE Gateway (/agui/run/{employeeId})"]
        BizAPI["27 组企业 REST API (Auth/Projects/HITL/DAG/Usage)"]
        Dispatcher["Proactive Dispatcher (Hash去重 + RelevanceGate)"]
        IMBridge["IM 路由器 (AES-256-GCM 凭据 + sessionId 绑定)"]
    end

    subgraph L3["L3: Agent 运行时核心 (AgentScope 2.0.5)"]
        Harness["HarnessAgent 动态工厂 (Skills / Subagent / 自动压缩)"]
        HITL["HitlToolApprovalHook (拦截挂起 / CAS 恢复)"]
        TeamDAG["EmployeeTeamOrchestrator (虚拟线程 DAG + 防自审复核)"]
        StateStore["AgentStateStore (Redis Lua CAS / Memory / File)"]
    end

    subgraph L4["L4: 能力与执行平面 (Tools & Infra)"]
        KB["5 层可插拔知识库 & DeerMem 半衰期长期记忆"]
        Sandbox["双模受控执行沙箱 (Local 进程护栏 / 可选 Docker 隔离)"]
        MCP["MCP Client 池 (stdio / streamable_http)"]
        Guard["PriorityLlmLimiter (前台优先 / 故障降级 / LiteLLM 兼容)"]
        PG[("PostgreSQL 16 (Flyway V001~V010)")]
        RD[("Redis 7 (StateStore & Cluster Lease)")]
    end

    Web -->|AG-UI SSE| AGUI
    Web -->|REST| BizAPI
    IM <--> IMBridge
    Watcher --> Dispatcher
    Cron --> Dispatcher

    AGUI --> Harness
    IMBridge --> Harness
    Dispatcher -->|高价值信号| Harness
    BizAPI --> TeamDAG
    TeamDAG --> Harness
    Harness <--> HITL
    Harness <--> StateStore

    Harness --> KB
    Harness --> Sandbox
    Harness --> MCP
    Harness --> Guard
    BizAPI <--> PG
    Dispatcher <--> PG
    StateStore <--> RD
```

### Maven 多模块依赖结构（严格单向无环）

| 模块 | 职责与核心能力 |
| :--- | :--- |
| **`waker-common`** | 统一错误码与异常体系（`WakerException` / `ErrorCode`）、`TraceContext` MDC 链路透传、路径安全校验、前后台优先级 LLM 并发限流器（`PriorityLlmLimiter`） |
| **`waker-storage`** | PostgreSQL 16 + Flyway（`V001`~`V010` 完整演进），覆盖工作区/用户/PAT/线程/任务/渠道/数字员工/信号/简报/HITL 审批/个人 DWS & Lark；JDBC + 无库内存双模式仓库；`ChannelSecretCrypto` AES-256-GCM 凭据加密 |
| **`waker-knowledge`** | 5 层可插拔企业知识库（Project 文档、RAGFlow、LightRAG、Scope 权限校验与来源脱敏）与 `DeerMemService` 半衰期长期记忆 |
| **`waker-sandbox`** | 双模受控执行沙箱（默认 Local 进程护栏 + 可选多架构 Docker 容器隔离；超时强杀、UTF-8 安全截断、DWS 用户环境变量隔离）及内置防路径穿越/防 SSRF 的文件、Bash、Web 工具 |
| **`waker-runtime`** | `HarnessAgent` 动态工厂、跨进程 `AgentStateStore`（`Memory` / `Redis` Lua CAS / `File`）、分布式租约协调器（`ClusterLeaseCoordinator`）、LiteLLM 兼容与瞬态故障降级、多模态图像生成、MCP Client 池、Skills 渐进加载与防 ZipSlip 安装、`SignalWatcher` + `RelevanceGate`、`TaskSchedulerService`、`HitlToolApprovalHook`、`DwsCommandRiskClassifier`、`EmployeeTeamOrchestrator` |
| **`waker-server`** | Spring Boot 3.5 启动入口、AG-UI SSE 网关、JWT/PAT 鉴权与跨实例防爆破登录锁、可插拔工作区存储 SPI（`WorkspaceStorageBackend`）、全量业务 REST Controller、钉钉 Stream / 飞书长连接 / 微信 iLink 与个人 DWS & Lark 助手、Prometheus 指标与深度就绪探针 |
| **`frontend/`** | React 19 + TypeScript + Vite 6 + Tailwind CSS v4 企业级前端控制台（路由/视图按需懒加载分包、浅色/深色主题、`⌘K` 全局指令面板、双工作台模式、TanStack Query 状态管理） |

---

## 🧩 22 个开箱即用内置 Skills

`skills/builtin/` 预置了覆盖深度研究、工程开发、数据分析与办公自动化的 22 个标准技能包，支持按数字员工按需挂载，也支持通过 Web 端防 ZipSlip 安全上传自定义技能包：

| 领域 | 内置 Skills |
| :--- | :--- |
| **深度研究与学术** | `deep-research`、`github-deep-research`、`academic-paper-review`、`systematic-literature-review`、`consulting-analysis` |
| **数据与内容创作** | `data-analysis`、`chart-visualization`、`ppt-generation`、`newsletter-generation`、`image-generation` |
| **工程与产品设计** | `frontend-design`、`web-design-guidelines`、`code-documentation`、`vercel-deploy` |
| **生态协同与元能力** | `dingtalk-cli`、`feishu-cli`、`claude-to-deerflow`、`find-skills`、`skill-creator`、`skill-reviewer`、`bootstrap`、`surprise-me` |

---

## 🚀 快速开始

### 环境要求

- **主推部署（单实例持久化全栈）**：Docker & Docker Compose v2（支持 `linux/arm64` 与 `linux/amd64`，建议总可用内存 ≥ 3 GiB）
- **本地源码开发**：JDK 21+、Node.js 22 LTS（仓库已内置 Maven Wrapper `./mvnw` 3.9.9，无需全局安装 Maven）
- **大模型接入**：任意 OpenAI 兼容协议网关（如 OpenAI、LiteLLM、DeepSeek、Qwen 等）；若暂无真实 API Key，可在 `.env` 设置 `LLM_MOCK_ENABLED=true` 启动零密钥演示模式

### 方式一（主推）：Docker Compose 单实例一键部署（PostgreSQL + Redis + Server + Nginx）

```bash
# 1. 克隆仓库并准备环境变量
git clone https://github.com/XiLingNote/waker-java.git
cd waker-java
cp .env.example .env && chmod 600 .env

# 2. 编辑 .env 中的关键配置（未替换占位符会在启动前立即拦截报错）：
#    DB_PASSWORD=<PostgreSQL 强密码>
#    AUTH_JWT_SECRET=<至少 32 字节随机字符串，可用 openssl rand -hex 32 生成>
#    WAKER_CHANNELS_SECRET_ENCRYPTION_KEY=<可选，32 字节 Base64/Hex AES 密钥>
#    LLM_BASE_URL=<OpenAI 兼容接口地址，如 https://api.openai.com/v1>
#    LLM_API_KEY=<真实 API Key；若仅本地预览演示，可改设 LLM_MOCK_ENABLED=true>

# 3. 执行启动前环境与配置自检，并校验 Compose 编排
bash scripts/check_env.sh --compose
docker compose -f deploy/docker-compose.yml --env-file .env config -q

# 4. 启动全栈容器（二选一）：
# 选项 A（免编译 30 秒极速体验）：直接拉取 GHCR 官方多架构预构建镜像
docker compose -f deploy/docker-compose.ghcr.yml --env-file .env up -d

# 选项 B（本地源码完整构建）：适用于二次开发或定制修改后部署
docker compose -f deploy/docker-compose.yml --env-file .env up -d --build
```

> [!TIP]
> 如需挂载宿主机 **个人钉钉 DWS CLI** 或 **个人飞书 Lark CLI**，可在 `.env` 中配置二进制绝对路径（`WAKER_DWS_BIN` / `WAKER_LARK_BIN`）并叠加对应覆盖文件：
> - 钉钉 DWS：`docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dws.yml --env-file .env up -d`
> - 飞书 Lark：`docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.lark.yml --env-file .env up -d`
> - 两者同时挂载：`docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dws.yml -f deploy/docker-compose.lark.yml --env-file .env up -d`

默认严格绑定本机回环地址 `127.0.0.1`（修改 `.env` 中的 `SERVER_PORT` 或 `WAKER_WEB_PORT` 会自动同步更新容器监听、健康探针与 Nginx 上游代理）：
- **Web 控制台 & AG-UI 网关**：`http://127.0.0.1:8080`
- **深度就绪探针（探测 DB / Redis / LLM 配置）**：`http://127.0.0.1:8010/api/health/ready`

### 方式二：本地源码开发模式（零外部容器依赖，自动加载根目录 `.env`）

```bash
# 1. 复制环境变量并修改密钥（默认 WAKER_STORAGE_MODE=memory 与 WAKER_STATE_STORE_TYPE=memory，无需安装 PG/Redis）
cp .env.example .env && chmod 600 .env
# 编辑 .env：设置至少 32 字节的 AUTH_JWT_SECRET，并填写 LLM_API_KEY（或设 LLM_MOCK_ENABLED=true）
bash scripts/check_env.sh

# 2. 使用内置 Maven Wrapper 安装兄弟模块并启动后端（默认端口 8010，自动读取根目录 .env）
./mvnw -DskipTests install
./mvnw -pl waker-server spring-boot:run

# 3. 另开终端启动前端开发控制台（Node.js 22+，默认端口 5173，自动跟随 .env 中的 SERVER_PORT 代理）
cd frontend
npm ci
npm run dev
```

打开浏览器访问 `http://127.0.0.1:5173`。若启用 `AUTH_ENABLED=true`，首次打开将引导初始化管理员账号（密码至少 8 位），后续亦支持使用个人访问令牌（PAT，前缀 `wkp_`）登录。

---

## ⚙️ 核心环境变量速查

完整配置（含沙箱 `WAKER_SANDBOX_*` 与知识库 `WAKER_KNOWLEDGE_*` / `WAKER_RAGFLOW_*` / `WAKER_LIGHTRAG_*`）请查阅 [`.env.example`](./.env.example)：

| 变量名 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `LLM_BASE_URL` / `LLM_API_KEY` | — | OpenAI / LiteLLM 兼容接口与密钥（未填且未开演示模式时启动即报错） |
| `LLM_MOCK_ENABLED` | `false` | 设为 `true` 开启零密钥本地模拟 LLM 模式（可跑通流式对话与主动简报演示） |
| `LLM_DEFAULT_MODEL` | `gpt-4o-mini` | 全局默认模型（各数字员工可单独覆盖） |
| `LLM_MAX_CONCURRENT_CALLS` | `2` | LLM 并发信号量槽位（前台交互优先抢占） |
| `WAKER_STORAGE_MODE` | 本地 `memory` / 容器 `jdbc` | 业务存储模式：`memory`（零容器内存兜底）或 `jdbc`（PostgreSQL + Flyway） |
| `WAKER_STATE_STORE_TYPE` | 本地 `memory` / 容器 `redis` | Agent 会话态存储引擎：`memory` / `redis` / `file` |
| `AUTH_ENABLED` / `AUTH_JWT_SECRET` | `true` | 控制台鉴权开关与 JWT 签名密钥（≥ 32 字节） |
| `WAKER_PROACTIVE_SCHEDULER_ENABLED` | `true` | 启用后台主动信号巡检与定时调度 |
| `WAKER_MCP_PARALLEL_SEARCH_ENABLED` | `false` | 远程搜索 MCP 开关（默认关闭，避免未授权外联） |
| `WAKER_CHANNELS_ENABLED` | `true` | 启用钉钉 Stream、飞书长连接与微信 iLink 渠道网桥 |
| `WAKER_CHANNELS_SECRET_ENCRYPTION_KEY` | 空 | 渠道凭据落盘加密密钥（AES-256-GCM） |

---

## 🛡️ 工程规范、质量校验与开源安全门禁

Waker Java 内置严格的质量与安全红线：
- **虚拟线程安全**：JDK 21 虚拟线程环境下，阻塞 I/O 链路严禁使用裸 `synchronized`，统一采用 `ReentrantLock` / `Semaphore`。
- **前后台算力隔离**：共享模型并发额度时，前台对话交互永远优先获取许可，后台主动巡检受每日预算配额（`WAKER_PROACTIVE_DAILY_BUDGET_LIMIT`）约束。
- **零信任与防注入**：文件读写防路径穿越、信号抓取防 SSRF、技能包安装防 ZipSlip、渠道密钥 AES-256-GCM 加密。

提交代码或发布前请运行全套门禁命令：

```bash
# 1. 后端代码格式校验 + 全量单元测试与集成测试
./mvnw -B spotless:check test

# 2. 前端 TypeScript 类型检查 + Vitest 单元测试 + 生产构建
cd frontend && npm run typecheck && npm run test && npm run build

# 3. 开源脱敏与工程卫生扫描（拦截硬编码密钥、内网 IP、本机路径、.env、UTF-8 BOM 与裸 synchronized）
bash scripts/check_sanitization.sh
```

---

## 📚 相关文档

- [架构设计方案 (ARCHITECTURE.md)](./docs/ARCHITECTURE.md)
- [分阶段开发方案 (DEVELOPMENT_PLAN.md)](./docs/DEVELOPMENT_PLAN.md)
- [开发进度台账 (PROGRESS.md)](./docs/PROGRESS.md)
- [安全政策与漏洞披露 (SECURITY.md)](./SECURITY.md)

---

## 🤝 参与贡献与开源协议

欢迎通过 Issue 提交 Bug 反馈与功能建议，或直接发起 Pull Request！
请确保你的 PR 通过 `./mvnw -B spotless:check test`、`npm run typecheck && npm run test` 以及 `bash scripts/check_sanitization.sh`。

本项目基于 [Apache License 2.0](./LICENSE) 协议开源。

<div align="center">
<sub>如果 Waker Java 对你构建企业级数字员工或 AgentScope Java 落地有帮助，欢迎点亮一颗 ⭐ Star 支持！</sub>
</div>
