"""Agent（MCP）接入端到端测试：临时库 + 本地 uvicorn 子进程 + 官方 MCP 客户端。
用法：cd server && .venv/bin/python mcp_test.py
覆盖：令牌管理 API、/mcp 鉴权、5 个工具、scope 校验、source 隔离、消除幂等、订阅/App 可见性。
"""
import asyncio
import hashlib
import json
import os
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time

import httpx
from mcp import ClientSession
from mcp.client.streamable_http import streamablehttp_client

HERE = os.path.dirname(os.path.abspath(__file__))
checks = 0


def ok(cond, name):
    global checks
    assert cond, "FAILED: " + name
    checks += 1


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def call(session, name, args):
    async def run():
        res = await session.call_tool(name, args)
        text = res.content[0].text if res.content else ""
        try:
            data = json.loads(text)
        except Exception:
            data = text
        return res.isError, data
    return run()


async def main():
    tmp = tempfile.mktemp(prefix="notifies_mcp_", suffix=".db")
    port = free_port()
    base = f"http://127.0.0.1:{port}"
    env = dict(os.environ, NOTIFIES_DB=tmp, NOTIFIES_RATE_LIMIT="60")
    proc = subprocess.Popen(
        [sys.executable, "-m", "uvicorn", "app:app", "--host", "127.0.0.1",
         "--port", str(port), "--log-level", "warning"],
        cwd=HERE, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    try:
        # 等待服务就绪
        for _ in range(80):
            try:
                if httpx.get(base + "/health", timeout=0.5).status_code == 200:
                    break
            except Exception:
                time.sleep(0.15)
        else:
            raise RuntimeError("server not started: " + proc.stderr.read().decode()[-800:])

        # 造一个推送令牌（npt_），用于调用管理 API
        npt = "npt_alice_" + "x" * 20
        c = sqlite3.connect(tmp)
        c.execute("INSERT INTO push_tokens(token_hash,sub,username,name,email,token_name,created_at) "
                  "VALUES(?,?,?,?,?,?,?)",
                  (hashlib.sha256(npt.encode()).hexdigest(), "alice", "alice", "Alice", "", "t", time.time()))
        c.commit()
        c.close()
        H = {"Authorization": "Bearer " + npt}

        # 1) 令牌管理 API
        r = httpx.get(base + "/api/agent-tokens")
        ok(r.status_code == 401, "agent-tokens 未登录 401")
        r = httpx.post(base + "/api/agent-tokens", headers=H, json={"name": "Work Buddy"})
        ok(r.status_code == 200, "创建默认 Agent 令牌 200")
        d = r.json()
        tok_a = d["token"]
        ok(tok_a.startswith("nag_") and d["scopes"] == ["notify:write", "events:read"], "默认 scopes")
        ok(d["source"].startswith("agent:work-buddy"), f"source slug: {d['source']}")
        r = httpx.post(base + "/api/agent-tokens", headers=H,
                       json={"name": "Work Buddy", "scopes": ["events:ack", "bad:scope"]})
        d2 = r.json()
        tok_b = d2["token"]
        ok(d2["scopes"] == ["events:ack"], "白名单过滤 scopes / 重复名 source 去重")
        ok(d2["source"] != d["source"] and d2["source"].startswith("agent:work-buddy-"), "重复 source 加后缀")
        r = httpx.post(base + "/api/agent-tokens", headers=H, json={"name": "x", "scopes": []})
        ok(r.status_code == 400, "空 scopes 400")
        lst = httpx.get(base + "/api/agent-tokens", headers=H).json()["items"]
        ok(len(lst) == 2 and "token" not in lst[0], "列表不含明文")
        ok(httpx.put(base + "/api/subscriptions/infra", headers=H,
                     json={"subscribed": True}).status_code == 200, "订阅 infra 通道")

        # 2) /mcp 鉴权
        ok(httpx.post(base + "/mcp", json={"jsonrpc": "2.0", "id": 1, "method": "ping"}).status_code == 401,
           "MCP 无令牌 401")
        ok(httpx.post(base + "/mcp", headers={"Authorization": "Bearer nag_bad"},
                      json={"jsonrpc": "2.0", "id": 1, "method": "ping"}).status_code == 401,
           "MCP 错令牌 401")
        ok(httpx.post(base + "/mcp", headers={"Authorization": "Bearer " + npt},
                      json={"jsonrpc": "2.0", "id": 1, "method": "ping"}).status_code == 401,
           "MCP 不接受 npt 令牌")

        # 3) MCP 工具
        async with streamablehttp_client(base + "/mcp",
                                         headers={"Authorization": "Bearer " + tok_a}) as (rd, wr, _):
            async with ClientSession(rd, wr) as s:
                await s.initialize()
                tools = [t.name for t in (await s.list_tools()).tools]
                ok(set(tools) == {"send_message", "resolve_message", "list_channels",
                                  "list_messages", "ack_message"}, f"5 个工具: {tools}")

                err, d = await call(s, "send_message", {
                    "kind": "infra.host_offline", "title": "服务器离线：GXY_66",
                    "summary": "连续 2 次探活失败", "severity": "critical",
                    "channel": "infra", "channel_label": "基础设施", "key": "gxy_66",
                    "fields": [{"label": "节点", "value": "GXY_66", "format": "code"},
                               {"label": "坏", "value": "x", "format": "nope"}],
                    "group": "infra.hosts", "group_label": "主机",
                    "url": "https://example.com/node/gxy_66",
                    "actions": [{"type": "ack", "label": "确认"},
                                {"type": "open_url", "label": "查看", "url": "https://example.com/x"},
                                {"type": "webhook", "label": "忽略"}],
                    "data": {"node": "GXY_66"},
                })
                ok(not err and d["channel"] == "infra" and d["key"] == "gxy_66"
                   and d["mode"] == "state" and d["state"] == "active", f"send_message(state): {d}")
                evs = httpx.get(base + "/api/events", headers=H).json()
                ok(len(evs) == 1, "首个事件写入")
                ev = evs[0]
                ok(ev["source"].startswith("agent:work-buddy") and ev["channel"] == "infra", "服务端注入 source/channel")
                ok(ev["summary"] == "连续 2 次探活失败" and ev["group"] == "infra.hosts", "summary/group 写入")
                ok(len(ev["fields"]) == 2 and ev["fields"][1]["format"] == "text", "fields 未知 format 降级 text")
                ok(len(ev["actions"]) == 2 and ev["actions"][0]["type"] == "ack", "actions 白名单忽略未知")
                ok(ev["click_url"] == "https://example.com/node/gxy_66"
                   and json.loads(ev["data"]) == {"node": "GXY_66"}, "url/data 写入")
                err, d = await call(s, "send_message", {
                    "kind": "infra.host_offline", "title": "服务器离线：GXY_66（更新）",
                    "channel": "infra", "key": "gxy_66", "severity": "critical"})
                ok(not err and d["key"] == "gxy_66" and d["mode"] == "state", "同 key 更新")
                evs = httpx.get(base + "/api/events", headers=H).json()
                ok(len(evs) == 1 and evs[0]["title"].endswith("（更新）"), "同 key 合并更新不新建")

                err, d = await call(s, "send_message", {
                    "kind": "backup.completed", "title": "备份完成", "channel": "infra"})
                ok(not err and d["mode"] == "event" and d["key"].startswith("evt_"), f"无 key → event: {d}")
                err, d = await call(s, "send_message", {
                    "kind": "badkind", "title": "x", "key": "k"})
                ok(err and "bad kind" in str(d), "非法 kind 报错")
                err, d = await call(s, "send_message", {
                    "kind": "backup.completed", "title": "x", "data": {"a": "b" * 5000}})
                ok(err and "4KB" in str(d), "data 超 4KB 报错")
                err, d = await call(s, "send_message", {
                    "kind": "backup.completed", "title": "x", "mode": "state"})
                ok(err and "key" in str(d), "mode=state 无 key 报错")

                err, d = await call(s, "list_channels", {})
                ok(not err and any(c["channel"] == "infra" and c["active_count"] == 1
                                   and c["message_count"] == 2 and c["subscribed"] is True
                                   for c in d["channels"])
                   and "kind" in d["guide"] and "ack_required" in d["guide"], "list_channels")

                err, d = await call(s, "list_messages", {"channel": "infra", "state": "active"})
                ok(not err and d["count"] == 1 and
                   all(m["channel"] == "infra" for m in d["messages"]), "list_messages active 仅需确认")
                ok("body" not in d["messages"][0] and "group" in d["messages"][0], "list_messages 精简字段")
                err, d = await call(s, "list_messages", {"channel": "infra", "state": "done"})
                ok(not err and d["count"] == 1 and d["messages"][0]["ack_required"] is False,
                   "list_messages done 含无需确认 event")
                err, d = await call(s, "list_messages", {"state": "bogus"})
                ok(err, "list_messages 非法 state 报错")

                err, d = await call(s, "resolve_message", {"channel": "infra", "key": "gxy_66"})
                ok(not err and d["changed"] is True, "resolve_message 消除")
                err, d = await call(s, "resolve_message", {"channel": "infra", "key": "gxy_66"})
                ok(not err and d["changed"] is False, "resolve_message 幂等")
                ev = httpx.get(base + "/api/events?state=resolved", headers=H).json()
                ok(len(ev) == 1 and ev[0]["key"] == "gxy_66", "消除后 App 可见 resolved")

                err, d = await call(s, "ack_message", {"channel": "infra", "key": "gxy_66"})
                ok(err and "events:ack" in str(d), "缺 events:ack scope 拒绝 ack")

                # 再建一条 active 用于跨令牌隔离测试
                err, d = await call(s, "send_message", {
                    "kind": "service.project_offline", "title": "项目离线：demo",
                    "channel": "infra", "key": "demo", "severity": "warn"})
                ok(not err, "再次发告警")

        # 4) source 隔离：另一个有 notify:write 的令牌不能消除 A 的告警
        tok_c = httpx.post(base + "/api/agent-tokens", headers=H,
                           json={"name": "probe", "scopes": ["notify:write"]}).json()["token"]
        async with streamablehttp_client(base + "/mcp",
                                         headers={"Authorization": "Bearer " + tok_c}) as (rd, wr, _):
            async with ClientSession(rd, wr) as s:
                await s.initialize()
                err, d = await call(s, "resolve_message", {"channel": "infra", "key": "demo"})
                ok(not err and d["changed"] is False, "跨 source 不能消除")
        evs = httpx.get(base + "/api/events?state=active", headers=H).json()
        ok(any(e["key"] == "demo" for e in evs), "A 的告警仍 active")

        # 5) 无 ack 权限的令牌 B 拒绝；有 events:ack 后确认成功
        async with streamablehttp_client(base + "/mcp",
                                         headers={"Authorization": "Bearer " + tok_b}) as (rd, wr, _):
            async with ClientSession(rd, wr) as s:
                await s.initialize()
                err, d = await call(s, "send_message", {"kind": "x.y", "title": "t"})
                ok(err and "notify:write" in str(d), "缺 notify:write 拒绝发消息")
                err, d = await call(s, "resolve_message", {"channel": "infra", "key": "demo"})
                ok(err and "notify:write" in str(d), "缺 notify:write 拒绝消除")
                err, d = await call(s, "list_channels", {})
                ok(err and "events:read" in str(d), "缺 events:read 拒绝查询")
                err, d = await call(s, "ack_message", {"channel": "infra", "key": "demo", "note": "已处理"})
                ok(not err and d["changed"] is True, "ack_message 成功")
                err, d = await call(s, "ack_message", {"channel": "infra", "key": "demo"})
                ok(not err and d["changed"] is False, "ack_message 幂等")

        evs = httpx.get(base + "/api/events?state=ack", headers=H).json()
        ok(len(evs) == 1 and evs[0]["key"] == "demo" and evs[0]["ack_note"] == "已处理", "ack 写入 ack_note")

        # 5) 令牌撤销后立即 401
        r = httpx.delete(base + f"/api/agent-tokens/{d2_id(httpx, base, H)}", headers=H)
        ok(r.status_code == 200, "撤销令牌")
        ok(httpx.post(base + "/mcp", headers={"Authorization": "Bearer " + tok_b},
                      json={"jsonrpc": "2.0", "id": 1, "method": "ping"}).status_code == 401,
           "撤销后 MCP 401")
        print(f"ALL MCP TESTS PASSED ({checks} checks)")
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except Exception:
            proc.kill()
        for sfx in ("", "-wal", "-shm"):
            try:
                os.remove(tmp + sfx)
            except OSError:
                pass


def d2_id(client, base, headers):
    for it in client.get(base + "/api/agent-tokens", headers=headers).json()["items"]:
        if "events:ack" in it["scopes"]:
            return it["id"]
    return -1


if __name__ == "__main__":
    asyncio.run(main())
