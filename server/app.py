"""notifies 第一版 demo 服务端：分级 + key 去重 + 确认 + 未确认升级 + WebSocket 广播。"""
import asyncio
import json
import os
import sqlite3
import threading
from contextlib import asynccontextmanager
from datetime import datetime, timezone

from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

DB_PATH = os.getenv("NOTIFIES_DB", os.path.join(os.path.dirname(__file__), "notifies.db"))
APK_DIR = os.path.join(os.path.dirname(__file__), "apks")
# demo 用秒级阶梯便于观察；正式版改分钟级
ESCALATE_STEPS = [int(x) for x in os.getenv("NOTIFIES_ESCALATE_STEPS", "10,20,30").split(",")]
TICK = float(os.getenv("NOTIFIES_TICK", "2"))

SEVERITIES = {"critical", "warn", "info"}
_lock = threading.Lock()
_conn = sqlite3.connect(DB_PATH, check_same_thread=False)
_conn.row_factory = sqlite3.Row
_conn.execute("""CREATE TABLE IF NOT EXISTS events (
    source TEXT NOT NULL, key TEXT NOT NULL, severity TEXT NOT NULL,
    title TEXT NOT NULL, body TEXT, data TEXT,
    state TEXT NOT NULL DEFAULT 'active',
    escalate INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL, updated_at TEXT NOT NULL, acked_at TEXT,
    ack_note TEXT,
    PRIMARY KEY (source, key))""")
# 旧库迁移：缺列则补（SQLite ADD COLUMN 幂等保护）
if "ack_note" not in {r[1] for r in _conn.execute("PRAGMA table_info(events)").fetchall()}:
    _conn.execute("ALTER TABLE events ADD COLUMN ack_note TEXT")
_conn.commit()


def now():
    return datetime.now(timezone.utc).isoformat()


def row2dict(r):
    d = dict(r)
    d["badge"] = int(d["severity"] == "critical" and d["state"] == "active") or int(
        d["severity"] == "warn" and d["state"] == "active")
    return d


class Hub:
    """WebSocket 连接池 + 广播。"""
    def __init__(self):
        self.clients: set[WebSocket] = set()

    async def connect(self, ws):
        await ws.accept()
        self.clients.add(ws)

    def disconnect(self, ws):
        self.clients.discard(ws)

    async def broadcast(self, payload):
        dead = []
        for ws in self.clients:
            try:
                await ws.send_json(payload)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.clients.discard(ws)


hub = Hub()


class NotifyIn(BaseModel):
    source: str = "test"
    key: str
    severity: str
    title: str
    body: str = ""
    data: dict = {}


async def escalator():
    """未确认的 critical 按阶梯升级，直到 ack/resolved。"""
    while True:
        await asyncio.sleep(TICK)
        with _lock:
            rows = _conn.execute(
                "SELECT source,key,escalate,created_at FROM events "
                "WHERE severity='critical' AND state='active'").fetchall()
        now_s = datetime.now(timezone.utc)
        for r in rows:
            age = (now_s - datetime.fromisoformat(r["created_at"])).total_seconds()
            wanted = sum(age >= step for step in ESCALATE_STEPS)
            if wanted > r["escalate"] and r["escalate"] < len(ESCALATE_STEPS):
                with _lock:
                    _conn.execute(
                        "UPDATE events SET escalate=?, updated_at=? "
                        "WHERE source=? AND key=?",
                        (wanted, now(), r["source"], r["key"]))
                    _conn.commit()
                    updated = _conn.execute(
                        "SELECT * FROM events WHERE source=? AND key=?",
                        (r["source"], r["key"])).fetchone()
                await hub.broadcast({"type": "escalate", "event": row2dict(updated)})


@asynccontextmanager
async def lifespan(app: FastAPI):
    task = asyncio.create_task(escalator())
    yield
    task.cancel()


app = FastAPI(title="notifies", lifespan=lifespan)


@app.post("/api/notify")
async def notify(n: NotifyIn):
    if n.severity not in SEVERITIES:
        return JSONResponse({"error": "bad severity"}, status_code=400)
    ts = now()
    with _lock:
        old = _conn.execute(
            "SELECT * FROM events WHERE source=? AND key=?", (n.source, n.key)).fetchone()
        if old and old["state"] == "active":
            # 同一 key 更新：保留创建时间与升级进度，刷新描述
            _conn.execute(
                "UPDATE events SET title=?,body=?,data=?,updated_at=? WHERE source=? AND key=?",
                (n.title, n.body, json.dumps(n.data), ts, n.source, n.key))
            kind = "update"
        else:
            # 新建或已结束的 key 重新激活：重置升级进度
            _conn.execute(
                "INSERT OR REPLACE INTO events VALUES (?,?,?,?,?,?,'active',0,?,?,NULL,NULL)",
                (n.source, n.key, n.severity, n.title, n.body, json.dumps(n.data), ts, ts))
            kind = "new"
        _conn.commit()
        row = _conn.execute(
            "SELECT * FROM events WHERE source=? AND key=?", (n.source, n.key)).fetchone()
    await hub.broadcast({"type": kind, "event": row2dict(row)})
    return row2dict(row)


@app.post("/api/ack")
async def ack(body: dict):
    source, key = body.get("source", "test"), body.get("key")
    note = (body.get("note") or "").strip()
    ts = now()
    with _lock:
        _conn.execute(
            "UPDATE events SET state='ack',acked_at=?,updated_at=?,ack_note=? "
            "WHERE source=? AND key=? AND state='active'", (ts, ts, note, source, key))
        _conn.commit()
        row = _conn.execute(
            "SELECT * FROM events WHERE source=? AND key=?", (source, key)).fetchone()
    if not row:
        return JSONResponse({"error": "not found"}, status_code=404)
    await hub.broadcast({"type": "ack", "event": row2dict(row)})
    return row2dict(row)


@app.post("/api/resolved")
async def resolved(body: dict):
    source, key = body.get("source", "test"), body.get("key")
    ts = now()
    with _lock:
        _conn.execute(
            "UPDATE events SET state='resolved',updated_at=? "
            "WHERE source=? AND key=? AND state='active'", (ts, source, key))
        _conn.commit()
        row = _conn.execute(
            "SELECT * FROM events WHERE source=? AND key=?", (source, key)).fetchone()
    if not row:
        return JSONResponse({"error": "not found"}, status_code=404)
    await hub.broadcast({"type": "resolved", "event": row2dict(row)})
    return row2dict(row)


@app.get("/api/events")
async def events(state: str | None = None):
    with _lock:
        if state:
            rows = _conn.execute("SELECT * FROM events WHERE state=? ORDER BY created_at DESC", (state,)).fetchall()
        else:
            rows = _conn.execute("SELECT * FROM events ORDER BY created_at DESC").fetchall()
    return [row2dict(r) for r in rows]


@app.get("/api/stats")
async def stats():
    with _lock:
        badge = _conn.execute(
            "SELECT COUNT(*) AS n FROM events WHERE state='active' AND severity IN ('critical','warn')").fetchone()["n"]
        critical = _conn.execute(
            "SELECT COUNT(*) AS n FROM events WHERE state='active' AND severity='critical'").fetchone()["n"]
    return {"badge": badge, "critical": critical}


@app.websocket("/ws")
async def ws(ws: WebSocket):
    await hub.connect(ws)
    try:
        with _lock:
            rows = _conn.execute("SELECT * FROM events WHERE state='active' ORDER BY created_at").fetchall()
        await ws.send_json({"type": "snapshot", "events": [row2dict(r) for r in rows]})
        while True:
            await ws.receive_text()  # 客户端心跳/占位；下行广播为主
    except WebSocketDisconnect:
        hub.disconnect(ws)


@app.get("/api/apk")
async def apk_info():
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
async def download():
    if not os.path.isdir(APK_DIR):
        return JSONResponse({"error": "no apk"}, status_code=404)
    files = [f for f in os.listdir(APK_DIR) if f.endswith(".apk")]
    if not files:
        return JSONResponse({"error": "no apk"}, status_code=404)
    name = max(files, key=lambda f: os.path.getmtime(os.path.join(APK_DIR, f)))
    return FileResponse(os.path.join(APK_DIR, name), filename=name,
                        media_type="application/vnd.android.package-archive")


@app.get("/")
async def index():
    return FileResponse(os.path.join(os.path.dirname(__file__), "static", "index.html"))


app.mount("/static", StaticFiles(directory=os.path.join(os.path.dirname(__file__), "static")), name="static")
