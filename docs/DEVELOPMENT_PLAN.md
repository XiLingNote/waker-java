# Waker Java 开发计划（12 个小步原子化交付）

> **防上下文溢出原则**：每个 Step 只聚焦 **1 个高内聚子系统**（1~2 个模块），确保单次 AI 会话内可完整编码、单测、提交并清理上下文。
> **核心目标**：100% 继承 `deer-flow-java` 现有能力，换装 `agentscope-java` 底座，并新增「数字员工 + 主动值守 + 群聊派活 + HITL 审批」闭环。

---

## 阶段总览（S01 ~ S12）

| Step | 阶段归属 | 核心交付物（每次会话只做这一步） | 来源标签 | 验收门禁 |
| :--- | :--- | :--- | :--- | :--- |
| **S01** | Phase 1 | 6 模块 Maven 骨架、`WakerException`、`PriorityLlmLimiter`、Spotless 门禁、初始文档 | `[基座]` | `mvn spotless:check test` 全绿（✅ 已完成） |
| **S02** | Phase 1 | `waker-runtime`：LiteLLM 兼容配置（禁 `reasoning_effort`）、`DigitalEmployeeAgentFactory`（`HarnessAgent`）、`/agui/**` 最小流式对话 & Studio 追踪 | `[基座升级]`<br>`[Waker 新增]` | `curl` / 测试验证 `/agui` 流式对话成功 |
| **S03** | Phase 1 | `waker-server`：迁入 Auth/PAT 鉴权防爆破、`TraceId` MDC 过滤器、Models Catalog / Features / Health 接口与 Prometheus 指标 | `[继承]` | 鉴权单测与集成测试全绿 |
| **S04** | Phase 2 | `waker-storage` & `waker-runtime`：全量 Flyway DDL（原有业务表 + `digital_employees` / `signal_*` / `proactive_digests`）+ Redis `AgentStateStore` 断点续跑 | `[继承+扩展]` | PG 迁移通过 + 重启后按 `sessionId` 恢复上下文 |
| **S05** | Phase 2 | `waker-sandbox`：ARM64 Docker 沙箱（超时强杀、UTF-8 截断、笔记挂载）+ 内置文件/Bash/Web 工具（SSRF/路径穿越防护）注册为 AgentScope Tools | `[继承]` | 沙箱隔离与安全拦截测试全绿 |
| **S06** | Phase 2 | `waker-runtime`：迁入 MCP Client（连接池/OAuth/租约）与 Skills 渐进加载（ZipSlip 拦截/回滚） | `[继承]` | MCP 调用与 Skill 加载测试全绿 |
| **S07** | Phase 2 | `waker-knowledge`：迁入 5 层知识库（RAGFlow/LightRAG + Scope 校验 + 来源截断）与 DeerMem 长期记忆（半衰期淘汰/`ProjectMemory` 晋升） | `[继承]` | 知识库检索与记忆淘汰测试全绿 |
| **S08** | Phase 2 | `waker-server`：迁入 Projects / Documents / Trash / Uploads / Artifacts / Shares / Feedback / Polish 路由 + 新增 `DigitalEmployeeController` | `[继承+新增]` | 全量 REST 工作区与员工 CRUD 集成测试全绿 |
| **S09** | Phase 3 | `waker-server` & `waker-runtime`：迁入定时调度器（Cron/`stop_condition`/Outbox）+ 新增 `SignalWatcher`（0 Token 去重）与 `RelevanceGate` 轻量打分 | `[继承+新增]` | 模拟信号 -> 去重 -> 打分 -> 生成简报测试全绿 |
| **S10** | Phase 3 | `waker-server`：迁入钉钉/微信 Stream + `/connect <code>`；增强群聊 `@数字员工` 派活、主动简报推送与回复唤醒同 `sessionId` | `[继承+增强]` | IM 双向消息、群聊派活与简报唤醒测试全绿 |
| **S11** | Phase 3 | `waker-runtime` & `waker-server`：高危工具 HITL 挂起审批闭环 + 多数字员工协同与独立复核（防自审幻觉） | `[Waker 新增]` | 挂起 -> 审批放行恢复、多员工接力复核测试全绿 |
| **S12** | Phase 4 | 前端 AG-UI 控制台改造（保留工作区页面 + 新增员工/信号/简报/审批视图）+ ARM64 `docker-compose.yml` + 开源脱敏与 CI 门禁 | `[继承+交付]` | 端到端联调全通、容器内存 `<= 2g`、全量回归全绿 |

---

## 每步收尾强制动作（防上下文膨胀）

1. 完成当前 Step 编码与测试，运行：`mvn spotless:apply spotless:check test`；
2. 更新 `docs/PROGRESS.md` 记录当前进度与关键接口变化；
3. `git commit` 提交当前 Step；
4. 在 CLI 中执行 **`/compact`**（或新开一个干净会话），再进入下一个 Step。
