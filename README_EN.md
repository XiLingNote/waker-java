<div align="center">

# Waker Java

**Enterprise Proactive Digital Employee Platform**

Built with **Java 21 Virtual Threads** · **AgentScope Java 2.0.5** · **Spring Boot 3.5** · **React 19**

[简体中文](./README.md) | English

[![Java](https://img.shields.io/badge/Java-21%20Virtual%20Threads-orange?style=flat-square&logo=openjdk)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-brightgreen?style=flat-square&logo=springboot)](https://spring.io/projects/spring-boot)
[![AgentScope](https://img.shields.io/badge/AgentScope%20Java-2.0.5-blue?style=flat-square)](https://github.com/agentscope-ai/agentscope-java)
[![React](https://img.shields.io/badge/React-19%20%2B%20Tailwind%20v4-61DAFB?style=flat-square&logo=react)](https://react.dev/)
[![Docker](https://img.shields.io/badge/Docker-ARM64%20%2F%20AMD64-2496ED?style=flat-square&logo=docker)](./deploy/docker-compose.yml)
[![License](https://img.shields.io/badge/License-Apache%202.0-yellow?style=flat-square)](./LICENSE)

<br/>

> **Moving beyond reactive chatbots to proactive, governable, multi-agent digital employees for enterprise production.**
>
> Complete closed-loop architecture: **Signal Watching → 0-Token Dedupe & RelevanceGate → Proactive Digests & IM Push → AG-UI / IM Interactive Wakeup → HITL High-Risk Tool Approval → Anti-Self-Review Multi-Employee DAG Collaboration**.

<br/>

<img src="docs/images/01-dashboard-light.png" alt="Waker Java Console Overview (Light Mode)" width="100%" />

<details>
<summary>🌙 Preview Dark Mode & Deep Research Workbench</summary>
<br/>
<img src="docs/images/02-dashboard-dark.png" alt="Waker Java Console Overview (Dark Mode)" width="100%" />
<br/><br/>
<img src="docs/images/03-research-workbench.png" alt="Waker Java Deep Research Workbench" width="100%" />
</details>

</div>

---

## ✨ Key Highlights

- 🧭 **Dual-Mode Enterprise Workbench**: Switch seamlessly between the **AgentScope Digital Employee Console** (operations, governance, approvals, DAG teams) and the **DeerFlow-style Deep Research Workbench** (multi-step reasoning, live Artifact preview & workspace diff, `/goal` & `/compact` slash commands, batch runs, sidecar Q&A).
- 🔔 **Proactive Signal Engine & Scheduler**: Built-in `SignalWatcher` (RSS/Atom, Git Releases/Commits, Web Page Diff, Signed Webhook) and Cron/Interval/Once scheduler with **0-Token Content-Hash deduplication, SSRF protection, and RelevanceGate scoring** to turn external events into actionable digests and IM notifications.
- 🛡️ **Human-in-the-Loop (HITL) Safety Gate**: Intercepts high-risk tool executions (`bash`, `shell`, `write_file`, `delete_file`) via AgentScope `PostReasoningEvent.stopAgent()`, suspends agent state into Redis `AgentStateStore` (bound to `toolName + argument fingerprint`), and resumes execution under the same `sessionId` upon CAS approval.
- 🔀 **Multi-Employee DAG Collaboration & Independent Cross-Review**: Executes topological DAG layers concurrently on JDK 21 Virtual Threads, strictly prohibits self-review (`reviewer == assignee` rejected with HTTP `409`), and performs independent cross-review under an isolated `reviewSessionId` with full handoff audit trails.
- 🧠 **5-Layer Pluggable Knowledge Base, DeerMem, 22 Built-in Skills & MCP Pool**: Project-scoped instructions, bookshelf documents with 30-day trash retention, RAGFlow/LightRAG integration, half-life long-term memory (`DeerMemService`), ZipSlip-safe skill package installer, and MCP (`stdio` / `streamable_http`) server health monitoring.
- 📱 **Enterprise IM & Personal Assistants (DingTalk Stream, Feishu WebSocket, WeChat iLink, Personal DWS & Lark CLI)**: Out-of-the-box bidirectional messaging without public webhook callbacks, **AES-256-GCM** encrypted credential storage, plus a unified Personal IM Assistant supporting DingTalk (DWS) group watchkeeping/DM forwarding and Feishu (`lark-cli`) draft-approval auto-replies.
- ⚡ **Production Guardrails & HA Coordination**: Foreground-first `PriorityLlmLimiter`, LiteLLM compatibility & transient failover (`LLM_FALLBACK_MODELS`), Redis Lua `ClusterLeaseCoordinator` & shared brute-force `LoginThrottle`, pluggable `WorkspaceStorageBackend` SPI, Token & cache-hit analytics dashboard, and ARM64-ready Docker Compose deployment (`<= 2 GB` server footprint).

---

## 🖼️ Feature Tour

| AG-UI Real-Time Streaming Chat | Deep Research & Artifact Workbench |
| :---: | :---: |
| <img src="docs/images/04-agui-chat.png" alt="AG-UI Streaming Chat" /> | <img src="docs/images/03-research-workbench.png" alt="Deep Research Workbench" /> |

| Digital Employee Lifecycle Governance | Multi-Employee DAG & Cross-Review |
| :---: | :---: |
| <img src="docs/images/06-digital-employees.png" alt="Digital Employees" /> | <img src="docs/images/09-teams-dag.png" alt="Multi-Employee DAG" /> |

| HITL High-Risk Tool Approval Center | Proactive Signals & RelevanceGate |
| :---: | :---: |
| <img src="docs/images/08-hitl-approvals.png" alt="HITL Approvals" /> | <img src="docs/images/07-proactive-signals.png" alt="Proactive Signals" /> |

| Project Workspaces & Document Bookshelf | 22 Built-in Progressive Skills |
| :---: | :---: |
| <img src="docs/images/05-projects-workspace.png" alt="Projects Workspace" /> | <img src="docs/images/10-skills-catalog.png" alt="Skills Catalog" /> |

| MCP Server Pool & Health Probes | Token Usage & Cache-Hit Analytics |
| :---: | :---: |
| <img src="docs/images/11-mcp-servers.png" alt="MCP Servers" /> | <img src="docs/images/12-token-usage.png" alt="Token Usage" /> |

| Unified IM Channels & Personal Assistants (DingTalk / Feishu / WeChat) | Read-Only Public Share Snapshot |
| :---: | :---: |
| <img src="docs/images/13-im-channels.png" alt="IM Channels & Settings" /> | <img src="docs/images/14-public-share.png" alt="Public Share Snapshot" /> |

---

## 🏗️ Architecture Overview

Waker Java follows a strict acyclic multi-module layout:

```text
waker-server          Spring Boot 3.5 entry point, AG-UI SSE gateway, REST controllers, DingTalk/Feishu/WeChat & DWS/Lark bridges, Storage SPI
 ├── waker-runtime    AgentScope HarnessAgent factory, AgentStateStore (Redis/Memory/File), ClusterLeaseCoordinator, HITL, DAG, MCP, Skills, Scheduler
 ├── waker-knowledge  5-layer pluggable KB (Project Docs / RAGFlow / LightRAG) & DeerMem long-term memory
 ├── waker-sandbox    Dual-mode execution sandbox (Local guarded process / optional multi-arch Docker isolation; anti-traversal, anti-SSRF, timeout kill, user profile env isolation)
 ├── waker-storage    PostgreSQL 16 + Flyway (V001-V010), dual JDBC/In-Memory repos, AES-256-GCM secret crypto
 └── waker-common     Unified error codes, MDC TraceContext, foreground-first PriorityLlmLimiter
frontend/             React 19 + TypeScript + Vite 6 + Tailwind v4 dual-workbench console (route-level lazy code splitting)
```

---

## 🧩 22 Built-in Progressive Skills

`skills/builtin/` ships with 22 ready-to-mount skills across deep research, engineering, analytics, and office collaboration:

| Domain | Built-in Skills |
| :--- | :--- |
| **Deep Research & Academia** | `deep-research`, `github-deep-research`, `academic-paper-review`, `systematic-literature-review`, `consulting-analysis` |
| **Analytics & Content** | `data-analysis`, `chart-visualization`, `ppt-generation`, `newsletter-generation`, `image-generation` |
| **Engineering & Product Design** | `frontend-design`, `web-design-guidelines`, `code-documentation`, `vercel-deploy` |
| **IM Ecosystem & Meta-Skills** | `dingtalk-cli`, `feishu-cli`, `claude-to-deerflow`, `find-skills`, `skill-creator`, `skill-reviewer`, `bootstrap`, `surprise-me` |

---

## 🚀 Quick Start

### Prerequisites

- **Recommended Full-Stack Deployment**: Docker & Docker Compose v2 (`linux/arm64` & `linux/amd64`, >= 3 GiB RAM recommended)
- **Local Source Development**: JDK 21+, Node.js 22 LTS (Maven Wrapper `./mvnw` 3.9.9 is bundled)
- **LLM Gateway**: Any OpenAI-compatible endpoint (OpenAI, LiteLLM, DeepSeek, Qwen, etc.), or set `LLM_MOCK_ENABLED=true` in `.env` for a zero-key interactive demo

### Option 1 (Recommended): Docker Compose Full-Stack Deployment (PostgreSQL + Redis + Server + Nginx)

```bash
# 1. Clone repository & prepare .env
git clone https://github.com/XiLingNote/waker-java.git
cd waker-java
cp .env.example .env && chmod 600 .env

# 2. Configure required secrets in .env (placeholders are blocked at startup):
#    DB_PASSWORD=<strong PostgreSQL password>
#    AUTH_JWT_SECRET=<at least 32 random bytes, e.g. openssl rand -hex 32>
#    WAKER_CHANNELS_SECRET_ENCRYPTION_KEY=<optional 32-byte Base64/Hex AES key>
#    LLM_BASE_URL=<OpenAI-compatible endpoint, e.g. https://api.openai.com/v1>
#    LLM_API_KEY=<real API key, or set LLM_MOCK_ENABLED=true for zero-key demo mode>

# 3. Run pre-flight configuration checks
bash scripts/check_env.sh --compose

# 4A. Zero-Build 30s Quickstart (pulls pre-built multi-arch GHCR images):
docker compose -f deploy/docker-compose.ghcr.yml --env-file .env up -d

# 4B. Or build images locally from source:
docker compose -f deploy/docker-compose.yml --env-file .env up -d --build
```

> [!TIP]
> To mount host **Personal DingTalk DWS CLI** (`WAKER_DWS_BIN`) or **Personal Feishu/Lark CLI** (`WAKER_LARK_BIN`), layer the override files:
> - DingTalk DWS: `docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dws.yml --env-file .env up -d`
> - Feishu Lark: `docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.lark.yml --env-file .env up -d`

Default endpoints (strictly bound to `127.0.0.1`; front with Caddy or Nginx for HTTPS):
- **Web Console & AG-UI Gateway**: `http://127.0.0.1:8080`
- **Deep Readiness Probe (DB / Redis / LLM)**: `http://127.0.0.1:8010/api/health/ready`

### Option 2: Local Source Development (Zero External Containers Required)

```bash
# 1. Copy .env (defaults to WAKER_STORAGE_MODE=memory and WAKER_STATE_STORE_TYPE=memory)
cp .env.example .env && chmod 600 .env
# Edit .env: set AUTH_JWT_SECRET (>= 32 bytes) and LLM_API_KEY (or LLM_MOCK_ENABLED=true)
bash scripts/check_env.sh

# 2. Install sibling modules and start backend on port 8010 (auto-loads root .env)
./mvnw -DskipTests install
./mvnw -pl waker-server spring-boot:run

# 3. Start frontend dev server in another terminal (http://127.0.0.1:5173)
cd frontend
npm ci
npm run dev
```

---

## 🧪 Verification & Open-Source Hygiene Gate

```bash
# Backend formatting + full offline-safe unit & integration tests
./mvnw -B spotless:check test

# Frontend TypeScript check + Vitest unit tests + production code-split build
cd frontend && npm run typecheck && npm run test && npm run build

# Open-source sanitization gate (blocks leaked secrets, private IPs, local paths, .env, UTF-8 BOM, raw synchronized)
bash scripts/check_sanitization.sh
```

---

## 📚 Documentation & License

- [Architecture Design](./docs/ARCHITECTURE.md)
- [Development Plan](./docs/DEVELOPMENT_PLAN.md)
- [Progress Ledger](./docs/PROGRESS.md)
- [Security Policy](./SECURITY.md)

Licensed under the [Apache License 2.0](./LICENSE).
