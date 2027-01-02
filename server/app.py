"""notifies 服务端：分级 + key 去重 + 确认 + 未确认升级 + WebSocket 广播 + Study3D ID 鉴权 + 多用户隔离。"""
import asyncio
import hashlib
from collections import deque
from contextvars import ContextVar
import json
import os
import re
import secrets
import sqlite3
import threading
import time
from contextlib import asynccontextmanager
from datetime import datetime, timedelta, timezone
from urllib.parse import urlencode

from fastapi import Depends, FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, RedirectResponse
from mcp.server.fastmcp import FastMCP
from mcp.server.transport_security import TransportSecuritySettings
from pydantic import BaseModel
from starlette.routing import Route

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
CONTRACT_VERSION = "v1.2"  # v1.1 ack_required；v1.2 四字概要 brief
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
    ack_required INTEGER NOT NULL DEFAULT 1,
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
        ack_required INTEGER NOT NULL DEFAULT 1,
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
# 消息 v1 字段（channel/kind/mode/summary/fields/group）；beta 阶段迁移时丢弃旧事件，不做回填
if "channel" not in _ev_cols:
    for ddl in (
        "ALTER TABLE events ADD COLUMN channel TEXT NOT NULL DEFAULT 'default'",
        "ALTER TABLE events ADD COLUMN channel_label TEXT",
        "ALTER TABLE events ADD COLUMN kind TEXT",
        "ALTER TABLE events ADD COLUMN mode TEXT NOT NULL DEFAULT 'state'",
        "ALTER TABLE events ADD COLUMN summary TEXT",
        "ALTER TABLE events ADD COLUMN fields TEXT",
        "ALTER TABLE events ADD COLUMN group_key TEXT",
        "ALTER TABLE events ADD COLUMN group_label TEXT",
    ):
        _conn.execute(ddl)
    _conn.execute("DELETE FROM events")
# v1.1：显式区分「需要人工确认」与「无需确认」。历史数据按旧行为推导回填：
# 一次性 event 与纯信息 info 不要求确认，state 告警维持需确认。
_ev_cols = {r[1] for r in _conn.execute("PRAGMA table_info(events)").fetchall()}
if "ack_required" not in _ev_cols:
    _conn.execute("ALTER TABLE events ADD COLUMN ack_required INTEGER NOT NULL DEFAULT 1")
    _conn.execute("UPDATE events SET ack_required=0 WHERE mode='event' OR severity='info'")
# v1.2：四字消息概要，供 App 列表类型位直接显示（≤4 字）
_ev_cols = {r[1] for r in _conn.execute("PRAGMA table_info(events)").fetchall()}
if "brief" not in _ev_cols:
    _conn.execute("ALTER TABLE events ADD COLUMN brief TEXT NOT NULL DEFAULT ''")
_conn.execute("""CREATE TABLE IF NOT EXISTS subscriptions (
    owner TEXT NOT NULL,
    device_id TEXT NOT NULL DEFAULT '',
    channel TEXT NOT NULL,
    subscribed INTEGER NOT NULL DEFAULT 1,
    prefs TEXT NOT NULL DEFAULT '{}',
    label TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL,
    PRIMARY KEY (owner, device_id, channel))""")
_sub_cols = [r[1] for r in _conn.execute("PRAGMA table_info(subscriptions)").fetchall()]
if "label" not in _sub_cols:
    _conn.execute("ALTER TABLE subscriptions ADD COLUMN label TEXT NOT NULL DEFAULT ''")
_conn.commit()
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
    token_name TEXT NOT NULL DEFAULT '', created_at REAL NOT NULL, last_used_at REAL)""")
_pt_cols = {r[1] for r in _conn.execute("PRAGMA table_info(push_tokens)").fetchall()}
if "token_name" not in _pt_cols:
    _conn.execute("ALTER TABLE push_tokens ADD COLUMN token_name TEXT NOT NULL DEFAULT ''")
# Agent（MCP）令牌：与 App 设备令牌 / 推送令牌完全隔离；明文 nag_ 仅创建时返回一次
_conn.execute("""CREATE TABLE IF NOT EXISTS agent_tokens (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    token_hash TEXT NOT NULL UNIQUE,
    sub TEXT NOT NULL,
    name TEXT NOT NULL,
    scopes TEXT NOT NULL,
    source TEXT NOT NULL,
    created_at REAL NOT NULL,
    last_used_at REAL)""")
_conn.commit()


def now():
    return datetime.now(timezone.utc).isoformat()


def row2dict(r):
    d = dict(r)
    d["badge"] = int(d["severity"] == "critical" and d["state"] == "active") or int(
        d["severity"] == "warn" and d["state"] == "active")
    d["click_url"] = d.get("click_url") or ""
    # 文本列在库里可能为 NULL，统一归一化为空串，避免下游把 JSON null 渲染成字面 "null"
    d["body"] = d.get("body") or ""
    d["acked_at"] = d.get("acked_at") or ""
    d["ack_note"] = d.get("ack_note") or ""
    d["data"] = d.get("data") or "{}"
    try:
        d["actions"] = json.loads(d.get("actions") or "[]")
    except Exception:
        d["actions"] = []
    d["channel"] = d.get("channel") or "default"
    d["channel_label"] = d.get("channel_label") or ""
    d["kind"] = d.get("kind") or ""
    d["mode"] = d.get("mode") or "state"
    d["ack_required"] = bool(d.get("ack_required", 1))
    d["summary"] = d.get("summary") or ""
    d["brief"] = d.get("brief") or ""
    d["group"] = d.get("group_key") or ""
    d["group_label"] = d.get("group_label") or ""
    d.pop("group_key", None)
    try:
        f = json.loads(d.get("fields") or "[]")
        d["fields"] = f if isinstance(f, list) else []
    except Exception:
        d["fields"] = []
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


class PushTokenIn(BaseModel):
    name: str = ""


class NotifyIn(BaseModel):
    source: str = "test"
    key: str = ""
    severity: str
    title: str
    body: str = ""
    data: dict = {}
    # 消息 v1：channel（订阅与分段单位）、kind（<领域>.<事件>）、mode（state|event）、
    # summary（一句话结论）、brief（四字概要）、fields（自由字段数组）、group（聚合键，可选）
    channel: str = "default"
    channel_label: str = ""
    kind: str = ""
    mode: str = "state"
    ack_required: bool | None = None
    summary: str = ""
    brief: str = ""
    fields: list[dict] = []
    group: str = ""
    group_label: str = ""
    # 点击通知打开的外部链接（http/https），以及最多 5 个通知动作按钮
    click_url: str = ""
    actions: list[dict] = []
    # 仅服务令牌（client_credentials）需要显式指定归属用户 sub；用户令牌忽略该字段
    owner: str | None = None


class SubscriptionIn(BaseModel):
    subscribed: bool = True
    prefs: dict = {}
    label: str | None = None


def _is_http_url(u: str) -> bool:
    return u.startswith("http://") or u.startswith("https://")


_CHANNEL_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{0,31}$")
_KIND_RE = re.compile(r"^[a-z0-9_]+(\.[a-z0-9_]+)+$")
_FIELD_FORMATS = {"text", "code", "time", "duration"}
_SUB_PREF_KEYS = ("notify", "bypassQuiet")


def _ack_required_default(mode: str, severity: str) -> bool:
    """缺省确认要求：critical 必须确认（循环响铃需终止）；event 与 info 为纯告知；其余 state 告警需确认。"""
    if severity == "critical":
        return True
    return mode == "state" and severity != "info"


def _coerce_ack_required(raw, mode: str, severity: str) -> bool:
    """显式 ack_required 优先（兼容 MCP/脚本传字符串），critical 强制 True。"""
    if raw is None or raw == "":
        req = _ack_required_default(mode, severity)
    elif isinstance(raw, bool):
        req = raw
    else:
        req = str(raw).strip().lower() in ("1", "true", "yes", "on")
    return True if severity == "critical" else bool(req)


def _normalize_fields(items) -> list[dict]:
    out = []
    for it in (items or []):
        if len(out) >= 10:
            break
        if not isinstance(it, dict):
            continue
        label = str(it.get("label") or "").strip()[:24]
        value = str(it.get("value") if it.get("value") is not None else "").strip()[:200]
        if not label and not value:
            continue
        fmt = str(it.get("format") or "text").strip().lower()
        if fmt not in _FIELD_FORMATS:
            fmt = "text"
        out.append({"label": label, "value": value, "format": fmt})
    return out


def _normalize_actions(items, ack_required: bool = True) -> list[dict]:
    """动作白名单：ack / open_url；兼容旧版 {label,url,method} 写法；未知类型忽略。
    无需确认的消息自动剔除 ack 动作，避免出现点了没用的「确认」按钮。"""
    out = []
    for it in (items or []):
        if len(out) >= 5:
            break
        if not isinstance(it, dict):
            continue
        typ = str(it.get("type") or "").strip().lower()
        label = str(it.get("label") or "").strip()[:20]
        url = str(it.get("url") or "").strip()
        method = str(it.get("method") or "").strip().upper()
        if typ == "ack":
            if ack_required:
                out.append({"type": "ack", "label": label or "确认", "action": "ack"})
            continue
        if typ in ("", "open", "open_url") or method in ("GET", "POST", "PUT", "DELETE"):
            if not label or not _is_http_url(url):
                continue
            if method and method != "GET":
                act = {"type": "open_url", "label": label, "url": url,
                       "method": method, "action": "http"}
                if it.get("body") is not None:
                    act["body"] = str(it.get("body"))[:2000]
            else:
                act = {"type": "open_url", "label": label, "url": url, "action": "view"}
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
                "WHERE severity='critical' AND state='active' AND ack_required=1").fetchall()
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
    # MCP Streamable HTTP 会话管理器（mcp 在模块末尾创建，session_manager 需先 streamable_http_app()）
    async with mcp.session_manager.run():
        try:
            yield
        finally:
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


MAX_PUSH_TOKENS = 10  # 每用户最多保留的推送令牌数（命名区分用途）


def _pt_item(r) -> dict:
    return {"id": r["id"], "name": r["token_name"] or "未命名",
            "created_at": r["created_at"], "last_used_at": r["last_used_at"]}


def _new_push_token() -> tuple[str, str]:
    token = "npt_" + secrets.token_urlsafe(32)
    return token, _hash_token(token)


@app.get("/api/push-token")
async def push_token_status(user: dict = Depends(require_personal_user)):
    with _lock:
        rows = _conn.execute(
            "SELECT rowid AS id, token_name, created_at, last_used_at "
            "FROM push_tokens WHERE sub=? ORDER BY created_at, rowid",
            (user["sub"],)).fetchall()
    items = [_pt_item(r) for r in rows]
    return {"exists": bool(items), "items": items,
            "created_at": items[0]["created_at"] if items else None,
            "last_used_at": max((i["last_used_at"] or 0 for i in items), default=None) or None}


@app.post("/api/push-token")
async def push_token_create(body: PushTokenIn | None = None,
                            user: dict = Depends(require_personal_user)):
    """新建命名推送令牌（明文仅返回一次）。多个令牌独立，互不影响。"""
    name = ((body.name if body else "") or "").strip()[:40] or "默认令牌"
    token, token_hash = _new_push_token()
    ts = time.time()
    with _lock:
        n = _conn.execute(
            "SELECT COUNT(*) AS c FROM push_tokens WHERE sub=?", (user["sub"],)).fetchone()["c"]
        if n >= MAX_PUSH_TOKENS:
            return JSONResponse(
                {"error": f"推送令牌最多 {MAX_PUSH_TOKENS} 个，请先删除不用的"},
                status_code=400)
        _conn.execute(
            "INSERT INTO push_tokens(token_hash,sub,username,name,email,token_name,created_at) "
            "VALUES(?,?,?,?,?,?,?)",
            (token_hash, user["sub"], user["username"], user["name"], user["email"], name, ts))
        row_id = _conn.execute("SELECT last_insert_rowid() AS id").fetchone()["id"]
        _conn.commit()
    return {"id": row_id, "name": name, "token": token, "created_at": ts}


@app.post("/api/push-token/{token_id}/reset")
async def push_token_reset(token_id: int, user: dict = Depends(require_personal_user)):
    """重置指定令牌：旧明文立即失效，沿用原名称返回新令牌（明文仅返回一次）。"""
    token, token_hash = _new_push_token()
    ts = time.time()
    with _lock:
        row = _conn.execute(
            "SELECT * FROM push_tokens WHERE rowid=? AND sub=?",
            (token_id, user["sub"])).fetchone()
        if not row:
            return JSONResponse({"error": "令牌不存在"}, status_code=404)
        _conn.execute("DELETE FROM push_tokens WHERE rowid=?", (token_id,))
        _conn.execute(
            "INSERT INTO push_tokens(token_hash,sub,username,name,email,token_name,created_at) "
            "VALUES(?,?,?,?,?,?,?)",
            (token_hash, row["sub"], row["username"], row["name"], row["email"],
             row["token_name"], ts))
        new_id = _conn.execute("SELECT last_insert_rowid() AS id").fetchone()["id"]
        _conn.commit()
    return {"id": new_id, "name": row["token_name"] or "未命名",
            "token": token, "created_at": ts}


@app.delete("/api/push-token/{token_id}")
async def push_token_delete_one(token_id: int, user: dict = Depends(require_personal_user)):
    with _lock:
        cur = _conn.execute(
            "DELETE FROM push_tokens WHERE rowid=? AND sub=?", (token_id, user["sub"]))
        _conn.commit()
    if not cur.rowcount:
        return JSONResponse({"error": "令牌不存在"}, status_code=404)
    return {"ok": True}


@app.delete("/api/push-token")
async def push_token_delete(user: dict = Depends(require_personal_user)):
    """撤销当前用户的全部推送令牌。"""
    with _lock:
        _conn.execute("DELETE FROM push_tokens WHERE sub=?", (user["sub"],))
        _conn.commit()
    return {"ok": True}


# ───────────────────────────── Agent 令牌（MCP） ─────────────────────────────

MAX_AGENT_TOKENS = 10
_AGENT_SCOPES = ("notify:write", "events:read", "events:ack")
_AGENT_SCOPE_DEFAULT = ["notify:write", "events:read"]


class AgentTokenIn(BaseModel):
    name: str = ""
    scopes: list[str] | None = None
    source: str = ""


def _agent_item(r) -> dict:
    have = set((r["scopes"] or "").split(","))
    return {"id": r["id"], "name": r["name"],
            "scopes": [s for s in _AGENT_SCOPES if s in have],
            "source": r["source"], "created_at": r["created_at"],
            "last_used_at": r["last_used_at"]}


def _new_agent_token() -> tuple[str, str]:
    token = "nag_" + secrets.token_urlsafe(32)
    return token, _hash_token(token)


def _agent_source(owner: str, name: str, explicit: str = "") -> str:
    """source 由服务端生成并绑定到令牌（agent:<slug>），同用户重复时追加随机后缀。"""
    raw = (explicit or "").strip().lower()
    if raw.startswith("agent:"):
        raw = raw[6:]
    if not raw:
        raw = (name or "").lower()
    slug = re.sub(r"[^a-z0-9]+", "-", raw).strip("-")[:24]
    if not slug:
        slug = "t-" + secrets.token_hex(2)
    base = "agent:" + slug
    with _lock:
        existing = {r["source"] for r in _conn.execute(
            "SELECT source FROM agent_tokens WHERE sub=?", (owner,)).fetchall()}
    src = base
    while src in existing:
        src = f"{base}-{secrets.token_hex(2)}"
    return src


@app.get("/api/agent-tokens")
async def agent_tokens_list(user: dict = Depends(require_personal_user)):
    with _lock:
        rows = _conn.execute(
            "SELECT * FROM agent_tokens WHERE sub=? ORDER BY created_at, id",
            (user["sub"],)).fetchall()
    return {"items": [_agent_item(r) for r in rows]}


@app.post("/api/agent-tokens")
async def agent_token_create(body: AgentTokenIn | None = None,
                             user: dict = Depends(require_personal_user)):
    name = ((body.name if body else "") or "").strip()[:40] or "Agent"
    want = set((body.scopes if body and body.scopes is not None else _AGENT_SCOPE_DEFAULT))
    scopes = [s for s in _AGENT_SCOPES if s in want]
    if not scopes:
        return JSONResponse({"error": "至少选择一个权限（notify:write / events:read / events:ack）"},
                            status_code=400)
    source = _agent_source(user["sub"], name, (body.source if body else "").strip())
    token, token_hash = _new_agent_token()
    ts = time.time()
    with _lock:
        n = _conn.execute(
            "SELECT COUNT(*) AS c FROM agent_tokens WHERE sub=?", (user["sub"],)).fetchone()["c"]
        if n >= MAX_AGENT_TOKENS:
            return JSONResponse(
                {"error": f"Agent 令牌最多 {MAX_AGENT_TOKENS} 个，请先撤销不用的"}, status_code=400)
        _conn.execute(
            "INSERT INTO agent_tokens(token_hash,sub,name,scopes,source,created_at) "
            "VALUES(?,?,?,?,?,?)",
            (token_hash, user["sub"], name, ",".join(scopes), source, ts))
        row_id = _conn.execute("SELECT last_insert_rowid() AS id").fetchone()["id"]
        _conn.commit()
    return {"id": row_id, "name": name, "token": token, "scopes": scopes,
            "source": source, "created_at": ts, "mcp_url": "/mcp"}


@app.delete("/api/agent-tokens/{token_id}")
async def agent_token_delete(token_id: int, user: dict = Depends(require_personal_user)):
    with _lock:
        cur = _conn.execute(
            "DELETE FROM agent_tokens WHERE id=? AND sub=?", (token_id, user["sub"]))
        _conn.commit()
    if not cur.rowcount:
        return JSONResponse({"error": "令牌不存在"}, status_code=404)
    return {"ok": True}


# ───────────────────────────── 业务 API ─────────────────────────────

class MessageError(Exception):
    def __init__(self, message: str, status: int = 400, headers: dict | None = None):
        super().__init__(message)
        self.message = message
        self.status = status
        self.headers = headers


async def _ingest(owner: str, source: str, m: dict) -> dict:
    """校验并写入一条消息（/api/notify 与 MCP send_message 共用）：同 owner+source+key 合并。
    失败抛 MessageError；成功广播并返回 row2dict。"""
    severity = str(m.get("severity") or "")
    if severity not in SEVERITIES:
        raise MessageError("bad severity")
    title = str(m.get("title") or "").strip()[:120]
    if not title:
        raise MessageError("title 不能为空")
    click_url = str(m.get("click_url") or "").strip()
    if click_url and not _is_http_url(click_url):
        raise MessageError("click_url 需以 http:// 或 https:// 开头")
    channel = str(m.get("channel") or "default").strip() or "default"
    if not _CHANNEL_RE.match(channel):
        raise MessageError("bad channel（小写字母数字 . _ -，1-32 位）")
    channel_label = str(m.get("channel_label") or "").strip()[:24]
    kind = str(m.get("kind") or "").strip()[:48]
    if kind and not _KIND_RE.match(kind):
        raise MessageError("bad kind（格式：<领域>.<事件>，如 infra.host_offline）")
    mode = "event" if str(m.get("mode") or "state").strip().lower() == "event" else "state"
    summary = str(m.get("summary") or "").strip()[:500]
    brief = str(m.get("brief") or "").strip()[:4]
    body = str(m.get("body") or "")
    raw_data = m.get("data")
    data = raw_data if isinstance(raw_data, dict) else {}
    group_key = str(m.get("group") or "").strip()[:64]
    group_label = str(m.get("group_label") or "").strip()[:24]
    fields = _normalize_fields(m.get("fields"))
    ack_required = _coerce_ack_required(m.get("ack_required"), mode, severity)
    actions = _normalize_actions(m.get("actions"), ack_required)
    wait = _check_notify_rate(owner)
    if wait:
        raise MessageError(
            f"推送过于频繁，请 {wait} 秒后再试（每分钟最多 {RATE_LIMIT} 条）",
            429, {"Retry-After": str(wait)})
    ts = now()
    key = str(m.get("key") or "").strip()[:128]
    if not key:
        key = "evt_" + secrets.token_hex(4)
        mode = "event"
    with _lock:
        seq = _next_seq()
        if mode == "event":
            # 一次性事件：不合并，同 key 已存在时自动加后缀保证每次新建
            base = key
            i = 0
            while _conn.execute(
                "SELECT 1 FROM events WHERE owner=? AND source=? AND key=?",
                (owner, source, key)).fetchone():
                i += 1
                key = f"{base}-{i}" if i > 1 else f"{base}-{secrets.token_hex(2)}"
                if i > 50:
                    key = base + "-" + secrets.token_hex(4)
                    break
        old = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND key=?",
            (owner, source, key)).fetchone()
        if mode == "state" and old and old["state"] == "active":
            # 同一 key 更新：保留创建时间与升级进度，刷新描述与结构化字段
            _conn.execute(
                "UPDATE events SET severity=?,title=?,summary=?,brief=?,body=?,data=?,click_url=?,actions=?,"
                "channel=?,channel_label=?,kind=?,mode='state',ack_required=?,"
                "fields=?,group_key=?,group_label=?,updated_at=?,seq=? "
                "WHERE owner=? AND source=? AND key=?",
                (severity, title, summary, brief, body, json.dumps(data), click_url,
                 json.dumps(actions, ensure_ascii=False), channel, channel_label, kind,
                 int(ack_required), json.dumps(fields, ensure_ascii=False), group_key, group_label,
                 ts, seq, owner, source, key))
            kind_out = "update"
        else:
            # 新建或已结束的 key 重新激活：
            # state 保持 active（告警进行中，等待 ack/resolved）；无需确认的 event 直接落 done（纯记录）
            initial_state = "active" if (mode == "state" or ack_required) else "done"
            _conn.execute(
                "INSERT OR REPLACE INTO events"
                "(owner,source,key,severity,title,summary,brief,body,data,click_url,actions,"
                "channel,channel_label,kind,mode,ack_required,fields,group_key,group_label,"
                "state,escalate,seq,created_at,updated_at,acked_at,ack_note) "
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,?,?,?,NULL,NULL)",
                (owner, source, key, severity, title, summary, brief, body, json.dumps(data),
                 click_url, json.dumps(actions, ensure_ascii=False), channel, channel_label, kind,
                 mode, int(ack_required), json.dumps(fields, ensure_ascii=False), group_key,
                 group_label, initial_state, seq, ts, ts))
            kind_out = "new"
        _conn.commit()
        row = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND key=?",
            (owner, source, key)).fetchone()
    await hub.broadcast({"type": kind_out, "event": row2dict(row)}, owner)
    return row2dict(row)


@app.post("/api/notify")
async def notify(n: NotifyIn, user: dict = Depends(require_user)):
    if user.get("service"):
        owner = (n.owner or "").strip()
        if not owner:
            return _service_owner_conflict()
    else:
        owner = user.get("sub") or ""
        if not owner:
            return JSONResponse({"error": "无法识别用户"}, status_code=403)
    try:
        return await _ingest(owner, n.source, n.model_dump())
    except MessageError as e:
        return JSONResponse({"error": e.message}, status_code=e.status, headers=e.headers)


@app.post("/api/ack")
async def ack(body: dict, user: dict = Depends(require_personal_user)):
    owner, source, key = user["sub"], body.get("source", "test"), body.get("key")
    note = (body.get("note") or "").strip()
    ts = now()
    with _lock:
        row = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND key=?",
            (owner, source, key)).fetchone()
        if not row:
            return JSONResponse({"error": "not found"}, status_code=404)
        if not row["ack_required"]:
            return JSONResponse({"error": "该消息无需确认"}, status_code=400)
        seq = _next_seq()
        _conn.execute(
            "UPDATE events SET state='ack',acked_at=?,updated_at=?,ack_note=?,seq=? "
            "WHERE owner=? AND source=? AND key=? AND state='active'",
            (ts, ts, note, seq, owner, source, key))
        _conn.commit()
        row = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND key=?",
            (owner, source, key)).fetchone()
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


@app.get("/api/history")
async def history(limit: int = 100, user: dict = Depends(require_personal_user)):
    """最近已结束（ack/resolved）事件，按 seq 倒序；供 App/Web 补全归档（含新装/换机）。"""
    owner = user["sub"]
    n = max(1, min(limit, 200))
    with _lock:
        rows = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND state!='active' ORDER BY seq DESC LIMIT ?",
            (owner, n)).fetchall()
    return [row2dict(r) for r in rows]


def _channels_for(owner: str) -> list[dict]:
    """频道目录：从事件聚合（label 取最近非空值、消息数、待确认数、最近时间），并并入仅订阅、尚无消息的频道。"""
    with _lock:
        rows = _conn.execute(
            "SELECT channel, COALESCE(MAX(NULLIF(channel_label,'')),'') AS label, "
            "COUNT(*) AS message_count, "
            "SUM(CASE WHEN state='active' AND ack_required=1 THEN 1 ELSE 0 END) AS active_count, "
            "MAX(created_at) AS last_at "
            "FROM events WHERE owner=? GROUP BY channel ORDER BY last_at DESC", (owner,)).fetchall()
        sub_rows = _conn.execute(
            "SELECT channel, subscribed, label FROM subscriptions WHERE owner=? AND device_id=''",
            (owner,)).fetchall()
    subs = {r["channel"]: r for r in sub_rows}
    out = []
    seen = set()
    for r in rows:
        ch = r["channel"]
        seen.add(ch)
        sub = subs.get(ch)
        out.append({
            "channel": ch,
            "label": (r["label"] or (sub["label"] if sub else "") or ch),
            "message_count": r["message_count"],
            "active_count": r["active_count"],
            "last_at": r["last_at"],
            # default 恒订阅；未在 subscriptions 中出现的其他通道默认未订阅（进草稿）
            "subscribed": ch == "default" or (bool(sub["subscribed"]) if sub else False),
        })
    for ch, sub in subs.items():
        if ch in seen:
            continue
        # 手工添加/订阅但还没有消息的频道
        out.append({
            "channel": ch, "label": sub["label"] or ch,
            "message_count": 0, "active_count": 0, "last_at": "",
            "subscribed": ch == "default" or bool(sub["subscribed"]),
        })
    return out


@app.get("/api/channels")
async def channels(user: dict = Depends(require_personal_user)):
    return {"channels": _channels_for(user["sub"])}


@app.get("/api/subscriptions")
async def get_subscriptions(user: dict = Depends(require_personal_user)):
    owner = user["sub"]
    with _lock:
        rows = _conn.execute(
            "SELECT * FROM subscriptions WHERE owner=? AND device_id=''", (owner,)).fetchall()
    items = {}
    for r in rows:
        try:
            prefs = json.loads(r["prefs"] or "{}")
        except Exception:
            prefs = {}
        items[r["channel"]] = {"subscribed": bool(r["subscribed"]), "prefs": prefs,
                               "label": r["label"] or "", "updated_at": r["updated_at"]}
    return {"items": items}


@app.put("/api/subscriptions/{channel}")
async def put_subscription(channel: str, body: SubscriptionIn,
                           user: dict = Depends(require_personal_user)):
    if not _CHANNEL_RE.match(channel):
        return JSONResponse({"error": "bad channel"}, status_code=400)
    if channel == "default" and not body.subscribed:
        return JSONResponse({"error": "default channel cannot be unsubscribed"}, status_code=400)
    prefs = body.prefs if isinstance(body.prefs, dict) else {}
    clean = {k: bool(v) for k, v in prefs.items() if k in _SUB_PREF_KEYS}
    ts = now()
    with _lock:
        old = _conn.execute(
            "SELECT label FROM subscriptions WHERE owner=? AND device_id='' AND channel=?",
            (user["sub"], channel)).fetchone()
        label = (body.label or "").strip()[:24] if body.label is not None else (old["label"] if old else "")
        _conn.execute(
            "INSERT OR REPLACE INTO subscriptions(owner,device_id,channel,subscribed,prefs,label,updated_at) "
            "VALUES (?,?,?,?,?,?,?)",
            (user["sub"], "", channel, 1 if body.subscribed else 0,
             json.dumps(clean, ensure_ascii=False), label, ts))
        _conn.commit()
    return {"channel": channel, "subscribed": body.subscribed, "prefs": clean,
            "label": label, "updated_at": ts}


@app.delete("/api/subscriptions/{channel}")
async def delete_subscription(channel: str, user: dict = Depends(require_personal_user)):
    if not _CHANNEL_RE.match(channel):
        return JSONResponse({"error": "bad channel"}, status_code=400)
    if channel == "default":
        return JSONResponse({"error": "default channel cannot be deleted"}, status_code=400)
    with _lock:
        _conn.execute(
            "DELETE FROM subscriptions WHERE owner=? AND device_id='' AND channel=?",
            (user["sub"], channel))
        _conn.commit()
    return {"channel": channel, "deleted": True}


@app.get("/api/poll")
async def poll(since: int | None = None, user: dict = Depends(require_personal_user)):
    """保底轮询：一次请求拿到当前 active 快照 + 游标 + 断线期间变更，供 App 后台兜底拉取。"""
    owner = user["sub"]
    with _lock:
        active_rows = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND state='active' AND ack_required=1 "
            "ORDER BY created_at", (owner,)).fetchall()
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
            "SELECT COUNT(*) AS n FROM events WHERE owner=? AND state='active' AND ack_required=1 "
            "AND severity IN ('critical','warn')", (owner,)).fetchone()["n"]
        critical = _conn.execute(
            "SELECT COUNT(*) AS n FROM events WHERE owner=? AND state='active' AND ack_required=1 "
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
                "SELECT * FROM events WHERE owner=? AND state='active' AND ack_required=1 "
                "ORDER BY created_at", (owner,)).fetchall()
            max_seq = _conn.execute(
                "SELECT COALESCE(MAX(seq),0) AS n FROM events WHERE owner=?", (owner,)).fetchone()["n"]
            # 带 since 重连：补发断线期间错过的全部变更（含 ack/resolved），避免划走即丢
            # 游标大于服务端 max_seq（库重建/回滚）时视为失效，补最近 100 条已结束事件
            missed = []
            if since is not None and since > max_seq:
                missed = list(reversed(_conn.execute(
                    "SELECT * FROM events WHERE owner=? AND state!='active' "
                    "ORDER BY seq DESC LIMIT 100", (owner,)).fetchall()))
            elif since is not None and since < max_seq:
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
        return {"ok": True, "contract": CONTRACT_VERSION,
                "ack_required": {"supported": True,
                                 "default": {"state": "true", "event": "false", "info": "false"},
                                 "force_true_for": ["critical"]}}
    except Exception:
        return JSONResponse({"ok": False}, status_code=503)


@app.get("/favicon.ico", include_in_schema=False)
async def favicon_ico():
    return FileResponse(os.path.join(STATIC_DIR, "favicon.ico"), media_type="image/x-icon")


@app.get("/favicon.svg", include_in_schema=False)
async def favicon_svg():
    return FileResponse(os.path.join(STATIC_DIR, "favicon.svg"), media_type="image/svg+xml")


@app.get("/license-mitnc.svg", include_in_schema=False)
async def license_badge():
    return FileResponse(os.path.join(STATIC_DIR, "license-mitnc.svg"), media_type="image/svg+xml")


@app.get("/apple-touch-icon.png", include_in_schema=False)
async def apple_touch_icon():
    return FileResponse(os.path.join(STATIC_DIR, "apple-touch-icon.png"), media_type="image/png")


@app.get("/")
async def index(request: Request):
    no_store = {"Cache-Control": "no-store"}
    if not _resolve_user(request.cookies, request.headers.get("authorization")):
        return FileResponse(os.path.join(STATIC_DIR, "home.html"), headers=no_store)
    return FileResponse(os.path.join(STATIC_DIR, "index.html"), headers=no_store)


# ───────────────────────────── Agent 接入（MCP · Streamable HTTP /mcp） ─────────────────────────────

_agent_ctx: ContextVar[dict | None] = ContextVar("notifies_agent", default=None)

_AGENT_GUIDE = {
    "kind": "<领域>.<事件>：小写字母/数字/下划线，至少一个点；如 infra.host_offline、infra.cert_expiring、"
            "service.project_offline、monitor.stopped、backup.completed",
    "key": "状态型告警传 key（配对键，如主机名/项目名）：同 channel+key 更新合并，resolve_message 消除；"
           "一次性通知不传 key，自动生成且不可消除",
    "ack_required": "是否需要人工确认并填说明（布尔，可选）。缺省：state+warn/critical 需确认，"
                    "event 与 info 不需确认；critical 强制需确认。不需确认的消息不进待确认、不计角标",
    "channel": "消息分组，App 首页按已订阅 channel 分段；新 channel 会进「草稿」段，可先 list_channels 查看",
    "brief": "四字消息概要（≤4 字），用于 App 列表类型位显示，如 项目离线 / 证书临期 / 备份成功",
    "fields": "补充键值对，最多 10 个：[{\"label\":\"节点\",\"value\":\"GXY_66\",\"format\":\"text\"}]，"
              "format 可选 text / code / time / duration",
    "actions": "按钮，最多 5 个：{\"type\":\"ack\",\"label\":\"确认\"} 或 "
               "{\"type\":\"open_url\",\"label\":\"查看\",\"url\":\"https://...\"}",
    "limits": "title≤120、summary≤500、brief≤4、data≤4KB；每用户默认 60 条/分钟",
}

mcp = FastMCP(
    "notifies",
    instructions="notifies 告警/通知服务：send_message 发消息（告警或通知）、resolve_message 消除状态型告警、"
                 "list_channels 查看通道目录与约定、list_messages 查询消息、ack_message 确认消息。",
    streamable_http_path="/mcp",
    stateless_http=True,
    json_response=True,
    transport_security=TransportSecuritySettings(enable_dns_rebinding_protection=False),
)


def _resolve_agent(authorization: str | None) -> dict | None:
    """校验 Agent 令牌（Bearer nag_...）；返回 {id, sub, name, source, scopes}。"""
    auth = (authorization or "").strip()
    if not auth.lower().startswith("bearer "):
        return None
    token = auth[7:].strip()
    if not token.startswith("nag_"):
        return None
    ts = time.time()
    with _lock:
        row = _conn.execute(
            "SELECT * FROM agent_tokens WHERE token_hash=?", (_hash_token(token),)).fetchone()
        if not row:
            return None
        if not row["last_used_at"] or ts - row["last_used_at"] > 60:
            _conn.execute("UPDATE agent_tokens SET last_used_at=? WHERE id=?", (ts, row["id"]))
            _conn.commit()
    return {"id": row["id"], "sub": row["sub"], "name": row["name"],
            "source": row["source"],
            "scopes": {s for s in (row["scopes"] or "").split(",") if s}}


def _current_agent() -> dict:
    ag = _agent_ctx.get()
    if not ag:
        raise ValueError("未授权：缺少或无效的 Agent 令牌")
    return ag


def _need_scope(ag: dict, scope: str) -> None:
    if scope not in ag["scopes"]:
        raise ValueError(f"权限不足：当前 Agent 令牌缺少 {scope} 权限")


@mcp.tool()
async def send_message(
    kind: str,
    title: str,
    summary: str = "",
    brief: str = "",
    severity: str = "info",
    channel: str = "default",
    channel_label: str = "",
    key: str = "",
    mode: str = "",
    fields: list[dict] | None = None,
    group: str = "",
    group_label: str = "",
    url: str = "",
    actions: list[dict] | None = None,
    data: dict | None = None,
    ack_required: bool | None = None,
) -> dict:
    """发送一条消息（告警/通知）到 notifies。

    - 传 key：状态型告警，同 channel+key 合并更新，之后可用 resolve_message 消除。
    - 不传 key：一次性通知（自动生成 key，mode=event，不可消除）。
    - kind 用 `<领域>.<事件>`（如 infra.host_offline、infra.cert_expiring、backup.completed）；severity：critical / warn / info。
    - ack_required 控制是否需人工确认并填说明；缺省 state+warn/critical 需确认，event 与 info 不需确认，critical 强制需确认。
    - channel 决定 App 首页分组与订阅；新 channel 进「草稿」段，可先 list_channels 查看已有通道。
    - brief 为 ≤4 字概要，显示在 App 列表类型位（如 项目离线 / 证书临期 / 备份成功）。
    - fields: [{"label":"节点","value":"GXY_66","format":"text"}]；actions: [{"type":"ack","label":"确认"}] 或
      [{"type":"open_url","label":"查看","url":"https://..."}]；url 为点击通知打开的链接。
    """
    ag = _current_agent()
    _need_scope(ag, "notify:write")
    if not str(kind or "").strip():
        raise ValueError("kind 不能为空（格式 <领域>.<事件>，如 infra.host_offline）")
    if not str(title or "").strip():
        raise ValueError("title 不能为空")
    has_key = bool(str(key or "").strip())
    md = str(mode or "").strip().lower()
    if md not in ("", "state", "event"):
        raise ValueError("mode 仅支持 state 或 event（留空按有无 key 自动判断）")
    if md == "state" and not has_key:
        raise ValueError("mode=state 需要传 key；不传 key 时消息为一次性通知（event）")
    if not md:
        md = "state" if has_key else "event"
    if data is not None and not isinstance(data, dict):
        raise ValueError("data 必须是对象")
    if data and len(json.dumps(data, ensure_ascii=False).encode("utf-8")) > 4096:
        raise ValueError("data 超过 4KB")
    try:
        row = await _ingest(ag["sub"], ag["source"], {
            "kind": kind, "title": title, "summary": summary, "brief": brief, "severity": severity,
            "channel": channel, "channel_label": channel_label, "key": key, "mode": md,
            "fields": fields or [], "group": group, "group_label": group_label,
            "click_url": url, "actions": actions or [], "data": data or {},
            "ack_required": ack_required,
        })
    except MessageError as e:
        raise ValueError(e.message)
    return {"ok": True, "channel": row["channel"], "key": row["key"], "mode": row["mode"],
            "state": row["state"], "kind": row["kind"], "title": row["title"]}


@mcp.tool()
async def resolve_message(channel: str, key: str) -> dict:
    """消除（恢复）本令牌来源的一条状态型告警：把同 channel+key 的 active 事件置为 resolved 并通知 App。
    没有 active 事件时幂等返回 changed=false。"""
    ag = _current_agent()
    _need_scope(ag, "notify:write")
    channel = str(channel or "default").strip() or "default"
    key = str(key or "").strip()
    if not _CHANNEL_RE.match(channel):
        raise ValueError("bad channel（小写字母数字 . _ -，1-32 位）")
    if not key:
        raise ValueError("key 不能为空")
    ts = now()
    with _lock:
        row = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND channel=? AND key=? AND state='active'",
            (ag["sub"], ag["source"], channel, key)).fetchone()
        if not row:
            return {"ok": True, "changed": False, "channel": channel, "key": key}
        seq = _next_seq()
        _conn.execute(
            "UPDATE events SET state='resolved',updated_at=?,seq=? "
            "WHERE owner=? AND source=? AND channel=? AND key=? AND state='active'",
            (ts, seq, ag["sub"], ag["source"], channel, key))
        _conn.commit()
        row = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND channel=? AND key=?",
            (ag["sub"], ag["source"], channel, key)).fetchone()
    await hub.broadcast({"type": "resolved", "event": row2dict(row)}, ag["sub"])
    return {"ok": True, "changed": True, "channel": channel, "key": key, "title": row["title"]}


@mcp.tool()
async def list_channels() -> dict:
    """列出当前账号的消息通道目录（channel、名称、是否已订阅、待确认数、消息数、最近时间）以及 kind/字段约定 guide。"""
    ag = _current_agent()
    _need_scope(ag, "events:read")
    return {"channels": _channels_for(ag["sub"]), "guide": _AGENT_GUIDE}


@mcp.tool()
async def list_messages(channel: str = "", state: str = "all", limit: int = 20) -> dict:
    """查询最近消息（只读）。channel 留空查全部；state：active / ack / resolved / done / all；limit 默认 20，最多 50。"""
    ag = _current_agent()
    _need_scope(ag, "events:read")
    st = str(state or "all").strip().lower()
    if st not in ("active", "ack", "resolved", "done", "all"):
        raise ValueError("state 仅支持 active / ack / resolved / done / all")
    try:
        n = int(limit or 20)
    except (TypeError, ValueError):
        n = 20
    n = max(1, min(n, 50))
    ch = str(channel or "").strip()
    sql = "SELECT * FROM events WHERE owner=?"
    args: list = [ag["sub"]]
    if ch:
        sql += " AND channel=?"
        args.append(ch)
    if st != "all":
        sql += " AND state=?"
        args.append(st)
    sql += " ORDER BY created_at DESC LIMIT ?"
    args.append(n)
    with _lock:
        rows = _conn.execute(sql, args).fetchall()
    out = []
    for r in rows:
        item = {k: (r[k] or "") for k in (
            "channel", "kind", "key", "title", "summary", "severity", "state",
            "created_at", "updated_at", "ack_note")}
        item["ack_required"] = bool(r["ack_required"])
        item["group"] = r["group_key"] or ""
        out.append(item)
    return {"messages": out, "count": len(out)}


@mcp.tool()
async def ack_message(channel: str, key: str, note: str = "") -> dict:
    """确认（应答）一条待确认消息：把同 channel+key 的 active 事件置为 ack 并写入说明 note，App/Web 同步更新。"""
    ag = _current_agent()
    _need_scope(ag, "events:ack")
    channel = str(channel or "default").strip() or "default"
    key = str(key or "").strip()
    if not _CHANNEL_RE.match(channel):
        raise ValueError("bad channel（小写字母数字 . _ -，1-32 位）")
    if not key:
        raise ValueError("key 不能为空")
    note = str(note or "").strip()[:200]
    ts = now()
    with _lock:
        row = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND channel=? AND key=? AND state='active' "
            "ORDER BY updated_at DESC LIMIT 1", (ag["sub"], channel, key)).fetchone()
        if not row:
            return {"ok": True, "changed": False, "channel": channel, "key": key}
        if not row["ack_required"]:
            raise ValueError("该消息无需确认")
        seq = _next_seq()
        _conn.execute(
            "UPDATE events SET state='ack',acked_at=?,updated_at=?,ack_note=?,seq=? "
            "WHERE owner=? AND source=? AND key=? AND state='active'",
            (ts, ts, note, seq, row["owner"], row["source"], row["key"]))
        _conn.commit()
        row = _conn.execute(
            "SELECT * FROM events WHERE owner=? AND source=? AND key=?",
            (row["owner"], row["source"], row["key"])).fetchone()
    await hub.broadcast({"type": "ack", "event": row2dict(row)}, ag["sub"])
    return {"ok": True, "changed": True, "channel": row["channel"], "key": row["key"],
            "title": row["title"], "note": note}


class AgentAuthMiddleware:
    """MCP 入口鉴权：Bearer nag_ 令牌；校验通过后把 agent 放进 ContextVar 供工具读取。"""

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        headers = {k.decode("latin1").lower(): v.decode("latin1")
                   for k, v in (scope.get("headers") or [])}
        agent = _resolve_agent(headers.get("authorization"))
        if not agent:
            resp = JSONResponse(
                {"error": "unauthorized", "hint": "需要 Authorization: Bearer nag_…（Agent 令牌）"},
                status_code=401, headers={"WWW-Authenticate": "Bearer"})
            await resp(scope, receive, send)
            return
        token = _agent_ctx.set(agent)
        try:
            await self.app(scope, receive, send)
        finally:
            _agent_ctx.reset(token)


_mcp_http_app = mcp.streamable_http_app()
# 直接挂 Route（不用 Mount，避免 /mcp → /mcp/ 307）；streamable_http_path 与路由路径一致
app.router.routes.append(
    Route("/mcp", endpoint=AgentAuthMiddleware(_mcp_http_app), include_in_schema=False))
