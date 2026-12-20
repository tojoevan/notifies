package com.notifies.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 接收 widget 的「确认全部」，转发给前台服务执行网络 ack。 */
class AckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == NotifyService.ACTION_ACK_ALL) {
            val i = Intent(context, NotifyService::class.java).apply {
                action = NotifyService.ACTION_ACK_ALL
            }
            context.startForegroundService(i)
        }
    }
}
