# notifies 服务端部署（RackNerd · 宝塔面板）

代码已部署到 `root@racknerd1.study3d.com:/www/wwwroot/notifies.study3d.com`，
以下是**你需要在宝塔面板完成的配置**（参照 auth.study3d.com 的模式）。

## 已就位（无需你操作）

| 文件 | 说明 |
|---|---|
| `app.py` | FastAPI 服务端（分级/ack/升级/WS/APK 下载） |
| `requirements.txt` | fastapi、uvicorn[standard]、pydantic |
| `static/index.html` | 测试面板 |
| `apks/notifies-0.1.3.apk` | 托管 APK（App 内「下载最新版」用） |
| `gunicorn_conf.py` | 已按 notifies 参数预置（见下） |

属主已设为 `www:www`，`app.py` 语法检查通过。DB 文件未上传，首次启动会自动生成干净库。

## 你在宝塔面板的操作步骤

### 1. 创建 Python 项目
「网站」→「Python 项目」→「添加项目」，参数：

| 项 | 值 |
|---|---|
| 项目名称 | `notifies`（或 `notifies_study3d_com`） |
| 项目路径 | `/www/wwwroot/notifies.study3d.com` |
| Python 版本 | **3.12.3**（与 auth 一致：`/www/server/pyporject_evn/py3.12.3`） |
| 项目入口 | `app:app` |
| 启动方式 | gunicorn |
| 配置文件 | 选 `gunicorn_conf.py`（已预置，见下方要点） |
| 端口 | **8301**（8000 被 docker 占、8300 是 auth） |

> 若面板自动生成 `gunicorn_conf.py` 覆盖了预置文件，把关键项改回：
> `worker_class = 'uvicorn.workers.UvicornWorker'`、`workers = 1`、
> `bind = '127.0.0.1:8301'`、`chdir = '/www/wwwroot/notifies.study3d.com'`。
>
> ⚠️ **WebSocket 必须用 UvicornWorker**，默认 sync worker 不支持 WS，手机就连不上。
> ⚠️ **workers 必须为 1**：连接和未确认状态在进程内存里，多进程会导致状态不一致。

### 2. 安装依赖
项目创建后，宝塔一般会自动 `pip install -r requirements.txt`。
若没装，在项目终端执行：
```bash
/www/server/pyporject_evn/py3.12.3/bin/pip install -r /www/wwwroot/notifies.study3d.com/requirements.txt
```

### 3. 配置域名与反代
给项目绑定域名 `notifies.study3d.com`（宝塔创建 Python 项目时会引导配反向代理到 `127.0.0.1:8301`）。
⚠️ 本次宝塔创建 Python 项目后，站点配置里的「HTTP反向代理」段是空的，**必须手动补 `location /`**，否则公网会返回 403/404：
```nginx
location / {
    proxy_pass http://127.0.0.1:8301;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_read_timeout 3600s;
}
```

### 4. SSL
按 auth 同样方式申请 Let's Encrypt 证书并开启（WebSocket 走 wss 更稳）。

### 5. 启动项目
面板里点「启动」。确认状态为运行中。

## 验证（面板配置完成后执行）

```bash
# 服务器本机
curl -s http://127.0.0.1:8301/api/stats          # 期望 {"badge":0,"critical":0}
curl -s http://127.0.0.1:8301/api/apk            # 期望返回 notifies-0.1.3.apk 信息

# 公网（域名解析 + SSL 生效后）
curl -s https://notifies.study3d.com/api/stats
```

浏览器打开 `https://notifies.study3d.com/` 应看到测试面板。

2026-12-21 已实测：`/`、`/api/stats`、`/api/apk`、`/download` 均 200；`wss://.../ws` 握手 101；发紧急消息 → 带说明 ack → 统计归零全链路通过。

## 手机端切换

App 里「服务器地址」从 `http://192.168.1.33:8000` 改为 **`https://notifies.study3d.com`**
（不带路径、不带 /ws，App 会自己拼 `/ws`），保存并启动服务，即可测试公网推送。

## 后续更新服务端代码

本地编译新 APK 后同步两处：
```bash
# 更新服务端代码
rsync -az server/app.py root@racknerd1.study3d.com:/www/wwwroot/notifies.study3d.com/
# 更新托管 APK（App 内下载按钮指向它）
rsync -az server/apks/ root@racknerd1.study3d.com:/www/wwwroot/notifies.study3d.com/apks/
ssh root@racknerd1.study3d.com 'chown -R www:www /www/wwwroot/notifies.study3d.com'
# 宝塔面板重启 Python 项目（或 kill gunicorn pid 让它自启）
```
