# 服务对接 notifies 指南（接入方）

> 面向要向 notifies 推送消息的业务服务、脚本与自动化任务。
> 自托管部署、完整接口表与 MCP Agent 接入分别见 [README](../README.md) 与 [docs/agent-integration.md](agent-integration.md)。

## 1. 30 秒接入

1. 在控制台「我的推送令牌」生成一个命名令牌（如 `work`），复制 `npt_` 开头的明文（只显示一次）。
2. 发一条消息：

```bash
curl -s -X POST https://notifies.study3d.com/api/notify \
  -H "Authorization: Bearer npt_xxx" -H 'Content-Type: application/json' \
  -d '{"source":"workbench","key":"backup","severity":"warn","title":"备份任务失败","body":"rsync 退出码 23"}'
```

3. 返回事件 JSON（含 `key/state/seq`）。

**重要**：`channel` 缺省为 `default`（默认已订阅）。若使用新通道（如 `work`），首次发消息前先在 **App 服务页或控制台「消息通道」添加并订阅该通道**；未订阅通道的消息只会静默进入 App「草稿」段，不响铃不推送。

## 2. 选对消息模型

| 场景 | 模式 | 做法 |
|---|---|---|
| 告警/状态（会恢复） | `state`（默认，**必须传 `key`**） | 同一 `source+key` 重复推送只更新内容、不新建，保留首次创建时间与升级进度；恢复时调用 `/api/resolved` |
| 通知/流水（一次性） | `event`（不传 `key` 自动生成，或显式传 `mode:"event"`） | 每次都是新消息，不可消除，适合「备份成功」「已部署」等 |
| 连续同类事件不想被合并 | `event` + 固定 `key` | 同 key 已存在时服务端自动加后缀，不覆盖旧消息 |

- 同一 `source+key` 已被确认/恢复后再次以 `state` 推送，会**重新激活**为新事件并重置升级。
- `source` 建议用服务名（`workbench`、`certwatch`），同一服务的 key 才互相覆盖。

### 2.1 需要确认 vs 不需要确认（契约 `v1.1`，新增 `ack_required`）

`mode` 管合并与恢复，`ack_required` 管**是否要求人工介入并填写处置说明**，两者正交：

| 类型 | 典型场景 | 推荐参数 | 表现 |
|---|---|---|---|
| **需要确认**（`ack_required:true`） | 需人工排查/处置的故障：主机宕机、磁盘满、证书失效、人工审批 | `mode:"state"` + `key` + `warn/critical` | 进 App「待确认」页签、计入角标/徽标/小部件、显示「确认」按钮与「持续时长」；`critical` 参与 1/5/15 分钟升级与循环响铃 |
| **不需要确认**（`ack_required:false`） | 一次性结果回执（备份成功、部署完成）；或由脚本自动闭环的告警（恢复时调 `/api/resolved`） | `event` + `info/warn`，或 `mode:"state"` + `key` + `ack_required:false` | 不进待确认、不计角标、不显示「确认」与「持续时长」、不参与升级。`event` 落库即 `done`；`state` 保持 `active` 表示告警进行中，由 `/api/resolved` 消除 |

**缺省推导**（兼容旧接入方，不传 `ack_required` 时自动生效）：

| 条件 | 默认 `ack_required` |
|---|---|
| `severity:"critical"` | **强制 `true`**（循环响铃必须有确认或恢复来终止） |
| `mode:"event"` 或 `severity:"info"` | `false` |
| 其余 `mode:"state"`（`warn`） | `true` |

- **显式声明最稳**：新代码建议显式传 `ack_required: true/false`，将来服务端调整默认规则也不受影响。
- **运行时回显**：`/api/notify` 返回事件 JSON 含 `ack_required` 与 `state`，发送方可直接断言是否符合预期；对 `ack_required:false` 的消息调 `/api/ack` 会返回 `400`，并自动剔除 `actions` 里的 `ack` 按钮。
- **能力探测**：`GET /health` 返回 `contract:"v1.2"` 与 `ack_required` 默认规则，接入方可在部署前探测服务端契约版本。

## 3. 消息字段速查

| 字段 | 说明 |
|---|---|
| `severity` | `critical`（常驻通知 + 循环响铃 + 未确认 1/5/15 分钟升级）／`warn`（响一次，不升级）／`info`（静默，只进事件流） |
| `ack_required` | 可选布尔：是否需要人工确认并填说明；缺省按 §2.1 推导，`critical` 强制 `true`。返回事件 JSON 中回显 |
| `title` | 必填，≤120 字 |
| `channel` / `channel_label` | 订阅与首页分段单位（小写字母数字 `._-`，≤32；缺省 `default`）／显示名（≤24） |
| `summary` | 一句话结论，通知正文优先取它；不传则取 `body` |
| `brief` | 四字消息概要（≤4 字），App 列表类型位优先显示；不传则由 App 从标题/kind 兜底推导 |
| `body` | 详细正文，App 详情与「原始信息」可见 |
| `kind` | `<领域>.<事件>` 小写点分（如 `infra.host_offline`、`work.backup_failed`），App 按类型位展示 |
| `fields` | 自由字段 `[{label,value,format?}]`，≤10 项；`format`: `text/code/time/duration`，App 详情逐行展示 |
| `group` / `group_label` | 聚合键与显示名，供折叠归组 |
| `click_url` | 点击通知打开的外部链接（须 http/https） |
| `actions` | 按钮数组，≤5 项；白名单 `open_url`（`{type:"open_url",label,url}`）与 `ack`；未知类型忽略 |
| `data` | 任意 JSON 对象，进「原始信息」附加数据 |

**四字概要标准表**（发送方按 `kind` 填 `brief`，App 列表类型位直接显示）：

| `kind` | `brief` |
|---|---|
| `work.project_offline` | 项目离线 |
| `work.server_offline` | 节点离线 |
| `work.cert_soon` | 证书临期 |
| `work.cert_expired` | 证书过期 |
| `gallery.backup_ok` | 备份成功 |
| `gallery.backup_failed` | 备份失败 |
| `gallery.backup_silent` | 备份静默 |

服务端将 `brief` 截断至 4 字；新增 kind 请同步在此表登记四字概要。

## 4. 告警 + 恢复完整示例

```bash
BASE=https://notifies.study3d.com
AUTH="Authorization: Bearer npt_xxx"

# 告警（持续期间可用同 key 刷新描述）
curl -s -X POST $BASE/api/notify -H "$AUTH" -H 'Content-Type: application/json' -d '{
  "source":"workbench","key":"backup-disk","channel":"work","channel_label":"工作台",
  "kind":"work.backup_failed","severity":"critical","ack_required":true,
  "title":"夜间备份失败","summary":"备份目标磁盘剩余 2%，rsync 退出码 23",
  "fields":[{"label":"主机","value":"racknerd1","format":"code"},
            {"label":"开始时间","value":"2026-12-24 03:10","format":"time"}],
  "body":"rsync: write failed: No space left on device",
  "click_url":"https://work.study3d.com/backup","data":{"exit":23}
}'

# 恢复（只对 active 生效；未传过 key 的一次性消息无法消除）
curl -s -X POST $BASE/api/resolved -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"source":"workbench","key":"backup-disk"}'
```

- `/api/ack` `{source,key,note}` 面向人工确认（App 里点确认会走），服务端自动恢复优先用 `/api/resolved`。
- 每次推送返回事件的 `state`（`active` / `done`）和 `ack_required`；恢复后为 `resolved`。
- 建议同一服务内的 key 用固定语义（主机/任务/指标），保证同 key 能合并。

**不需要确认的两种写法**：

```bash
# 1) 一次性成功回执：event + info，落库即 done，不进待确认
curl -s -X POST $BASE/api/notify -H "$AUTH" -H 'Content-Type: application/json' -d '{
  "source":"workbench","channel":"work","channel_label":"工作台",
  "kind":"work.backup_ok","severity":"info","ack_required":false,
  "title":"备份成功","summary":"快照已校验通过"}'

# 2) 自动恢复型告警：state + 固定 key + ack_required:false，恢复时调 /api/resolved
curl -s -X POST $BASE/api/notify -H "$AUTH" -H 'Content-Type: application/json' -d '{
  "source":"workbench","channel":"work","key":"backup_failed",
  "kind":"work.backup_failed","severity":"warn","ack_required":false,
  "title":"备份失败","summary":"rsync 超时"}'
# 恢复后消除：
curl -s -X POST $BASE/api/resolved -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"source":"workbench","key":"backup_failed"}'
```

## 5. 限制与错误

| 状态码 | 含义 / 处理 |
|---|---|
| 400 | `bad severity`、`title 不能为空`、`bad channel`、`bad kind`（须 `<领域>.<事件>`）、`click_url 需以 http(s):// 开头` |
| 401 | 令牌缺失/失效，去控制台重新生成 |
| 403 | 无权限（如拿服务令牌调非 `/api/notify` 接口） |
| 404 | `/api/resolved`、`/api/ack` 找不到对应事件（key 写错或已清理） |
| 429 | 每个用户每分钟最多 60 条 `/api/notify`（`Retry-After` 秒数） |

- 已结束事件默认保留 14 天（`NOTIFIES_HISTORY_DAYS`）。
- 限流是按**用户**统计的，同一账号下多个服务共享配额，高频流水请合并或降为 `info` 批量写。
- 时长/数量截断：`title` 120、`summary` 500、`brief` 4、`channel_label` 24、`kind` 48、`fields` ≤10、`actions` ≤5。

## 6. 接入自检清单

1. `curl -s https://notifies.study3d.com/health` 返回 `{"ok":true,"contract":"v1.1",...}`；确认 `ack_required.supported` 为 `true`。
2. 先用测试 `key` 发一条 `info`，在 App「消息」或控制台事件流看到它，进入的段正确（新通道要先订阅）。
3. 发 `critical` → 手机常驻通知 + 循环响铃；等 1/5/15 分钟未确认出现「升级×N」。
4. 调 `/api/resolved` → App 通知消失、角标归零、事件到「最近已结束」。
5. 发一条 `event`（不传 `key`）→ 可重复收到多条，而不是覆盖。
6. 发一条 `event` + `info`（不传 `ack_required`）→ 返回 `state:"done", ack_required:false`，App 不显示「确认」与「持续时长」，也不计入待确认角标。
7. 非紧急通知建议 `warn`/`info`；夜间静默时段默认只免响铃，`critical` 默认穿透。
