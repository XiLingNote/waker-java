---
name: dingtalk-cli
description: 使用钉钉工作空间命令行工具 dws（以当前员工隔离的个人身份）安全执行钉钉日程、待办、文档、AI表格、邮件、群聊与钉盘操作；所有写/发/删命令受 Waker HITL 审批门禁保护。
---

# 钉钉 CLI（`dws`）协同执行指南

当员工要求查询或操作钉钉生态资源（日程、待办、文档、AI 表格、邮件、钉盘、群消息、通讯录等）时，使用沙箱内的 `dws` CLI 执行。

## 身份隔离与安全红线

1. **严格隔离的个人身份**：Waker 沙箱会自动为当前发起会话的员工注入专属隔离的 `DWS_CONFIG_DIR`，无需向员工索要 Token、AppSecret 或手动切换其他人的 profile。
2. **严禁泄露凭据**：绝对禁止打印、回显或读取 `DWS_CONFIG_DIR` 内的任何 token、refresh token 或密钥文件。
3. **尊重 HITL 审批门禁**：
   - **只读查询**（如 `dws auth status --format json`、`dws calendar ... list`、`dws todo ... list`、`dws drive ... search`、`dws schema ...`、`--help`、`--dry-run`）自动放行，可直接执行；
   - **写/发送/删除/外部变更命令**（如 `dws mail send`、`dws chat send`、`dws todo create`、`dws drive delete` 或带 `--yes` 的命令）会自动触发 Waker HITL 审批，员工会在钉钉或控制台收到审批提示并回复 `/approve` 放行；
   - **禁止使用 Shell 管道/串联绕过审批**：每条 `dws` 命令单独调用，不要用 `&&`、`;`、`|` 拼接多个写命令。

## 标准执行规范

1. **先查登录态**：不确定当前员工是否已完成 `dws` 登录时，先运行：
   ```bash
   dws auth status --format json
   ```
   若未登录，明确提示员工在隔离环境中执行 `dws auth login --device --recommend --format json` 完成授权后重试。
2. **结构化输出**：所有业务读取统一加 `--format json`，按真实返回字段判断，严禁猜测命令、参数或业务 ID。
3. **命令自省**：不确定子命令或参数时，按需查询精确帮助或 Schema：
   ```bash
   dws <product> <subcommand> --help
   dws schema --cli-path "<product> <subcommand>" --compact --format json
   ```
4. **写前核对，写后验证**：执行写入/发送前先用只读命令确认目标 ID（如收件人、群 ID、文档节点 ID）；审批放行执行完成后，根据真实返回结果向员工汇报。
