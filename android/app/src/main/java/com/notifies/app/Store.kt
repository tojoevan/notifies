package com.notifies.app

import android.content.Context
import org.json.JSONObject

/** Android org.json 的 optString 对 JSON null 会返回字面量 "null"；统一转成空串。 */
fun JSONObject.txt(name: String, fallback: String = ""): String {
    val v = opt(name)
    return if (v == null || v === JSONObject.NULL) fallback else v.toString()
}

/** 轻量本地状态：服务器地址 + 待确认事件 JSON + 升级计数。widget 与前台服务共享。 */
object Store {
    private const val PREF = "notifies"
    private const val K_SERVER = "server"
    private const val K_EVENTS = "events"
    private const val K_BADGE = "badge"
    private const val K_RECV = "recv"
    private const val K_ALARM = "alarm"
    private const val K_SALT = "id_salt"
    private const val K_TOKEN = "device_token"
    private const val K_USER = "user_name"
    private const val K_HISTORY = "history"
    private const val K_SEQ = "last_seq"
    private const val K_HIST_SYNCED = "hist_synced"
    private const val K_QUIET = "quiet_enabled"
    private const val K_QUIET_START = "quiet_start"
    private const val K_QUIET_END = "quiet_end"
    private const val K_QUIET_SEGMENTS = "quiet_segments"
    private const val K_QUIET_BYPASS = "quiet_bypass"
    private const val K_SUBS = "subscriptions"
    private const val K_CHANNELS = "channels_cache"
    private const val K_COLLAPSED = "collapsed_sections"
    private const val K_LEGACY_CLEAN = "legacy_channel_clean"
    private const val K_UPDATE_DIAG = "update_diag"
    private const val K_WS_DIAG = "ws_diag"

    /** Beta：默认连主站，首次安装无需手填服务器地址。 */
    private const val DEFAULT_SERVER = "https://notifies.study3d.com"

    fun server(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_SERVER, DEFAULT_SERVER) ?: DEFAULT_SERVER

    fun setServer(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(K_SERVER, url).apply()
    }

    /** 待确认事件（critical/warn）的 JSON 数组字符串 */
    fun events(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_EVENTS, "[]") ?: "[]"

    fun setEvents(ctx: Context, json: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_EVENTS, json).apply()
    }

    /** 最近已结束（ack/resolved）事件 JSON 数组（最多 100 条），供归档分页/搜索与断线回看。 */
    fun history(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_HISTORY, "[]") ?: "[]"

    fun setHistory(ctx: Context, json: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_HISTORY, json).apply()
    }

    /**
     * 以当前待确认集合为准，清理本地归档中同 (source, key) 的旧版本。
     * 服务端同一 key 重新激活时会整行覆盖旧事件（如旧测试告警被真实告警复用），
     * 若只把新事件写入待确认而不清归档，同一条事件会新旧并存。
     */
    fun pruneHistoryForActive(ctx: Context, activeJson: String) {
        val keys = HashSet<String>()
        try {
            val arr = org.json.JSONArray(activeJson)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                keys.add(o.txt("source") + "\u0000" + o.txt("key"))
            }
        } catch (_: Exception) { return }
        if (keys.isEmpty()) return
        val arr = try { org.json.JSONArray(history(ctx)) } catch (_: Exception) { return }
        val out = org.json.JSONArray()
        var changed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.txt("source") + "\u0000" + o.txt("key") in keys) {
                changed = true
                continue
            }
            out.put(o)
        }
        if (changed) setHistory(ctx, out.toString())
    }

    /** 一次性清理旧版本地缓存：消息 v1 之前收到的消息没有 channel（归到 default），统丢弃。 */
    fun cleanupLegacyMessages(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (sp.getBoolean(K_LEGACY_CLEAN, false)) return
        fun clean(raw: String): String = try {
            val arr = org.json.JSONArray(raw)
            val out = org.json.JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val ch = o.txt("channel")
                if (ch.isNotBlank() && ch != "default") out.put(o)
            }
            out.toString()
        } catch (_: Exception) { "[]" }
        sp.edit()
            .putString(K_EVENTS, clean(sp.getString(K_EVENTS, "[]") ?: "[]"))
            .putString(K_HISTORY, clean(sp.getString(K_HISTORY, "[]") ?: "[]"))
            .putBoolean(K_LEGACY_CLEAN, true)
            .apply()
    }

    /** 已处理到的事件变更序号（WS 重连带 since 补拉断线期间错过的变更）。 */
    fun lastSeq(ctx: Context): Long =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong(K_SEQ, 0L)

    fun setLastSeq(ctx: Context, seq: Long) {
        if (seq > lastSeq(ctx)) {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putLong(K_SEQ, seq).apply()
        }
    }

    /** 服务端游标回退（库重建/回滚）时归零，使下次同步重新校准。 */
    fun resetLastSeq(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putLong(K_SEQ, 0L).apply()
    }

    /** 服务端历史是否已同步过一次（新装/换机/升级后补齐全量归档，之后不再重复拉）。 */
    fun historySynced(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(K_HIST_SYNCED, false)

    fun setHistorySynced(ctx: Context, v: Boolean = true) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(K_HIST_SYNCED, v).apply()
    }

    fun quietEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(K_QUIET, false)

    /** 静默时段列表（start to end，按存储顺序；兼容旧版单时段配置）。 */
    fun quietSegments(ctx: Context): List<Pair<String, String>> {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val raw = sp.getString(K_QUIET_SEGMENTS, null)
        if (raw != null) {
            return try {
                val arr = org.json.JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val a = arr.optJSONArray(i) ?: return@mapNotNull null
                    val s = a.optString(0).trim()
                    val e = a.optString(1).trim()
                    if (quietMinutes(s) != null && quietMinutes(e) != null) s to e else null
                }
            } catch (_: Exception) { emptyList() }
        }
        val s = sp.getString(K_QUIET_START, "23:00") ?: "23:00"
        val e = sp.getString(K_QUIET_END, "07:00") ?: "07:00"
        return listOf(s to e)
    }

    /** 静默时段内是否允许 critical 穿透响铃，默认开启。 */
    fun quietBypass(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(K_QUIET_BYPASS, true)

    fun setQuiet(ctx: Context, enabled: Boolean, segments: List<Pair<String, String>>, bypass: Boolean) {
        val arr = org.json.JSONArray()
        segments.forEach { arr.put(org.json.JSONArray().put(it.first).put(it.second)) }
        val ed = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(K_QUIET, enabled)
            .putBoolean(K_QUIET_BYPASS, bypass)
            .putString(K_QUIET_SEGMENTS, arr.toString())
        segments.firstOrNull()?.let { ed.putString(K_QUIET_START, it.first).putString(K_QUIET_END, it.second) }
        ed.apply()
    }

    fun quietMinutes(hhmm: String): Int? {
        val p = hhmm.split(":")
        if (p.size != 2) return null
        val h = p[0].toIntOrNull() ?: return null
        val m = p[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    /** 是否在任一静默时段内（支持跨零点，起止相同视为全天静默）。 */
    fun inQuietHours(ctx: Context, now: java.util.Calendar = java.util.Calendar.getInstance()): Boolean {
        if (!quietEnabled(ctx)) return false
        val mins = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE)
        return quietSegments(ctx).any { (s0, e0) ->
            val s = quietMinutes(s0) ?: return@any false
            val e = quietMinutes(e0) ?: return@any false
            when {
                s == e -> true
                s < e -> mins in s until e
                else -> mins >= s || mins < e
            }
        }
    }

    /** 下一次静默开始/结束的本地时间毫秒；无有效时段或全是全天静默时返回 null。 */
    fun nextQuietBoundary(ctx: Context, now: java.util.Calendar = java.util.Calendar.getInstance()): Long? {
        val boundaries = quietSegments(ctx).flatMap { (s0, e0) ->
            val s = quietMinutes(s0) ?: return@flatMap emptyList<Int>()
            val e = quietMinutes(e0) ?: return@flatMap emptyList<Int>()
            if (s == e) emptyList() else listOf(s, e)
        }
        if (boundaries.isEmpty()) return null
        return boundaries.map { m ->
            val c = now.clone() as java.util.Calendar
            c.set(java.util.Calendar.HOUR_OF_DAY, m / 60)
            c.set(java.util.Calendar.MINUTE, m % 60)
            c.set(java.util.Calendar.SECOND, 0)
            c.set(java.util.Calendar.MILLISECOND, 0)
            if (c.timeInMillis <= now.timeInMillis) c.add(java.util.Calendar.DAY_OF_YEAR, 1)
            c.timeInMillis
        }.minOrNull()
    }

    /** 诊断：累计收到的下行消息帧数 */
    fun received(ctx: Context): Int =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(K_RECV, 0)

    fun addReceived(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        sp.edit().putInt(K_RECV, sp.getInt(K_RECV, 0) + 1).apply()
    }

    fun alarmState(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_ALARM, "未触发") ?: "未触发"

    fun setAlarmState(ctx: Context, s: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(K_ALARM, s).apply()
    }

    /** 诊断：最近一次更新检查、WS 连接的结果与失败原因（写入复制诊断文本）。 */
    fun updateDiag(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_UPDATE_DIAG, "未检查") ?: "未检查"

    fun setUpdateDiag(ctx: Context, s: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(K_UPDATE_DIAG, cleanDiag(s)).apply()
    }

    fun wsDiag(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_WS_DIAG, "未连接") ?: "未连接"

    fun setWsDiag(ctx: Context, s: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(K_WS_DIAG, cleanDiag(s)).apply()
    }

    private fun cleanDiag(s: String): String =
        s.replace('\n', ' ').replace('\r', ' ').take(160)

    /** 诊断时间统一用本地时分秒，便于与手机时间对照。 */
    fun diagTime(): String =
        java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())

    fun badge(ctx: Context): Int =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(K_BADGE, 0)

    fun setBadge(ctx: Context, n: Int) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(K_BADGE, n).apply()
    }

    /** Study3D ID 登录后换取的长效设备令牌（Bearer）。 */
    fun token(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_TOKEN, "") ?: ""

    fun userName(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_USER, "") ?: ""

    fun setAuth(ctx: Context, token: String, userName: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_TOKEN, token).putString(K_USER, userName).apply()
    }

    fun setUserName(ctx: Context, userName: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(K_USER, userName).apply()
    }

    fun clearAuth(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .remove(K_TOKEN).remove(K_USER).remove(K_HISTORY).remove(K_SEQ)
            .remove(K_HIST_SYNCED).remove(K_SUBS).remove(K_CHANNELS).remove(K_COLLAPSED).apply()
    }

    // ---------- 通道订阅（服务端账号级同步，本地缓存）与分段折叠状态 ----------

    /** 订阅表：channel -> {subscribed: Boolean, prefs: {notify, bypassQuiet}} */
    fun subscriptions(ctx: Context): org.json.JSONObject {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_SUBS, "{}") ?: "{}"
        return try { org.json.JSONObject(raw) } catch (_: Exception) { org.json.JSONObject() }
    }

    fun setSubscriptions(ctx: Context, json: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(K_SUBS, json).apply()
    }

    /** 未显式配置的通道：default 恒订阅，其余默认未订阅（消息进草稿段）。 */
    fun isSubscribed(ctx: Context, channel: String): Boolean {
        val ch = channel.ifBlank { "default" }
        if (ch == "default") return true
        val e = subscriptions(ctx).optJSONObject(ch) ?: return false
        return e.optBoolean("subscribed", true)
    }

    fun channelPref(ctx: Context, channel: String, key: String, def: Boolean): Boolean {
        val ch = channel.ifBlank { "default" }
        val p = subscriptions(ctx).optJSONObject(ch)?.optJSONObject("prefs") ?: return def
        return p.optBoolean(key, def)
    }

    fun putSubscription(ctx: Context, channel: String, subscribed: Boolean, prefs: org.json.JSONObject, label: String? = null) {
        val subs = subscriptions(ctx)
        val oldLabel = subs.optJSONObject(channel)?.txt("label").orEmpty()
        subs.put(channel, org.json.JSONObject().apply {
            put("subscribed", subscribed)
            put("prefs", org.json.JSONObject(prefs.toString()))
            put("label", label ?: oldLabel)
        })
        setSubscriptions(ctx, subs.toString())
    }

    /** 删除单个通道的订阅配置与缓存（不影响已有消息）。 */
    fun removeSubscription(ctx: Context, channel: String) {
        val subs = subscriptions(ctx)
        subs.remove(channel)
        setSubscriptions(ctx, subs.toString())
        val cache = channelCache(ctx)
        if (cache.has(channel)) {
            cache.remove(channel)
            setChannelCache(ctx, cache.toString())
        }
    }

    /** 是否属于需要提醒的通道：已订阅且未关闭该通道通知。 */
    fun isAlerting(ctx: Context, e: org.json.JSONObject): Boolean {
        val ch = e.txt("channel").ifBlank { "default" }
        return isSubscribed(ctx, ch) && channelPref(ctx, ch, "notify", true)
    }

    fun collapsed(ctx: Context, key: String, def: Boolean): Boolean {
        val arr = try {
            org.json.JSONObject(ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getString(K_COLLAPSED, "{}") ?: "{}")
        } catch (_: Exception) { org.json.JSONObject() }
        return if (arr.has(key)) arr.optBoolean(key, def) else def
    }

    fun setCollapsed(ctx: Context, key: String, value: Boolean = true) {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val arr = try { org.json.JSONObject(sp.getString(K_COLLAPSED, "{}") ?: "{}") }
        catch (_: Exception) { org.json.JSONObject() }
        arr.put(key, value)
        sp.edit().putString(K_COLLAPSED, arr.toString()).apply()
    }

    /** 一次性清空旧折叠状态，使新默认（仅最新有消息的通道展开）生效。 */
    fun resetCollapsedOnce(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (sp.getBoolean("collapsed_reset_v2", false)) return
        sp.edit().remove(K_COLLAPSED).putBoolean("collapsed_reset_v2", true).apply()
    }

    fun channelCache(ctx: Context): org.json.JSONObject {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_CHANNELS, "{}") ?: "{}"
        return try { org.json.JSONObject(raw) } catch (_: Exception) { org.json.JSONObject() }
    }

    fun setChannelCache(ctx: Context, json: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(K_CHANNELS, json).apply()
    }

    fun channelLabel(ctx: Context, channel: String): String {
        val ch = channel.ifBlank { "default" }
        val sub = subscriptions(ctx).optJSONObject(ch)?.txt("label").orEmpty()
        if (sub.isNotBlank()) return sub
        val cached = channelCache(ctx).optJSONObject(ch)?.txt("label").orEmpty()
        return cached.ifBlank { ch }
    }

    /** 通知 id 偏移：换一个 id 等于发出一条“新通知”，用于让 HyperOS 重新计入未读角标。 */    fun idSalt(ctx: Context): Int =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(K_SALT, 0)

    fun bumpIdSalt(ctx: Context): Int {
        val n = idSalt(ctx) + 1
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(K_SALT, n).apply()
        return n
    }

    /** 直接从待确认事件列表计算 critical 数（仅已订阅且开启通知的通道），避免与列表不同步。 */
    fun criticalCount(ctx: Context): Int {
        val arr = try { org.json.JSONArray(events(ctx)) } catch (_: Exception) { return 0 }
        var n = 0
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            if (e.txt("severity").trim() == "critical" && isAlerting(ctx, e)) n++
        }
        return n
    }
}
