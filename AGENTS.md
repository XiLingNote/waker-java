# Waker Java 开发协作与上下文管理规范（AGENTS.md）

## 1. 会话启动与收尾协议（防上下文溢出）
- **启动必读**：先读 `docs/PROGRESS.md` 与 `docs/DEVELOPMENT_PLAN.md`，每次只领取 **1 个 Step（如 `S02`）**，严禁跨多个 Step 连续开发导致上下文膨胀。
- **收尾必做**：
  1. 运行 `mvn spotless:apply spotless:check test` 确保全绿；
  2. 更新 `docs/PROGRESS.md`；
  3. 执行 `git commit`（严禁提交 `.env` 或任何密钥）。

## 2. 工程与安全红线
- **参考仓库只读**：如需参考同级只读目录 `../deer-flow-java` 或 `../waker` 的协议与业务实现，仅限只读参考，严禁修改原仓库。
- **编码规范**：UTF-8 无 BOM，4 空格缩进，120 列宽（由 Spotless Palantir Java Format 强制校验）。
- **虚拟线程安全**：JDK 21 虚拟线程环境下，阻塞 I/O 周围严禁使用 `synchronized`，统一用 `ReentrantLock` 或 `Semaphore`。
- **LiteLLM 兼容**：严禁在 LLM 请求中发送 `reasoning_effort` 字段；所有 LLM 调用必须经过 `PriorityLlmLimiter`。
- **开源脱敏**：严禁将真实服务器 IP、内网路径、密码或 API Key 写入任何代码或文档。

## 3. 容器部署与个人 IM（DWS / Lark）登录态保护规范
- **禁止无必要重建 `waker-server`**：仅修改前端（`frontend/`）代码时，必须使用 `docker compose ... up -d --build --no-deps waker-frontend` 单独重建前端容器，严禁连带重建 `waker-server`，避免容器指纹变化导致个人钉钉（DWS）或个人飞书（Lark）登录态失效、需要重新扫码授权。
- **CLI 挂载与环境变量必须完整叠加**：每次启动或重建 `waker-server` 前，须核对 `.env` 中是否配置了 `WAKER_DWS_BIN` / `WAKER_LARK_BIN`，并显式携带 `--env-file .env` 及对应的 `-f deploy/docker-compose.dws.yml`、`-f deploy/docker-compose.lark.yml`（两者均有配置时必须同时叠加，不可遗漏）。
