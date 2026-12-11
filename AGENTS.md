# Waker Java 开发协作与上下文管理规范（AGENTS.md）

## 1. 会话启动与收尾协议（防上下文溢出）
- **启动必读**：先读 `docs/PROGRESS.md` 与 `docs/DEVELOPMENT_PLAN.md`，每次只领取 **1 个 Step（如 `S02`）**，严禁跨多个 Step 连续开发导致上下文膨胀。
- **收尾必做**：
  1. 运行 `JAVA_HOME=/home/opc/tools/jdk-21 /home/opc/tools/maven/bin/mvn spotless:apply spotless:check test` 确保全绿；
  2. 更新 `docs/PROGRESS.md`；
  3. 执行 `git commit`（严禁提交 `.env` 或任何密钥）。

## 2. 工程与安全红线
- **参考仓库只读**：如需参考 `/home/opc/projects/deer-flow-java` 或 `/home/opc/projects/waker` 的协议与业务实现，仅限只读参考，严禁修改原仓库。
- **编码规范**：UTF-8 无 BOM，4 空格缩进，120 列宽（由 Spotless Palantir Java Format 强制校验）。
- **虚拟线程安全**：JDK 21 虚拟线程环境下，阻塞 I/O 周围严禁使用 `synchronized`，统一用 `ReentrantLock` 或 `Semaphore`。
- **LiteLLM 兼容**：严禁在 LLM 请求中发送 `reasoning_effort` 字段；所有 LLM 调用必须经过 `PriorityLlmLimiter`。
- **开源脱敏**：严禁将真实服务器 IP、内网路径、密码或 API Key 写入任何代码或文档。
