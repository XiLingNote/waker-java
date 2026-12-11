# Waker Java

> **基于 `agentscope-java` 2.0.5 + Spring Boot 3.5 + React 19 的企业级主动式数字员工平台**
>
> 全面承接单机版 Waker 能力，以 **Java 21 虚拟线程 + AgentScope `HarnessAgent` + AG-UI SSE + PostgreSQL + Redis** 重构为高可用企业级生产平台，形成「事件感知 -> 0-Token 去重与价值裁判 -> 主动简报与 IM 推送 -> AG-UI/IM 对话唤醒 -> 高危工具 HITL 审批 -> 多员工防自审协同」完整闭环。

---

## 核心能力矩阵

| 模块 / 能力 | 说明 |
| :--- | :--- |
| **`waker-common`** | 统一错误体系（`WakerException` / `ErrorCode`）、`TraceContext` MDC 透传、前后台优先级并发限流器（`PriorityLlmLimiter`） |
| **`waker-storage`** | Flyway 25 张核心业务表（`V001` 工作区/用户/线程/任务/渠道 + `V002` 数字员工/信号/简报/HITL 审批）、JDBC + 无库内存兜底仓库、`ChannelSecretCrypto` AES-256-GCM 加密 |
| **`waker-knowledge`** | 5 层可插拔企业知识库（Project 文档、RAGFlow、LightRAG、Scope 校验与来源脱敏）与 `DeerMemService` 半衰期长期记忆 |
| **`waker-sandbox`** | ARM64 隔离执行沙箱（超强杀、UTF-8 安全截断、笔记只读挂载）与内置防穿越/防 SSRF 文件、Bash、Web 工具 |
| **`waker-runtime`** | `HarnessAgent` 动态工厂与按 `sessionId` 跨进程状态持久化（`Memory` / `Redis` Lua CAS / `File`）、LiteLLM 兼容拦截（禁 `reasoning_effort`）、MCP Client 池与 OAuth 租约、Skills 渐进加载与防 ZipSlip 安装、`SignalWatcher` + `RelevanceGate`、Cron/`once` 调度器、`HitlToolApprovalHook` 挂起恢复、`EmployeeTeamOrchestrator` DAG 协同与独立交叉复核 |
| **`waker-server`** | Spring Boot 3 启动入口、AG-UI SSE 流式网关（`/agui/run/{employeeId}`）、JWT/PAT 鉴权与防爆破、Projects/Documents/Trash/Uploads/Artifacts/Shares/Feedback/Polish/Memory/MCP/Skills/Employees/Signals/Digests/Approvals/Teams/Channels 全量 REST API、钉钉 Stream & 微信 iLink 长轮询连接器 |
| **`frontend/`** | React 19 + TypeScript + Tailwind v4 企业控制台，支持 AG-UI SSE 实时流式对话、项目工作区与回收站、数字员工生命周期、主动信号与简报唤醒、HITL 审批中心、多员工 DAG 协同视图、Skills/MCP/记忆管理与系统设置 |

---

## 快速开始

### 1. 本地开发模式（无需外部容器，自动内存兜底）

```bash
# 1) 配置环境变量（至少配置 LLM_BASE_URL 与 LLM_API_KEY 才可实际调用大模型）
cp .env.example .env
# 如仅本地快速体验，可将 WAKER_STATE_STORE_TYPE=memory 且保留本地开发环境变量

# 2) 启动后端（Java 21 + Maven）
mvn -pl waker-server spring-boot:run

# 3) 启动前端控制台（另开终端，Node.js 20+）
cd frontend
npm install
npm run dev
# 访问 http://127.0.0.1:5173（自动代理 /api 与 /agui 到 127.0.0.1:8010）
```

> 首次打开控制台如启用了 `AUTH_ENABLED=true`，系统会引导初始化管理员账号（密码至少 8 位），也可使用个人访问令牌（PAT）登录。

### 2. ARM64 生产级 Docker Compose 一键部署

适用于 `linux/arm64`（如 Oracle Cloud Ampere / Apple Silicon / ARM64 服务器）与 `linux/amd64`：

```bash
# 1) 复制并安全配置环境变量
cp .env.example .env && chmod 600 .env
# 请务必修改 .env 中的：
#   DB_PASSWORD
#   AUTH_JWT_SECRET (>= 32 字节随机串)
#   WAKER_CHANNELS_SECRET_ENCRYPTION_KEY (32 字节 Base64/Hex 密钥)
#   LLM_BASE_URL & LLM_API_KEY

# 2) 校验 Compose 编排配置
docker compose -f deploy/docker-compose.yml --env-file .env config -q

# 3) 构建并启动全栈服务（PostgreSQL + Redis + Waker Server <= 2g + Frontend/Nginx）
docker compose -f deploy/docker-compose.yml --env-file .env up -d --build
```

服务端口（默认严格绑定 `127.0.0.1`）：
- **Web 控制台 & Nginx AG-UI 网关**：`http://127.0.0.1:8080`
- **后端直连与健康检查**：`http://127.0.0.1:8010/api/health/ready`
- **Prometheus 指标**：`http://127.0.0.1:8010/actuator/prometheus`

---

## 质量校验与开源脱敏门禁

```bash
# 1) 后端格式化检查 + 全量单测与集成测试
mvn spotless:check test

# 2) 前端静态类型检查 + Vitest 单元测试 + 生产构建
cd frontend && npm run typecheck && npm run test && npm run build

# 3) 开源脱敏扫描（拦截真实密钥、私网 IP、本机路径、.env、UTF-8 BOM 与裸 synchronized）
bash scripts/check_sanitization.sh
```

更多设计与开发台账请参考：
- [架构设计方案](docs/ARCHITECTURE.md)
- [分阶段开发方案](docs/DEVELOPMENT_PLAN.md)
- [开发进度台账](docs/PROGRESS.md)
- [安全政策](SECURITY.md)
