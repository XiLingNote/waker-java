# 安全政策 (Security Policy)

## 报告安全漏洞

请勿在公开 Issue 或 Pull Request 中披露未修复的安全漏洞。如发现任何安全隐患，请通过仓库的「Private Vulnerability Reporting」或联系项目维护者私下提交报告。

漏洞报告请尽可能包含：
- 影响模块与版本
- 复现步骤或 PoC
- 潜在安全影响评估
- 建议的缓解或修复方案

## 工程安全边界与约定

1. **凭据与密钥隔离**：
   - 严禁将 `.env`、真实数据库密码、JWT Secret、LLM API Key、钉钉/微信渠道密钥或内网路径/IP 提交至代码仓库。
   - 持久化在数据库中的 IM 渠道敏感配置通过 `ChannelSecretCrypto`（AES-256-GCM）加密存储，且 API 返回时统一脱敏。
2. **高危操作 HITL 审批闭环**：
   - 数字员工调用 Shell、文件修改/删除等高危工具时，由 `HitlToolApprovalHook` 基于 `PostReasoningEvent.stopAgent()` 拦截挂起并生成 `tool_approval_requests`，通过原子 CAS 审批后才可执行并恢复会话推理。
3. **SSRF 与路径穿越防护**：
   - `SignalWatcher` 与 `WebTools` 强制校验 URL 协议与目标 IP（拦截私网/环回/元数据地址并逐跳校验 HTTP 重定向）；
   - 工作区文件上传、文档下载与 Skill ZIP 安装严格拦截 `..`、符号链接、NUL 字节、ZipSlip 与 ZipBomb，文件预览响应强制注入沙箱 CSP (`sandbox; default-src 'none'`)。
4. **JDK 21 虚拟线程并发安全**：
   - 全项目阻塞 I/O 周围禁止使用 `synchronized`，统一采用 `ReentrantLock` / `Semaphore` 避免 pinning carrier threads。
5. **独立审校防自审红线**：
   - 多数字员工 DAG 协同引擎强制校验 `reviewer != assignee`（违反返回 `409 CONFLICT`），并使用独立 `reviewSessionId` 执行交叉审校。
6. **开源脱敏与 CI 门禁**：
   - 每次提交均由 `scripts/check_sanitization.sh` 与 GitHub Actions `.github/workflows/ci.yml` 自动扫描秘密凭据、内网 IP/路径、UTF-8 BOM 与裸 `synchronized`。
