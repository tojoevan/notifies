package com.notifies.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机后若已配置服务器则自动启动服务。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED &&
            Store.server(context).isNotBlank() && Store.token(context).isNotBlank()) {
            NotifyService.start(context)
        }
    }
}
