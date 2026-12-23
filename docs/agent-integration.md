# Agent 接入设计（notifies 服务端 · v1）

> 状态：已实施（2026-12-23，v1）。依赖的「消息信封 v1（channel / kind / fields / mode / group）」已先落地。
>
> 实施备注：FastMCP 设 `streamable_http_path="/mcp"`，直接以 `Route("/mcp")` 挂到 FastAPI（不用 Mount，避免 `/mcp → /mcp/` 307 重定向）；前置 `AgentAuthMiddleware` 校验 `nag_` 令牌并把身份放入 ContextVar 供工具读取；`stateless_http=True`、`json_response=True`、关闭 DNS rebinding 校验（由自身 Bearer 鉴权）；`lifespan` 中运行 `mcp.session_manager.run()`。`send_message` 额外接受可选 `channel_label`、`mode`（留空按有无 key 自动判断）。`server/requirements.txt` 用 `mcp>=1.30,<2`；线上安装用 `--no-deps` + 补齐缺失依赖，避免升级既有 starlette/uvicorn/fastapi。

## 1. 边界（先定死）

- **agent 只对接 notifies 服务端**（HTTP API 或 MCP），与 App 无关联；App 端零改动。
- agent 写出的消息就是普通 event：同一张 `events` 表、同一套字段、同一条广播/推送链路；`source` 由服务端强制填 `agent:<name>`。
- **用户控制权不变**：agent 不能改订阅、删事件、管令牌、建通道；新 channel 的消息仍按未订阅规则进「草稿」段，用户订阅后才进主段。
- agent 令牌与 App 设备令牌 `nt_`、Web/脚本推送令牌 `npt_` **完全隔离**；撤销即失效，不影响 App 登录态。

## 2. 接入形态

| 形态 | 说明 |
|---|---|
| **MCP（主线）** | 远程 Streamable HTTP，端点 `/mcp`，`Authorization: Bearer nag_…`；用官方 `mcp` Python SDK（FastMCP）挂在现有 FastAPI 上，单 worker，无额外进程。 |
| **HTTP API（保底）** | 既有 `/api/notify`、`/api/events`、`/api/resolve` 等继续给脚本/后端用（`npt_` 个人令牌），不因本设计改动。 |
| 暂不做 | stdio 桥接（本地客户端可用 `mcp-remote` 转远程）、出站 webhook、订阅写权限、资源订阅推送。 |

## 3. 令牌与权限

```sql
CREATE TABLE IF NOT EXISTS agent_tokens (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  token_hash TEXT NOT NULL UNIQUE,   -- sha256(nag_ 明文)
  sub TEXT NOT NULL,                 -- 所属用户（owner）
  name TEXT NOT NULL,
  scopes TEXT NOT NULL,              -- 逗号分隔: notify:write,events:read,events:ack
  source TEXT NOT NULL,              -- 写入事件的 source，如 agent:workbuddy
  created_at TEXT NOT NULL,
  last_used_at TEXT
);
```

- 明文格式 `nag_<32 hex>`，仅创建时返回一次；库内只存哈希。
- **scopes**：`notify:write`（发消息/消除）、`events:read`（查频道/查消息）、`events:ack`（确认事件）。创建时默认勾选 `notify:write,events:read`，`events:ack` 默认关、可勾选。
- **source**：创建时确定（默认 `agent:<name>`，slug 化），调用方不能覆盖；写入时服务端注入。
- 管理 API（走现有 `require_personal_user`，仅 Web 面板/登录态可用）：
  - `POST /api/agent-tokens` `{name, scopes?, source?}` → `{id, name, token, scopes, source}`
  - `GET /api/agent-tokens` → 列表（不含明文）
  - `DELETE /api/agent-tokens/{id}` → 撤销
- Web 面板加一个「Agent 令牌」小节（创建/勾选 scopes/复制/撤销）。
- MCP 校验：缺失或无效令牌 → 401；scope 不足 → 工具级错误（不泄露内部细节）。

## 4. MCP 工具 v1（5 个）

| 工具 | scope | 参数 | 行为 |
|---|---|---|---|
| `send_message` | notify:write | `channel`（缺省 `default`）、`kind`（必填）、`title`（必填）、`summary`、`severity`（默认 `info`）、`key`、`fields`、`group`、`group_label`、`url`、`actions`、`data` | 无 `key` → 服务端生成一次性 key、`mode=event`（不可消除）；有 `key` → `mode=state`（同 key 合并，可消除）。`owner` 取令牌 `sub`，`source` 取令牌 `source`。返回 `{channel, key, mode, state}`。 |
| `resolve_message` | notify:write | `channel`、`key` | 把**本令牌 source 的** active 事件置 `resolved`，发恢复通知。无 active 时幂等返回 `{ok:true, changed:false}`。 |
| `list_channels` | events:read | 无 | 返回频道目录 `{channel, label, subscribed, active_count, message_count, last_at}`（`subscribed` 取账号级订阅）+ `guide`（kind 命名、字段约定、示例）。 |
| `list_messages` | events:read | `channel?`、`state?`（active/ack/resolved/all）、`limit`（默认 20，上限 50） | 精简事件列表：`channel, kind, key, title, summary, severity, state, group, created_at, updated_at, ack_note`。 |
| `ack_message` | events:ack | `channel`、`key`、`note?` | 把 owner 范围内 active 事件置 `ack`，写 `ack_note`。 |

校验与限制（MCP 与 `/api/notify` 共用同一套）：
- `channel` 正则 `^[a-z0-9][a-z0-9._-]{0,31}$`；`kind` 正则 `^[a-z0-9_]+(\.[a-z0-9_]+)+$`；未知 kind/format/action 按降级规则处理。
- `title` ≤ 120、`summary` ≤ 500、`fields` ≤ 10、`actions` ≤ 5、`url` 仅 http/https、`data` ≤ 4KB。
- 限流沿用 owner 级（默认 60 条/分钟，`RATE_LIMIT`），超限返回含等待秒数的错误文本。

## 5. 不改动的部分

- App（Android）不做任何修改。
- `events` 表不新增 agent 专用字段；不改现有 `/api/notify` 鉴权、不改订阅/推送/WebSocket 链路。
- 仅新增 `agent_tokens` 表、令牌管理 API、Web 面板令牌区、`/mcp` 挂载。

## 6. 部署注意

- `server/requirements.txt` 增加 `mcp>=1.2`。
- nginx 对 `/mcp` 关闭代理缓冲并放宽超时（Streamable HTTP 流式响应）：`proxy_buffering off; proxy_read_timeout 3600s;`。
- gunicorn 保持 `workers = 1`；重启 `notifies` 后生效。

## 7. 后续扩展位

per-token 限流与审计日志、出站 webhook、`snooze`/`webhook` actions、stdio 包装、MCP resources 订阅；均为加性改动，不破坏 v1。
