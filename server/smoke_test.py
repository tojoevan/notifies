"""notifies 服务端冒烟测试（不碰生产数据：用临时 SQLite 库）。

用法：cd server && .venv/bin/python smoke_test.py
覆盖：/health、鉴权、多用户隔离、actions 校验、ack/resolved、增量补拉、推送限流。
"""
import hashlib
import os
import sys
import tempfile
import time

_tmp = tempfile.mktemp(prefix="notifies_smoke_", suffix=".db")
os.environ["NOTIFIES_DB"] = _tmp
os.environ.setdefault("NOTIFIES_RATE_LIMIT", "60")
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import app as srv  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402

checks = 0


def ok(cond, name):
    global checks
    assert cond, "FAILED: " + name
    checks += 1


def add_token(sub):
    token = "npt_" + sub + "_smoke"
    srv._conn.execute(
        "INSERT INTO push_tokens(token_hash,sub,username,name,email,created_at) VALUES(?,?,?,?,?,?)",
        (hashlib.sha256(token.encode()).hexdigest(), sub, sub, sub, "", int(time.time())))
    srv._conn.commit()
    return {"Authorization": f"Bearer {token}"}


def main():
    add_token("alice")
    add_token("bob")
    A, B = {"Authorization": "Bearer npt_alice_smoke"}, {"Authorization": "Bearer npt_bob_smoke"}

    with TestClient(srv.app) as c:
        # 健康检查 & 鉴权
        r = c.get("/health")
        ok(r.status_code == 200 and r.json().get("ok") is True, "health ok")
        ok(c.get("/api/events").status_code == 401, "events 未登录 401")
        ok(c.post("/api/notify", json={"source": "s", "key": "k", "severity": "info", "title": "t"}).status_code == 401,
           "notify 未登录 401")

        # 推送：actions 非法丢弃、click_url 非法 400
        r = c.post("/api/notify", headers=A, json={
            "source": "s", "key": "k1", "severity": "critical", "title": "t1", "body": "b1",
            "click_url": "https://example.com/x",
            "actions": [{"label": "看", "url": "https://example.com/a"},
                        {"label": "坏", "url": "javascript:alert(1)"}]})
        ok(r.status_code == 200, "notify 200")
        ev = r.json()
        ok(ev["owner"] == "alice" and ev["state"] == "active", "owner/state")
        ok(len(ev["actions"]) == 1 and ev["actions"][0]["label"] == "看", "actions 非法 scheme 丢弃")
        r = c.post("/api/notify", headers=A, json={
            "source": "s", "key": "k2", "severity": "warn", "title": "t", "click_url": "javascript:x"})
        ok(r.status_code == 400, "非法 click_url 400")

        # 隔离
        ok(c.get("/api/events?state=active", headers=B).json() == [], "bob 看不到 alice 事件")
        ok(c.get("/api/poll", headers=B).json()["active"] == [], "bob poll 空")

        # 同 key 更新不重复建事件
        r = c.post("/api/notify", headers=A, json={
            "source": "s", "key": "k1", "severity": "critical", "title": "t1-updated", "body": "b1"})
        ok(r.json()["title"] == "t1-updated", "同 key 更新标题")
        act = c.get("/api/events?state=active", headers=A).json()
        ok(len(act) == 1, "同 key 不重复")

        # ack（带说明）→ 移出 active，+ since 增量可补拉
        r = c.post("/api/ack", headers=A, json={"source": "s", "key": "k1", "note": "已处理"})
        ok(r.status_code == 200 and r.json()["state"] == "ack" and r.json()["ack_note"] == "已处理", "ack 带说明")
        ok(c.get("/api/events?state=active", headers=A).json() == [], "ack 后无 active")
        since = c.get("/api/events?since=0", headers=A).json()
        ok(len(since) == 1 and since[0]["state"] == "ack", "since 增量含已 ack")
        p = c.get("/api/poll?since=0", headers=A).json()
        ok(p["active"] == [] and len(p["changes"]) == 1 and p["seq"] >= 3, "poll 快照+增量+游标")
        r = c.post("/api/ack", headers=A, json={"source": "s", "key": "none", "note": "x"})
        ok(r.status_code == 404, "ack 不存在 404")

        # 已结束 key 重新激活：重置升级进度
        r = c.post("/api/notify", headers=A, json={
            "source": "s", "key": "k1", "severity": "critical", "title": "again"})
        ok(r.json()["state"] == "active" and r.json()["escalate"] == 0, "key 重新激活")

        # resolved 流转
        r = c.post("/api/resolved", headers=A, json={"source": "s", "key": "k1"})
        ok(r.json()["state"] == "resolved", "resolved")

        # 推送限流：每用户独立，超限 429 + Retry-After
        old_limit = srv.RATE_LIMIT
        srv.RATE_LIMIT = 3
        srv._rate_hits.clear()
        codes = [c.post("/api/notify", headers=B, json={
            "source": "s", "key": f"rl-{i}", "severity": "info", "title": "x"}).status_code for i in range(4)]
        ok(codes == [200, 200, 200, 429], f"限流 3 次后 429: {codes}")
        r = c.post("/api/notify", headers=B, json={"source": "s", "key": "rl-x", "severity": "info", "title": "x"})
        ok(r.status_code == 429 and r.headers.get("Retry-After"), "429 带 Retry-After")
        r = c.post("/api/notify", headers=A, json={"source": "s", "key": "after-429", "severity": "info", "title": "x"})
        ok(r.status_code == 200, "限流按用户隔离")
        srv.RATE_LIMIT = old_limit

        # 订阅删除与隔离
        ok(c.put("/api/subscriptions/infra", headers=A,
                 json={"subscribed": True, "prefs": {"notify": True}, "label": "基础设施"}).status_code == 200,
           "put subscription")
        ok(c.put("/api/subscriptions/infra", headers=B,
                 json={"subscribed": True, "prefs": {}}).status_code == 200, "put subscription B")
        ok(c.get("/api/subscriptions", headers=A).json()["items"]["infra"]["label"] == "基础设施",
           "get subscription label")
        ok(c.delete("/api/subscriptions/infra", headers=A).status_code == 200, "delete subscription")
        ok("infra" not in c.get("/api/subscriptions", headers=A).json()["items"], "subscription deleted")
        ok("infra" in c.get("/api/subscriptions", headers=B).json()["items"], "delete 不影响他人订阅")
        ok(c.delete("/api/subscriptions/BAD!", headers=A).status_code == 400, "delete 非法通道 400")

    print(f"ALL SMOKE TESTS PASSED ({checks} checks)")


if __name__ == "__main__":
    try:
        main()
    finally:
        for suffix in ("", "-wal", "-shm"):
            try:
                os.remove(_tmp + suffix)
            except OSError:
                pass
