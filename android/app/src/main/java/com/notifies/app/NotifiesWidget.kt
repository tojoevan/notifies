package com.notifies.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import org.json.JSONArray

/** 桌面小部件：显示待确认 Critical 数；点击拉起 App 进行应答（需填写说明）。 */
class NotifiesWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, awm: AppWidgetManager, ids: IntArray) {
        for (id in ids) refreshOne(context, awm, id)
    }

    companion object {
        /** 主动刷新所有小部件（Service 与 MainActivity 共用）。 */
        fun refreshAll(context: Context) {
            val awm = AppWidgetManager.getInstance(context)
            val ids = awm.getAppWidgetIds(ComponentName(context, NotifiesWidget::class.java))
            for (id in ids) refreshOne(context, awm, id)
        }

        fun refreshOne(context: Context, awm: AppWidgetManager, id: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget)
            val n = Store.criticalCount(context)
            views.setTextViewText(R.id.widget_count, n.toString())
            views.setTextColor(R.id.widget_count,
                if (n > 0) 0xFFE5484D.toInt() else 0xFF46A758.toInt())

            try {
                val arr = JSONArray(Store.events(context))
                var title = ""
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONObject(i)
                    if (e.optString("severity") == "critical") { title = e.optString("title"); break }
                }
                views.setTextViewText(R.id.widget_sub, if (title.isNotBlank()) title else "点击查看并应答")
            } catch (_: Exception) {}

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_pending", true)
            }
            val pi = PendingIntent.getActivity(
                context, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            views.setOnClickPendingIntent(R.id.widget_root, pi)
            awm.updateAppWidget(id, views)
        }
    }
}
