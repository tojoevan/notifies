package com.notifies.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import org.json.JSONArray

/** 桌面小部件：显示待确认 Critical 数；点击触发「确认全部」。 */
class NotifiesWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, awm: AppWidgetManager, ids: IntArray) {
        for (id in ids) refreshOne(context, awm, id)
    }

    companion object {
        fun refreshOne(context: Context, awm: AppWidgetManager, id: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget)
            val n = Store.badge(context)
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
                views.setTextViewText(R.id.widget_sub, if (title.isNotBlank()) title else "点击确认全部")
            } catch (_: Exception) {}

            val ackIntent = Intent(context, AckReceiver::class.java).apply {
                action = NotifyService.ACTION_ACK_ALL
            }
            val pi = PendingIntent.getBroadcast(
                context, 0, ackIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            views.setOnClickPendingIntent(R.id.widget_root, pi)
            awm.updateAppWidget(id, views)
        }
    }
}
