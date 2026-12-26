# notifies · 源码开放 / 自托管告警通知

[![License: MITNC-1.0](server/static/license-mitnc.svg)](https://github.com/the-shop/mitnc/blob/main/LICENSE)

> 源码开放、自托管、多租户的通知服务：分级推送 + 确认升级闭环
> 设计文档见 [docs/design.md](docs/design.md)，构建环境见 [docs/android-build-setup.md](docs/android-build-setup.md)
> 业务服务接入请看 **[docs/integration.md](docs/integration.md)**（令牌、消息模型、字段、恢复、限制与自检清单）

核心能力：**多租户隔离 + WebSocket 实时推送与断线补拉 + 未确认 Critical 阶梯升级 + Android 原生通知与小部件**。

## 组成

| 模块 | 路径 | 说明 |
|---|---|---|
| 服务端 | `server/` | FastAPI + SQLite + WebSocket；分级、key 去重、ack、未确认阶梯升级 |
| 首页 | `server/static/home.html` | 未登录访问 `/` 展示的介绍页，点「登录」跳转 Study3D ID |
| 控制台 | `server/static/index.html` | 浏览器手动发 Critical/Warn/Info，实时查看事件流、管理令牌与下载客户端 |
| Android 端 | `android/` | 前台服务 + WebSocket；分级通知、Critical 循环响铃、桌面小部件 |

## 跑起来

### 1. 启动服务端

```bash
cd server
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
.venv/bin/uvicorn app:app --host 0.0.0.0 --port 8000
```

- 控制台：<http://127.0.0.1:8000/>（未登录展示首页，登录后进入控制台）
- 升级阶梯默认 1/5/15 分钟（`NOTIFIES_ESCALATE_STEPS=60,300,900`）；本地想快速观察升级可覆盖为秒级：
  `NOTIFIES_ESCALATE_STEPS="6,12,18" NOTIFIES_TICK=2 .venv/bin/uvicorn app:app ...`
- 数据库：`server/notifies.db`（SQLite，自动生成）

### 2. Android 端

```bash
cd android
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/notifies-<versionName>.apk（如 notifies-0.1.4-202612210245.apk）
# release 沿用 debug 证书签名，可直接覆盖旧版安装
```

手机安装后，在 App 里填服务端地址（局域网 `http://192.168.1.10:8000`，或公网 `https://notifies.study3d.com`），点「使用 Study3D ID 登录」（跳系统浏览器登录后自动返回 App，换取设备令牌并自动启动服务），允许通知权限。桌面长按添加 notifies 小部件。

### 3. 版本规则（Beta 阶段）

- `0.4.N`：N 为当前 0.4 周期的第几天（第 1 天 = 0.4.1）；满 30 天或功能里程碑升 `0.5.0`，N 归 1 重新计天（周期固定 30 天，不随日历月长短变化）
- 同一天发多版：第三位不变，用 `versionName` 时间戳后缀区分（如 `0.4.2-beta-202612231030`），更新检测按 beta 时间戳比较
- `versionCode` 为纯递增整数，每次发版 +1（当前 `2026122606`，下一版 `2026122607`），只用于系统判断新旧、不编码日期；日期信息见 `versionName` 时间戳。注意必须 ≤ 2147483647（Android 32 位整数上限）

### 3. 验证闭环

1. 面板发一条 **Critical** → 手机弹出常驻通知 + 循环响铃，小部件角标变 1
2. 等 1/5/15 分钟（本地开发可用 `NOTIFIES_ESCALATE_STEPS` 改成秒级）→ 通知标题出现「⚠升级×N」（未确认持续升级）
3. 点通知的「确认」或点小部件 → 响铃立即停止、通知消失、角标归零
4. 发 **Warn** → 响一次不升级；发 **Info** → 静默，只进事件流，不计角标
5. 服务端冒烟测试（临时库，不碰生产数据）：`cd server && .venv/bin/python smoke_test.py`

## 接口

> 业务服务接入请直接看 **[docs/integration.md](docs/integration.md)**：按场景给出消息模型选择、完整示例、常见错误与自检清单；本节保留完整接口参考。

所有接口都需要认证（**Study3D ID** `https://auth.study3d.com` OIDC）。**数据按账号隔离**：事件归属到用户 `sub`，只能看到/确认/接收自己的事件，WS 也只推自己的。

- **浏览器会话 Cookie**：访问 `https://notifies.study3d.com/` 未登录时显示介绍首页，点「登录」跳转 Study3D ID，登录后进入控制台；任何 Study3D ID 用户均可登录，面板里可生成「我的推送令牌」。
- **App 设备令牌**：App 内点登录走系统浏览器 OIDC，回调 `notifies://auth/callback` 后换取 `nt_...` 令牌，后续 WS/ack/下载带 `Authorization: Bearer <token>`；App 登录哪个账号就只收哪个账号的事件。
- **个人推送令牌（推荐给脚本/workbench）**：面板「我的推送令牌」按名称管理（如 `work`），可建多个、单独「重置」或「删除」，重置指定令牌仅使该令牌旧值失效、不影响其他令牌；明文只在生成/重置时显示一次。用它推送的事件自动归属当前用户：

```bash
curl -s -X POST https://notifies.study3d.com/api/notify \
  -H "Authorization: Bearer npt_xxx" -H 'Content-Type: application/json' \
  -d '{"source":"workbench","key":"gxy66-offline","severity":"critical","title":"GXY_66 离线"}'
```

- **点击跳转与动作按钮**：`click_url` 为点击通知打开的链接（App 未配置时点击打开 App 并定位到该条）；`actions` 为按钮数组（最多 5 项，白名单）：`{"type":"open_url","label":"查看","url":"https://..."}` 打开链接（兼容旧写法 `{label,url}`，带 `method` GET/POST/PUT/DELETE + `body` 时后台发送 HTTP），`{"type":"ack","label":"确认"}` 无副作用（App 本来就有固定确认按钮）；未知 type 忽略。
- **消息 v1 扩展字段（均可选，向后兼容）**：`channel`（通道，小写字母数字 `._-`，≤32 位，缺省 `default`；订阅与首页分段单位）、`channel_label`（通道显示名）、`kind`（`<领域>.<事件>`，如 `infra.host_offline`；未知按通用模板展示）、`summary`（一句话结论，通知正文优先取它）、`fields`（自由字段数组 `[{label,value,format?}]`，format: text/code/time/duration，最多 10 项）、`group`/`group_label`（聚合键，供小部件/折叠归组）。`mode` 缺省 `state`：同 `source+key` 更新合并、可 `/api/resolved` 或 ack 消除；`mode:"event"` 为一次性事件（不传 `key` 自动生成 `evt_...` 且每次新建，不可消除）。**v1.1 新增 `ack_required`**（可选布尔）：显式区分「需要人工确认并填说明」与「无需确认」，缺省 `state+warn/critical` 为 `true`、`event`/`info` 为 `false`，`critical` 强制 `true`；无需确认的消息不进待确认、不计角标、不显示「确认」与「持续时长」，`event` 落库即 `done`，详见 [docs/integration.md §2.1](docs/integration.md)：

```json
{
  "source": "workbench", "key": "gxy66-offline", "severity": "critical",
  "title": "GXY_66 离线", "body": "已离线 3 分钟",
  "click_url": "https://monitor.example.com/host/gxy66",
  "actions": [
    {"label": "查看监控", "url": "https://monitor.example.com/host/gxy66"},
    {"label": "重启服务", "url": "https://ops.example.com/restart", "method": "POST", "body": "{}"}
  ]
}
```

- **服务令牌（`client_credentials`）**：不归属任何用户，只能用于 `/api/notify`，且必须显式传 `owner`（目标用户的 Study3D ID `sub`），其余接口一律 403。适合极少数系统级场景，日常推送用个人推送令牌即可。

```bash
TOKEN=$(curl -s -X POST https://auth.study3d.com/oauth/token \
  -u "$OIDC_CLIENT_ID:$OIDC_CLIENT_SECRET" \
  -d grant_type=client_credentials -d scope=openid | jq -r .access_token)

curl -s -X POST https://notifies.study3d.com/api/notify \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"owner":"<目标用户 sub>","source":"workbench","key":"gxy66-offline","severity":"critical","title":"GXY_66 离线"}'
```

接口（全部需鉴权，未登录 401 / WS 握手 403）：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/me` | 当前登录用户（含 `via`: session/device/push/access，`service`） |
| GET | `/auth/login` `/auth/logout` | 浏览器登录 / 退出（RP 注销） |
| GET/POST | `/api/push-token` | 查看自己的推送令牌列表（id/名称/生成/最近使用） / 新建命名令牌（`{name}`，明文仅返回一次，最多 10 个） |
| POST | `/api/push-token/{id}/reset` | 重置指定令牌：旧值立即失效，沿用名称返回新令牌（明文仅返回一次） |
| DELETE | `/api/push-token/{id}` | 删除指定令牌（立即失效）；`DELETE /api/push-token` 仍可撤销自己全部令牌 |
| GET/POST | `/api/agent-tokens` | 查看自己的 Agent（MCP）令牌列表 / 新建 `{name, scopes?, source?}`（明文 `nag_...` 仅返回一次；scopes: `notify:write,events:read,events:ack`，默认前两个；最多 10 个） |
| DELETE | `/api/agent-tokens/{id}` | 撤销 Agent 令牌（立即失效，不影响 App 与推送令牌） |
| POST | `/api/notify` | 发送事件：必填 `source,severity,title`；`key`（缺省自动生成并视为一次性事件）；消息 v1 可选 `channel,channel_label,kind,mode,summary,fields,group,group_label`；`body,data,click_url,actions`（动作白名单，最多 5 项）保留；服务令牌另需 `owner`；`mode=state`（缺省）同用户同 `source+key` 更新不新建，`mode=event` 每次新建 |
| GET | `/api/channels` | 频道目录：从事件聚合 `channel,label,message_count,active_count,last_at,subscribed`（账号级订阅；未显式订阅时仅 `default` 视为已订阅） |
| GET | `/api/subscriptions` | 账号级订阅与每通道策略：`{items:{channel:{subscribed,prefs:{notify,bypassQuiet},label,updated_at}}}`（`device_id=''` 全设备共用，预留设备级覆盖） |
| PUT | `/api/subscriptions/{channel}` | 设置单通道订阅/策略：`{subscribed,prefs,label?}`（`label` 显示名，省略则保留原值），服务端按时间 LWW 覆盖，多端同步；`/api/channels` 同时并入仅订阅、尚无消息的通道 |
| POST | `/api/ack` | 确认自己的事件：`{source,key,note}` |
| POST | `/api/resolved` | 恢复自己的事件：`{source,key}` |
| GET | `/api/events?state=active` | 自己的事件列表；带 `?since=<seq>` 返回该序号之后的全部变更（含已 ack/resolved），供断线补拉 |
| GET | `/api/history?limit=100` | 最近已结束（ack/resolved）事件，按 seq 倒序；App 新装/换机/升级后一次性补齐归档 |
| GET | `/api/poll?since=<seq>` | 保底轮询：一次返回 `{seq, active, changes}`，供 App 后台断线兜底 |
| GET | `/api/stats` | 自己的 `{badge, critical}` 角标统计 |
| GET | `/api/apk` / `/download` | 最新 APK 信息 / 下载 |
| WS | `/ws?since=<seq>` | 只推送自己的 new/update/escalate/ack/resolved/snapshot；带 `since` 重连时在 snapshot 后补发 `history`（断线期间错过的全部变更，含已结束） |
| POST | `/mcp` | Agent 接入（MCP Streamable HTTP，JSON 响应，无状态）：`Authorization: Bearer nag_...`；工具 `send_message / resolve_message / list_channels / list_messages / ack_message` |

### Agent 接入（MCP）

- 在面板「Agent 令牌（MCP）」生成 `nag_...` 令牌（按 scope 授权），交给支持远程 MCP 的客户端：端点 `https://notifies.study3d.com/mcp`，Header `Authorization: Bearer nag_...`。
- 工具 v1（5 个，详见 `docs/agent-integration.md`）：
  - `send_message(kind, title, summary?, severity?, channel?, key?, mode?, fields?, actions?, group?, group_label?, url?, data?)`：不传 `key` → 一次性通知（`mode=event`，自动生成 key）；传 `key` → 状态型告警（同 `channel+key` 合并）。`owner` 取令牌所属用户，`source` 固定为令牌绑定的 `agent:<name>`。
  - `resolve_message(channel, key)`：消除本令牌来源的 active 告警（幂等）。
  - `list_channels()`：频道目录 + kind/字段约定 `guide`。
  - `list_messages(channel?, state?, limit?)`：最近消息（`state`: active/ack/resolved/done/all，最多 50 条；返回项含 `ack_required`）。
  - `ack_message(channel, key, note?)`：确认消息（需 `events:ack` 权限）。
- agent 发出的消息就是普通事件（同一 `/api/events`、WS 广播与 App 展示链路）；agent 不能改订阅、删事件或管理令牌；新 channel 消息仍进「草稿」段。
- 验证：`cd server && .venv/bin/python mcp_test.py`（临时库 + 本地服务 + 官方 MCP 客户端，45 项检查）。

### 服务端环境变量

| 变量 | 说明 |
|---|---|
| `NOTIFIES_PUBLIC_URL` | 对外地址，默认 `https://notifies.study3d.com`（拼回调地址用） |
| `OIDC_ISSUER` | `https://auth.study3d.com` |
| `OIDC_CLIENT_ID` / `OIDC_CLIENT_SECRET` | auth 后台为 notifies 创建的应用凭证 |
| `NOTIFIES_SESSION_DAYS` / `NOTIFIES_DEVICE_DAYS` | 浏览器会话 / App 设备令牌有效期（默认 30 / 90 天） |
| `NOTIFIES_HISTORY_DAYS` | 已结束（ack/resolved/done）事件保留天数（默认 14），超期自动清理 |
| `NOTIFIES_ESCALATE_STEPS` | 未确认升级阶梯（秒，逗号分隔），默认 `60,300,900`（1/5/15 分钟） |
| `NOTIFIES_RATE_LIMIT` | 每个用户每分钟最多 `/api/notify` 次数（默认 60，0 关闭），超限返回 429 |

缺失 OIDC 配置时服务端拒绝所有请求（fail closed）。App 登录过期后会收到「notifies 登录已过期」提示，重新登录即可。

## 已知限制

- 状态机简化为 `active → ack/resolved`（`ack_required:true` 需人工确认）与 `done`（`ack_required:false` 的一次性事件落库即结束），delivered/read 按设备记录留待后续
- 移动端最后一公里用前台服务 + WebSocket 保活（60s 心跳 + 网络恢复即时重连）；进程被杀/WS 断开时由 WorkManager 每 15 分钟拉 `/api/poll` 兜底补通知、角标与小部件；APNs/厂商通道留待后续
- App「服务」页可配置静默时段（支持跨零点，默认 23:00–07:00，默认关闭）：静默时只免响铃/震动，通知栏条目、角标与待确认列表照常保留；「紧急告警穿透」默认开启，critical 仍会响铃
- 升级阶梯默认 1/5/15 分钟（可用 `NOTIFIES_ESCALATE_STEPS` 调整）
- 健康检查：`GET /health` 返回 `{"ok": true}`，可用于外部探活

下一步：调研全部竞品后再评估扩容能力（见设计文档第 5、11 节）。

## 许可证

本项目自有代码采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)（SPDX：`LicenseRef-MITNC-1.0`）——除 Anthropic, PBC 及其关联方外，其他人均可按 MIT 条款自由使用、修改与分发。注意：该许可证属于 source-available，并非 OSI 认证的开源许可证；第三方依赖仍遵循各自原有许可证。
