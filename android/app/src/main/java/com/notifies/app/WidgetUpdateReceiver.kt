package com.notifies.app

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/** 静态注册：接收前台服务的状态更新广播，刷新所有 notifies 小部件。 */
class WidgetUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != NotifyService.BROADCAST_STATE) return
        val awm = AppWidgetManager.getInstance(context)
        val ids = awm.getAppWidgetIds(ComponentName(context, NotifiesWidget::class.java))
        for (id in ids) NotifiesWidget.refreshOne(context, awm, id)
    }
}
