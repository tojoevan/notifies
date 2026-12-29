package com.notifies.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

/** 前台服务：维持 WebSocket 长连接，按分级发通知；Critical 循环响铃直到确认。 */
class NotifyService : Service() {
    companion object {
        const val TAG = "notifies"
        const val CH_CRITICAL = "critical"
        const val CH_WARN = "warn"
        const val CH_INFO = "info"
        const val CH_SILENT = "silent"
        const val ACTION_ACK = "com.notifies.ACK"
        const val ACTION_STOP_ALARM = "com.notifies.STOP_ALARM"
        const val ACTION_RESTORE = "com.notifies.RESTORE"
        const val ACTION_HTTP = "com.notifies.HTTP"
        const val BROADCAST_STATE = "com.notifies.STATE"

        @Volatile var instance: NotifyService? = null

        fun start(ctx: Context) {
            val i = Intent(ctx, NotifyService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        /** 更新单个通道订阅/策略：先写本地，再异步同步到服务端（账号级，多端共享）。 */
        fun saveSubscription(ctx: Context, channel: String, subscribed: Boolean, prefs: JSONObject, label: String? = null) {
            Store.putSubscription(ctx, channel, subscribed, prefs, label)
            val server = Store.server(ctx).trimEnd('/')
            val token = Store.token(ctx)
            if (server.isBlank() || token.isBlank()) return
            val body = JSONObject().apply {
                put("subscribed", subscribed)
                put("prefs", JSONObject(prefs.toString()))
                if (label != null) put("label", label)
            }.toString()
            Thread {
                try {
                    val req = Request.Builder().url("$server/api/subscriptions/$channel")
                        .header("Authorization", "Bearer $token")
                        .put(body.toRequestBody("application/json".toMediaType())).build()
                    Net.client(ctx).newCall(req).execute().close()
                } catch (e: Exception) { Log.w(TAG, "saveSubscription failed: ${e.message}") }
            }.start()
        }

        /** 删除单个通道订阅：先删服务端，成功后再清本地，避免失败后被 syncMeta 覆盖复活。 */
        fun deleteSubscription(ctx: Context, channel: String, onDone: (Boolean) -> Unit) {
            val server = Store.server(ctx).trimEnd('/')
            val token = Store.token(ctx)
            if (server.isBlank() || token.isBlank()) { onDone(false); return }
            Thread {
                val ok = try {
                    val req = Request.Builder().url("$server/api/subscriptions/$channel")
                        .header("Authorization", "Bearer $token")
                        .delete().build()
                    Net.client(ctx).newCall(req).execute().use { it.isSuccessful }
                } catch (e: Exception) {
                    Log.w(TAG, "deleteSubscription failed: ${e.message}")
                    false
                }
                Handler(Looper.getMainLooper()).post {
                    if (ok) Store.removeSubscription(ctx, channel)
                    onDone(ok)
                }
            }.start()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var ws: WebSocket? = null
    private var client: OkHttpClient? = null
    private var alarm: MediaPlayer? = null
    private val active = LinkedHashMap<String, JSONObject>() // key -> event
    private var reconnect = 0
    private var muted = false // 用户已打开 App 看过消息：同一批未确认消息不再响铃，新消息到来后恢复
    private var refreshedOnce = false // 进程启动后首次快照强制刷新一次通知，确保升级后角标状态正确
    private var suppressRestore = false // refreshBadge 主动换 id 重建期间，忽略旧通知 cancel 触发的 ACTION_RESTORE
    private var quietBoundary: Runnable? = null // 静默时段起止边界的定时重算
    private fun notifId(key: String) = Notif.notifId(this, key)
    @Volatile private var wsConnected = false
    private val netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            main.post {
                if (!wsConnected && Store.token(this@NotifyService).isNotBlank()) reconnectNow()
            }
        }
    }
    private val reconnectHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        instance = this
        Store.cleanupLegacyMessages(this)
        notifyState()
        Notif.createChannels(this)
        startForeground(1, foregroundNotification())
        // 后台保底轮询：每 15 分钟检查一次（WS 在线时由 WS 实时推送，不消耗该轮询）
        PollWorker.schedule(this)
        // 网络恢复（切换 Wi-Fi/蜂窝、飞行模式结束）时立即重连，不等退避计时
        try {
            getSystemService(android.net.ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(netCallback)
        } catch (e: Exception) { Log.w(TAG, "register network callback failed: ${e.message}") }
    }

    /** 供后台轮询触发：立即重连 WebSocket（跳过退避等待）。 */
    fun reconnectNow() {
        if (wsConnected) return
        reconnectHandler.removeCallbacksAndMessages(null)
        reconnect = 0
        connect()
    }

    fun isWsConnected() = wsConnected

    /** 诊断：记录最近一次 WS 结果，附带当前网络类型便于区分 Wi-Fi / 蜂窝。 */
    private fun wsDiag(s: String) = Store.setWsDiag(this, "$s ${netLabel()}")

    private fun netLabel(): String {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return "net?"
        val n = cm.activeNetwork ?: return "net=none"
        val caps = cm.getNetworkCapabilities(n) ?: return "net?"
        return when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "net=wifi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "net=cell"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "net=eth"
            else -> "net=other"
        }
    }

    /** 静默设置变更后，立即重算响铃与通知渠道并刷新界面状态。 */
    fun refreshQuiet() {
        reconcile()
        notifyState()
    }

    /** 通知前台界面刷新服务运行/连接状态（按钮文案、状态标签联动）。 */
    private fun notifyState() {
        try {
            sendBroadcast(Intent(BROADCAST_STATE).setPackage(packageName))
        } catch (_: Exception) {}
    }

    /** 用户在 App 中查看了消息：停止响铃，但消息仍保持待确认。 */
    fun markViewed() {
        muted = true
        stopAlarm()
    }

    /** App 内确认后立即本地移除并取消通知，不依赖服务端 ack 帧回来，避免角标残留。 */
    fun localAck(key: String) {
        active.remove(key)
        getSystemService(NotificationManager::class.java).cancel(notifId(key))
        reconcile()
    }

    /**
     * HyperOS 打开 App 会把该应用通知标为已读并清掉桌面角标；同 id 重新 notify 无法恢复。
     * 这里换一批新通知 id 静默重建 active 通知（等价于“新未读通知”），让桌面角标回到未确认数。
     */
    fun refreshBadge() {
        if (active.values.none { Store.isAlerting(this, it) }) return
        val nm = getSystemService(NotificationManager::class.java)
        suppressRestore = true
        for (e in active.values) nm.cancel(notifId(e.getString("key")))
        Store.bumpIdSalt(this)
        for (e in active.values) {
            if (!Store.isAlerting(this, e)) continue
            try { showEventNotification(e, silent = true) } catch (ex: Exception) { Log.e(TAG, "refresh failed", ex) }
        }
        Badge.setHyperOs(this, Store.criticalCount(this))
        main.postDelayed({ suppressRestore = false }, 500)
    }

    /** 通知栏里缺失的未确认事件补发通知，保证图标角标只在确认后才撤销。 */
    private fun restoreMissing(force: Boolean = false) {
        val nm = getSystemService(NotificationManager::class.java)
        val shown = nm.activeNotifications.map { it.id }.toSet()
        for (e in active.values) {
            if (!Store.isAlerting(this, e)) continue
            if (!force && notifId(e.getString("key")) in shown) continue
            try { showEventNotification(e) } catch (ex: Exception) { Log.e(TAG, "restore failed", ex) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ACK -> intent.getStringExtra("key")?.let {
                ack(it, intent.getStringExtra("note") ?: "", intent.getStringExtra("source") ?: "")
            }
            ACTION_STOP_ALARM -> markViewed()
            ACTION_HTTP -> {
                runHttpAction(
                    intent.getStringExtra("label") ?: "",
                    intent.getStringExtra("url") ?: "",
                    intent.getStringExtra("method") ?: "GET",
                    intent.getStringExtra("body") ?: ""
                )
            }
            ACTION_RESTORE -> {
                if (suppressRestore) return START_STICKY
                val key = intent.getStringExtra("key")
                val e = if (key != null) active[key] else null
                if (e != null) {
                    // 用户划掉了通知但消息仍未确认：立刻重建，角标随之恢复
                    try { showEventNotification(e) } catch (ex: Exception) { Log.e(TAG, "restore notify failed", ex) }
                } else connect() // 进程/状态已丢失：重连让 snapshot 重建全部未确认通知
            }
            else -> connect()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun connect() {
        // 先摘引用再取消旧连接：旧连接的迟到回调会被 webSocket !== ws 拦掉；
        // 否则 cancel 触发的 onFailure 会再次调度重连，形成每秒重连风暴，snapshot 反复弹横幅
        val old = ws
        ws = null
        wsConnected = false
        old?.cancel()
        val server = Store.server(this)
        if (server.isBlank()) { wsDiag("skip ${Store.diagTime()} no_server"); Log.w(TAG, "server 未配置，跳过连接"); return }
        val token = Store.token(this)
        if (token.isBlank()) { wsDiag("skip ${Store.diagTime()} no_token"); Log.w(TAG, "未登录，跳过连接"); return }
        val wsUrl = server.replace("http://", "ws://").replace("https://", "wss://")
            .trimEnd('/') + "/ws" + (Store.lastSeq(this).let { if (it > 0) "?since=$it" else "" })
        // pingInterval 60s：省电优先，控制帧极轻且足以保活（nginx proxy_read_timeout 3600s）
        client = Net.client(this).newBuilder().pingInterval(60, java.util.concurrent.TimeUnit.SECONDS).build()
        val req = Request.Builder().url(wsUrl).header("Authorization", "Bearer $token").build()
        ws = client!!.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                if (webSocket !== ws) return
                wsConnected = true
                reconnectHandler.removeCallbacksAndMessages(null)
                wsDiag("connected ${Store.diagTime()}")
                notifyState()
                syncHistory()
                syncMeta()
                Log.i(TAG, "WS connected"); reconnect = 0
                getSystemService(NotificationManager::class.java).cancel(2)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                main.post { handleMessage(text) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                if (webSocket !== ws) return
                wsConnected = false
                notifyState()
                if (response?.code == 401 || response?.code == 403) { onAuthExpired(); return }
                val reason = response?.let { "HTTP ${it.code}" } ?: "${t.javaClass.simpleName}:${t.message}"
                wsDiag("failed ${Store.diagTime()} $reason")
                Log.w(TAG, "WS failure: ${t.message}"); scheduleReconnect()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                wsConnected = false
                wsDiag("closed ${Store.diagTime()} code=$code $reason")
                notifyState()
                scheduleReconnect()
            }
        })
    }

    /** 服务端拒绝令牌：停止重连、清本地登录态，并提示重新登录。 */
    private fun onAuthExpired() {
        wsDiag("auth_expired ${Store.diagTime()}")
        Log.w(TAG, "WS auth rejected")
        ws = null
        reconnectHandler.removeCallbacksAndMessages(null)
        if (Store.token(this).isBlank()) return
        Store.clearAuth(this)
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(this, 2, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            android.app.Notification.Builder(this, CH_INFO)
        else android.app.Notification.Builder(this)
        val n = b.setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle("notifies 登录已过期")
            .setContentText("点击打开 App 重新使用 Study3D ID 登录")
            .setContentIntent(pi).setAutoCancel(true).build()
        getSystemService(NotificationManager::class.java).notify(2, n)
    }

    /**
     * WS 断线自适应退避：先快速重试瞬断，再逐步拉长到 30s→60s→120s 封顶，省电且避免重连风暴。
     * 连上（onOpen）或网络恢复/手动触发（reconnectNow）会重置 reconnect 并立即连接，退避链随之停止。
     */
    private fun scheduleReconnect() {
        reconnectHandler.removeCallbacksAndMessages(null)
        val delay = when (reconnect) {
            0 -> 1000L
            1 -> 2000L
            2 -> 5000L
            3 -> 10000L
            4 -> 30000L
            5 -> 60000L
            else -> 120000L
        }
        reconnect++
        reconnectHandler.postDelayed({ connect() }, delay)
    }

    private fun handleMessage(text: String) {
        Store.addReceived(this)
        try {
            val msg = JSONObject(text)
            when (msg.optString("type")) {
                "snapshot" -> {
                    val snapSeq = msg.optLong("seq", 0)
                    // 服务端游标小于本地（库重建/回滚）：归零并重新补齐归档，避免断线补偿永久失效
                    if (snapSeq < Store.lastSeq(this)) {
                        Store.resetLastSeq(this)
                        syncHistory(force = true)
                    }
                    active.clear()
                    val arr = msg.optJSONArray("events") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONObject(i)
                        // 只有「需要确认」的 active 才进待确认集合；无需确认的落历史/动态
                        if (e.optBoolean("ack_required", true) && e.optString("state") == "active") {
                            active[e.getString("key")] = e
                        }
                    }
                    // 后面还有 history 补拉时先不推进游标，等 history 处理完再推进；否则中途崩溃会漏事件
                    if (!msg.optBoolean("has_history", false)) Store.setLastSeq(this, snapSeq)
                    // 重连/重启后重建未确认事件的通知，否则角标与通知栏会缺失；
                    // 通知栏里已有的不重复发（否则每次重连/快照都会再弹一次横幅）
                    restoreMissing(force = !refreshedOnce)
                    refreshedOnce = true
                    reconcile()
                }
                "history" -> {
                    // 断线期间错过的全部变更（含 ack/resolved）：已结束的进“最近已结束”，仍在 active 的补回
                    val arr = msg.optJSONArray("events") ?: JSONArray()
                    var maxSeq = Store.lastSeq(this)
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONObject(i)
                        val seq = e.optLong("seq", 0)
                        if (seq > maxSeq) maxSeq = seq
                        if (e.optBoolean("ack_required", true) && e.optString("state") == "active") {
                            active[e.getString("key")] = e
                        } else {
                            active.remove(e.getString("key"))
                            recordHistory(e)
                        }
                    }
                    Store.setLastSeq(this, maxSeq)
                    restoreMissing(force = false)
                    reconcile()
                }
                "new", "update", "escalate" -> {
                    if (msg.optString("type") == "new") muted = false // 新消息重新开始响铃
                    val e = msg.getJSONObject("event")
                    Store.setLastSeq(this, e.optLong("seq", 0))
                    if (e.optBoolean("ack_required", true) && e.optString("state") == "active") {
                        active[e.getString("key")] = e
                    } else {
                        active.remove(e.getString("key"))
                        recordHistory(e)
                    }
                    try { showEventNotification(e) }
                    catch (e2: Exception) { Log.e(TAG, "notify failed", e2) }
                    reconcile()
                }
                "ack", "resolved" -> {
                    val e = msg.getJSONObject("event")
                    Store.setLastSeq(this, e.optLong("seq", 0))
                    recordHistory(e)
                    active.remove(e.getString("key"))
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.cancel(notifId(e.getString("key")))
                    reconcile()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "handleMessage error", e)
        }
    }

    /** 已结束事件写入本地历史（最多 100 条，新→旧），供归档分页/搜索与断线回看。 */
    private fun recordHistory(e: JSONObject) {
        val list = ArrayList<JSONObject>()
        try {
            val arr = JSONArray(Store.history(this))
            for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
        } catch (_: Exception) {}
        list.removeAll {
            it.optString("source") == e.optString("source") && it.optString("key") == e.optString("key")
        }
        list.add(0, e)
        while (list.size > 100) list.removeAt(list.size - 1)
        val out = JSONArray()
        list.forEach { out.put(it) }
        Store.setHistory(this, out.toString())
    }

    private fun reconcile() {
        // 持久化待确认事件供 widget 读取
        val arr = JSONArray()
        var critical = 0
        for (e in active.values) {
            arr.put(e)
            if (e.optString("severity") == "critical" && Store.isAlerting(this, e)) critical++
        }
        Store.setEvents(this, arr.toString())
        Store.pruneHistoryForActive(this, arr.toString())
        Store.setBadge(this, critical)
        pruneStaleNotifications()
        Badge.setHyperOs(this, critical)
        // Critical 响铃控制：有未确认 critical、用户未查看过，且不在静默时段（或允许穿透）才响
        val quiet = Store.inQuietHours(this)
        val alarmAllowed = !quiet || Store.quietBypass(this)
        if (critical > 0 && !muted && alarmAllowed) startAlarm() else stopAlarm()
        if (critical == 0) muted = false
        scheduleQuietBoundary()
        // 直接刷新 widget（绕开广播在后台的限制）
        val awm = AppWidgetManager.getInstance(this)
        val ids = awm.getAppWidgetIds(ComponentName(this, NotifiesWidget::class.java))
        for (id in ids) NotifiesWidget.refreshOne(this, awm, id)
    }

    /** 取消当前 active 之外的通知（换 id 偏移/历史残留），保证通知栏与角标和待确认集合一致。 */
    private fun pruneStaleNotifications() {
        val nm = getSystemService(NotificationManager::class.java)
        val keep = active.values.filter { Store.isAlerting(this, it) }
            .map { notifId(it.getString("key")) }.toSet()
        for (n in nm.activeNotifications) {
            if (n.id == 1) continue // 前台常驻通知
            if (n.id !in keep) nm.cancel(n.id)
        }
    }

    private fun showEventNotification(e: JSONObject, silent: Boolean = false) {
        // 未订阅通道（草稿）或关闭了该通道通知：仅落本地列表，不发通知、不响铃
        if (!Store.isAlerting(this, e)) return
        val badge = active.values.count { it.optString("severity") == "critical" && Store.isAlerting(this, it) }
        val ch = e.optString("channel").ifBlank { "default" }
        val channelBypass = Store.channelPref(this, ch, "bypassQuiet", false)
        val quiet = Store.inQuietHours(this) && !channelBypass &&
            !(Store.quietBypass(this) && e.optString("severity") == "critical")
        Notif.show(this, e, silent || quiet, badge)
    }

    /** 同步账号级订阅与频道目录（多端共享；WS 连上/下拉刷新时拉取）。 */
    private fun syncMeta() {
        val token = Store.token(this)
        if (token.isBlank()) return
        val server = Store.server(this).trimEnd('/')
        fun get(path: String, cb: (String?) -> Unit) {
            val req = Request.Builder().url(server + path)
                .header("Authorization", "Bearer $token").build()
            Net.client(this).newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    Log.w(TAG, "meta $path failed: ${e.message}")
                }
                override fun onResponse(call: okhttp3.Call, resp: okhttp3.Response) {
                    resp.use { r ->
                        if (r.code != 200) return
                        val body = r.body?.string()
                        main.post { cb(body) }
                    }
                }
            })
        }
        get("/api/subscriptions") { text ->
            try {
                val items = JSONObject(text ?: "").optJSONObject("items") ?: return@get
                Store.setSubscriptions(this, items.toString())
                restoreMissing(force = false)
                reconcile()
                notifyState()
            } catch (e: Exception) { Log.w(TAG, "parse subscriptions failed: ${e.message}") }
        }
        get("/api/channels") { text ->
            try {
                val arr = JSONObject(text ?: "").optJSONArray("channels") ?: return@get
                val map = JSONObject()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    map.put(o.optString("channel"), o)
                }
                Store.setChannelCache(this, map.toString())
                notifyState()
            } catch (e: Exception) { Log.w(TAG, "parse channels failed: ${e.message}") }
        }
    }

    /** 新装/换机/升级后一次性从服务端补齐已结束归档（14 天内），成功后不再重复拉。 */
    private fun syncHistory(force: Boolean = false) {
        if (Store.token(this).isBlank()) return
        if (!force && Store.historySynced(this)) return
        val c = client ?: return
        val url = Store.server(this).trimEnd('/') + "/api/history?limit=100"
        val req = Request.Builder().url(url)
            .header("Authorization", "Bearer " + Store.token(this)).build()
        c.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                Log.w(TAG, "history sync failed: ${e.message}")
            }
            override fun onResponse(call: okhttp3.Call, resp: okhttp3.Response) {
                resp.use { r ->
                    if (r.code != 200) return
                    val arr = JSONArray(r.body?.string() ?: "[]")
                    main.post {
                        // 服务端按 seq 倒序，倒序遍历后逐条头插，保证本地归档新→旧
                        for (i in arr.length() - 1 downTo 0) {
                            arr.optJSONObject(i)?.let { recordHistory(it) }
                        }
                        Store.setHistorySynced(this@NotifyService)
                        arr.optJSONObject(0)?.optLong("seq", 0)?.let {
                            Store.setLastSeq(this@NotifyService, it)
                        }
                        notifyState()
                    }
                }
            }
        })
    }

    /** 下拉刷新：重新拉取服务端最近 100 条历史归档并合并，主线程回调是否成功。 */
    fun refreshHistory(onDone: (Boolean) -> Unit) {
        val token = Store.token(this)
        if (token.isBlank()) { main.post { onDone(false) }; return }
        val url = Store.server(this).trimEnd('/') + "/api/history?limit=100"
        val req = Request.Builder().url(url)
            .header("Authorization", "Bearer $token").build()
        Net.client(this).newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                Log.w(TAG, "history refresh failed: ${e.message}")
                main.post { onDone(false) }
            }
            override fun onResponse(call: okhttp3.Call, resp: okhttp3.Response) {
                resp.use { r ->
                    if (r.code != 200) { main.post { onDone(false) }; return }
                    val arr = JSONArray(r.body?.string() ?: "[]")
                    main.post {
                        for (i in arr.length() - 1 downTo 0) {
                            arr.optJSONObject(i)?.let { recordHistory(it) }
                        }
                        Store.setHistorySynced(this@NotifyService)
                        syncMeta()
                        notifyState()
                        onDone(true)
                    }
                }
            }
        })
    }

    /** 在下一个静默开始/结束时刻重算响铃与通知渠道；仅静默开启时调度一次。 */
    private fun scheduleQuietBoundary() {
        quietBoundary?.let { main.removeCallbacks(it) }
        quietBoundary = null
        if (!Store.quietEnabled(this)) return
        val now = java.util.Calendar.getInstance()
        val next = Store.nextQuietBoundary(this, now) ?: return
        val r = Runnable { reconcile() }
        quietBoundary = r
        main.postDelayed(r, next - now.timeInMillis)
    }

    /** 执行通知按钮的 HTTP 动作（GET/POST 等），结果用 Toast 提示。 */
    private fun runHttpAction(label: String, url: String, method: String, body: String) {
        if (!(url.startsWith("http://") || url.startsWith("https://"))) return
        Thread {
            val ok = try {
                val b = Request.Builder().url(url)
                val m = method.uppercase()
                if (m == "GET") b.get()
                else b.method(m, if (body.isBlank()) "".toRequestBody(null)
                    else body.toRequestBody("application/json".toMediaType()))
                val resp = Net.client(this).newCall(b.build()).execute()
                val good = resp.isSuccessful
                resp.close()
                good
            } catch (e: Exception) {
                Log.w(TAG, "http action failed: ${e.message}")
                false
            }
            main.post {
                try {
                    Toast.makeText(this, if (ok) "已执行：$label" else "执行失败：$label", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {}
            }
        }.start()
    }

    private fun startAlarm() {
        if (alarm != null) return
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getValidRingtoneUri(this)
            alarm = if (uri != null) MediaPlayer.create(this, uri) else null
            if (alarm == null) {
                Store.setAlarmState(this, "创建失败(无可用铃声)")
                Log.w(TAG, "alarm create failed, uri=$uri")
                return
            }
            alarm?.apply {
                isLooping = true
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                start()
            }
            Store.setAlarmState(this, "响铃中")
        } catch (e: Exception) {
            Store.setAlarmState(this, "异常:${e.message}")
            Log.w(TAG, "alarm start failed: ${e.message}")
        }
    }

    private fun stopAlarm() {
        alarm?.let { try { it.stop(); it.release() } catch (_: Exception) {} }
        alarm = null
        Store.setAlarmState(this, "停止")
    }

    private fun ack(key: String, note: String = "", source: String = "") {
        val server = Store.server(this).trimEnd('/')
        val token = Store.token(this)
        if (server.isBlank() || token.isBlank()) return
        // source 必须由调用方随 Intent 传入：localAck 会先移除 active[key]，不能再依赖 active 查询
        val src = source.ifBlank { active[key]?.optString("source") ?: "test" }
        val body = JSONObject().apply {
            put("source", src)
            put("key", key)
            if (note.isNotBlank()) put("note", note)
        }.toString()
        Thread {
            try {
                val req = okhttp3.Request.Builder().url("$server/api/ack")
                    .header("Authorization", "Bearer $token")
                    .post(body.toRequestBody("application/json".toMediaType())).build()
                Net.client(this).newCall(req).execute().close()
            } catch (e: Exception) { Log.w(TAG, "ack failed: ${e.message}") }
        }.start()
    }

    private fun foregroundNotification(): android.app.Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            android.app.Notification.Builder(this, CH_INFO)
        else android.app.Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle("notifies 运行中")
            .setContentText("X notifies U")
            .setContentIntent(pi).build()
    }

    override fun onDestroy() {
        instance = null
        notifyState()
        val old = ws
        ws = null
        old?.cancel(); stopAlarm()
        reconnectHandler.removeCallbacksAndMessages(null)
        quietBoundary?.let { main.removeCallbacks(it) }
        quietBoundary = null
        try {
            getSystemService(android.net.ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(netCallback)
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
