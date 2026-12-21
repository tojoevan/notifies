package com.notifies.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject

/** 桌面小部件：显示待确认 Critical 数与最多 3 条标题；点击拉起 App 应答。支持水平/垂直调整。 */
class NotifiesWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, awm: AppWidgetManager, ids: IntArray) {
        for (id in ids) refreshOne(context, awm, id)
    }

    companion object {
        private val LINES = intArrayOf(R.id.widget_line1, R.id.widget_line2, R.id.widget_line3)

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

            val items = mutableListOf<JSONObject>()
            try {
                val arr = JSONArray(Store.events(context))
                for (i in 0 until arr.length()) items.add(arr.getJSONObject(i))
            } catch (_: Exception) {}
            items.sortWith(compareBy(
                { if (it.optString("severity") == "critical") 0 else 1 },
                { -it.optInt("escalate", 0) }
            ))

            for (i in LINES.indices) {
                if (i < items.size) {
                    val e = items[i]
                    val tag = if (e.optString("severity") == "critical") "紧急" else "警告"
                    val esc = e.optInt("escalate", 0)
                    val text = "• [$tag] ${e.optString("title")}" +
                               (if (esc > 0) " ⚠×$esc" else "")
                    views.setTextViewText(LINES[i], text)
                    views.setViewVisibility(LINES[i], View.VISIBLE)
                } else {
                    views.setViewVisibility(LINES[i], View.GONE)
                }
            }
            views.setTextViewText(R.id.widget_sub,
                if (items.size > LINES.size) "还有 ${items.size - LINES.size} 条 · 点击查看"
                else "点击查看并应答")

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
