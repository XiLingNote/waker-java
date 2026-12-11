# Waker Java 进度台账（PROGRESS.md）

> **交接规则**：任何 Agent 开始工作前先读本文件与 `docs/DEVELOPMENT_PLAN.md`；每完成一个 Step（`S01 ~ S12`）必须更新本台账、跑通测试并 `git commit`。

## 当前状态
- **当前已完成**：**S05 + S06 + S07（Wave 2 全部交付并集成验收）**
  - `S05`（`waker-sandbox`）：ARM64 Docker 沙箱（`DockerArm64Sandbox` + `LocalProcessSandbox` + `SandboxManager` + `AcquireSerializer`/`FileOperationLock` + `EnvPolicy` + `Utf8ByteTruncator`）+ 内置文件/Bash/Web 工具（`SafePathValidator` 路径穿越/symlink 拦截、`UrlSafetyValidator` SSRF 拦截与重定向二次校验、`WorkspaceChangeTracker`）+ AgentScope `Toolkit` 能力门控适配器（`WakerSandboxToolkitFactory`）
  - `S06`（`waker-runtime`）：MCP Client 连接池/OAuth 单飞刷新/引用计数租约（`McpServerConfig`/`McpOAuthTokenStore`/`McpTaskLeaseManager`/`McpClientManager`）+ Skills 渐进加载与安全安装（`SkillCatalog`/`SkillFrontmatterParser`/`SkillInstaller`/`SkillMutationService`，Central Directory symlink 拦截、流式 ZipBomb 拦截、失败原子回滚）
  - `S07`（`waker-knowledge`）：5 层企业知识库（L1 `KnowledgeScopeValidator`、L2 `ProjectDocumentKnowledgeProvider`、L3 `RagFlowProvider` / `LightRagProvider` + `CompositeKnowledgeGateway`、L4 `KnowledgeSourceFormatter` 脱敏截断、L5 `WakerKnowledgeTools` / `KnowledgeToolFactory`）+ DeerMem 长期记忆（`MemoryMessageFilter`、`MemoryExtractor`、`FactEvictionScorer` 半衰期衰减淘汰、`DeerMemService` Global/Project 隔离与 `ProjectMemory` 晋升 + `InMemoryMemoryRepository` 无库回退）+ `WakerKnowledgeAutoConfiguration`
  - **Wave 2 运行时统一集成**：在 `WakerRuntimeProperties`、`WakerRuntimeAutoConfiguration` 与 `DigitalEmployeeAgentFactory` 中非侵入式接入 S05 沙箱工具、S06 MCP/Skills 与 S07 知识库/DeerMem 工具（按 `allowedTools` 精准门控，向后兼容旧构造器与默认员工隔离策略）
- **下一步目标**：**S08 ~ S11（Wave 3）** — 工作区全量 REST 路由与 `DigitalEmployeeController`（S08）、定时调度器/`SignalWatcher`/`RelevanceGate`（S09）、钉钉/微信 Stream 与群聊 `@数字员工`/简报唤醒（S10）、高危工具 HITL 审批与多数字员工协同复核（S11）
- **最近一次构建**：`mvn spotless:apply spotless:check test` — 7/7 模块 BUILD SUCCESS（98/98 单测与集成测试全部通过：`waker-common` 7、`waker-storage` 7、`waker-knowledge` 14、`waker-sandbox` 12、`waker-runtime` 44、`waker-server` 14）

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
| **S08** | 工作区全量路由与 `DigitalEmployeeController` | ⬜ 待开始 | Projects/Docs/Trash/Artifacts/Shares/员工管理 |
| **S09** | 定时调度器、`SignalWatcher` 与 `RelevanceGate` | ⬜ 待开始 | 主动感知引擎核心 |
| **S10** | 钉钉/微信 Stream、群聊 `@数字员工` 与简报唤醒 | ⬜ 待开始 | IM 双向协同闭环 |
| **S11** | 高危工具 HITL 审批与多数字员工协同复核 | ⬜ 待开始 | 挂起恢复 + 独立复核 |
| **S12** | 前端 AG-UI 改造、ARM64 容器交付与开源 CI | ⬜ 待开始 | 生产验收与脱敏 |
