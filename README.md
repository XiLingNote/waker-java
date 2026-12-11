# Waker Java

> **基于 `agentscope-java` + Spring Boot 3 的企业级主动式数字员工平台**
> 
> **Waker**（Python 单机轻量版）的企业级分布式 Java 演进版：事件驱动感知、轻量裁判过滤、长程断点续跑、AG-UI 实时流式工作台、IM 双向协同闭环。

## 核心定位

- **轻量单机用 `waker`（Python）**：单进程、SQLite WAL，适合个人与小团队快速开箱。
- **企业生产用 `waker-java`（Java 21 + AgentScope-Java）**：多租户、PostgreSQL + Redis 状态外置、JDK 21 虚拟线程高并发、AG-UI / MCP / A2A 标准协议、企业知识库与沙箱隔离。

## 模块结构

| 模块 | 职责 |
| :--- | :--- |
| `waker-common` | 统一异常、TraceId、路径安全校验、前后台优先级 LLM 限流器 |
| `waker-storage` | PostgreSQL + Flyway DDL（Projects、知识库、信号源、简报、IM 绑定） |
| `waker-knowledge` | 5 层可插拔知识库（RAGFlow / LightRAG）与 `ProjectMemory` |
| `waker-sandbox` | ARM64 Docker 容器隔离沙箱（超时强杀、输出截断） |
| `waker-runtime` | `agentscope-java` 核心装配（`HarnessAgent`、`AgentStateStore`、LiteLLM 兼容拦截、Tools/MCP 注册） |
| `waker-server` | Spring Boot 启动入口、AG-UI 流式网关、业务 REST API、IM 渠道、主动感知调度引擎 |

## 技术栈

- **Java 21**（Virtual Threads）+ **Spring Boot 3.5.x**
- **AgentScope Java**（`agentscope-spring-boot-starter` / `agentscope-harness` / `agentscope-agui-spring-boot-starter`）
- **PostgreSQL** + **Flyway** + **Redis**（`AgentStateStore` & 去重锁）
- **Spotless**（Palantir Java Format）

## 快速验证

```bash
export JAVA_HOME=/home/opc/tools/jdk-21
/home/opc/tools/maven/bin/mvn spotless:check test
```

详细架构设计与开发计划请查看：
- [架构设计方案](docs/ARCHITECTURE.md)
- [分阶段开发方案](docs/DEVELOPMENT_PLAN.md)
