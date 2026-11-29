package com.beike.daytally.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.beike.daytally.Repo

/**
 * 一处刷新所有桌面组件。
 *
 * 1.4.2 之前：每点一下方块都在主线程把 4 个 1×1、周视图大卡、身高大卡、体脂大卡全部重画一遍，
 * Repo.save() 里还会再刷一遍（同样的一遍跑两次）。加了体脂/多项目两张 4×2 大卡之后，
 * 这两遍的开销翻倍，连点就明显卡、数字也跟不上。
 *
 * 现在分三档：
 *  - 点方块：立刻只刷被点的那一块（毫秒级），周视图大卡 250ms 合并刷一次；
 *  - App 内改数据：整页刷新合并到后台线程，350ms 内多次改动只刷一次；
 *  - 体脂/身高：各自单独入口，互不牵连。
 * 所有绘制都在后台线程做，不再占主线程。
 */
object WidgetRefresh {

    /** 桌面方块加/减组后，通知还活着的 App 进程重绘当前页，避免“今天”页停在旧颜色 */
    const val ACTION_DATA_CHANGED = "com.beike.daytally.DATA_CHANGED"

    private val TILES = listOf(
        "push" to PushWidget::class.java,
        "horse" to HorseWidget::class.java,
        "pullup" to PullupWidget::class.java,
        "custom" to CustomWidget::class.java
    )

    private var app: Context? = null
    private val bgThread by lazy { HandlerThread("daytally-widgets").apply { start() } }
    private val bg by lazy { Handler(bgThread.looper) }
    private val main by lazy { Handler(Looper.getMainLooper()) }

    private var lastNotify = 0L
    private var notifyPending = false
    /** 大卡节流：连点时最多 400ms 刷一次，但停止连点后一定补一次最终值 */
    private var lastWeek = 0L
    private var weekPending = false

    private val notifyTask = Runnable {
        val c = app ?: return@Runnable
        notifyPending = false
        lastNotify = SystemClock.uptimeMillis()
        runCatching {
            val i = Intent(ACTION_DATA_CHANGED).setPackage(c.packageName)
            i.addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            c.sendBroadcast(i)
        }
    }

    private val refreshTask = Runnable {
        val c = app ?: return@Runnable
        doRefreshAll(c)
    }

    private val weekTask = Runnable {
        val c = app ?: return@Runnable
        weekPending = false
        lastWeek = SystemClock.uptimeMillis()
        runCatching { doRefreshWeek(c) }
    }

    private fun ctxOf(c: Context): Context {
        app?.let { return it }
        val a = c.applicationContext
        app = a
        return a
    }

    /** 桌面方块加/减组后，通知还活着的 App 进程重绘当前页（400ms 合并，连点不会疯狂重绘） */
    fun notifyApp(ctx: Context) {
        ctxOf(ctx)
        val now = SystemClock.uptimeMillis()
        if (now - lastNotify < 400L) {
            if (!notifyPending) {
                notifyPending = true
                main.postDelayed(notifyTask, 400L - (now - lastNotify))
            }
            return
        }
        main.post(notifyTask)
    }

    /**
     * 把「每组多少个」同步给桌面模块，方块上那颗浮动数字要用它显示 +12 / −11。
     * 不指定包名，桌面进程里模块动态注册的接收器才收得到。
     */
    private fun syncPer(ctx: Context, repo: Repo) {
        runCatching {
            val i = Intent("com.beike.daytally.PER_SYNC")
            listOf("push", "horse", "pullup", "custom").forEach { k ->
                i.putExtra("per_$k", repo.metric(k).per)
            }
            i.addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            ctx.sendBroadcast(i)
        }
    }

    /** 整页刷新，排到后台线程，默认 350ms 合并。App 内改数据统一走这里。 */
    fun scheduleRefreshAll(ctx: Context, delayMs: Long = 350L) {
        ctxOf(ctx)
        bg.removeCallbacks(refreshTask)
        bg.postDelayed(refreshTask, delayMs)
    }

    /** 需要尽快看到（App 打开、同步回包）：不等待合并窗口，直接排队到后台线程 */
    fun refreshAll(ctx: Context) {
        ctxOf(ctx)
        bg.removeCallbacks(refreshTask)
        bg.post(refreshTask)
    }

    /**
     * 桌面点了一组：只刷被点的 1×1 方块（立刻），周视图大卡合并到后台。
     * 体脂、身高和别的小方块都不会因为这一下重画。
     */
    fun onCountChanged(ctx: Context, key: String) {
        val c = ctxOf(ctx)
        runCatching { refreshTileNow(c, key) }
        refreshWeek(c)
        notifyApp(c)
    }

    /** 只刷新某一个 1×1 方块。调用方线程直接执行（RemoteViews 很轻，不等合并窗口） */
    fun refreshTileNow(ctx: Context, key: String) {
        val app = ctxOf(ctx)
        val cls = TILES.firstOrNull { it.first == key }?.second ?: return
        val manager = AppWidgetManager.getInstance(app) ?: return
        val ids = manager.getAppWidgetIds(ComponentName(app, cls))
        if (ids.isEmpty()) return
        val repo = Repo.get(app).also { it.ensureToday() }
        ids.forEach { id ->
            runCatching { manager.updateAppWidget(id, WidgetProvider.buildTile(app, repo, key, cls)) }
        }
    }

    /** 只刷周视图大卡（点方块时项目会切过去，需要跟着变）。400ms 节流，带首帧和收尾补刷。 */
    fun refreshWeek(ctx: Context) {
        ctxOf(ctx)
        val now = SystemClock.uptimeMillis()
        if (now - lastWeek >= 400L) {
            bg.removeCallbacks(weekTask)
            bg.post(weekTask)
            return
        }
        if (weekPending) return
        weekPending = true
        bg.postDelayed(weekTask, 400L - (now - lastWeek))
    }

    /**
     * 项目切换这一下必须立刻看到：不等 400ms 合并窗口，直接排队重画一次。
     * 只给「点方块把大卡切到当前项目」用；数字变化仍然走 refreshWeek 合并。
     */
    fun refreshWeekNow(ctx: Context) {
        ctxOf(ctx)
        bg.removeCallbacks(weekTask)
        weekPending = false
        bg.post(weekTask)
    }

    private fun doRefreshWeek(app: Context) {
        val manager = AppWidgetManager.getInstance(app) ?: return
        val repo = Repo.get(app).also { it.ensureToday() }
        manager.getAppWidgetIds(ComponentName(app, WeekWidget::class.java)).forEach { id ->
            runCatching {
                manager.updateAppWidget(id, WeekWidget.buildCard(app, repo, WeekWidget.currentKey(app)))
            }
        }
    }

    private fun doRefreshAll(app: Context) {
        runCatching {
            val repo = Repo.get(app).also { it.ensureToday() }
            val manager = AppWidgetManager.getInstance(app) ?: return
            syncPer(app, repo)

            // 4 个 1×1 方块
            TILES.forEach { (key, cls) ->
                manager.getAppWidgetIds(ComponentName(app, cls)).forEach { id ->
                    runCatching {
                        manager.updateAppWidget(id, WidgetProvider.buildTile(app, repo, key, cls))
                    }
                }
            }

            // 计数大卡
            manager.getAppWidgetIds(ComponentName(app, WeekWidget::class.java)).forEach { id ->
                runCatching {
                    manager.updateAppWidget(id, WeekWidget.buildCard(app, repo, WeekWidget.currentKey(app)))
                }
            }

            // 身高大卡
            manager.getAppWidgetIds(ComponentName(app, HeightWidget::class.java)).forEach { id ->
                runCatching { manager.updateAppWidget(id, HeightWidget.buildCard(app, repo)) }
            }

            // 体脂率大卡
            manager.getAppWidgetIds(ComponentName(app, BodyFatWidget::class.java)).forEach { id ->
                runCatching { manager.updateAppWidget(id, BodyFatWidget.buildCard(app)) }
            }
        }
    }

    fun refreshBodyFat(ctx: Context) {
        val app = ctxOf(ctx)
        bg.post {
            runCatching {
                val manager = AppWidgetManager.getInstance(app) ?: return@runCatching
                val ids = manager.getAppWidgetIds(ComponentName(app, BodyFatWidget::class.java))
                ids.forEach { id ->
                    runCatching { manager.updateAppWidget(id, BodyFatWidget.buildCard(app)) }
                }
            }
        }
    }
}
