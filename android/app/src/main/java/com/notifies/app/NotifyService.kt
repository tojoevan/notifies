package com.notifies.app

import android.app.NotificationChannel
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
import android.net.Uri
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
    private fun notifId(key: String) = key.hashCode() + Store.idSalt(this)
    private val reconnectHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannels()
        startForeground(1, foregroundNotification())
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
        if (active.isEmpty()) return
        val nm = getSystemService(NotificationManager::class.java)
        suppressRestore = true
        for (e in active.values) nm.cancel(notifId(e.getString("key")))
        Store.bumpIdSalt(this)
        for (e in active.values) {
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
            if (!force && notifId(e.getString("key")) in shown) continue
            try { showEventNotification(e) } catch (ex: Exception) { Log.e(TAG, "restore failed", ex) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ACK -> intent.getStringExtra("key")?.let {
                ack(it, intent.getStringExtra("note") ?: "")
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
        old?.cancel()
        val server = Store.server(this)
        if (server.isBlank()) { Log.w(TAG, "server 未配置，跳过连接"); return }
        val token = Store.token(this)
        if (token.isBlank()) { Log.w(TAG, "未登录，跳过连接"); return }
        val wsUrl = server.replace("http://", "ws://").replace("https://", "wss://")
            .trimEnd('/') + "/ws" + (Store.lastSeq(this).let { if (it > 0) "?since=$it" else "" })
        client = OkHttpClient.Builder().build()
        val req = Request.Builder().url(wsUrl).header("Authorization", "Bearer $token").build()
        ws = client!!.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                if (webSocket !== ws) return
                Log.i(TAG, "WS connected"); reconnect = 0
                getSystemService(NotificationManager::class.java).cancel(2)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                main.post { handleMessage(text) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                if (webSocket !== ws) return
                if (response?.code == 401 || response?.code == 403) { onAuthExpired(); return }
                Log.w(TAG, "WS failure: ${t.message}"); scheduleReconnect()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                scheduleReconnect()
            }
        })
    }

    /** 服务端拒绝令牌：停止重连、清本地登录态，并提示重新登录。 */
    private fun onAuthExpired() {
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
        val n = b.setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("notifies 登录已过期")
            .setContentText("点击打开 App 重新使用 Study3D ID 登录")
            .setContentIntent(pi).setAutoCancel(true).build()
        getSystemService(NotificationManager::class.java).notify(2, n)
    }

    private fun scheduleReconnect() {
        reconnectHandler.removeCallbacksAndMessages(null)
        val delay = minOf(500L * (1 shl minOf(reconnect, 5)), 15000L)
        reconnect++
        reconnectHandler.postDelayed({ connect() }, delay)
    }

    private fun handleMessage(text: String) {
        Store.addReceived(this)
        try {
            val msg = JSONObject(text)
            when (msg.optString("type")) {
                "snapshot" -> {
                    active.clear()
                    val arr = msg.optJSONArray("events") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONObject(i)
                        active[e.getString("key")] = e
                    }
                    // 后面还有 history 补拉时先不推进游标，等 history 处理完再推进；否则中途崩溃会漏事件
                    if (!msg.optBoolean("has_history", false)) Store.setLastSeq(this, msg.optLong("seq", 0))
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
                        if (e.optString("state") == "active") {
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
                    active[e.getString("key")] = e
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

    /** 已结束事件写入本地历史（最多 20 条，新→旧），供“最近已结束”展示与断线回看。 */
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
        while (list.size > 20) list.removeAt(list.size - 1)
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
            if (e.optString("severity") == "critical") critical++
        }
        Store.setEvents(this, arr.toString())
        Store.setBadge(this, critical)
        pruneStaleNotifications()
        Badge.setHyperOs(this, critical)
        // Critical 响铃控制：有未确认 critical 且用户未查看过才响
        if (critical > 0 && !muted) startAlarm() else stopAlarm()
        if (critical == 0) muted = false
        // 直接刷新 widget（绕开广播在后台的限制）
        val awm = AppWidgetManager.getInstance(this)
        val ids = awm.getAppWidgetIds(ComponentName(this, NotifiesWidget::class.java))
        for (id in ids) NotifiesWidget.refreshOne(this, awm, id)
    }

    /** 取消当前 active 之外的通知（换 id 偏移/历史残留），保证通知栏与角标和待确认集合一致。 */
    private fun pruneStaleNotifications() {
        val nm = getSystemService(NotificationManager::class.java)
        val keep = active.keys.map { notifId(it) }.toSet()
        for (n in nm.activeNotifications) {
            if (n.id == 1) continue // 前台常驻通知
            if (n.id !in keep) nm.cancel(n.id)
        }
    }

    private fun showEventNotification(e: JSONObject, silent: Boolean = false) {
        val sev = e.optString("severity")
        val channel = if (silent) CH_SILENT else when (sev) {
            "critical" -> CH_CRITICAL
            "warn" -> CH_WARN
            else -> CH_INFO
        }
        val title = e.optString("title")
        val body = e.optString("body")
        val esc = e.optInt("escalate", 0)
        val displayTitle = if (sev == "critical" && esc > 0) "$title  ⚠升级×$esc" else title
        val key = e.getString("key")
        val badge = active.values.count { it.optString("severity") == "critical" }

        // 确认按钮拉起 App，由用户在列表中填写说明后应答
        val ackIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_pending", true)
            putExtra("focus_key", key)
        }
        val pi = PendingIntent.getActivity(
            this, key.hashCode(), ackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        // 点击通知：配置了 click_url 则打开链接，否则打开 App 定位到该条消息
        val clickUrl = e.optString("click_url")
        val contentPi = if (clickUrl.startsWith("http://") || clickUrl.startsWith("https://")) {
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(clickUrl)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            PendingIntent.getActivity(
                this, key.hashCode() xor 0x1111, view,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        } else {
            val open = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_pending", true)
                putExtra("focus_key", key)
            }
            PendingIntent.getActivity(
                this, key.hashCode() xor 0x2222, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        // 用户手动划掉通知但消息还未确认：触发重建，保证角标只在确认后才撤销
        val delIntent = Intent(this, NotifyService::class.java).apply {
            action = ACTION_RESTORE
            putExtra("key", key)
        }
        val delPi = PendingIntent.getService(
            this, key.hashCode() xor 0x5A5A, delIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            android.app.Notification.Builder(this, channel)
        else android.app.Notification.Builder(this)

        builder.setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(displayTitle)
            .setContentText(body)
            .setNumber(badge)
            .setBadgeIconType(android.app.Notification.BADGE_ICON_SMALL)
            .setOngoing(false) // HyperOS 下 ongoing 通知不计入桌面角标，必须保持 false
            .setOnlyAlertOnce(true) // 同一条消息更新/重建只响一次，不再反复弹横幅
            .setAutoCancel(sev != "critical")
            .setDeleteIntent(delPi)
            .setContentIntent(contentPi)

        // 自定义动作按钮（最多 2 个，加上固定的「确认」共 3 个，Android 通知栏上限）
        val acts = e.optJSONArray("actions") ?: JSONArray()
        for (i in 0 until minOf(acts.length(), 2)) {
            val a = acts.optJSONObject(i) ?: continue
            val label = a.optString("label")
            val url = a.optString("url")
            if (label.isBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) continue
            val actPi = if (a.optString("action") == "http") {
                val req = Intent(this, NotifyService::class.java).apply {
                    action = ACTION_HTTP
                    putExtra("label", label)
                    putExtra("url", url)
                    putExtra("method", a.optString("method", "GET"))
                    putExtra("body", a.optString("body", ""))
                }
                PendingIntent.getService(
                    this, key.hashCode() xor (0x3000 + i), req,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            } else {
                val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                PendingIntent.getActivity(
                    this, key.hashCode() xor (0x4000 + i), view,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
            builder.addAction(android.R.drawable.ic_menu_share, label, actPi)
        }
        builder.addAction(android.R.drawable.ic_menu_save, "确认", pi)

        getSystemService(NotificationManager::class.java)
            .notify(notifId(key), builder.build())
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
                val resp = OkHttpClient().newCall(b.build()).execute()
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

    private fun ack(key: String, note: String = "") {
        val server = Store.server(this).trimEnd('/')
        val token = Store.token(this)
        if (server.isBlank() || token.isBlank()) return
        val body = JSONObject().apply {
            put("source", active[key]?.optString("source") ?: "test")
            put("key", key)
            if (note.isNotBlank()) put("note", note)
        }.toString()
        Thread {
            try {
                val req = okhttp3.Request.Builder().url("$server/api/ack")
                    .header("Authorization", "Bearer $token")
                    .post(body.toRequestBody("application/json".toMediaType())).build()
                OkHttpClient().newCall(req).execute().close()
            } catch (e: Exception) { Log.w(TAG, "ack failed: ${e.message}") }
        }.start()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        val defs = listOf(
            Triple(CH_CRITICAL, "紧急", NotificationManager.IMPORTANCE_HIGH),
            Triple(CH_WARN, "警告", NotificationManager.IMPORTANCE_DEFAULT),
            Triple(CH_INFO, "信息", NotificationManager.IMPORTANCE_LOW)
        )
        defs.forEach { (id, name, imp) ->
            val ch = NotificationChannel(id, name, imp)
            ch.setShowBadge(true)
            nm.createNotificationChannel(ch)
        }
        // 静默渠道：仅用于换 id 重建通知以恢复 HyperOS 角标，不响铃不震动不弹横幅
        val silent = NotificationChannel(CH_SILENT, "紧急（静默恢复）", NotificationManager.IMPORTANCE_DEFAULT)
        silent.setSound(null, null)
        silent.enableVibration(false)
        silent.setShowBadge(true)
        nm.createNotificationChannel(silent)
    }

    private fun foregroundNotification(): android.app.Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            android.app.Notification.Builder(this, CH_INFO)
        else android.app.Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("notifies 运行中")
            .setContentText("X notifies U")
            .setContentIntent(pi).build()
    }

    override fun onDestroy() {
        instance = null
        val old = ws
        ws = null
        old?.cancel(); stopAlarm()
        reconnectHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
