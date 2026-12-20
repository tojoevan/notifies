package com.notifies.app

import android.content.Context

/** 轻量本地状态：服务器地址 + 待确认事件 JSON + 升级计数。widget 与前台服务共享。 */
object Store {
    private const val PREF = "notifies"
    private const val K_SERVER = "server"
    private const val K_EVENTS = "events"
    private const val K_BADGE = "badge"

    fun server(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_SERVER, "") ?: ""

    fun setServer(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(K_SERVER, url).apply()
    }

    /** 待确认事件（critical/warn）的 JSON 数组字符串 */
    fun events(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_EVENTS, "[]") ?: "[]"

    fun setEvents(ctx: Context, json: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_EVENTS, json).putInt(K_BADGE, 0).apply()
    }

    fun badge(ctx: Context): Int =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(K_BADGE, 0)

    fun setBadge(ctx: Context, n: Int) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(K_BADGE, n).apply()
    }
}
