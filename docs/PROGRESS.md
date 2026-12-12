# Waker Java 进度台账（PROGRESS.md）

> **交接规则**：任何 Agent 开始工作前先读本文件与 `docs/DEVELOPMENT_PLAN.md`；每完成一个 Step（`S01 ~ S12`）必须更新本台账、跑通测试并 `git commit`。

## 当前状态
- **当前已完成**：**S01 ~ S12（Wave 1 ~ Wave 4 全部完成并验收交付）**
  - `S08`（`waker-storage` + `waker-server`）：
    - `waker-storage` 新增 `ThreadShare*`、`RunFeedback*` JDBC 与 InMemory 仓库；`WorkspaceConfiguration` 与 `WakerStorageAutoConfiguration` 提供无库内存兜底与全量 JDBC 注册；
    - `waker-server` 迁入并完善 Projects / Documents / Trash / Uploads / Artifacts / Shares / Feedback / InputPolish / Memory / MCP / Skills 全套 REST 路由（含 `WorkspaceFileStore` 路径穿越与 symlink 拦截、CSP 沙箱预览、SHA-256 去重与乐观锁更新、Skill ZIP 安全安装与启停）；
    - 新增 `DigitalEmployeeController` & `DigitalEmployeeService`（`/api/employees` 全生命周期 CRUD、启停与策略更新，实时联动 `DigitalEmployeeAgentFactory.evictAgent(...)` 与 `DigitalEmployeeAguiRegistrar.sync()`，保护默认员工不被删除）。
  - `S09`（`waker-storage` + `waker-runtime` + `waker-server`）：
    - `waker-storage` 新增 `ScheduledTask*` / `ScheduledTaskRun*` / `NotificationOutbox*`（含确定性主键与 `enqueueIfAbsent` 原子防重投）以及 `InMemorySignal*` 内存仓库；
    - `waker-runtime` 新增 `CronScheduleHelper`、`TaskSchedulerService`（Cron/`once`、`[STOP_SCHEDULE]` 自动终止、虚拟线程 + `TraceContext` 隔离执行、`Priority.BACKGROUND` 保护、Outbox 防重投）以及 `SignalWatcher` + `SafeHttpSignalFetcher`（RSS/Git/Webhook/WebDiff、SSRF 与重定向每跳校验、XXE 防护、`WebhookSignatureVerifier` HMAC-SHA256 恒定时间验签、0 Token Content-Hash 去重）+ `RelevanceGate`（`DailyBackgroundBudget` 单日配额、`Priority.BACKGROUND` 与禁 `reasoning_effort`、高价值信号触发数字员工生成简报落盘 `proactive_digests` 并种子化 `AgentStateStore` 会话上下文）；
    - `waker-server` 新增 `ScheduledTaskController`（`/api/scheduled-tasks`）、`SignalController`（`/api/signals/*` & `/api/digests/*`）、`ProactiveSchedulingConfiguration` 与 `TraceAndAuthFilter` 匿名 Webhook 强制 HMAC 校验。
  - `S10`（`waker-storage` + `waker-server`）：
    - `waker-storage` 新增 `ChannelThreadBinding*`（含 `session_id` 与 `employee_id` 字段）、`ChannelConnection*`、`ChannelConnectCode*`（并发原子 `consumeCode`）、`ChannelRuntimeConfig*`（乐观版本号与 `ChannelSecretCrypto` AES-256-GCM 字段加密）的 JDBC 与 InMemory 实现；
    - `waker-server` 迁入并增强钉钉 Stream（`app-stream-client`）与微信 iLink 虚拟线程长轮询连接器、`/connect <code>` 绑定、`/api/channels/**` 全量控制端点、`EmployeeMentionResolver` 群聊 `@数字员工` 路由派活、以及 `ProactiveImDispatcher` + `ProactiveSessionTracker` 主动简报 IM 推送与用户回复自动唤醒同 `sessionId`（继承 `AgentStateStore` 断点上下文）。
  - `S11`（`waker-storage` + `waker-runtime` + `waker-server`）：
    - `waker-storage` 新增 `InMemoryToolApprovalRepository`（CAS `decide` + 过期清理）；
    - `waker-runtime` 新增 `ToolApprovalPolicy`、`HitlApprovalContext`、`HitlToolApprovalHook`（基于 AgentScope `PostReasoningEvent.stopAgent()` 拦截未批准高危工具并落库 `tool_approval_requests`）、`HitlExecutionService`（CAS 并发防重放、真实 `Toolkit.callTool` 执行与 `MsgRole.TOOL` `ToolResultBlock` 喂回同 `sessionId` 恢复推理，及拒绝安全收尾）；并基于 `DigitalEmployeeAgentFactory` 保留全构造器向后兼容完成可选挂载；
    - `waker-runtime` 新增多数字员工协同引擎 `EmployeeTeamOrchestrator` & `IndependentReviewerSelector`（DAG 拓扑分层与环检测、虚拟线程层内并行、显式交接账本、硬性禁止自审 `reviewer == assignee` 抛出 `409 CONFLICT`、独立隔离 `reviewSessionId` 交叉审校、`CHANGES_REQUESTED` 打回修正再复核闭环）；
    - `waker-server` 新增 `ToolApprovalController`（`/api/approvals/**`，含 `202 TOOL_APPROVAL_REQUIRED` 与审批恢复闭环）和 `TeamCollaborationController`（`/api/teams/**`）。
  - `S12`（`frontend/` + `deploy/` + `Dockerfile` + `.github/workflows/ci.yml` + 文档）：
    - 交付 React 19 + TypeScript + TailwindCSS v4 + TanStack Query 前端控制台（`frontend/`），覆盖 AG-UI SSE 实时流式对话与 HITL 守护模式、项目工作区与回收站、数字员工生命周期与实时 AG-UI 同步、主动信号源/简报唤醒/定时调度、HITL 高危工具审批中心、多员工 DAG 协同与防自审交叉复核、Skills/MCP/DeerMem 记忆管理、系统设置与 IM 渠道绑定/微信扫码；
    - 交付 ARM64 多阶段生产 `Dockerfile`、`frontend/Dockerfile`、`deploy/nginx.conf`（SSE 零缓冲代理 `/agui/`）与 `deploy/docker-compose.yml`（PostgreSQL 16 + Redis 7 + `waker-server` `mem_limit: 2g` & `-XX:MaxRAMPercentage=70.0` + `waker-frontend`，全量与 `.env.example` 对齐）；
    - 交付开源脱敏与虚拟线程合规扫描脚本 `scripts/check_sanitization.sh`（及 `scripts/check_sanitization.py`）、GitHub Actions `.github/workflows/ci.yml`、`SECURITY.md` 与 `README.md` 快速启动文档。
  - **S13（联调加固 + DeerFlow 研究工作台双模式 1:1 功能对齐）**：
    - 后端补齐工作区/AG-UI 上下文桥接（`ThreadSandboxWorkspaceBridge`、`WakerAguiRuntimeContextResolver`、`ProjectContextProviderAdapter`、`V003__widen_thread_id_columns.sql`）、前端 5 项 P0/P1 修复（微信 iLink 扫码与钉钉脱敏回显、`once` 单次调度、多员工防误关交叉复核、员工模型回退默认与审批 0 工具告警、PAT 鉴权预览/下载与 AG-UI `RAW` 错误帧）；
    - 新增「数字员工控制台 ⇄ 研究工作台（DeerFlow 风格）」双模式切换与 `GET/PATCH /api/auth/preferences` 偏好持久化，完整交付三栏沉浸式研究对话台、右侧 Artifact 富媒体分栏预览/SHA-256 乐观锁编辑/一键归档项目书架、公开只读分享页与分享撤销管理、项目指令 UTF-8 字节配额、DeerMem 记忆在线编辑/Markdown 全景/双晋升、Skills 自定义诊断与详情、MCP 健康探测、独立定时任务面板，以及后端 `/api/threads` 线程列表跨端持久化（JDBC + InMemory 双模式）。
- **下一步目标**：**全部阶段（S01 ~ S13）已收官交付，可随时发布或按业务需求迭代扩展。**
- **最近一次构建**：`mvn -o test`（7/7 模块 BUILD SUCCESS，145/145 后端单测与集成测试全绿）+ `frontend`（`tsc --noEmit`、Vitest 6/6 文件 34/34 用例、`vite build`）+ 源码脱敏与虚拟线程合规扫描 0 违规

## Step 进度表

| Step | 名称 | 状态 | 备注 |
| :--- | :--- | :--- | :--- |
| **S01** | 工程骨架与优先级限流器 | ✅ 已完成 | 7/7 模块构建通过，Spotless + 单测全绿（2/2） |
| **S02** | AgentScope 运行时、`DigitalEmployeeAgentFactory` 与 AG-UI 闭环 | ✅ 已完成 | 新增 `LlmRequestBodySanitizer`、`SanitizingHttpTransport`、`PriorityGuardedModel`、`LlmMetricsRecorder`、`DefaultWakerLlmModelFactory`、`DigitalEmployeeProfile`、`DigitalEmployeeRegistry`、`InMemoryDigitalEmployeeRegistry`、`DigitalEmployeeAgentFactory`、`AgentScopeStudioLifecycle`、`DigitalEmployeeAguiRegistrar`；21/21 全绿 |
| **S03** | Auth/PAT 鉴权、TraceId、Models/Features 与 Prometheus | ✅ 已完成 | 新增 `ErrorCode`、`JsonUtils`、`TraceContext`、`UserRepository`/`PatRepository` 接口及默认内存实现、`AuthService`/`AuthController`/`LoginThrottle`/`JwtTokenService`/`PatTokenService`、`TraceAndAuthFilter`、`GlobalExceptionHandler`、`ModelsController`、`FeaturesController`、`HealthController`（含 `/api/health/ready`）与 `/actuator/prometheus`；37/37 全绿 |
| **S04** | 全量 Flyway DDL 与 Redis `AgentStateStore` 断点续跑 | ✅ 已完成 | 全量 Flyway `V001`（20 张核心表）+`V002`（5 张 Waker 专属表：`digital_employees`/`signal_sources`/`signal_events`/`proactive_digests`/`tool_approval_requests`）；11 个 PostgreSQL JDBC 仓库；`RedisAgentStateStore` + `SpringDataRedisStateClient`（Lua 原子 CAS/TTL，零 `KEYS *`）+ `PersistentDigitalEmployeeRegistry`；52/52 全绿 |
| **S05** | ARM64 沙箱与内置文件/Bash/Web 工具 | ✅ 已完成 | `DockerArm64Sandbox`、`LocalProcessSandbox`、`SandboxManager`/`SandboxRunner`、`SafePathValidator`、`EnvPolicy`、`Utf8ByteTruncator`、`BuiltInFileTools`、`BashTool`、`UrlSafetyValidator`/`WebTools`、`WakerSandboxToolkitFactory`；12/12 单测全绿 |
| **S06** | MCP Client 与 Skills 渐进加载 | ✅ 已完成 | `McpServerConfig`/`McpOAuthTokenStore`/`McpTaskLeaseManager`/`McpClientManager`、`SkillCatalog`/`SkillFrontmatterParser`/`SkillInstaller`/`SkillMutationService`（ZipSlip/symlink/ZipBomb 拦截与原子回滚）；`waker-runtime` 44/44 全绿 |
| **S07** | 5 层知识库与 DeerMem 长期记忆 | ✅ 已完成 | `KnowledgeScopeValidator`、`ProjectDocumentKnowledgeProvider`、`RagFlowProvider`、`LightRagProvider`、`CompositeKnowledgeGateway`、`KnowledgeSourceFormatter`、`WakerKnowledgeTools`/`KnowledgeToolFactory`、`DeerMemService`/`FactEvictionScorer`/`MemoryExtractor`/`MemoryMessageFilter`、`WakerKnowledgeAutoConfiguration`；14/14 单测全绿，Wave 2 全量 98/98 全绿 |
| **S08** | 工作区全量路由与 `DigitalEmployeeController` | ✅ 已完成 | Projects/Documents/Trash/Uploads/Artifacts/Shares/Feedback/Polish/Memory/MCP/Skills 全量路由 + `DigitalEmployeeController`（联动 `evictAgent` 与 AG-UI 同步）+ `Share`/`Feedback` JDBC/InMemory 仓库 |
| **S09** | 定时调度器、`SignalWatcher` 与 `RelevanceGate` | ✅ 已完成 | Cron/`once`/`[STOP_SCHEDULE]`/Outbox 防重投调度器 + SSRF/HMAC/0-Token 去重 `SignalWatcher` + `Priority.BACKGROUND` 单日预算 `RelevanceGate` + `/api/scheduled-tasks`、`/api/signals/*`、`/api/digests/*` |
| **S10** | 钉钉/微信 Stream、群聊 `@数字员工` 与简报唤醒 | ✅ 已完成 | 钉钉 Stream / 微信 iLink 连接器 + `/connect <code>` + `ChannelSecretCrypto` AES-GCM 加密 + 群聊 `@数字员工` 路由派活 + 主动简报推送与回复唤醒同 `sessionId` |
| **S11** | 高危工具 HITL 审批与多数字员工协同复核 | ✅ 已完成 | `HitlToolApprovalHook`（`PostReasoningEvent` 拦截挂起 + CAS 审批 + `Toolkit` 恢复）+ `EmployeeTeamOrchestrator`（DAG 并行 + 显式交接 + 防自审独立复核）；Wave 3 全量 142/142 全绿 |
| **S12** | 前端 AG-UI 控制台改造、ARM64 容器交付与开源 CI | ✅ 已完成 | React 19 AG-UI 控制台、ARM64 多阶段 Dockerfile & Compose（<=2g）、脱敏门禁与 CI 全绿 |
