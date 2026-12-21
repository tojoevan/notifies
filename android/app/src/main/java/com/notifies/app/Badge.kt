package com.notifies.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent

/** 小米/澎湃 OS 桌面角标：除标准 setNumber 外，再发一条 UNREAD_CHANGED 广播。 */
object Badge {
    fun setHyperOs(ctx: Context, count: Int) {
        try {
            val cm = ComponentName(ctx.packageName, MainActivity::class.java.name)
            val i = Intent("android.intent.action.UNREAD_CHANGED").apply {
                putExtra("component", cm)
                putExtra("unread_number", count)
            }
            ctx.sendBroadcast(i)
        } catch (_: Exception) {}
    }
}
