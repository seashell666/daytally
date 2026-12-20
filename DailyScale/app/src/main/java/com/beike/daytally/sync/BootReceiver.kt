package com.beike.daytally.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.beike.daytally.widget.WidgetRefresh

/** 开机/升级后把实时同步长连接和兜底任务接回来；root 守护由 Magisk 模块自己的 service.sh 启动。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val app = context.applicationContext
                SyncPushService.start(app)
                SyncJob.schedule(app)
                WidgetRefresh.refreshAll(app)
            }
        }
    }
}
