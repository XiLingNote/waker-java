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
  - **S14（Wave B1 ~ Wave B5：1:1 对齐原版 DeerFlow 2.0 全部核心与高阶研究能力）**：
    - `Wave B1`：修正 `preferences.mode` 语义并真落库 `users.preferences_json`，解耦 `workspace_mode` 与 4 档会话分级（`flash`/`thinking`/`pro`/`ultra`）；AG-UI 运行时全链路透传分级指令、本轮模型覆盖与审批模式（`ask`/`auto`/`full`）及撤销会话授权接口；前端落地 4 档模式、推理深度偏好、对话级模型搜索/收藏选择器与工具权限下拉；
    - `Wave B2`：复用 `threads_meta` 落地置顶、归档/恢复、`goal_state_json` 会话目标 CRUD 与跨轮注入、`POST /api/threads/{id}/compact` 手动上下文压缩；前端落地 `⌘K` 全局搜索与命令面板、Markdown/JSON 导出、章节大纲、`@` 引用、`/` 命令与 Goal Bar、6 类欢迎模板、语音输入与草稿自动保存；
    - `Wave B3`：复用 `runs` 表新增双模式 `RunRepository`、`RunRecorder` 与 `ConsoleUsageController`（`/api/console/usage`、`/api/console/runs`、`/api/threads/{id}/usage`、`/api/threads/{id}/changes`）；前端新增 `TokenUsagePage` 仪表盘、顶栏 4 档 Token 预设与上下文窗口条、消息耗时/重新生成/编辑重跑/引用卡片、`CsvTablePreview` 分页表格预览与工作区 Diff 标签页；
    - `Wave B4`：新增 `AdminUsersController`（管理员用户启停与即时失效 JWT）、记忆 JSON 导出/校验导入（`replace`/`merge`）/一键清空、定时任务 `PATCH` 在线编辑、`interval` 间隔调度与 `max_runs`/`end_at` 保险上限；前端升级 `SettingsModal` 为完整 9 大分区，增强 `ScheduledTasksPanel`（状态 Tab、搜索、Cron 预设、编辑/复制与 4 套快速模板）；
    - `Wave B5`：新增 `KnowledgeController`（`/api/knowledge/catalog`）与全链路 `knowledgeScope` 约束，复用 `subagent_batches` / `subagent_batch_items` 表新增虚拟线程并行 `SubagentBatchService` 与 `/api/threads/{id}/subagent-batches`（含暂停/恢复/取消/重试/导出 JSONL）；前端新增 `SidecarChatDrawer` 侧边追问、知识库 Scope 选择器、`SubagentBatchDrawer` 批处理面板及流式运行中 `Queue`/`Steer` 补充消息队列。
  - **S15（飞书长连接通道 + QoderWake 风格统一多平台 IM 通道 UI + 飞书官方 CLI Skill）**：
    - 后端引入飞书官方 Java SDK（`com.larksuite.oapi:oapi-sdk:2.4.25`），新增 `FeishuStreamTransport`、`FeishuStreamChannel`（`provider="feishu"`，虚拟线程安全 `ReentrantLock`、群聊 `@` 去噪、单/群聊区分与白名单校验）与 `FeishuMarkdownAdapter`（Markdown 转互动卡片 JSON + 长文本分片 + 纯文本降级）；
    - 扩展 `ChannelCapabilities` 统一 Provider Schema（新增 `description`、字段 `placeholder` 与可选 `allowed_users`），在 `ChannelsProperties`、`ChannelsConfiguration`、`ChannelGatewayService`、`application.yml` 与 `.env.example` 全链路接入 `feishu`（支持脱敏回显与可选字段保留/清空）；
    - 新增飞书官方 CLI（`@larksuite/cli` / `lark-cli`）内置 Skill `skills/builtin/feishu-cli/SKILL.md`；
    - 前端抽离 `ImChannelsPanel.tsx` 与 `channelFormHelpers.ts`，实现模仿 QoderWake 的统一多平台通道卡片（钉钉 / 飞书 / 微信）、零硬编码元数据驱动动态表单、微信扫码与手动凭据共存、统一 `/connect` 绑定码与结构化实时诊断状态，替换 `SettingsModal.tsx` 原硬编码实现。
  - **S16（统一个人 IM 助手：个人钉钉 DWS + 个人飞书 Lark）**：
    - `waker-storage` 新增 Flyway `V009__lark_personal_assistant.sql`（`lark_auto_reply_settings` 与 `lark_auto_reply_logs`）及 `lark/` JDBC/InMemory 双仓库；同步增强 `dws/` 日志仓库支持按状态与关键词查询及待审批草稿计数（`countByUserAndStatus`）；
    - `waker-server` 新增 `lark/` 个人飞书助手全栈实现（`LarkCliExecutor` 每用户配置隔离、自动复用并同步飞书渠道解密后 `app_id`/`app_secret`、`LarkAuthManager` OAuth 登录/状态查询、`LarkPersonalAssistantService` 虚拟线程增量轮询与去重、防自回复、`draft_approval`/`whitelist_auto`/`full_auto` 三档护栏、草稿发送/丢弃与启动恢复、`LarkProfileController` `/api/lark/*` 含 `/chats` 选群查询）及 `deploy/docker-compose.lark.yml`；并同步增强 `DwsProfileController` 新增 `/auto-reply/start`、`/auto-reply/stop`、`pending_drafts` 与按状态/关键词查询日志；
    - 前端新增 `PersonalImAssistantPanel.tsx` 与 `personalImHelpers.ts`（替换原 `DwsPersonalAssistantPanel.tsx`），将「个人钉钉 (DWS)」与「个人飞书 (Lark CLI)」整合为 QoderWake 风格的统一多平台个人助手面板（顶部多平台账号卡片与快捷登录/启停 + 通用接管策略表单 + 飞书选群助手 + 跨平台草稿审批与日志查询列表），并在 `client.test.ts` 与 `personalImHelpers.test.ts` 补齐单测。
  - **P0-1（`v0.1.0` 安装路径加固与离线测试自包含）**：
    - 新增 `DotenvEnvironmentPostProcessor`（自动加载根目录 `.env`、优先级低于系统环境与 CLI 参数、测试环境隔离不读宿主机 `.env`）及 `WAKER_STORAGE_MODE=auto|memory|jdbc` 零外部容器内存模式自动切换；
    - 新增 `WakerStartupConfigValidator`（启动即拦截未替换 `.env.example` 占位符、过短 JWT 密钥与缺失必填 LLM 凭据）与 `MockChatModel`（`LLM_MOCK_ENABLED=true` 零密钥演示对话与主动信号简报），并将默认模型切换为通用 OpenAI 兼容模型名 `gpt-4o-mini`；
    - 升级 `HealthController` `/api/health/ready` 为真实深度就绪探针（探测 JDBC `SELECT 1`、Redis `PING` 与 LLM 就绪配置，异常返回 `503 SERVICE_UNAVAILABLE`）；将 `waker.proactive.scheduler-enabled` 默认设为 `true`、`parallel-search` 远程 MCP 默认设为 `false`（同步解决集成测试离线自包含问题）；
    - 升级全模块版本至 `0.1.0` 并内置脚本化 Maven Wrapper `./mvnw`（Maven 3.9.9），在 `application.yml` 与 `.env.example` 补齐沙箱与知识库配置入口及 `scripts/check_env.sh` 预检脚本；
    - 打通 `deploy/docker-compose.yml` + `deploy/nginx.conf`（`NGINX_ENVSUBST_FILTER=^WAKER_`）+ `frontend/vite.config.ts` 改端口全链路，钉定全部基础镜像小版本，对齐 Node.js 22 LTS（`.nvmrc` + `package.json#engines`），补齐 CI Docker 镜像构建校验与 `release-ghcr.yml` 标签发布工作流。
  - **工作台验收反馈修复（内部会话隔离 + 单次定时任务时区 + 控制台交互补齐）**：
    - 后端 `ThreadMetaJsonHelper`、`JdbcThreadMetaRepository`、`InMemoryThreadMetaRepository` 与 `PersistentRunRecorder` 识别并标记内部系统子会话（`team:`、`review:`、`sched:`、`subagent:`），在保持 Token 用量计费外键完整性的同时不再污染 `/api/threads` 与项目对话列表；`ProactiveProperties` 默认启用对齐并在 `/api/features` 暴露 `scheduler_enabled` 与 `proactive_im_dispatch_enabled`；
    - 前端 `scheduledTaskHelpers.ts` 与 `ScheduledTasksPanel.tsx` 修复单次任务（`once`）与 `end_at` 按所选 IANA `timezone` 精确转换与回显（不再依赖浏览器本地时区），修正 `SettingsModal.tsx` 零授权工具展示为「无授权工具」；
    - 前端补齐 `WorkspacePage.tsx` 项目名称与说明在线编辑、`ProactiveSignalsPage.tsx` 信号源启停开关与站内/IM 投递范围标识、以及 `CapabilitiesMemoryPage.tsx` 长期记忆关键词实时搜索框，同步补齐前后端单测与集成测试。
  - **个人钉钉（DWS）指定群监控分析与私聊转发扩展**：
    - `waker-storage` 新增 Flyway `V010__dws_group_monitor_forward.sql`（`watch_chat_ids` 与 `forward_to_user`）并扩展 `DwsAutoReplySettingsRecord`（`scope=group`、`mode=forward`）及 JDBC/InMemory 仓库；
    - `waker-server` 扩展 `DwsPersonalAssistantService` 支持 `all-group` 监听与 `watchChatIds` 白名单 0-Token 过滤、AI 群情分析筛选（无关内容 `[SKIP]`）、`dws chat +dm` 私聊转发给指定接收人或当前授权本人，以及 `DwsProfileController` 新增 `GET /api/dws/chats`（`dws chat +my-groups`）；
    - 前端 `PersonalImAssistantPanel.tsx`、`waker.ts` 与 `client.ts` 补齐「指定钉钉群监控」、「从钉钉选群」与「分析并私聊转发给我」配置项。
  - **DWS 监听进程 `HOME` 环境变量隔离修复**：
    - 修复 `DwsUserProfileEnvProvider.resolveEnv` 未注入 `HOME` 导致 `EnvPolicy.sanitize` 后子进程缺失 `HOME`、`dws event +listen-im` 启动 `busctl` 子进程失败并超时报 `/tmp/dws-event-100` 不存在（退出码 5）的问题；现将个人隔离目录同时作为 `HOME` 注入。
    - 增强 `DwsPersonalAssistantService` 对不可重试认证错误（`not logged in` / `token data not found` / `unauthenticated`）的快速失败提示，避免无意义退避重连；并集成 `dws event consume --foreground` 托管模式，规避 Alpine/gcompat 容器中 `dws` 后台 fork `busctl` 子进程失败导致 `/tmp/dws-event-100` 发现超时的兼容性问题。同步补充 `DwsUserProfileEnvIsolationTest` 隔离断言。
  - **2026-12-25 问题总清单全量代码 Bug 集中修复（P0 安全加固 + 知识库/预览 + 主动闭环 + HITL 可靠性）**：
    - **P0 安全加固**：`deploy/docker-compose.yml` 移除 `AUTH_JWT_SECRET` 与 `DB_PASSWORD` 公开默认值兜底（改为必填 `${VAR:?...}`），并在 `WakerStartupConfigValidator` 与 `scripts/check_env.sh` 拦截已知开发弱密钥/默认密码；新增可选首次管理员引导令牌 `AUTH_BOOTSTRAP_TOKEN`（`AuthProperties` / `AuthService` 恒定时间比对 / `AuthController` / 前端 `AuthModal`）；为 `DigitalEmployeeController` 与 `SkillsController` 全量写接口补齐管理员 RBAC 鉴权；禁止员工 `workspace_dir` 配置逃逸出 `workspaceRoot` 的绝对路径；在 `WakerAguiRuntimeContextResolver` 中禁止非管理员请求 `approvalMode=full`（自动降级为 `ask`）并为未显式指定模式会话默认启用 `auto` Shell 修改/外联命令拦截；在 `TraceAndAuthFilter` 中对非公开 `/actuator/**`（如 `/actuator/prometheus`、`/actuator/metrics`）强制管理员认证。
    - **知识库「全部」范围与文档预览编码修复**：在 `ProjectDocumentRepository`（JDBC + InMemory）新增 `listActiveByUser`，修复 `ProjectDocumentKnowledgeProvider` 在未绑定单项目的 `ALL` 模式下未扫描用户活跃项目文档的问题；`ProjectDocumentService` 上传文档时同步写入确定性全文初始摘要确保即传即搜；在 `WorkspaceFileStore.resolveResponseMediaType`、`ProjectDocumentController`、`ArtifactController` 及前端 `htmlPreview.ts` / `client.ts` 补齐 UTF-8 字符集与 HTML UTF-8 文本预览页，解决中文文档在线预览乱码。
    - **主动闭环与 HITL 可靠性修复**：优化 `RelevanceGate` 用户订阅简报源评分提示词（解决常规订阅更新被误判 0.1 跳过）、支持源级阈值/关注词配置与多渠道投递扇出，并使用 `<untrusted_external_signal>` 边界标签隔离外部信号提示注入；`SignalWatcher` 支持对瞬态失败/推迟（`error`/`deferred`/`budget_exceeded`）信号重评估，且在存在瞬态未决项时不提前推进 `lastFingerprint`；`DailyBackgroundBudget` 支持从 JDBC `signal_events` 恢复当日 UTC 已消耗配额；默认开启 `waker.channels.proactive-dispatch-enabled=true`，`NotificationOutboxRepository.listDispatchable` 与 `ProactiveImDispatcher` 支持按活跃渠道过滤、失败退避重试（消除跨渠道/同渠道队头阻塞）及 `web` 简报自动向已绑定 IM 渠道扇出推送；`HitlToolApprovalHook` 将已批准重放校验绑定至 `toolName + 参数指纹`，`HitlExecutionService` 通过 `AgentStateStore` 持久化多工具部分审批恢复暂存状态，并在 `HitlAndTeamConfiguration` 新增定时过期审批单清理任务。
  - **前端多账号会话缓存隔离与 `Thread not found` 自愈修复**：
    - `threadSync.ts` 按当前登录 `userId`（`waker_java_chat_threads_v2:<userScope>`）隔离本地会话缓存，未鉴权态（`null`）禁止读写全局缓存；合并 `/api/threads` 远端列表时仅按当前账号本人拥有的 `thread_id` 白名单从旧版 `v1` 缓存无损恢复本地消息时间线，杜绝同一浏览器切换账号后跨用户会话与项目 ID 混串；
    - `App.tsx`、`ResearchWorkbenchShell.tsx`、`ResearchChatView.tsx` 与 `ChatWorkspacePage.tsx` 接入 `userScope` 状态树隔离、未鉴权后台查询守卫、无效 `projectId` 过滤，以及检测到 `Thread not found` 时自动剔除失效线程并无缝切换至新会话自动重试发送；`llmErrorFormatting.ts` 补齐 `Thread not found` 中文诊断提示，同步扩充 Vitest 单元测试（99/99 全绿）。
  - **`v0.1.1` 全栈优化与高可用底座升级（开源门面收口 + 前端分包瘦身 92% + 分布式协调 + CI 真容器 E2E）**：
    - **P0 开源门面与 `v0.1.1` 升级**：全模块与前端版本统一升至 `0.1.1`；中英文 `README.md` / `README_EN.md` 与 `docs/ARCHITECTURE.md` 全面补齐飞书长连接（Feishu Stream）、个人飞书助手（`lark-cli`）、个人钉钉群情监控与私聊转发、22 个内置 Skills（含 `feishu-cli`）与 Flyway `V001`~`V010` 演进口径，修复英文快速开始 `./mvnw` 流程并新增免编译 30 秒极速启动编排 `deploy/docker-compose.ghcr.yml`。
    - **P1 前端按需懒加载与大组件拆解**：抽离 `ResearchMessageFolds.tsx`、`PersonalImUnifiedLogsSection.tsx` 与 `publicShareHelpers.ts`，在 `App.tsx`、`ResearchWorkbenchShell.tsx`、`ResearchChatView.tsx`、`SettingsModal.tsx` 全面落地 `React.lazy` + `Suspense` 动态分包及 `vite.config.ts` Vendor 切分，首屏主业务入口包由 `965.08 kB` 降至 `75.14 kB`（gzip `21.11 kB`，消除 500 kB 大包告警），Vitest 扩充至 18 套件 101 项单测全绿。
    - **P1 沙箱安全预检与 CI 全栈真容器 E2E 冒烟**：`scripts/check_env.sh` 与 `SECURITY.md` 新增沙箱运行模式（`local` vs `docker` + `network_mode=none`）及独立渠道加密密钥生产安全检查；`.github/workflows/ci.yml` 新增穿过 Nginx `:8080` + 真实 PostgreSQL 16 + 真实 Redis 7 的管理员初始化、项目持久化与 AG-UI SSE 流式对话全链路 E2E 冒烟校验。
    - **P2 高可用多副本分布式协调与存储 SPI 底座**：新增虚拟线程安全 `ClusterLeaseCoordinator`（本地 `LocalClusterLeaseCoordinator` 与 Redis Lua 原子 `RedisClusterLeaseCoordinator`），接入后台定时调度、`SignalWatcher`、Outbox 投递及可选 IM 长连接单活主备切换（`waker.channels.cluster-single-active`）；升级 `LoginThrottle` 支持 Redis 跨实例共享防爆破锁定计数；新增 `WorkspaceStorageBackend` 与默认 `LocalWorkspaceStorageBackend` 可插拔对象存储 SPI，并补齐 `ClusterLeaseCoordinatorTest` 与 `ClusterAuthAndStorageSpiTest`。
  - **双模执行沙箱多架构自动探测与开源文档安全边界对齐**：
    - `SandboxProperties` 与 `WakerRuntimeProperties.SandboxConfigProperties` 新增 `WAKER_SANDBOX_PLATFORM=auto` 宿主机架构自动推导（按 `os.arch` 自动映射 `linux/arm64` / `linux/amd64` / `linux/arm/v7`，同步更新 `application.yml`、`.env.example` 与 `DockerArm64SandboxTest`），消除 `x86_64` 主机启用 `mode=docker` 时的架构硬编码陷阱；
    - 对齐 `README.md`、`README_EN.md`、`docs/ARCHITECTURE.md`、`SECURITY.md` 与 `scripts/check_env.sh` 中的双模受控执行沙箱表述（默认 `local` 进程护栏 + 可选多架构 Docker 容器隔离），明确补充 Docker-out-of-Docker 模式下的同路径 bind-mount 前提与 `docker.sock` 宿主机特权边界提示；并将 `Dockerfile` 构建阶段产物拷贝改为版本无关的 `/build/app.jar`，消除版本升级时的 JAR 名称硬编码漂移。
  - **主动感知闭环加固（一键测试信号 + 待汇总池 + 钉钉 OpenAPI/DWS/飞书显式投递 + Outbox 回执/死信/参数修正重试）**：
    - `waker-storage` 新增 Flyway `V011__outbox_receipt_and_dead_letter.sql`（`max_retries`、`delivery_receipt`、`delivered_at` 及死信索引），升级 `NotificationOutboxRepository`（JDBC + InMemory 双仓库）支持真实回执落库、重试达上限自动流转 `dead_letter`、`resetForRetry` 参数修正重置重试与按状态筛选；
    - `waker-runtime` 扩展 `RelevanceGate` 支持源级阈值/投递渠道/目标提取、`forceGenerateDigest` 绕过阈值强制生成简报，以及 `summarizeEventsIntoDigest` 将多条低分跳过（`skip`）事件合并生成单份汇总简报并标记 `summarized`；
    - `waker-server` 为 `DingTalkStreamTransport`/`DingTalkStreamChannel` 补齐 `ReentrantLock` 缓存 `accessToken` 与钉钉机器人主动单聊/群聊 OpenAPI（`oToMessages/batchSend`、`groupMessages/send`）直推及真实 `processQueryKey` 回执校验（严禁吞错或伪造回执，同步加固飞书通道）；新增 `DwsDirectSender` 与 `DwsPersonalAssistantService.sendDirectDmWithReceipt` 打通个人钉钉 `dws chat +dm` 直推，升级 `ProactiveImDispatcher`（显式目标严禁静默回退、指数退避重试、`dispatchOutboxById`）；在 `SignalController` 新增 `/api/signals/test`、`/api/signals/events/{id}/generate-digest`、`/api/signals/events/summarize`、`/api/signals/outbox`、`/api/signals/outbox/{id}/retry` 与 `/api/signals/digests/{id}/dispatch`；同步修正 `Dockerfile` / `frontend/Dockerfile` 至 `0.1.1`；
    - 前端升级 `ProactiveSignalsPage.tsx` 并新增 `proactiveSignalHelpers.ts`、`ProactiveSignalModals.tsx`、`OutboxRetryModal.tsx`，提供「发送测试信号」「立即生成简报」、显式 `评分 / 阈值` 与跳过原因、「待汇总池（勾选合并/一键汇总）」多渠道投递选项（`web_only` / `dingtalk` / `dws` / `feishu`）及「投递回执与 Outbox（含修改参数并重试）」面板。
- **下一步目标**：**基于 `v0.1.1` 持续收集社区反馈并按需演进 S3/MinIO 对象存储适配器。**
- **最近一次构建**：`./mvnw -B spotless:apply spotless:check test`（7/7 模块 `0.1.1` BUILD SUCCESS，88 个 Java 测试类全绿）+ 前端 `tsc` & Vitest（19/19 套件，110/110）& `vite build`（零大包告警）全绿 + `check_sanitization.sh` 全绿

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
| **S15** | 飞书长连接通道、统一多平台 IM 通道 UI 与 `lark-cli` Skill | ✅ 已完成 | `FeishuStreamChannel`/`FeishuStreamTransport`/`FeishuMarkdownAdapter` + 统一 Provider Schema + `ImChannelsPanel` 动态表单 UI + `feishu-cli` Skill；前后端测试全绿 |
| **S16** | 个人飞书助手（`lark-cli`）与统一个人 IM 助手面板 | ✅ 已完成 | Flyway V009 + `waker-storage/lark` + `waker-server/lark`（增量轮询/草稿审批/白名单代回复/选群查询）+ `PersonalImAssistantPanel` 统一钉钉/飞书面板；前后端测试全绿 |
