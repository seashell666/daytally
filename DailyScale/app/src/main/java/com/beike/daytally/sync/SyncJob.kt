package com.beike.daytally.sync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * 非 root 场景的兜底：每 15 分钟让系统把同步服务检查一次。
 * 被 force-stop 后 JobScheduler 也会被取消，所以它不能替代 root 守护，
 * 只用于普通系统限制/进程被普通回收后的自愈。
 * 这里不再调用 RootKeepAlive.ensure：后台任务请求 root 会让 Magisk 后台弹授权提示。
 */
class SyncJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        SyncPushService.start(this)
        SyncManager.request(this, "job_scheduler")
        jobFinished(params, false)
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}

object SyncJob {
    private const val TAG = "DayTallyJob"
    private const val JOB_ID = 4711

    fun schedule(context: Context) {
        val app = context.applicationContext
        val js = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        runCatching {
            if (js.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(app, SyncJobService::class.java))
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build()
            js.schedule(info)
        }.onFailure { Log.w(TAG, "schedule failed", it) }
    }
}
