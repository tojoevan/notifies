# notifies · 第一版 demo

> X notifies U · 自建通知服务，分级打扰 + 确认升级闭环
> 设计文档见 [docs/design.md](docs/design.md)，构建环境见 [docs/android-build-setup.md](docs/android-build-setup.md)

第一版 demo 的最小集：**消息分级 + 桌面小部件 + 紧急消息必须确认否则持续报警**。

## 组成

| 模块 | 路径 | 说明 |
|---|---|---|
| 服务端 | `server/` | FastAPI + SQLite + WebSocket；分级、key 去重、ack、未确认阶梯升级 |
| 测试面板 | `server/static/index.html` | 浏览器手动发 Critical/Warn/Info，实时查看事件流 |
| Android 端 | `android/` | 前台服务 + WebSocket；分级通知、Critical 循环响铃、桌面小部件 |

## 跑起来

### 1. 启动服务端

```bash
cd server
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
.venv/bin/uvicorn app:app --host 0.0.0.0 --port 8000
```

- 测试面板：<http://127.0.0.1:8000/>
- 升级阶梯默认秒级 `10,20,30`（demo 便于观察），可用环境变量覆盖：
  `NOTIFIES_ESCALATE_STEPS="6,12,18" NOTIFIES_TICK=2 .venv/bin/uvicorn app:app ...`
- 数据库：`server/notifies.db`（SQLite，自动生成）

### 2. Android 端

```bash
cd android
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/notifies-<versionName>.apk（如 notifies-0.1.4-202612210245.apk）
# release 沿用 debug 证书签名，可直接覆盖旧版安装
```

手机安装后，在 App 里填服务端地址（局域网 `http://192.168.1.10:8000`，或公网 `https://notifies.study3d.com`），点「保存并启动服务」，允许通知权限。桌面长按添加 notifies 小部件。

### 3. 验证闭环

1. 面板发一条 **Critical** → 手机弹出常驻通知 + 循环响铃，小部件角标变 1
2. 等 10/20/30 秒 → 通知标题出现「⚠升级×N」（未确认持续升级）
3. 点通知的「确认」或点小部件 → 响铃立即停止、通知消失、角标归零
4. 发 **Warn** → 响一次不升级；发 **Info** → 静默，只进事件流，不计角标

## 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/notify` | 发送事件：`source,key,severity,title,body,data`；同 `source+key` 更新不新建 |
| POST | `/api/ack` | 确认：`{source,key}` |
| POST | `/api/resolved` | 恢复：`{source,key}` |
| GET | `/api/events?state=active` | 事件列表 |
| GET | `/api/stats` | `{badge, critical}` 角标统计 |
| WS | `/ws` | 实时推送 new/update/escalate/ack/resolved/snapshot |

## 已知限制（第一版刻意不做）

- 无鉴权（单机自用 demo）
- 状态机简化为 `active → ack/resolved`，delivered/read 按设备记录留待后续
- 移动端最后一公里用前台服务 + WebSocket 保活；进程被杀会断，靠前台服务 + 开机自启缓解；APNs/厂商通道留待后续
- 升级阶梯为秒级，正式版改分钟级（5/15/30）

下一步：调研全部竞品后再评估扩容能力（见设计文档第 5、11 节）。
