# Waker Java 架构设计方案（v1.0）

## 一、 设计目标

**Waker Java** 是面向企业级生产环境的**主动式数字员工平台（Proactive Digital Employee Platform）**：
- **底座托管**：全面采用 **`agentscope-java`**（`HarnessAgent`、`AgentStateStore`、AG-UI、MCP、A2A）接管 Agent 运行时，不再重复造轮子维护底层状态机与上下文压缩引擎。
- **主动感知**：在被动对话之外，建立 `SignalWatcher -> 去重过滤 -> RelevanceGate 轻量裁判 -> HarnessAgent 深度分析 -> IM 主动推送 -> 交互唤醒` 的完整闭环。
- **资产复用**：平滑承接前期验证过的 PostgreSQL 业务模型、5 层知识库（RAGFlow / LightRAG）、ARM64 Docker 沙箱及 LiteLLM 兼容经验。

---

## 二、 四层解耦架构

```mermaid
flowchart TB
    subgraph L1["L1: 交互与触发层 (Entry & Triggers)"]
        Web["React/Next.js 前端 (AG-UI 客户端)"]
        IM["钉钉 / 微信 Stream (双向消息 + /connect 绑定)"]
        Watcher["SignalWatcher (RSS / Git / 网页Diff / Webhook)"]
        Cron["Scheduler (周期巡检与日报)"]
    end

    subgraph L2["L2: 网关与业务控制面 (Control Plane)"]
        AGUI["AG-UI Gateway (agentscope-agui-spring-boot-starter)"]
        BizAPI["业务 REST API (Auth / Projects / Docs / Signals)"]
        Dispatcher["Proactive Dispatcher (Hash去重 + RelevanceGate)"]
        IMBridge["IM 路由器 (sessionId 映射与推送)"]
    end

    subgraph L3["L3: Agent 运行时核心 (AgentScope Runtime)"]
        Harness["HarnessAgent (Skills / 自动压缩 / Subagent)"]
        StateStore["AgentStateStore (Redis 跨进程唤醒)"]
    end

    subgraph L4["L4: 能力与执行平面 (Tools & Infra)"]
        KB["5层知识库 & ProjectMemory"]
        Sandbox["ARM64 Docker 沙箱"]
        Guard["LlmConcurrencyGuard (前台优先 / 后台配额 / 禁reasoning_effort)"]
        PG[("PostgreSQL")]
        RD[("Redis")]
    end

    Web -->|AG-UI SSE| AGUI
    Web -->|REST| BizAPI
    IM <--> IMBridge
    Watcher --> Dispatcher
    Cron --> Dispatcher

    AGUI --> Harness
    IMBridge --> Harness
    Dispatcher -->|高价值信号| Harness
    Harness <--> StateStore

    Harness --> KB
    Harness --> Sandbox
    Harness --> Guard
    BizAPI <--> PG
    Dispatcher <--> PG
    StateStore <--> RD
```

---

## 三、 模块依赖边界（单向无环）

```text
waker-server
 ├── waker-runtime   ──▶ waker-knowledge, waker-sandbox, waker-common
 ├── waker-knowledge ──▶ waker-storage, waker-common
 ├── waker-sandbox   ──▶ waker-common
 └── waker-storage   ──▶ waker-common
```

1. **`waker-common`**：统一异常（`WakerException`）、`TraceContext` MDC 透传、路径安全校验、前后台优先级并发限流器（`PriorityLlmLimiter`）。
2. **`waker-storage`**：PostgreSQL + Flyway DDL（`projects`、`project_documents`、`signal_sources`、`signal_events`、`proactive_digests`、`channel_thread_bindings`）。
3. **`waker-knowledge`**：5 层可插拔知识库（Scope 校验、来源截断脱敏、RAGFlow / LightRAG）与 `ProjectMemory`。
4. **`waker-sandbox`**：ARM64 容器隔离执行器（命令超时强杀、输出截断防 OOM）。
5. **`waker-runtime`**：`agentscope-java` 核心集成（`HarnessAgent` 工厂、`AgentStateStore`、LiteLLM 兼容拦截、Tools/MCP 注册）。
6. **`waker-server`**：Spring Boot 启动类、AG-UI 端点、业务 REST Controller、钉钉/微信 Stream 渠道、主动感知调度引擎。

---

## 四、 关键工程红线

1. **前后台算力隔离**：共享 LLM Key 池时，前台交互请求永远高优先级抢占并发槽位；后台主动巡检仅在空闲窗口运行并设单日 Token 上限。
2. **LiteLLM 兼容**：严禁发送 `reasoning_effort` 字段（避免中转 Gemini 卡死）。
3. **虚拟线程安全**：JDK 21 虚拟线程环境下，阻塞 I/O 周围严禁使用 `synchronized`，统一使用 `ReentrantLock` 或 `Semaphore`。
4. **状态分区**：Redis（`AgentStateStore`）只存 Agent 运行态；PostgreSQL 只存业务事实与审计记录。
