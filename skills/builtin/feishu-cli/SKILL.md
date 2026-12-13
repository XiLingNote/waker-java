---
name: feishu-cli
description: 使用飞书官方命令行工具 lark-cli（@larksuite/cli）安全执行飞书即时消息、云文档、多维表格、日历、任务与妙记等业务操作；所有写/发/删命令受 Waker HITL 审批门禁保护。
---

# 飞书 CLI（`lark-cli`）协同执行指南

当员工要求查询或操作飞书 / Lark 生态资源（IM 消息、云文档、多维表格、日历、任务、妙记等）时，使用沙箱内的飞书官方 CLI 工具 `lark-cli`（`@larksuite/cli`）执行。

## 安装与认证初始化

1. **安装或升级 `lark-cli`**（若沙箱内尚未预装）：
   ```bash
   npm install -g @larksuite/cli@latest
   ```
2. **应用配置初始化**：
   ```bash
   lark-cli config init
   ```
3. **用户身份授权登录**（推荐开启常用读写只读组合权限）：
   ```bash
   lark-cli auth login --recommend
   ```
4. **查询当前认证状态**：
   ```bash
   lark-cli auth status
   ```
   若未登录或 Token 已过期，明确提示员工先在隔离环境中完成 `lark-cli auth login --recommend` 授权后重试。

## 身份隔离与安全红线

1. **严格隔离的个人身份**：所有操作必须基于当前员工隔离环境下的 `lark-cli` 凭据目录，严禁向员工索要 App Secret、User Access Token 或跨人复用凭据。
2. **严禁泄露凭据**：绝对禁止打印、回显或读取 `lark-cli` 本地配置文件中的 `app_secret`、`access_token` 或 `refresh_token`。
3. **写操作安全边界与 HITL 审批门禁**：
   - **只读查询**（如 `lark-cli auth status`、消息/文档/多维表格/日历/任务/妙记的 `list` / `get` / `search`、`--help`）可直接执行；
   - **写/发送/删除/权限变更命令**（如发送消息、创建或修改日程/任务、写入或删除云文档/多维表格记录、变更协作者权限）必须经过 Waker HITL 审批门禁，员工确认放行后方可执行；
   - **禁止绕过审批**：每条 `lark-cli` 写命令单独执行，禁止使用 `&&`、`;`、`|` 串联多个写操作。

## 常用业务域快捷命令

不确定具体子命令或参数时，统一先用 `lark-cli <domain> --help` 或 `lark-cli <domain> <action> --help` 自省，严禁凭空猜测参数名或业务 ID：

- **IM 即时消息**（`im`）：查询会话列表、拉取历史消息、搜索消息；发送/回复消息前须确认 `chat_id` 或 `message_id`。
  ```bash
  lark-cli im --help
  ```
- **云文档 / 知识库**（`docx` / `wiki` / `drive`）：检索文档节点、读取文档正文或目录结构；写入或修改前先核对 `document_id` / `node_token`。
  ```bash
  lark-cli docx --help
  lark-cli wiki --help
  ```
- **多维表格**（`bitable`）：查询多维表格数据表、字段与记录；新增或更新记录前先核对 `app_token`、`table_id` 及字段类型。
  ```bash
  lark-cli bitable --help
  ```
- **日历与日程**（`calendar`）：查询日历列表、日程详情与闲忙状态；创建、改期或取消日程前须确认参会人与时间。
  ```bash
  lark-cli calendar --help
  ```
- **任务**（`task`）：查看待办任务列表与详情；创建、指派或完成任务前核对目标任务与负责人。
  ```bash
  lark-cli task --help
  ```
- **妙记**（`minutes`）：查询会议妙记元信息、摘要与转写内容，用于会后纪要整理与行动项提取。
  ```bash
  lark-cli minutes --help
  ```

## 标准执行规范

1. **先查登录态，再查业务数据**：优先使用结构化 JSON 输出（如支持 `--json` / `--format json` 参数），严格依据真实返回值做判断。
2. **写前核对，写后验证**：执行任何写入、发送或删除前，先通过只读命令确认目标 ID 与影响范围；审批放行执行完成后，根据真实返回的资源 ID 或状态向员工汇报。
