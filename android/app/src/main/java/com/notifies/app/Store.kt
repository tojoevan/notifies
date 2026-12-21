package com.notifies.app

import android.content.Context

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

    /** 最近已结束（ack/resolved）事件 JSON 数组（最多 20 条），供“最近已结束”与断线回看。 */
    fun history(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_HISTORY, "[]") ?: "[]"

    fun setHistory(ctx: Context, json: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_HISTORY, json).apply()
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
            .remove(K_TOKEN).remove(K_USER).remove(K_HISTORY).remove(K_SEQ).apply()
    }

    /** 通知 id 偏移：换一个 id 等于发出一条“新通知”，用于让 HyperOS 重新计入未读角标。 */
    fun idSalt(ctx: Context): Int =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(K_SALT, 0)

    fun bumpIdSalt(ctx: Context): Int {
        val n = idSalt(ctx) + 1
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(K_SALT, n).apply()
        return n
    }

    /** 直接从待确认事件列表计算 critical 数，避免单独存数的角标与列表不同步。 */
    fun criticalCount(ctx: Context): Int {
        val arr = try { org.json.JSONArray(events(ctx)) } catch (_: Exception) { return 0 }
        var n = 0
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            if (e.optString("severity").trim() == "critical") n++
        }
        return n
    }
}
