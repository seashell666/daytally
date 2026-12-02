package com.beike.daytally.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.widget.RemoteViews
import com.beike.daytally.MainActivity
import com.beike.daytally.R
import com.beike.daytally.Repo
import com.beike.daytally.Sound
import com.beike.daytally.sync.SyncPushService
import com.beike.daytally.util.C
import com.beike.daytally.util.Ui
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 1×1 桌面方块组件。每个计数项目一个子类 receiver，绑定固定 key。
 * 点圆环：广播加一组；点卡片：打开 App 对应趋势页。
 */
open class WidgetProvider(private val key: String) : AppWidgetProvider() {

    companion object {
        const val ACTION_ADD = "com.beike.daytally.WIDGET_ADD"
        const val ACTION_REMOVE = "com.beike.daytally.WIDGET_REMOVE"
        const val EXTRA_KEY = "metric_key"
        private const val TAP_VIBRATE_MS = 36L
        private const val TAP_VIBRATE_AMPLITUDE = 255
        private const val HOLD_VIBRATE_MS = 20L
        private const val HOLD_VIBRATE_AMPLITUDE = 200
        private const val EXTRA_PAGE = "page"
        private const val EXTRA_METRIC = "metric"
        /** 广播的兜底收尾定时器：复用同一个，别为每次点击 new 一个 Handler */
        private val MAIN = Handler(Looper.getMainLooper())
        private val STEP_RES = intArrayOf(
            R.drawable.bg_step_0, R.drawable.bg_step_1, R.drawable.bg_step_2, R.drawable.bg_step_3,
            R.drawable.bg_step_4, R.drawable.bg_step_5, R.drawable.bg_step_6, R.drawable.bg_step_7
        )

        /** 生成方块组件的 RemoteViews（桌面刷新与 App 内预览共用同一套渲染） */
        fun buildTile(
            context: Context,
            repo: Repo,
            key: String,
            target: Class<*> = PushWidget::class.java
        ): RemoteViews {
            val m = repo.metric(key)
            val groups = repo.todayRaw(m).toInt()
            val done = repo.isDone(m)
            val idx = minOf(groups, 7)
            val fgIdx = if (groups == 1) 0 else idx
            val fg = if (done) Color.WHITE else C.FG_WHITE[fgIdx]
            val cum = repo.cumTotal(m)
            val progress = if (m.goal > 0) (cum / m.goal).toFloat().coerceIn(0f, 1f) else 0f

            val views = RemoteViews(context.packageName, R.layout.widget_tile)

            if (done) {
                views.setInt(R.id.tile_root, "setBackgroundResource", R.drawable.bg_gold_v)
            } else {
                views.setInt(R.id.tile_root, "setBackgroundResource", STEP_RES[idx])
            }

            val size = RingBitmap.defaultSize(context)
            views.setImageViewBitmap(
                R.id.widget_ring,
                RingBitmap.draw(size, progress, fg, 0x3DFFFFFF)
            )
            views.setTextViewText(R.id.widget_cnt, groups.toString())
            views.setTextColor(R.id.widget_cnt, fg)
            views.setTextViewText(R.id.widget_lbl, m.name)
            views.setTextColor(R.id.widget_lbl, fg)

            // 点圆环：加一组
            val addIntent = Intent(context, target).apply {
                action = ACTION_ADD
                putExtra(EXTRA_KEY, key)
                setPackage(context.packageName)
            }
            val addPi = PendingIntent.getBroadcast(
                context, key.hashCode(), addIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_ring, addPi)
            /* 用户经常直接点数字或「俯卧撑」这三个字。只给圆环挂点击时，点字会落到
               整张卡片的「打开 App」上，看起来就像点了没反应。把数字和名称也挂成
               加组，和圆环完全同一套反馈；卡片边缘留白仍然打开趋势页。 */
            views.setOnClickPendingIntent(R.id.widget_cnt, addPi)
            views.setOnClickPendingIntent(R.id.widget_lbl, addPi)

            // 点卡片：进 App 趋势页
            val openIntent = Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_PAGE, "trend")
                putExtra(EXTRA_METRIC, key)
                setPackage(context.packageName)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openPi = PendingIntent.getActivity(
                context, 1000 + key.hashCode(), openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.tile_root, openPi)
            return views
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_ADD -> handleTap(context, intent, add = true)
            ACTION_REMOVE -> handleTap(context, intent, add = false)
        }
    }

    /**
     * 1.4.2 的点击处理顺序（旧版是反的，所以连点时音效/震动总是最后一个到）：
     *  1. 先震、先响 —— 不碰数据、不画组件，用户手指刚抬起就有反馈；
     *  2. 数据只改内存，桌面只刷被点的这一块；
     *  3. 写盘合并到后台（120ms），写完才让系统回收这次广播；
     *  4. 网络同步交给 SyncManager 的 1.8 秒合并窗口，不再每点一次发一个请求。
     * 旧版在这里同步做了：整文件写两次、所有组件重画两遍、还立刻发一次同步。
     */
    private fun handleTap(context: Context, intent: Intent, add: Boolean) {
        val t0 = SystemClock.uptimeMillis()
        val k = intent.getStringExtra(EXTRA_KEY) ?: key

        /* 1. 反馈先走：震动 + 音效都不依赖后面的数据和绘制 */
        runCatching {
            vibrate(
                context,
                if (add) TAP_VIBRATE_MS else HOLD_VIBRATE_MS,
                if (add) TAP_VIBRATE_AMPLITUDE else HOLD_VIBRATE_AMPLITUDE
            )
        }
        runCatching {
            /* 桌面这条路径由上面统一发震，音效就不再自带 12ms，避免一次点击震两下 */
            if (add) Sound.get(context).add(withHaptic = false) else Sound.get(context).remove()
        }
        val fxDone = SystemClock.uptimeMillis()

        val pending = goAsync()
        val repo = Repo.get(context).also { it.ensureToday() }
        /* 用户刚点了方块，是一次明确的用户操作：顺手把被系统清掉的实时同步服务
           拉回来。服务已经在跑时 start() 只会重复走一次 onStartCommand，不会开
           第二条 SSE；系统若因后台限制拒绝，start() 内部会静默记日志，不影响
           这次加组和一次性同步。 */
        runCatching { SyncPushService.start(context.applicationContext) }
        val m = runCatching { repo.metric(k) }.getOrNull()

        /* 1.4.4：先切项目，再改数据。
           旧顺序是 addGroup 内部先刷大卡、之后才 setCurrentKey，大卡会先按旧项目画一次，
           再被 400ms 节流挡住，切页最多慢 400ms。切页必须立即，数字变化可以等合并窗口。 */
        val switched = WeekWidget.currentKey(context) != k
        if (switched) WeekWidget.setCurrentKey(context, k)

        if (m != null) {
            if (add) repo.addGroup(m) else repo.removeGroup(m)
        }
        /* 项目变化绕开 400ms 节流，立即重画一次大卡；数字变化仍走原来的合并窗口 */
        if (switched) WidgetRefresh.refreshWeekNow(context)


        /* 3. 本地写盘完成后结束广播（另加 1.5s 兜底，避免任何异常场景把广播挂住） */
        val done = AtomicBoolean(false)
        val finish = {
            if (done.compareAndSet(false, true)) runCatching { pending.finish() }
        }
        repo.flushAsync { finish() }
        MAIN.postDelayed({ finish() }, 1500L)

        Log.i(
            "DTPERF",
            "${if (add) "add" else "remove"} key=$k fx=${fxDone - t0}ms handler=${SystemClock.uptimeMillis() - t0}ms"
        )
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val repo = Repo.get(context).also { it.ensureToday() }
        ids.forEach { render(context, manager, repo, it) }
    }

    private fun render(context: Context, manager: AppWidgetManager, repo: Repo, id: Int) {
        manager.updateAppWidget(id, buildTile(context, repo, key, javaClass))
    }

    /**
     * 桌面反馈震动。单击加组用 36ms + 最大振幅，比旧版 12ms 默认振幅明显得多；
     * 户外/口袋里也能感觉到，同时不会像长震动那样拖沓。
     *
     * Android 13 会把后台 App 的 USAGE_TOUCH 震动标成 ignored_background 直接丢掉，
     * 所以这里显式用 USAGE_ALARM（系统允许后台响的类别）来保证这条路真的震；
     * 真机 dumpsys 已确认 36ms、振幅 255、status=finished。
     */
    private fun vibrate(context: Context, ms: Long, amplitude: Int) {
        runCatching {
            val vib: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                    ?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (!vib.hasVibrator()) return
            val amp = if (vib.hasAmplitudeControl()) amplitude else VibrationEffect.DEFAULT_AMPLITUDE
            val effect = VibrationEffect.createOneShot(ms, amp)
            if (Build.VERSION.SDK_INT >= 31) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_ALARM)
                    .build()
                vib.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(effect)
            }
        }
    }
}

class PushWidget : WidgetProvider("push")
class HorseWidget : WidgetProvider("horse")
class PullupWidget : WidgetProvider("pullup")
class CustomWidget : WidgetProvider("custom")
