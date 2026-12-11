# Waker Java 进度台账（PROGRESS.md）

> **交接规则**：任何 Agent 开始工作前先读本文件与 `docs/DEVELOPMENT_PLAN.md`；每完成一个 Step（`S01 ~ S12`）必须更新本台账、跑通测试并 `git commit`。

## 当前状态
- **当前已完成**：**S04**（`waker-storage` + `waker-runtime` + `waker-server`：全量 Flyway DDL `V001`+`V002` 共 25 张表、11 个 PostgreSQL JDBC 仓库与自动回退装配、基于 AgentScope `JsonCodec` 与 5 个 Redis Lua 脚本的 `RedisAgentStateStore` 断点续跑、数据库驱动的 `PersistentDigitalEmployeeRegistry` 与全链路 JDBC/AG-UI 集成验证）
- **下一步目标**：**S05 / S06 / S07**（Wave 2 并行隔离分支：`waker-sandbox` ARM64 沙箱与内置工具、`waker-runtime` MCP Client 与 Skills 渐进加载、`waker-knowledge` 5 层知识库与 DeerMem 长期记忆）
- **最近一次构建**：`mvn spotless:apply spotless:check test` — 7/7 模块 BUILD SUCCESS（52/52 单测与集成测试全部通过：`waker-common` 7、`waker-storage` 7、`waker-runtime` 24、`waker-server` 14）

## Step 进度表

| Step | 名称 | 状态 | 备注 |
| :--- | :--- | :--- | :--- |
| **S01** | 工程骨架与优先级限流器 | ✅ 已完成 | 7/7 模块构建通过，Spotless + 单测全绿（2/2） |
| **S02** | AgentScope 运行时、`DigitalEmployeeAgentFactory` 与 AG-UI 闭环 | ✅ 已完成 | 新增 `LlmRequestBodySanitizer`、`SanitizingHttpTransport`、`PriorityGuardedModel`、`LlmMetricsRecorder`、`DefaultWakerLlmModelFactory`、`DigitalEmployeeProfile`、`DigitalEmployeeRegistry`、`InMemoryDigitalEmployeeRegistry`、`DigitalEmployeeAgentFactory`、`AgentScopeStudioLifecycle`、`DigitalEmployeeAguiRegistrar`；21/21 全绿 |
| **S03** | Auth/PAT 鉴权、TraceId、Models/Features 与 Prometheus | ✅ 已完成 | 新增 `ErrorCode`、`JsonUtils`、`TraceContext`、`UserRepository`/`PatRepository` 接口及默认内存实现、`AuthService`/`AuthController`/`LoginThrottle`/`JwtTokenService`/`PatTokenService`、`TraceAndAuthFilter`、`GlobalExceptionHandler`、`ModelsController`、`FeaturesController`、`HealthController`（含 `/api/health/ready`）与 `/actuator/prometheus`；37/37 全绿 |
| **S04** | 全量 Flyway DDL 与 Redis `AgentStateStore` 断点续跑 | ✅ 已完成 | 全量 Flyway `V001`（20 张核心表）+`V002`（5 张 Waker 专属表：`digital_employees`/`signal_sources`/`signal_events`/`proactive_digests`/`tool_approval_requests`）；11 个 PostgreSQL JDBC 仓库；`RedisAgentStateStore` + `SpringDataRedisStateClient`（Lua 原子 CAS/TTL，零 `KEYS *`）+ `PersistentDigitalEmployeeRegistry`；52/52 全绿 |
| **S05** | ARM64 沙箱与内置文件/Bash/Web 工具 | ⬜ 待开始 | Wave 2 并行入口（迁自 `deer-flow-java`） |
| **S06** | MCP Client 与 Skills 渐进加载 | ⬜ 待开始 | 迁自 `deer-flow-java` |
| **S07** | 5 层知识库与 DeerMem 长期记忆 | ⬜ 待开始 | 迁自 `deer-flow-java` |
| **S08** | 工作区全量路由与 `DigitalEmployeeController` | ⬜ 待开始 | Projects/Docs/Trash/Artifacts/Shares/员工管理 |
| **S09** | 定时调度器、`SignalWatcher` 与 `RelevanceGate` | ⬜ 待开始 | 主动感知引擎核心 |
| **S10** | 钉钉/微信 Stream、群聊 `@数字员工` 与简报唤醒 | ⬜ 待开始 | IM 双向协同闭环 |
| **S11** | 高危工具 HITL 审批与多数字员工协同复核 | ⬜ 待开始 | 挂起恢复 + 独立复核 |
| **S12** | 前端 AG-UI 改造、ARM64 容器交付与开源 CI | ⬜ 待开始 | 生产验收与脱敏 |
