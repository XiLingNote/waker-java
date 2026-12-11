# Waker Java 进度台账（PROGRESS.md）

> **交接规则**：任何 Agent 开始工作前先读本文件与 `docs/DEVELOPMENT_PLAN.md`；每完成一个 Step（`S01 ~ S12`）必须更新本台账、跑通测试并 `git commit`。

## 当前状态
- **当前已完成**：**S01**（6 模块 Maven 骨架、`WakerException`、`PriorityLlmLimiter`、Spotless、`agentscope-bom:2.0.5`）
- **下一步目标**：**S02**（`waker-runtime`：LiteLLM 兼容配置、`DigitalEmployeeAgentFactory`、`/agui/**` 最小流式对话闭环）
- **最近一次构建**：`mvn spotless:apply spotless:check test` — 7/7 模块 BUILD SUCCESS（2/2 单测通过）

## Step 进度表

| Step | 名称 | 状态 | 备注 |
| :--- | :--- | :--- | :--- |
| **S01** | 工程骨架与优先级限流器 | ✅ 已完成 | 7/7 模块构建通过，Spotless + 单测全绿 |
| **S02** | AgentScope 运行时、`DigitalEmployeeAgentFactory` 与 AG-UI 闭环 | ⬜ 待开始 | 下一步入口 |
| **S03** | Auth/PAT 鉴权、TraceId、Models/Features 与 Prometheus | ⬜ 待开始 | 迁自 `deer-flow-java` |
| **S04** | 全量 Flyway DDL 与 Redis `AgentStateStore` 断点续跑 | ⬜ 待开始 | 继承业务表 + 数字员工/信号表 |
| **S05** | ARM64 沙箱与内置文件/Bash/Web 工具 | ⬜ 待开始 | 迁自 `deer-flow-java` |
| **S06** | MCP Client 与 Skills 渐进加载 | ⬜ 待开始 | 迁自 `deer-flow-java` |
| **S07** | 5 层知识库与 DeerMem 长期记忆 | ⬜ 待开始 | 迁自 `deer-flow-java` |
| **S08** | 工作区全量路由与 `DigitalEmployeeController` | ⬜ 待开始 | Projects/Docs/Trash/Artifacts/Shares/员工管理 |
| **S09** | 定时调度器、`SignalWatcher` 与 `RelevanceGate` | ⬜ 待开始 | 主动感知引擎核心 |
| **S10** | 钉钉/微信 Stream、群聊 `@数字员工` 与简报唤醒 | ⬜ 待开始 | IM 双向协同闭环 |
| **S11** | 高危工具 HITL 审批与多数字员工协同复核 | ⬜ 待开始 | 挂起恢复 + 独立复核 |
| **S12** | 前端 AG-UI 改造、ARM64 容器交付与开源 CI | ⬜ 待开始 | 生产验收与脱敏 |
