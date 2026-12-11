# Waker Java 进度台账（PROGRESS.md）

> **交接规则**：任何 Agent 开始工作前先读本文件与 `docs/DEVELOPMENT_PLAN.md`；每完成一个 Step（`S01 ~ S12`）必须更新本台账、跑通测试并 `git commit`。

## 当前状态
- **当前已完成**：**S08 + S09（Wave 3A 工作区全量路由、数字员工控制面与主动感知引擎全部交付）**
  - `S08`（`waker-storage` + `waker-server`）：
    - `waker-storage` 新增 `ThreadShareRecord`/`Repository`/`Jdbc*`/`InMemory*` 与 `RunFeedbackRecord`/`Repository`/`Jdbc*`/`InMemory*`，补全 `WakerStorageAutoConfiguration` 全量 16 个 JDBC Repository Bean 注册，并在 `WorkspaceConfiguration` 提供无数据库回退（`InMemoryThreadMetaRepository`、`InMemoryProjectRepository`、`InMemoryProjectDocumentRepository`、`InMemoryThreadShareRepository`、`InMemoryRunFeedbackRepository`）；
    - `waker-server` 迁入并完善全量工作区与工具 REST 路由：Projects/Documents/Trash（SHA-256 去重、回收站恢复与清理、CSP 沙箱预览）、Uploads/Artifacts（`WorkspaceFileStore` 路径穿越与 symlink 拦截、ZIP 归档、`expected_sha256` 乐观锁更新）、Shares/Feedback/InputPolish、Memory（对接 S07 `DeerMemService`）、MCP（对接 S06 `McpClientManager`）、Skills（对接 S06 `SkillCatalog` + `SkillMutationService` ZIP 安装/启停/卸载）；
    - 新增 `DigitalEmployeeController` & `DigitalEmployeeService`（`/api/employees` 全生命周期 CRUD + `/enable` + `/disable` + `/policy`，联动 `DigitalEmployeeAgentFactory.evictAgent(...)` 与 `DigitalEmployeeAguiRegistrar.sync()` 实现 AG-UI 热更新与默认员工删除保护）。
  - `S09`（`waker-storage` + `waker-runtime` + `waker-server`）：
    - `waker-storage` 新增 `ScheduledTask*` / `ScheduledTaskRun*` / `NotificationOutbox*`（含确定性 ID 与 `enqueueIfAbsent` 原子防重投）的 JDBC 与 InMemory 仓库，并补齐 `InMemorySignalSourceRepository` / `InMemorySignalEventRepository`（原子 `(sourceId, contentHash)` 去重） / `InMemoryProactiveDigestRepository`；
    - `waker-runtime` 新增 `CronScheduleHelper`、`TaskSchedulerService`（Cron/`once`、虚拟线程 + `TraceContext` 透传、`[STOP_SCHEDULE]` 自动终止、失败隔离、`Priority.BACKGROUND` 算力保护与 Outbox 防重投）以及 `SignalWatcher` + `SafeHttpSignalFetcher`（RSS/Git/Webhook/WebDiff、SSRF 与重定向二次校验、XXE 防护、`WebhookSignatureVerifier` HMAC-SHA256 恒定时间验签、0 Token Content-Hash 去重）+ `RelevanceGate`（`DailyBackgroundBudget` 单日配额、`Priority.BACKGROUND` 严格优先级与禁 `reasoning_effort`、高价值信号触发数字员工生成简报落盘 `proactive_digests` 并同步写入 `AgentStateStore` 供后续唤醒）；
    - `waker-server` 新增 `ScheduledTaskController`（`/api/scheduled-tasks`）、`SignalController`（`/api/signals/*` & `/api/digests/*`）、`ProactiveSchedulingConfiguration` 与 `TraceAndAuthFilter` 匿名 Webhook 强制 HMAC 校验增强。
- **下一步目标**：**S10 + S11（Wave 3B）** — 钉钉/微信 Stream、群聊 `@数字员工` 派活与简报回复唤醒同 `sessionId`（S10）；高危工具 HITL 挂起审批闭环与多数字员工协同独立复核（S11）
- **最近一次构建**：`mvn spotless:apply spotless:check test` — 7/7 模块 BUILD SUCCESS（123/123 单测与集成测试全部通过：`waker-common` 7、`waker-storage` 13、`waker-knowledge` 14、`waker-sandbox` 12、`waker-runtime` 53、`waker-server` 24）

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
| **S09** | 定时调度器、`SignalWatcher` 与 `RelevanceGate` | ✅ 已完成 | Cron/`once`/`[STOP_SCHEDULE]`/Outbox 防重投调度器 + SSRF/HMAC/0-Token 去重 `SignalWatcher` + `Priority.BACKGROUND` 单日预算 `RelevanceGate` + `/api/scheduled-tasks`、`/api/signals/*`、`/api/digests/*`；全量 123/123 全绿 |
| **S10** | 钉钉/微信 Stream、群聊 `@数字员工` 与简报唤醒 | ⬜ 待开始 | IM 双向协同闭环 |
| **S11** | 高危工具 HITL 审批与多数字员工协同复核 | ⬜ 待开始 | 挂起恢复 + 独立复核 |
| **S12** | 前端 AG-UI 控制台改造、ARM64 容器交付与开源 CI | ⬜ 待开始 | 生产验收与脱敏 |
