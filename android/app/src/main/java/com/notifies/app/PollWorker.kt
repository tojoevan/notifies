package com.notifies.app

import android.app.NotificationManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 后台保底轮询：WS 断开或进程被杀时，每 15 分钟拉一次 /api/poll，
 * 补齐 active 状态、角标与桌面小部件，并补发缺失的通知（断网/被杀期间的消息不丢）。
 */
class PollWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (Store.server(ctx).isBlank() || Store.token(ctx).isBlank()) return Result.success()
        // 前台服务在线：交给它的 WebSocket（若未连上则立即触发重连），避免两条链路重复处理
        NotifyService.instance?.let {
            it.reconnectNow()
            return Result.success()
        }
        val server = Store.server(ctx).trimEnd('/')
        val since = Store.lastSeq(ctx)
        val url = "$server/api/poll" + (if (since > 0) "?since=$since" else "")
        val body = try {
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer ${Store.token(ctx)}").build()
            val resp = Net.client(ctx).newCall(req).execute()
            val code = resp.code
            val text = resp.body?.string() ?: ""
            resp.close()
            if (code == 401 || code == 403) return Result.success()
            if (code != 200) { Log.w(TAG, "poll http $code"); return Result.retry() }
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "poll failed: ${e.message}")
            return Result.retry()
        }
        return try {
            applyPoll(ctx, body)
            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "applyPoll error", e)
            Result.success()
        }
    }

    private fun applyPoll(ctx: Context, d: JSONObject) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        Notif.createChannels(ctx)
        val actArr = d.optJSONArray("active") ?: JSONArray()
        val active = LinkedHashMap<String, JSONObject>()
        for (i in 0 until actArr.length()) {
            val e = actArr.getJSONObject(i)
            active[e.getString("key")] = e
        }
        // 断线期间已结束（ack/resolved）的事件写入“最近已结束”
        val ended = ArrayList<JSONObject>()
        val changes = d.optJSONArray("changes") ?: JSONArray()
        for (i in 0 until changes.length()) {
            val e = changes.getJSONObject(i)
            if (e.optString("state") != "active") ended.add(e)
        }
        recordHistory(ctx, ended)

        val storeArr = JSONArray()
        var critical = 0
        for (e in active.values) {
            storeArr.put(e)
            if (e.optString("severity") == "critical" && Store.isAlerting(ctx, e)) critical++
        }
        Store.setEvents(ctx, storeArr.toString())
        Store.pruneHistoryForActive(ctx, storeArr.toString())
        Store.setBadge(ctx, critical)
        Store.setLastSeq(ctx, d.optLong("seq", 0))
        Badge.setHyperOs(ctx, critical)

        // 补发缺失的通知（通知栏已有的不重复弹）；静默时段内不响铃，critical 按配置可穿透
        val shown = nm.activeNotifications.map { it.id }.toSet()
        val quiet = Store.inQuietHours(ctx)
        for (e in active.values) {
            if (!Store.isAlerting(ctx, e)) continue // 草稿通道/关闭通知：静默接收
            val id = Notif.notifId(ctx, e.getString("key"))
            if (id !in shown) {
                val ch = e.optString("channel").ifBlank { "default" }
                val bypass = Store.channelPref(ctx, ch, "bypassQuiet", false) ||
                    (Store.quietBypass(ctx) && e.optString("severity") == "critical")
                val silent = quiet && !bypass
                try { Notif.show(ctx, e, silent = silent, badge = critical) }
                catch (ex: Exception) { Log.e(TAG, "poll notify failed", ex) }
            }
        }
        // 清理不属于当前 active（或不可提醒通道）的残留通知
        val keep = active.values.filter { Store.isAlerting(ctx, it) }
            .map { Notif.notifId(ctx, it.getString("key")) }.toSet()
        for (n in nm.activeNotifications) {
            if (n.id == 1) continue
            if (n.id !in keep) nm.cancel(n.id)
        }
        // 刷新桌面小部件
        val awm = AppWidgetManager.getInstance(ctx)
        val ids = awm.getAppWidgetIds(ComponentName(ctx, NotifiesWidget::class.java))
        for (id in ids) NotifiesWidget.refreshOne(ctx, awm, id)
    }

    private fun recordHistory(ctx: Context, ended: List<JSONObject>) {
        if (ended.isEmpty()) return
        val list = ArrayList<JSONObject>()
        try {
            val arr = JSONArray(Store.history(ctx))
            for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
        } catch (_: Exception) {}
        for (e in ended) {
            list.removeAll {
                it.optString("source") == e.optString("source") &&
                    it.optString("key") == e.optString("key")
            }
            list.add(0, e)
        }
        while (list.size > 100) list.removeAt(list.size - 1)
        val out = JSONArray()
        list.forEach { out.put(it) }
        Store.setHistory(ctx, out.toString())
    }

    companion object {
        private const val TAG = "notifies"
        private const val UNIQUE = "notifies_poll"

        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<PollWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            try {
                WorkManager.getInstance(ctx)
                    .enqueueUniquePeriodicWork(UNIQUE, ExistingPeriodicWorkPolicy.KEEP, req)
            } catch (e: Exception) {
                Log.w(TAG, "schedule poll failed: ${e.message}")
            }
        }
    }
}
