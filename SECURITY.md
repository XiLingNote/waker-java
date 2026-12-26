# 安全政策 (Security Policy)

## 报告安全漏洞

请勿在公开 Issue 或 Pull Request 中披露未修复的安全漏洞。如发现任何安全隐患，请通过仓库的「Private Vulnerability Reporting」或联系项目维护者私下提交报告。

漏洞报告请尽可能包含：
- 影响模块与版本
- 复现步骤或 PoC
- 潜在安全影响评估
- 建议的缓解或修复方案

## 工程安全边界与生产加固基线

1. **凭据与密钥隔离**：
   - 严禁将 `.env`、真实数据库密码、JWT Secret、LLM API Key、钉钉/飞书/微信渠道密钥或内网路径/IP 提交至代码仓库；启动前由 `WakerStartupConfigValidator` 与 `scripts/check_env.sh` 强制拦截占位符和弱默认密钥。
   - 首次公网或团队环境部署时，建议在 `.env` 配置一次性引导令牌 `AUTH_BOOTSTRAP_TOKEN`，防止首个管理员账号被抢注。
   - 持久化在数据库中的 IM 渠道敏感配置通过 `ChannelSecretCrypto`（AES-256-GCM）加密存储，且 API 返回时统一脱敏；生产环境建议独立配置 32 字节 `WAKER_CHANNELS_SECRET_ENCRYPTION_KEY` 以与 `AUTH_JWT_SECRET` 轮换解耦。
2. **RBAC、防爆破与高危操作 HITL 审批闭环**：
   - 数字员工生命周期、自定义 Skill 安装卸载及非公开 Actuator 监控端点强制校验管理员角色；非管理员会话禁止请求 `approvalMode=full`（自动降级为 `ask`），未显式指定模式的会话默认开启 `auto` Shell 修改/外联命令拦截。
   - 登录接口内置基于用户名 + 客户端 IP 的防爆破速率限制（`LoginThrottle`），在 Redis 模式下自动跨多副本原子共享失败计数。
   - 数字员工调用 Shell、文件修改/删除等高危工具时，由 `HitlToolApprovalHook` 基于 `PostReasoningEvent.stopAgent()` 拦截挂起（绑定 `toolName + 参数指纹` 防篡改重放）并生成 `tool_approval_requests`，通过原子 CAS 审批后才可执行并恢复会话推理。
3. **执行沙箱与生产隔离建议**：
   - 默认 `WAKER_SANDBOX_MODE=local` 通过受控子进程结合 `SafePathValidator`、`EnvPolicy` 环境变量清洗、超时进程树强杀、DWS 用户凭证目录隔离与 HITL 审批门禁，适用于单团队可信协作及直接调用宿主机挂载个人 IM CLI（`dws` / `lark-cli`）的场景；
   - 若面向不可信外部脚本执行，可切换至独立无网络容器沙箱（`WAKER_SANDBOX_MODE=docker` + `WAKER_SANDBOX_NETWORK_MODE=none`，默认 `WAKER_SANDBOX_PLATFORM=auto` 自动匹配 `linux/arm64` / `linux/amd64` 并限制内存与 `pids-limit`）。注意：`docker` 模式需宿主机直接运行 `waker-server`（或容器化部署时为工作区采用宿主机同路径 bind-mount 并挂载 `/var/run/docker.sock`）；挂载 `docker.sock` 具有宿主机特权等价风险，仅限受控主机启用，并避免将 `waker-server` 直接暴露至公网（默认 Compose 仅绑定 `127.0.0.1`，外层应前置 HTTPS 反向代理）。
4. **SSRF、提示词注入边界与路径穿越防护**：
   - `SignalWatcher` 与 `WebTools` 强制校验 URL 协议与目标 IP（拦截私网/环回/云元数据地址并逐跳校验 HTTP 重定向），外部抓取信号进入相关性门控时采用 `<untrusted_external_signal>` 边界隔离；
   - 工作区文件上传、文档下载、员工 `workspace_dir` 配置与 Skill ZIP 安装严格拦截 `..`、绝对路径逃逸、符号链接、NUL 字节、ZipSlip 与 ZipBomb，活跃内容预览响应强制注入沙箱 CSP (`sandbox; default-src 'none'`)。
5. **JDK 21 虚拟线程并发安全**：
   - 全项目阻塞 I/O 周围禁止使用 `synchronized`，统一采用 `ReentrantLock` / `Semaphore` 避免 pinning carrier threads。
6. **独立审校防自审红线**：
   - 多数字员工 DAG 协同引擎强制校验 `reviewer != assignee`（违反返回 `409 CONFLICT`），并使用独立 `reviewSessionId` 执行交叉审校。
7. **开源脱敏与 CI 门禁**：
   - 每次提交均由 `scripts/check_sanitization.sh` 与 GitHub Actions `.github/workflows/ci.yml` 自动扫描秘密凭据、内网 IP/路径、UTF-8 BOM 与裸 `synchronized`。
