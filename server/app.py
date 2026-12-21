"""notifies 服务端：分级 + key 去重 + 确认 + 未确认升级 + WebSocket 广播 + Study3D ID 鉴权 + 多用户隔离。"""
import asyncio
import hashlib
from collections import deque
import json
import os
import secrets
import sqlite3
import threading
import time
from contextlib import asynccontextmanager
from datetime import datetime, timedelta, timezone
from urllib.parse import urlencode

from fastapi import Depends, FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, RedirectResponse
from pydantic import BaseModel

import oidc

DB_PATH = os.getenv("NOTIFIES_DB", os.path.join(os.path.dirname(__file__), "notifies.db"))
APK_DIR = os.path.join(os.path.dirname(__file__), "apks")
# 未确认升级阶梯（秒）：默认 1 / 5 / 15 分钟
ESCALATE_STEPS = [int(x) for x in os.getenv("NOTIFIES_ESCALATE_STEPS", "60,300,900").split(",")]
# 推送限流：每个用户每分钟最多 /api/notify 次数（0 关闭）
RATE_LIMIT = int(os.getenv("NOTIFIES_RATE_LIMIT", "60"))
TICK = float(os.getenv("NOTIFIES_TICK", "2"))
SESSION_TTL = int(os.getenv("NOTIFIES_SESSION_DAYS", "30")) * 86400
DEVICE_TTL = int(os.getenv("NOTIFIES_DEVICE_DAYS", "90")) * 86400
# 已结束（ack/resolved）事件保留天数，供面板回看与 App 断线补拉
HISTORY_DAYS = int(os.getenv("NOTIFIES_HISTORY_DAYS", "14"))
STATE_TTL = 600
APP_CODE_TTL = 120

SID_COOKIE = "nt_session"
STATE_COOKIE = "nt_oidc_state"

SEVERITIES = {"critical", "warn", "info"}
_lock = threading.Lock()
_rate_lock = threading.Lock()
_rate_hits: dict = {}


def _check_notify_rate(owner: str) -> int:
    """滑动窗口限流：返回 0 放行，否则返回建议等待秒数。"""
    if RATE_LIMIT <= 0:
        return 0
    t = time.time()
    with _rate_lock:
        dq = _rate_hits.setdefault(owner, deque())
        while dq and t - dq[0] >= 60:
            dq.popleft()
        if len(dq) >= RATE_LIMIT:
            return max(1, int(60 - (t - dq[0])) + 1)
        dq.append(t)
        if len(_rate_hits) > 500:  # 防止长期运行后字典无限增长
            for k in [k for k, v in _rate_hits.items() if not v or t - v[-1] >= 60]:
                _rate_hits.pop(k, None)
        return 0
_conn = sqlite3.connect(DB_PATH, check_same_thread=False)
_conn.row_factory = sqlite3.Row
_conn.execute("""CREATE TABLE IF NOT EXISTS events (
    owner TEXT NOT NULL DEFAULT 'legacy',
    source TEXT NOT NULL, key TEXT NOT NULL, severity TEXT NOT NULL,
    title TEXT NOT NULL, body TEXT, data TEXT,
    state TEXT NOT NULL DEFAULT 'active',
    escalate INTEGER NOT NULL DEFAULT 0,
    seq INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL, updated_at TEXT NOT NULL, acked_at TEXT,
    ack_note TEXT, click_url TEXT, actions TEXT,
    PRIMARY KEY (owner, source, key))""")
# 旧库迁移：缺列则补（SQLite ADD COLUMN 幂等保护）
_ev_cols = {r[1] for r in _conn.execute("PRAGMA table_info(events)").fetchall()}
if "ack_note" not in _ev_cols:
    _conn.execute("ALTER TABLE events ADD COLUMN ack_note TEXT")
# 旧库没有 owner 列：重建表并把历史事件归到 legacy（不展示给任何用户）
if "owner" not in _ev_cols:
    _conn.execute("ALTER TABLE events RENAME TO events_old")
    _conn.execute("""CREATE TABLE events (
        owner TEXT NOT NULL DEFAULT 'legacy',
        source TEXT NOT NULL, key TEXT NOT NULL, severity TEXT NOT NULL,
        title TEXT NOT NULL, body TEXT, data TEXT,
        state TEXT NOT NULL DEFAULT 'active',
        escalate INTEGER NOT NULL DEFAULT 0,
        seq INTEGER NOT NULL DEFAULT 0,
        created_at TEXT NOT NULL, updated_at TEXT NOT NULL, acked_at TEXT,
        ack_note TEXT, click_url TEXT, actions TEXT,
        PRIMARY KEY (owner, source, key))""")
    _conn.execute(
        "INSERT INTO events(owner,source,key,severity,title,body,data,state,escalate,"
        "created_at,updated_at,acked_at,ack_note) "
        "SELECT 'legacy',source,key,severity,title,body,data,state,escalate,"
        "created_at,updated_at,acked_at,ack_note FROM events_old")
    _conn.execute("DROP TABLE events_old")
# 旧库没有 seq 列（事件变更序号，供增量补拉）
_ev_cols = {r[1] for r in _conn.execute("PRAGMA table_info(events)").fetchall()}
if "seq" not in _ev_cols:
    _conn.execute("ALTER TABLE events ADD COLUMN seq INTEGER NOT NULL DEFAULT 0")
# 旧库没有 click_url / actions（点击跳转与动作按钮）
if "click_url" not in _ev_cols:
    _conn.execute("ALTER TABLE events ADD COLUMN click_url TEXT")
if "actions" not in _ev_cols:
    _conn.execute("ALTER TABLE events ADD COLUMN actions TEXT")
_conn.execute("""CREATE TABLE IF NOT EXISTS sessions (
    sid TEXT PRIMARY KEY, sub TEXT, username TEXT, name TEXT, email TEXT,
    id_token TEXT, created_at REAL NOT NULL, expires_at REAL NOT NULL)""")
_conn.execute("""CREATE TABLE IF NOT EXISTS oidc_states (
    state TEXT PRIMARY KEY, nonce TEXT NOT NULL, verifier TEXT NOT NULL,
    kind TEXT NOT NULL, next_url TEXT, created_at REAL NOT NULL)""")
_conn.execute("""CREATE TABLE IF NOT EXISTS app_codes (
    code_hash TEXT PRIMARY KEY, sub TEXT, username TEXT, name TEXT, email TEXT,
    expires_at REAL NOT NULL)""")
_conn.execute("""CREATE TABLE IF NOT EXISTS device_tokens (
    token_hash TEXT PRIMARY KEY, sub TEXT, username TEXT, name TEXT, email TEXT,
    created_at REAL NOT NULL, expires_at REAL NOT NULL)""")
_conn.execute("""CREATE TABLE IF NOT EXISTS push_tokens (
    token_hash TEXT PRIMARY KEY, sub TEXT NOT NULL, username TEXT, name TEXT, email TEXT,
    created_at REAL NOT NULL, last_used_at REAL)""")
_conn.commit()


def now():
    return datetime.now(timezone.utc).isoformat()


def row2dict(r):
    d = dict(r)
    d["badge"] = int(d["severity"] == "critical" and d["state"] == "active") or int(
        d["severity"] == "warn" and d["state"] == "active")
    d["click_url"] = d.get("click_url") or ""
    try:
        d["actions"] = json.loads(d.get("actions") or "[]")
    except Exception:
        d["actions"] = []
    return d


def _next_seq() -> int:
    """全局递增的事件变更序号；调用方需持有 _lock。"""
    return _conn.execute("SELECT COALESCE(MAX(seq),0)+1 AS n FROM events").fetchone()["n"]


class Hub:
    """WebSocket 连接池 + 按用户（owner）定向广播。"""
    def __init__(self):
        self.clients: dict[WebSocket, str] = {}

    async def connect(self, ws, owner: str):
        await ws.accept()
        self.clients[ws] = owner

    def disconnect(self, ws):
        self.clients.pop(ws, None)

    async def broadcast(self, payload, owner: str):
        dead = []
        for ws, o in list(self.clients.items()):
            if o != owner:
                continue
            try:
                await ws.send_json(payload)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.clients.pop(ws, None)


hub = Hub()


class NotifyIn(BaseModel):
    source: str = "test"
    key: str
    severity: str
    title: str
    body: str = ""
    data: dict = {}
    # 点击通知打开的外部链接（http/https），以及最多 3 个通知动作按钮
    click_url: str = ""
    actions: list[dict] = []
    # 仅服务令牌（client_credentials）需要显式指定归属用户 sub；用户令牌忽略该字段
    owner: str | None = None


def _is_http_url(u: str) -> bool:
    return u.startswith("http://") or u.startswith("https://")


def _normalize_actions(items) -> list[dict]:
    out = []
    for it in (items or []):
        if len(out) >= 3:
            break
        if not isinstance(it, dict):
            continue
        label = str(it.get("label") or "").strip()[:20]
        url = str(it.get("url") or "").strip()
        if not label or not _is_http_url(url):
            continue
        method = str(it.get("method") or "").strip().upper()
        if method in ("GET", "POST", "PUT", "DELETE"):
            act = {"label": label, "url": url, "method": method, "action": "http"}
            if method != "GET" and it.get("body") is not None:
                act["body"] = str(it.get("body"))[:2000]
        else:
            act = {"label": label, "url": url, "action": "view"}
        out.append(act)
    return out


async def escalator():
    """未确认的 critical 按阶梯升级，直到 ack/resolved。"""
    last_cleanup = 0.0
    while True:
        await asyncio.sleep(TICK)
        # 每小时清理超期的已结束事件，避免历史表无限增长
        if time.time() - last_cleanup > 3600:
            last_cleanup = time.time()
            cutoff = (datetime.now(timezone.utc) - timedelta(days=HISTORY_DAYS)).isoformat()
            with _lock:
                _conn.execute(
                    "DELETE FROM events WHERE state!='active' AND updated_at < ?", (cutoff,))
                _conn.commit()
        with _lock:
            rows = _conn.execute(
                "SELECT owner,source,key,escalate,created_at FROM events "
                "WHERE severity='critical' AND state='active'").fetchall()
        now_s = datetime.now(timezone.utc)
        for r in rows:
            age = (now_s - datetime.fromisoformat(r["created_at"])).total_seconds()
            wanted = sum(age >= step for step in ESCALATE_STEPS)
            if wanted > r["escalate"] and r["escalate"] < len(ESCALATE_STEPS):
                with _lock:
                    seq = _next_seq()
                    _conn.execute(
                        "UPDATE events SET escalate=?, updated_at=?, seq=? "
                        "WHERE owner=? AND source=? AND key=?",
                        (wanted, now(), seq, r["owner"], r["source"], r["key"]))
                    _conn.commit()
                    updated = _conn.execute(
                        "SELECT * FROM events WHERE owner=? AND source=? AND key=?",
                        (r["owner"], r["source"], r["key"])).fetchone()
                await hub.broadcast({"type": "escalate", "event": row2dict(updated)}, r["owner"])


@asynccontextmanager
async def lifespan(app: FastAPI):
    task = asyncio.create_task(escalator())
    yield
    task.cancel()


app = FastAPI(title="notifies", lifespan=lifespan)


# ───────────────────────────── 鉴权（Study3D ID OIDC） ─────────────────────────────

def _hash_token(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def _user_row(r) -> dict:
    return {
        "sub": r["sub"] or "",
        "username": r["username"] or "",
        "name": r["name"] or "",
        "email": r["email"] or "",
    }


def _resolve_user(cookies, authorization: str | None) -> dict | None:
    """会话 Cookie、设备令牌（nt_）、推送令牌（npt_）、或 auth 签发的 Bearer access token。"""
    sid = cookies.get(SID_COOKIE)
    if sid:
        with _lock:
            row = _conn.execute("SELECT * FROM sessions WHERE sid=?", (sid,)).fetchone()
            if row and row["expires_at"] <= time.time():
                _conn.execute("DELETE FROM sessions WHERE sid=?", (sid,))
                _conn.commit()
                row = None
        if row:
            return {**_user_row(row), "via": "session", "service": False}
    auth = (authorization or "").strip()
    if auth.lower().startswith("bearer "):
        token = auth[7:].strip()
        if token.startswith("npt_"):
            ts = time.time()
            with _lock:
                row = _conn.execute(
                    "SELECT * FROM push_tokens WHERE token_hash=?", (_hash_token(token),)).fetchone()
                if row and (not row["last_used_at"] or ts - row["last_used_at"] > 60):
                    _conn.execute("UPDATE push_tokens SET last_used_at=? WHERE token_hash=?",
                                  (ts, row["token_hash"]))
                    _conn.commit()
            if row:
                return {**_user_row(row), "via": "push", "service": False}
        elif token.startswith("nt_"):
            with _lock:
                row = _conn.execute(
                    "SELECT * FROM device_tokens WHERE token_hash=?", (_hash_token(token),)).fetchone()
            if row and row["expires_at"] > time.time():
                return {**_user_row(row), "via": "device", "service": False}
        elif token:
            cfg = oidc.get_config()
            claims = oidc.verify_access_token(cfg, token) if cfg.enabled else None
            if claims:
                service = claims.get("gty") == "client_credentials"
                name = ("service:" + claims.get("client_id", "")) if service else claims.get("sub", "")
                return {"sub": claims.get("sub", ""), "username": "", "name": name, "email": "",
                        "via": "access", "service": service}
    return None


def require_user(request: Request) -> dict:
    user = _resolve_user(request.cookies, request.headers.get("authorization"))
    if not user:
        raise HTTPException(status_code=401, detail="unauthorized")
    return user


def require_personal_user(user: dict = Depends(require_user)) -> dict:
    """个人用户（网页会话 / App 设备令牌 / 个人推送令牌）。"""
    if user.get("service") or not user.get("sub"):
        raise HTTPException(status_code=403, detail="请使用用户登录或个人推送令牌")
    return user


def _service_owner_conflict():
    return JSONResponse(
        {"error": "服务令牌（client_credentials）不归属任何用户，请改用个人推送令牌，或在 /api/notify 里显式传 owner"},
        status_code=403)


def _auth_error(message: str, status: int = 400) -> HTMLResponse:
    safe = message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return HTMLResponse(
        "<!doctype html><meta charset='utf-8'><title>notifies 登录</title>"
        "<div style='font-family:system-ui;padding:40px;line-height:1.8'>"
        f"<h3>登录未完成</h3><p>{safe}</p>"
        "<p><a href='/auth/login'>重新使用 Study3D ID 登录</a></p></div>",
        status_code=status)


def _start_login(kind: str, next_url: str):
    cfg = oidc.get_config()
    if not cfg.enabled:
        return _auth_error("服务端未配置 Study3D ID 登录", 503)
    state, nonce, verifier, challenge = oidc.new_login_material()
    redirect_uri = cfg.redirect_uri if kind == "web" else cfg.app_redirect_uri
    ts = time.time()
    with _lock:
        _conn.execute("DELETE FROM oidc_states WHERE created_at < ?", (ts - STATE_TTL,))
        _conn.execute(
            "INSERT INTO oidc_states(state,nonce,verifier,kind,next_url,created_at) VALUES(?,?,?,?,?,?)",
            (state, nonce, verifier, kind, next_url, ts))
        _conn.commit()
    resp = RedirectResponse(
        oidc.build_authorize_url(cfg, redirect_uri, state, nonce, challenge), status_code=302)
    resp.set_cookie(STATE_COOKIE, state, max_age=STATE_TTL, httponly=True,
                    secure=cfg.cookie_secure, samesite="lax", path="/auth")
    return resp


def _consume_state(state: str, kind: str):
    with _lock:
        row = _conn.execute("SELECT * FROM oidc_states WHERE state=?", (state,)).fetchone()
        if row:
            _conn.execute("DELETE FROM oidc_states WHERE state=?", (state,))
            _conn.commit()
    if not row or row["kind"] != kind or time.time() - row["created_at"] > STATE_TTL:
        return None
    return row


def _complete_callback(request: Request, kind: str, code: str, state: str, error: str):
    """校验 state + 换码 + 验签 ID Token，返回 ((claims, id_token, next_url), None) 或错误响应。"""
    cfg = oidc.get_config()
    if not cfg.enabled:
        return None, _auth_error("服务端未配置 Study3D ID 登录", 503)
    if error:
        return None, _auth_error("登录未完成或已拒绝：" + error)
    cookie_state = request.cookies.get(STATE_COOKIE) or ""
    if not code or not state or state != cookie_state:
        return None, _auth_error("登录状态校验失败，请重试")
    row = _consume_state(state, kind)
    if not row:
        return None, _auth_error("登录状态已过期，请重试")
    redirect_uri = cfg.redirect_uri if kind == "web" else cfg.app_redirect_uri
    try:
        tokens = oidc.exchange_code(cfg, code, row["verifier"], redirect_uri)
        claims = oidc.verify_id_token(cfg, tokens["id_token"], row["nonce"])
    except oidc.OidcError as exc:
        return None, _auth_error("登录校验失败：" + exc.message, 502)
    return (claims, tokens.get("id_token", ""), row["next_url"] or "/"), None


@app.get("/auth/login")
def auth_login(next: str = "/"):
    safe = next if next.startswith("/") and not next.startswith("//") else "/"
    return _start_login("web", safe)


@app.get("/auth/callback")
def auth_callback(request: Request, code: str = "", state: str = "", error: str = ""):
    result, err = _complete_callback(request, "web", code, state, error)
    if err:
        return err
    claims, id_token, nxt = result
    cfg = oidc.get_config()
    sid = secrets.token_urlsafe(32)
    ts = time.time()
    with _lock:
        _conn.execute("DELETE FROM sessions WHERE expires_at < ?", (ts,))
        _conn.execute(
            "INSERT INTO sessions(sid,sub,username,name,email,id_token,created_at,expires_at) "
            "VALUES(?,?,?,?,?,?,?,?)",
            (sid, claims.get("sub", ""), claims.get("preferred_username") or "",
             claims.get("name") or "", claims.get("email") or "", id_token, ts, ts + SESSION_TTL))
        _conn.commit()
    resp = RedirectResponse(nxt, status_code=302)
    resp.delete_cookie(STATE_COOKIE, path="/auth")
    resp.set_cookie(SID_COOKIE, sid, max_age=SESSION_TTL, httponly=True,
                    secure=cfg.cookie_secure, samesite="lax", path="/")
    return resp


@app.get("/auth/app-login")
def auth_app_login():
    return _start_login("app", "")


@app.get("/auth/app-callback")
def auth_app_callback(request: Request, code: str = "", state: str = "", error: str = ""):
    result, err = _complete_callback(request, "app", code, state, error)
    if err:
        return err
    claims, _, _ = result
    app_code = secrets.token_urlsafe(32)
    ts = time.time()
    with _lock:
        _conn.execute("DELETE FROM app_codes WHERE expires_at < ?", (ts,))
        _conn.execute(
            "INSERT INTO app_codes(code_hash,sub,username,name,email,expires_at) VALUES(?,?,?,?,?,?)",
            (_hash_token(app_code), claims.get("sub", ""), claims.get("preferred_username") or "",
             claims.get("name") or "", claims.get("email") or "", ts + APP_CODE_TTL))
        _conn.commit()
    resp = RedirectResponse(
        "notifies://auth/callback?" + urlencode({"code": app_code}), status_code=302)
    resp.delete_cookie(STATE_COOKIE, path="/auth")
    return resp


@app.post("/api/auth/device")
async def auth_device(body: dict):
    """App 用一次性 code 换取长期设备令牌。"""
    code = str(body.get("code") or "").strip()
    if not code:
        raise HTTPException(status_code=400, detail="missing code")
    h = _hash_token(code)
    ts = time.time()
    with _lock:
        row = _conn.execute("SELECT * FROM app_codes WHERE code_hash=?", (h,)).fetchone()
        if row:
            _conn.execute("DELETE FROM app_codes WHERE code_hash=?", (h,))
        if row and row["expires_at"] >= ts:
            token = "nt_" + secrets.token_urlsafe(36)
            _conn.execute(
                "INSERT INTO device_tokens(token_hash,sub,username,name,email,created_at,expires_at) "
                "VALUES(?,?,?,?,?,?,?)",
                (_hash_token(token), row["sub"], row["username"], row["name"], row["email"],
                 ts, ts + DEVICE_TTL))
            _conn.execute("DELETE FROM device_tokens WHERE expires_at < ?", (ts,))
        else:
            token = None
        _conn.commit()
    if not token:
        raise HTTPException(status_code=400, detail="invalid or expired code")
    return {"token": token, "expires_at": ts + DEVICE_TTL,
            "user": {"sub": row["sub"], "username": row["username"], "name": row["name"],
                     "email": row["email"]}}


@app.get("/auth/logout")
def auth_logout(request: Request):
    sid = request.cookies.get(SID_COOKIE)
    id_token = ""
    if sid:
        with _lock:
            row = _conn.execute("SELECT id_token FROM sessions WHERE sid=?", (sid,)).fetchone()
            _conn.execute("DELETE FROM sessions WHERE sid=?", (sid,))
            _conn.commit()
        if row:
            id_token = row["id_token"] or ""
    cfg = oidc.get_config()
    if cfg.enabled and id_token:
        target = f"{cfg.logout_endpoint}?{urlencode({'id_token_hint': id_token, 'post_logout_redirect_uri': cfg.post_logout_uri})}"
    else:
        target = "/"
    resp = RedirectResponse(target, status_code=302)
    resp.delete_cookie(SID_COOKIE, path="/")
    return resp


@app.get("/api/me")
async def me(user: dict = Depends(require_user)):
    return user


@app.get("/api/push-token")
async def push_token_status(user: dict = Depends(require_personal_user)):
    with _lock:
        row = _conn.execute(
            "SELECT created_at, last_used_at FROM push_tokens WHERE sub=?", (user["sub"],)).fetchone()
    return {"exists": bool(row),
            "created_at": row["created_at"] if row else None,
            "last_used_at": row["last_used_at"] if row else None}


@app.post("/api/push-token")
async def push_token_create(user: dict = Depends(require_personal_user)):
    """生成/重置当前用户的推送令牌（旧令牌立即失效，明文仅返回一次）。"""
    token = "npt_" + secrets.token_urlsafe(32)
    ts = time.time()
    with _lock:
        _conn.execute("DELETE FROM push_tokens WHERE sub=?", (user["sub"],))
        _conn.execute(
            "INSERT INTO push_tokens(token_hash,sub,username,name,email,created_at) VALUES(?,?,?,?,?,?)",
            (_hash_token(token), user["sub"], user["username"], user["name"], user["email"], ts))
        _conn.commit()
    return {"token": token, "created_at": ts}


@app.delete("/api/push-token")
async def push_token_delete(user: dict = Depends(require_personal_user)):
    with _lock:
        _conn.execute("DELETE FROM push_tokens WHERE sub=?", (user["sub"],))
        _conn.commit()
    return {"ok": True}


# ───────────────────────────── 业务 API ─────────────────────────────

@app.post("/api/notify")
async def notify(n: NotifyIn, user: dict = Depends(require_user)):
    if n.severity not in SEVERITIES:
        return JSONResponse({"error": "bad severity"}, status_code=400)
    click_url = (n.click_url or "").strip()
    if click_url and not _is_http_url(click_url):
        return JSONResponse({"error": "click_url 需以 http:// 或 https:// 开头"}, status_code=400)
    actions = _normalize_actions(n.actions)
    if user.get("service"):
        owner = (n.owner or "").strip()
        if not owner:
            return _service_owner_conflict()
    else:
        owner = user.get("sub") or ""
        if not owner:
            return JSONResponse({"error": "无法识别用户"}, status_code=403)
    wait = _check_notify_rate(owner)
    if wait:
        return JSONResponse(
            {"error": f"推送过于频繁，请 {wait} 秒后再试（每分钟最多 {RATE_LIMIT} 条）"},
            status_code=429, headers={"Retry-After": str(wait)})
    ts = now()
    with _lock:
        seq = _next_seq()
        old = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND key=?",
            (owner, n.source, n.key)).fetchone()
        if old and old["state"] == "active":
            # 同一 key 更新：保留创建时间与升级进度，刷新描述
            _conn.execute(
                "UPDATE events SET title=?,body=?,data=?,click_url=?,actions=?,updated_at=?,seq=? "
                "WHERE owner=? AND source=? AND key=?",
                (n.title, n.body, json.dumps(n.data), click_url, json.dumps(actions, ensure_ascii=False),
                 ts, seq, owner, n.source, n.key))
            kind = "update"
        else:
            # 新建或已结束的 key 重新激活：重置升级进度
            _conn.execute(
                "INSERT OR REPLACE INTO events"
                "(owner,source,key,severity,title,body,data,click_url,actions,state,escalate,seq,"
                "created_at,updated_at,acked_at,ack_note) "
                "VALUES (?,?,?,?,?,?,?,?,?,'active',0,?,?,?,NULL,NULL)",
                (owner, n.source, n.key, n.severity, n.title, n.body, json.dumps(n.data),
                 click_url, json.dumps(actions, ensure_ascii=False), seq, ts, ts))
            kind = "new"
        _conn.commit()
        row = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND key=?",
            (owner, n.source, n.key)).fetchone()
    await hub.broadcast({"type": kind, "event": row2dict(row)}, owner)
    return row2dict(row)


@app.post("/api/ack")
async def ack(body: dict, user: dict = Depends(require_personal_user)):
    owner, source, key = user["sub"], body.get("source", "test"), body.get("key")
    note = (body.get("note") or "").strip()
    ts = now()
    with _lock:
        seq = _next_seq()
        _conn.execute(
            "UPDATE events SET state='ack',acked_at=?,updated_at=?,ack_note=?,seq=? "
            "WHERE owner=? AND source=? AND key=? AND state='active'",
            (ts, ts, note, seq, owner, source, key))
        _conn.commit()
        row = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND key=?",
            (owner, source, key)).fetchone()
    if not row:
        return JSONResponse({"error": "not found"}, status_code=404)
    await hub.broadcast({"type": "ack", "event": row2dict(row)}, owner)
    return row2dict(row)


@app.post("/api/resolved")
async def resolved(body: dict, user: dict = Depends(require_personal_user)):
    owner, source, key = user["sub"], body.get("source", "test"), body.get("key")
    ts = now()
    with _lock:
        seq = _next_seq()
        _conn.execute(
            "UPDATE events SET state='resolved',updated_at=?,seq=? "
            "WHERE owner=? AND source=? AND key=? AND state='active'",
            (ts, seq, owner, source, key))
        _conn.commit()
        row = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND key=?",
            (owner, source, key)).fetchone()
    if not row:
        return JSONResponse({"error": "not found"}, status_code=404)
    await hub.broadcast({"type": "resolved", "event": row2dict(row)}, owner)
    return row2dict(row)


@app.get("/api/events")
async def events(state: str | None = None, since: int | None = None,
                 user: dict = Depends(require_personal_user)):
    owner = user["sub"]
    with _lock:
        if since is not None:
            # 增量：自 since 之后的全部变更（含已 ack/resolved），供客户端补拉
            rows = _conn.execute(
                "SELECT * FROM events WHERE owner=? AND seq>? ORDER BY seq ASC",
                (owner, since)).fetchall()
        elif state:
            rows = _conn.execute(
                "SELECT * FROM events WHERE owner=? AND state=? ORDER BY created_at DESC",
                (owner, state)).fetchall()
        else:
            rows = _conn.execute(
                "SELECT * FROM events WHERE owner=? ORDER BY created_at DESC", (owner,)).fetchall()
    return [row2dict(r) for r in rows]


@app.get("/api/poll")
async def poll(since: int | None = None, user: dict = Depends(require_personal_user)):
    """保底轮询：一次请求拿到当前 active 快照 + 游标 + 断线期间变更，供 App 后台兜底拉取。"""
    owner = user["sub"]
    with _lock:
        active_rows = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND state='active' ORDER BY created_at",
            (owner,)).fetchall()
        max_seq = _conn.execute(
            "SELECT COALESCE(MAX(seq),0) AS n FROM events WHERE owner=?", (owner,)).fetchone()["n"]
        change_rows = []
        if since is not None:
            change_rows = _conn.execute(
                "SELECT * FROM events WHERE owner=? AND seq>? ORDER BY seq ASC LIMIT 100",
                (owner, since)).fetchall()
    return {"seq": max_seq,
            "active": [row2dict(r) for r in active_rows],
            "changes": [row2dict(r) for r in change_rows]}


@app.get("/api/stats")
async def stats(user: dict = Depends(require_personal_user)):
    owner = user["sub"]
    with _lock:
        badge = _conn.execute(
            "SELECT COUNT(*) AS n FROM events WHERE owner=? AND state='active' "
            "AND severity IN ('critical','warn')", (owner,)).fetchone()["n"]
        critical = _conn.execute(
            "SELECT COUNT(*) AS n FROM events WHERE owner=? AND state='active' "
            "AND severity='critical'", (owner,)).fetchone()["n"]
    return {"badge": badge, "critical": critical}


@app.websocket("/ws")
async def ws_endpoint(ws: WebSocket, since: int | None = None):
    user = _resolve_user(ws.cookies, ws.headers.get("authorization"))
    if not user or user.get("service") or not user.get("sub"):
        await ws.close(code=4401)
        return
    owner = user["sub"]
    await hub.connect(ws, owner)
    try:
        with _lock:
            rows = _conn.execute(
                "SELECT * FROM events WHERE owner=? AND state='active' ORDER BY created_at",
                (owner,)).fetchall()
            max_seq = _conn.execute(
                "SELECT COALESCE(MAX(seq),0) AS n FROM events WHERE owner=?", (owner,)).fetchone()["n"]
            # 带 since 重连：补发断线期间错过的全部变更（含 ack/resolved），避免划走即丢
            missed = []
            if since is not None and since < max_seq:
                missed = _conn.execute(
                    "SELECT * FROM events WHERE owner=? AND seq>? ORDER BY seq ASC",
                    (owner, since)).fetchall()
        await ws.send_json({"type": "snapshot", "seq": max_seq,
                            "has_history": bool(missed),
                            "events": [row2dict(r) for r in rows]})
        if missed:
            await ws.send_json({"type": "history",
                                "events": [row2dict(r) for r in missed]})
        while True:
            await ws.receive_text()  # 客户端心跳/占位；下行广播为主
    except WebSocketDisconnect:
        hub.disconnect(ws)


@app.get("/api/apk")
async def apk_info(user: dict = Depends(require_personal_user)):
    """返回托管 APK 的文件名与版本（供 App 显示/下载）。"""
    if not os.path.isdir(APK_DIR):
        return {"name": None, "version": None}
    files = [f for f in os.listdir(APK_DIR) if f.endswith(".apk")]
    if not files:
        return {"name": None, "version": None}
    name = max(files, key=lambda f: os.path.getmtime(os.path.join(APK_DIR, f)))
    version = name[len("notifies-"):-len(".apk")] if name.startswith("notifies-") else name
    return {"name": name, "version": version, "url": "/download"}


@app.get("/download")
async def download(user: dict = Depends(require_personal_user)):
    if not os.path.isdir(APK_DIR):
        return JSONResponse({"error": "no apk"}, status_code=404)
    files = [f for f in os.listdir(APK_DIR) if f.endswith(".apk")]
    if not files:
        return JSONResponse({"error": "no apk"}, status_code=404)
    name = max(files, key=lambda f: os.path.getmtime(os.path.join(APK_DIR, f)))
    return FileResponse(os.path.join(APK_DIR, name), filename=name,
                        media_type="application/vnd.android.package-archive")


STATIC_DIR = os.path.join(os.path.dirname(__file__), "static")


@app.get("/health")
async def health():
    try:
        with _lock:
            _conn.execute("SELECT 1").fetchone()
        return {"ok": True}
    except Exception:
        return JSONResponse({"ok": False}, status_code=503)


@app.get("/favicon.ico", include_in_schema=False)
async def favicon_ico():
    return FileResponse(os.path.join(STATIC_DIR, "favicon.ico"), media_type="image/x-icon")


@app.get("/favicon.svg", include_in_schema=False)
async def favicon_svg():
    return FileResponse(os.path.join(STATIC_DIR, "favicon.svg"), media_type="image/svg+xml")


@app.get("/apple-touch-icon.png", include_in_schema=False)
async def apple_touch_icon():
    return FileResponse(os.path.join(STATIC_DIR, "apple-touch-icon.png"), media_type="image/png")


@app.get("/")
async def index(request: Request):
    if not _resolve_user(request.cookies, request.headers.get("authorization")):
        return FileResponse(os.path.join(STATIC_DIR, "home.html"))
    return FileResponse(os.path.join(STATIC_DIR, "index.html"))
