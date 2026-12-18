---
name: waker-ops-deploy
description: 排查 waker-java 运行与部署问题、修改代码后执行全量校验，以及通过 Docker Compose 发布与重启服务的标准操作手册（Runbook）。Use when 用户需要排查 waker-java 报错/容器异常/CLI 挂载问题，或修改前后端代码后需要验证、提交、构建镜像并重启服务。
---

# Waker Java 排查、修改校验与发布重启手册

执行任何操作前，必须遵守仓库根目录 [AGENTS.md](../../../AGENTS.md) 的工程与安全红线：
- **严禁输出或提交 `.env` 中的任何密钥、密码、API Key 或真实内网信息**；
- 编码必须为 **UTF-8 无 BOM**，JDK 21 虚拟线程阻塞 I/O 周围严禁使用 `synchronized`（统一用 `ReentrantLock` / `Semaphore`）；
- 所有 LLM 调用严禁发送 `reasoning_effort`。

---

## 一、问题排查步骤（Troubleshooting）

### 1. 检查容器与端口健康状态
```bash
docker ps --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}"
curl -fsS http://127.0.0.1:${SERVER_PORT:-8010}/api/health/ready
```
- 正常返回应包含 `"ready":true`，且 `checks.storage`（`jdbc`）、`checks.stateStore`（`redis`）、`checks.llm` 均为 `"UP"`。
- 若返回 `503` 或连接失败，检查对应容器状态与日志。

### 2. 查看服务日志
```bash
# 查看后端最近 200 行日志
docker logs waker-server --tail 200

# 按关键字过滤排查（如异常、Flyway、DWS、Lark、HITL、调度器）
docker logs waker-server --tail 500 | grep -iE "ERROR|WARN|Exception|dws|lark|Flyway"
```

### 3. 排查个人 IM CLI 挂载与配置（DWS / Lark）
- 检查宿主机与容器内 CLI 是否存在：
```bash
which dws lark-cli
docker exec waker-server sh -c 'which dws lark-cli 2>/dev/null || true'
```
- 若宿主机有但容器内缺失，说明启动时未叠加对应 compose override，或 `.env` 未设置绝对路径变量（仅检查键名是否存在，勿打印敏感值）：
```bash
grep -nE '^(WAKER_DWS_BIN|WAKER_LARK_BIN|WAKER_WEB_PORT|SERVER_PORT)=' .env
```

### 4. 排查基础设施（PostgreSQL / Redis）
```bash
docker exec waker-postgres pg_isready -U waker -d waker_java
docker exec waker-redis redis-cli ping
```
- 若 Redis 配置了密码，使用 `docker exec waker-redis sh -c 'redis-cli -a "$REDIS_PASSWORD" ping'`。

---

## 二、代码修改与本地验证步骤

修改后端（`waker-common` / `waker-storage` / `waker-knowledge` / `waker-sandbox` / `waker-runtime` / `waker-server`）或前端（`frontend/`）代码后，**发布前必须全部通过以下检查**：

### 1. 后端格式化与全量测试
```bash
./mvnw -B spotless:apply spotless:check test
```
- 若新增了 Flyway 迁移脚本（`V0xx__*.sql`），注意同步更新 `FlywaySchemaMigrationTest` 中的迁移数量与目标版本号断言。

### 2. 前端类型检查、单测与生产构建
```bash
cd frontend && npx tsc --noEmit && npm test -- --run && npm run build
```

### 3. 开源脱敏与工程卫生检查
```bash
bash scripts/check_sanitization.sh
```
- 确保 `0 secrets, 0 private IPs, 0 local paths, 0 BOMs, 0 synchronized`。

### 4. 更新台账与提交推送
- 在 [docs/PROGRESS.md](../../../docs/PROGRESS.md) 补充本次变更与构建结果；
- 确认 `git status` 未包含 `.env` 或临时文件后提交并推送：
```bash
git status --short
git add <变更文件>
git commit -m "<type>(<scope>): <summary>"
git push
```

---

## 三、构建镜像、发布与重启步骤

> **重要**：
> 1. 所有 `docker compose` 命令必须显式携带 `--env-file .env`，并在 `.env` 配置了 `WAKER_DWS_BIN` / `WAKER_LARK_BIN` 时**同时叠加**对应的 `-f deploy/docker-compose.dws.yml` 与 `-f deploy/docker-compose.lark.yml`，严禁遗漏任一挂载。
> 2. **禁止无必要重建 `waker-server`**：仅改前端代码时必须加 `--no-deps waker-frontend`，避免 `waker-server` 容器指纹变化导致个人钉钉（DWS）/ 飞书（Lark）登录态失效而需要重新授权。

### 1. 全量重建并启动
- **同时挂载 DWS 与 Lark**（当前环境推荐，确保钉钉与飞书 CLI 均可用）：
```bash
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dws.yml -f deploy/docker-compose.lark.yml --env-file .env up -d --build
```
- **仅挂载个人钉钉（DWS）**：
```bash
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dws.yml --env-file .env up -d --build
```
- **仅挂载个人飞书（Lark）**：
```bash
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.lark.yml --env-file .env up -d --build
```

### 2. 仅重建单个服务（加速迭代且保护登录态）
- 仅修改前端代码时（**必须加 `--no-deps`，不动 `waker-server`**）：
```bash
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dws.yml -f deploy/docker-compose.lark.yml --env-file .env up -d --build --no-deps waker-frontend
```
- 仅修改后端 Java 代码时：
```bash
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dws.yml -f deploy/docker-compose.lark.yml --env-file .env up -d --build --no-deps waker-server
```

### 3. 仅重启（未改代码，仅调整容器状态）
```bash
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dws.yml --env-file .env restart waker-server
```

---

## 四、发布后必做核验清单

1. **容器状态**：`docker ps` 中 `waker-postgres`、`waker-redis`、`waker-server` 均为 `healthy`，`waker-frontend` 为 `Up`。
2. **深度就绪探针**：`curl -fsS http://127.0.0.1:${SERVER_PORT:-8010}/api/health/ready` 返回 `"ready":true`。
3. **CLI 挂载验证**（若启用了 DWS/Lark）：`docker exec waker-server which dws` 返回 `/usr/local/bin/dws`。
