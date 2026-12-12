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
- 🛡️ **Human-in-the-Loop (HITL) Safety Gate**: Intercepts high-risk tool executions (`bash`, `shell`, `write_file`, `delete_file`) via AgentScope `PostReasoningEvent.stopAgent()`, suspends agent state into Redis `AgentStateStore`, and resumes execution under the same `sessionId` upon approval (with CAS replay protection and expiration sweeps).
- 🔀 **Multi-Employee DAG Collaboration & Independent Cross-Review**: Executes topological DAG layers concurrently on JDK 21 Virtual Threads, strictly prohibits self-review (`reviewer == assignee` rejected with HTTP `409`), and performs independent cross-review under an isolated `reviewSessionId` with full handoff audit trails.
- 🧠 **5-Layer Pluggable Knowledge Base, DeerMem, 21 Built-in Skills & MCP Pool**: Project-scoped instructions, bookshelf documents with 30-day trash retention, RAGFlow/LightRAG integration, half-life long-term memory (`DeerMemService`), ZipSlip-safe skill package installer, and MCP (`stdio` / `streamable_http`) server health monitoring.
- 📱 **Enterprise IM Bridges (DingTalk Stream, WeChat iLink & Personal DWS)**: Out-of-the-box bidirectional messaging with **AES-256-GCM** encrypted credential storage, plus per-employee isolated DingTalk Workspace (DWS) proxy with command risk classification.
- ⚡ **Production Engineering Guardrails**: Foreground-first `PriorityLlmLimiter`, LiteLLM compatibility & transient failover (`LLM_FALLBACK_MODELS`), Token & cache-hit analytics dashboard, JWT/PAT auth with brute-force lockouts, and ARM64-ready Docker Compose deployment (`<= 2 GB` server footprint).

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

| Project Workspaces & Document Bookshelf | 21 Built-in Progressive Skills |
| :---: | :---: |
| <img src="docs/images/05-projects-workspace.png" alt="Projects Workspace" /> | <img src="docs/images/10-skills-catalog.png" alt="Skills Catalog" /> |

| MCP Server Pool & Health Probes | Token Usage & Cache-Hit Analytics |
| :---: | :---: |
| <img src="docs/images/11-mcp-servers.png" alt="MCP Servers" /> | <img src="docs/images/12-token-usage.png" alt="Token Usage" /> |

| System Settings & IM Channels (DingTalk / WeChat) | Read-Only Public Share Snapshot |
| :---: | :---: |
| <img src="docs/images/13-im-channels.png" alt="IM Channels & Settings" /> | <img src="docs/images/14-public-share.png" alt="Public Share Snapshot" /> |

---

## 🏗️ Architecture Overview

Waker Java follows a strict acyclic multi-module layout:

```text
waker-server          Spring Boot 3.5 entry point, AG-UI SSE gateway, 27 REST controllers, IM bridges
 ├── waker-runtime    AgentScope HarnessAgent factory, AgentStateStore (Redis/Memory/File), HITL, DAG, MCP, Skills, Scheduler
 ├── waker-knowledge  5-layer pluggable KB (Project Docs / RAGFlow / LightRAG) & DeerMem long-term memory
 ├── waker-sandbox    Isolated execution sandbox (ARM64-ready, anti-traversal, anti-SSRF, timeout kill)
 ├── waker-storage    PostgreSQL 16 + Flyway (V001-V008), dual JDBC/In-Memory repos, AES-256-GCM secret crypto
 └── waker-common     Unified error codes, MDC TraceContext, foreground-first PriorityLlmLimiter
frontend/             React 19 + TypeScript + Vite 6 + Tailwind v4 dual-workbench console
```

---

## 🚀 Quick Start

### Option 1: Local Development (Zero External Containers Required)

Prerequisites: **JDK 21+**, **Maven 3.9+**, **Node.js 20+**.

```bash
git clone https://github.com/XiLingNote/waker-java.git
cd waker-java
cp .env.example .env

# Configure LLM_BASE_URL, LLM_API_KEY, LLM_DEFAULT_MODEL, and set WAKER_STATE_STORE_TYPE=memory

# Start backend (http://127.0.0.1:8010)
mvn -pl waker-server spring-boot:run

# Start frontend console in another terminal (http://127.0.0.1:5173)
cd frontend && npm install && npm run dev
```

### Option 2: Production Docker Compose (`linux/arm64` & `linux/amd64`)

```bash
cp .env.example .env && chmod 600 .env
# Update DB_PASSWORD, AUTH_JWT_SECRET (>=32 bytes), WAKER_CHANNELS_SECRET_ENCRYPTION_KEY, LLM_BASE_URL, and LLM_API_KEY

docker compose -f deploy/docker-compose.yml --env-file .env config -q
docker compose -f deploy/docker-compose.yml --env-file .env up -d --build

# Optional: mount the personal DingTalk Workspace (dws) CLI
# echo 'WAKER_DWS_BIN=/absolute/path/to/dws' >> .env
# docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dws.yml --env-file .env up -d
```

Default endpoints (strictly bound to `127.0.0.1`; front with Caddy or Nginx for HTTPS):
- **Web Console & AG-UI Gateway**: `http://127.0.0.1:8080`
- **Readiness Health Check**: `http://127.0.0.1:8010/api/health/ready`
- **Prometheus Metrics**: `http://127.0.0.1:8010/actuator/prometheus`

---

## 🧪 Verification & Open-Source Hygiene Gate

```bash
# Backend formatting + unit & integration tests
mvn spotless:check test

# Frontend typecheck + unit tests + production build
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
