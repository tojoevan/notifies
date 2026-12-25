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
        ok(r.json().get("contract") == "v1.1" and r.json()["ack_required"]["supported"] is True,
           "health 契约声明 v1.1")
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

        # ── v1.1 ack_required：明确「需要确认」与「无需确认」 ──
        # 默认推导：event/info 无需确认；state+warn/critical 需确认
        r = c.post("/api/notify", headers=A, json={
            "source": "gallery", "channel": "gallery", "severity": "info",
            "title": "画廊异地备份成功", "actions": [{"type": "ack"},
            {"type": "open_url", "label": "打开", "url": "https://gallery.njit.top"}]})
        ev = r.json()
        ok(ev["mode"] == "event" and ev["state"] == "done" and ev["ack_required"] is False,
           "event+info 默认无需确认且落 done")
        ok(len(ev["actions"]) == 1 and ev["actions"][0]["type"] == "open_url",
           "无需确认时剔除 ack 动作")
        ok(c.post("/api/ack", headers=A, json={"source": "gallery", "key": ev["key"]}).status_code == 400,
           "无需确认的消息拒绝 ack 400")

        r = c.post("/api/notify", headers=A, json={
            "source": "gallery", "channel": "gallery", "key": "backup_failed",
            "severity": "warn", "title": "备份失败", "ack_required": False})
        ev = r.json()
        ok(ev["mode"] == "state" and ev["state"] == "active" and ev["ack_required"] is False,
           "显式 ack_required=false 的 state 告警保持 active 但不需确认")
        ok(c.get("/api/poll", headers=A).json()["active"] == [],
           "poll 待确认快照不含无需确认的 active")
        ok(c.get("/api/stats", headers=A).json()["badge"] == 0, "stats 徽标不含无需确认告警")
        ch = next(x for x in c.get("/api/channels", headers=A).json()["channels"]
                  if x["channel"] == "gallery")
        ok(ch["active_count"] == 0, "通道待确认数不含无需确认告警")
        ok(c.post("/api/ack", headers=A, json={"source": "gallery", "key": "backup_failed"}).status_code == 400,
           "自动恢复型告警不接受人工 ack")
        ok(c.post("/api/resolved", headers=A,
                  json={"source": "gallery", "key": "backup_failed"}).json()["state"] == "resolved",
           "自动恢复型告警走 resolved 消除")

        r = c.post("/api/notify", headers=A, json={
            "source": "work", "key": "host_offline", "severity": "warn", "title": "主机离线"})
        ok(r.json()["ack_required"] is True and r.json()["state"] == "active",
           "state+warn 默认需确认")
        ok(len(c.get("/api/poll", headers=A).json()["active"]) == 1, "poll 只含需确认告警")
        ok(c.get("/api/stats", headers=A).json()["badge"] == 1, "stats 徽标计入需确认告警")

        r = c.post("/api/notify", headers=A, json={
            "source": "work", "key": "cert_expiring", "severity": "critical",
            "title": "证书将过期", "ack_required": False})
        ok(r.json()["ack_required"] is True, "critical 强制需确认")
        r = c.post("/api/notify", headers=A, json={
            "source": "work", "severity": "warn", "title": "需人工复核", "ack_required": True})
        ok(r.json()["ack_required"] is True and r.json()["state"] == "active",
           "event 显式 ack_required=true 可进待确认")
        # 清理本组测试告警，避免影响后续断言
        for k in ("host_offline", "cert_expiring"):
            c.post("/api/resolved", headers=A, json={"source": "work", "key": k})
        c.post("/api/ack", headers=A, json={"source": "work", "key": r.json()["key"]})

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
