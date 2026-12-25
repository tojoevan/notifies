package com.notifies.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** 事件通知构建：前台服务与后台保底轮询共用同一套渠道、跳转与动作按钮。 */
object Notif {
    fun notifId(ctx: Context, key: String) = key.hashCode() + Store.idSalt(ctx)

    fun createChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val defs = listOf(
            Triple(NotifyService.CH_CRITICAL, "紧急", NotificationManager.IMPORTANCE_HIGH),
            Triple(NotifyService.CH_WARN, "警告", NotificationManager.IMPORTANCE_DEFAULT),
            Triple(NotifyService.CH_INFO, "信息", NotificationManager.IMPORTANCE_LOW)
        )
        defs.forEach { (id, name, imp) ->
            val ch = NotificationChannel(id, name, imp)
            ch.setShowBadge(true)
            nm.createNotificationChannel(ch)
        }
        // 静默渠道：仅用于换 id 重建通知以恢复 HyperOS 角标，不响铃不震动不弹横幅
        val silent = NotificationChannel(NotifyService.CH_SILENT, "紧急（静默恢复）", NotificationManager.IMPORTANCE_DEFAULT)
        silent.setSound(null, null)
        silent.enableVibration(false)
        silent.setShowBadge(true)
        nm.createNotificationChannel(silent)
    }

    fun show(ctx: Context, e: JSONObject, silent: Boolean = false, badge: Int = 0) {
        val sev = e.optString("severity")
        val channel = if (silent) NotifyService.CH_SILENT else when (sev) {
            "critical" -> NotifyService.CH_CRITICAL
            "warn" -> NotifyService.CH_WARN
            else -> NotifyService.CH_INFO
        }
        val title = e.optString("title")
        val body = e.optString("summary").ifBlank { e.optString("body") }
        val esc = e.optInt("escalate", 0)
        val displayTitle = if (sev == "critical" && esc > 0) "$title  ⚠升级×$esc" else title
        val key = e.getString("key")
        val ackRequired = e.optBoolean("ack_required", true)

        // 确认按钮拉起 App，由用户在列表中填写说明后应答
        val ackIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_pending", true)
            putExtra("focus_key", key)
        }
        val pi = PendingIntent.getActivity(
            ctx, key.hashCode(), ackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        // 点击通知：配置了 click_url 则打开链接，否则打开 App 定位到该条消息
        val clickUrl = e.optString("click_url")
        val contentPi = if (clickUrl.startsWith("http://") || clickUrl.startsWith("https://")) {
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(clickUrl)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            PendingIntent.getActivity(
                ctx, key.hashCode() xor 0x1111, view,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        } else {
            val open = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_pending", true)
                putExtra("focus_key", key)
            }
            PendingIntent.getActivity(
                ctx, key.hashCode() xor 0x2222, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        // 用户手动划掉通知但消息还未确认：触发重建，保证角标只在确认后才撤销
        val delIntent = Intent(ctx, NotifyService::class.java).apply {
            action = NotifyService.ACTION_RESTORE
            putExtra("key", key)
        }
        val delPi = PendingIntent.getService(
            ctx, key.hashCode() xor 0x5A5A, delIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(ctx, channel)
        else Notification.Builder(ctx)

        builder.setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(displayTitle)
            .setContentText(body)
            .setNumber(badge)
            .setBadgeIconType(Notification.BADGE_ICON_SMALL)
            .setOngoing(false) // HyperOS 下 ongoing 通知不计入桌面角标，必须保持 false
            .setOnlyAlertOnce(true) // 同一条消息更新/重建只响一次，不再反复弹横幅
            .setAutoCancel(sev != "critical" || !ackRequired)
            .setContentIntent(contentPi)

        // 自定义动作按钮（最多 2 个，加上固定的「确认」共 3 个，Android 通知栏上限）
        val acts = e.optJSONArray("actions") ?: JSONArray()
        var added = 0
        for (i in 0 until acts.length()) {
            if (added >= 2) break
            val a = acts.optJSONObject(i) ?: continue
            val label = a.optString("label")
            val url = a.optString("url")
            if (a.optString("action") == "ack") continue // 底部已有固定「确认」按钮
            if (label.isBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) continue
            val actPi = if (a.optString("action") == "http") {
                val req = Intent(ctx, NotifyService::class.java).apply {
                    action = NotifyService.ACTION_HTTP
                    putExtra("label", label)
                    putExtra("url", url)
                    putExtra("method", a.optString("method", "GET"))
                    putExtra("body", a.optString("body", ""))
                }
                PendingIntent.getService(
                    ctx, key.hashCode() xor (0x3000 + i), req,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            } else {
                val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                PendingIntent.getActivity(
                    ctx, key.hashCode() xor (0x4000 + i), view,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
            builder.addAction(android.R.drawable.ic_menu_share, label, actPi)
            added++
        }
        if (ackRequired) {
            builder.setDeleteIntent(delPi)
            builder.addAction(android.R.drawable.ic_menu_save, "确认", pi)
        }

        ctx.getSystemService(NotificationManager::class.java)
            .notify(notifId(ctx, key), builder.build())
    }
}
