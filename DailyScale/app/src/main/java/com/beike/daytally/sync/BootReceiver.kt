package com.beike.daytally.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.beike.daytally.widget.WidgetRefresh

/** 开机/升级后把实时同步长连接、root 守护和兜底任务都接回来。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val app = context.applicationContext
                SyncPushService.start(app)
                RootKeepAlive.ensure(app)
                SyncJob.schedule(app)
                WidgetRefresh.refreshAll(app)
            }
        }
    }
}
