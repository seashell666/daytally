package com.beike.daytally

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import com.beike.daytally.model.Metric
import com.beike.daytally.muscle.MusclePolicy
import com.beike.daytally.sync.SyncConfig
import com.beike.daytally.sync.SyncManager
import com.beike.daytally.sync.SyncStore
import com.beike.daytally.util.C
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.random.Random

/**
 * 全局数据仓库：单例，负责项目数据、本地 JSON 持久化、所有统计与配色计算。
 * 日期按真实日历滚动，0 点之后当天自动换成新日期。
 */
class Repo private constructor(private val ctx: Context) {

    companion object {
        const val N = 30
        @Volatile private var inst: Repo? = null
        fun get(ctx: Context): Repo = inst ?: synchronized(this) {
            inst ?: Repo(ctx.applicationContext).also { inst = it }
        }
        private const val FILE = "daytally.json"
    }

    /* 旧 height 数据不再参与界面和写入；只作为隐藏历史保留，避免厘米被误当成公斤。 */
    val order = listOf("muscle", "push", "horse", "pullup", "custom")
    val metrics = LinkedHashMap<String, Metric>()
    var days: List<LocalDate> = (N - 1 downTo 0).map { LocalDate.now().minusDays(it.toLong()) }
        private set
    private var builtFor: LocalDate = LocalDate.now()
    val todayIdx = N - 1
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    /* ---------- 落盘线程（1.4.2） ----------
       旧版每点一下就在主线程整文件重写 daytally.json，还要连带刷一遍桌面组件。
       连点时主线程被磁盘 IO + 远程视图绘制塞满，数字和音效就全卡在后面。
       现在：内存改完立刻返回，120ms 内的多次改动合并成一次写盘，放在后台线程做。 */
    private val persistThread by lazy { HandlerThread("daytally-persist").apply { start() } }
    private val persist by lazy { Handler(persistThread.looper) }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val writeRunnable = Runnable { writeFile() }

    init { load() }

    /** 合并写盘：120ms 内再点，重新计时，只写最后一次 */
    fun saveSoon(delayMs: Long = 120L) {
        runCatching {
            persist.removeCallbacks(writeRunnable)
            persist.postDelayed(writeRunnable, delayMs)
        }
    }

    /**
     * 立刻把当前内存写盘，写完回调到主线程。
     * 桌面广播用它在写盘完成后才 finish()，避免进程被系统回收时丢掉刚点的这一下。
     */
    fun flushAsync(onDone: (() -> Unit)? = null) {
        runCatching {
            persist.removeCallbacks(writeRunnable)
            persist.post {
                runCatching { SyncStore.flushBlocking(ctx) }
                runCatching { writeFile() }
                if (onDone != null) main.post(onDone)
            }
        }
    }

    /**
     * 跨天后重建 30 天窗口。
     * 组件进程会长期驻留，若不重建，过了 0 点 `days` 还是昨天的，桌面日期就卡住不动。
     */
    @Synchronized
    fun ensureToday() {
        val now = LocalDate.now()
        if (now == builtFor) return
        builtFor = now
        days = (N - 1 downTo 0).map { now.minusDays(it.toLong()) }
    }

    fun dateStr(d: LocalDate) = d.format(fmt)
    fun todayStr() = dateStr(days[todayIdx])
    fun metric(key: String) = metrics[key] ?: error("unknown metric $key")

    // ---------- 默认项目 ----------
    private fun defaults(): List<Metric> {
        val empty = mutableMapOf<String, Double>()
        return listOf(
            Metric("muscle", "肌肉重量", "公斤", 1, 0, 0, 0, empty),
            Metric("push", "俯卧撑", "个", 0, 12, 10000, 32, mutableMapOf()),
            Metric("horse", "蹲马步", "分钟", 0, 11, 10000, 32, mutableMapOf()),
            Metric("pullup", "引体向上", "个", 0, 12, 10000, 32, mutableMapOf()),
            Metric("custom", "自定义", "个", 0, 10, 10000, 32, mutableMapOf())
        )
    }

    // 演示种子数据（与原型同种子同区间，验收可见完整曲线；正式发布可清空）
    private fun seed(): Map<String, List<Double?>> {
        val rnd = Random(20261116)
        fun ri(a: Int, b: Int) = rnd.nextInt(a, b + 1).toDouble()
        val push = List(N) { ri(2, 8) }
        val horse = List(N) { ri(1, 4) }
        val pullup = List(N) { ri(1, 5) }
        val custom = List(N) { ri(1, 6) }
        /* 肌肉重量只来自真实 OKOK 测量，不再灌演示曲线。 */
        return mapOf("push" to push, "horse" to horse, "pullup" to pullup,
            "custom" to custom)
    }

    // ---------- 持久化 ----------
    private fun load() {
        val file = ctx.filesDir.resolve(FILE)
        val defs = defaults()
        if (!file.exists()) {
            /* 配了同步后端时，新装 App 不再灌 30 天演示数据：先空着，首次同步从服务端拉。
               没配后端（纯本地版）保留原来的演示种子，方便看完整曲线。 */
            if (SyncConfig.enabled(ctx)) {
                defs.forEach { metrics[it.key] = it }
                writeFile()
                return
            }
            val seed = seed()
            defs.forEach { m ->
                seed[m.key]?.forEachIndexed { i, v ->
                    if (v != null) m.data[dateStr(days[i])] = v
                }
            }
            defs.forEach { metrics[it.key] = it }
            writeFile()
            return
        }
        val root = JSONObject(file.readText(Charsets.UTF_8))
        val mj = root.optJSONObject("metrics") ?: JSONObject()
        defs.forEach { d ->
            metrics[d.key] = readMetric(mj.optJSONObject(d.key), d)
        }
        /* 兼容旧版：height 字段完整保留在本地文件里，但不再进入 order、不再显示或写入。
           这样旧厘米历史不会被当成公斤画进肌肉趋势。 */
        mj.optJSONObject("height")?.let { legacy ->
            metrics["height"] = readMetric(
                legacy,
                Metric("height", "身高", "厘米", 1, 0, 0, 0, mutableMapOf())
            )
        }
    }

    private fun readMetric(j: JSONObject?, d: Metric): Metric {
        if (j == null) return d
        val data = mutableMapOf<String, Double>()
        j.optJSONObject("data")?.let { dj ->
            dj.keys().forEach { k -> runCatching { data[k] = dj.getDouble(k) } }
        }
        return d.copy(
            name = j.optString("name", d.name),
            unit = j.optString("unit", d.unit),
            per = j.optInt("per", d.per),
            goal = j.optInt("goal", d.goal),
            maxGroups = j.optInt("maxGroups", d.maxGroups),
            data = data
        )
    }

    @Synchronized
    fun save() {
        writeFile()
        /* 落盘后让桌面组件在后台合并刷新一次：App 里改了数字/名字，桌面不能停在旧值。
           1.4.2 起不再在 save() 里同步 refreshAll —— 旧版每敲一个字都重画 6 个组件。 */
        runCatching { com.beike.daytally.widget.WidgetRefresh.scheduleRefreshAll(ctx) }
    }

    /** 只写文件，不碰桌面组件。连点走这里（saveSoon / flushAsync）。 */
    @Synchronized
    private fun writeFile() {
        val root = JSONObject()
        val mj = JSONObject()
        metrics.values.forEach { m ->
            val j = JSONObject()
            j.put("name", m.name); j.put("unit", m.unit); j.put("per", m.per)
            j.put("goal", m.goal); j.put("maxGroups", m.maxGroups)
            val dj = JSONObject()
            m.data.forEach { (k, v) -> dj.put(k, v) }
            j.put("data", dj)
            mj.put(m.key, j)
        }
        root.put("metrics", mj)
        ctx.filesDir.resolve(FILE).writeText(root.toString(), Charsets.UTF_8)
    }

    // ---------- 取值与统计 ----------
    fun rawVal(m: Metric, i: Int): Double? = m.data[dateStr(days[i])]

    fun valOf(m: Metric, i: Int): Double? {
        val g = rawVal(m, i) ?: return null
        return if (m.per > 0) g * m.per else g
    }

    fun prevIndex(m: Metric, i: Int): Int {
        for (k in i - 1 downTo 0) if (rawVal(m, k) != null) return k
        return -1
    }

    fun cumTotal(m: Metric): Double {
        var s = 0.0
        for (i in 0 until N) valOf(m, i)?.let { s += it }
        return s
    }

    fun isDone(m: Metric) = m.per > 0 && cumTotal(m) >= m.goal

    fun todayRaw(m: Metric) = m.data[todayStr()] ?: 0.0

    /**
     * 固定「周二 → 周一」周期：条带第 k 格（0..6）。
     * 返回该格日期、对应数据索引、以及是否在窗口外（今天之后 / 30 天之前）。
     * k=0 恒为周二，k=6 恒为周一；到下一个周二自动重置。
     */
    fun stripSlot(k: Int): Triple<LocalDate, Int, Boolean> {
        val off = (days[todayIdx].dayOfWeek.value + 5) % 7   // 周二=0 … 周一=6
        val idx = todayIdx + (k - off)
        val date = days[todayIdx].plusDays((k - off).toLong())
        return Triple(date, idx, idx > todayIdx || idx < 0)
    }

    fun seriesColors(m: Metric): List<Int?> {
        val cs = arrayOfNulls<Int>(N)
        for (i in 0 until N) {
            val v = valOf(m, i)
            if (v == null) { cs[i] = null; continue }
            val pi = prevIndex(m, i)
            if (pi < 0) { cs[i] = C.INK_NONE; continue }
            val pv = valOf(m, pi)!!
            cs[i] = when {
                v > pv + 1e-9 -> C.INK_UP
                v < pv - 1e-9 -> C.INK_DN
                else -> cs[pi] ?: C.INK_NONE
            }
        }
        return cs.toList()
    }

    fun fmt(v: Double, dec: Int): String =
        if (dec == 0) v.toInt().toString() else String.format("%.1f", v)

    // ---------- 写操作 ----------
    /**
     * 加一组。1.4.2 的改动：
     *  - 事件只进内存队列（SyncStore.recordCounter 内部合并写盘）；
     *  - 数据只改内存，落盘交给 saveSoon() 合并到后台线程；
     *  - 桌面组件只刷被点的这一块（大卡在后台节流刷新），不再整页重画。
     * 这三步原来是同步做完的，连点时主线程全堵在这里。
     */
    fun addGroup(m: Metric) {
        var changed = false
        synchronized(this) {
            if (isDone(m)) return
            if (todayRaw(m) >= 99) return
            val day = todayStr()
            /* 先记动作再改本地值：即使随后落盘失败，服务端也还能按动作恢复；
               动作带 id，重复上传不会多算一组。 */
            SyncStore.recordCounter(ctx, m.key, day, 1)
            m.data[day] = todayRaw(m) + 1
            changed = true
        }
        if (changed) {
            saveSoon()
            com.beike.daytally.widget.WidgetRefresh.onCountChanged(ctx, m.key)
            /* 同步请求集中在这里：App 内点、桌面点都走同一处。
               SyncManager 自己有 1.8 秒合并窗口，连点 20 下也只会发一两次请求。 */
            runCatching { SyncManager.request(ctx, "counter") }
        }
    }

    fun removeGroup(m: Metric) {
        var changed = false
        synchronized(this) {
            if (todayRaw(m) <= 0) return
            val day = todayStr()
            SyncStore.recordCounter(ctx, m.key, day, -1)
            m.data[day] = todayRaw(m) - 1
            changed = true
        }
        if (changed) {
            saveSoon()
            com.beike.daytally.widget.WidgetRefresh.onCountChanged(ctx, m.key)
            runCatching { SyncManager.request(ctx, "counter") }
        }
    }

    /** 肌肉重量是“设置值”，按测量发生日记录；同步时按动作时间取最新，不和计数事件相加。 */
    @Synchronized
    fun setMuscle(value: Double, measuredAt: Long = System.currentTimeMillis()): Boolean {
        if (!MusclePolicy.isValidValue(value)) return false
        val day = MusclePolicy.dayKey(measuredAt)
        val rounded = MusclePolicy.round1(value)
        SyncStore.recordSet(ctx, MusclePolicy.METRIC, day, rounded)
        metric(MusclePolicy.METRIC).data[day] = rounded
        save()
        return true
    }

    /** 项目名称/单位/每组/目标/纵轴上限改完后记一条配置动作 */
    fun noteConfigChanged(m: Metric) {
        SyncStore.recordConfig(ctx, m)
    }

    @Synchronized
    fun resetProject(m: Metric) {
        SyncStore.recordReset(ctx, m.key)
        m.data.clear()
        save()
    }

    /** 服务端权威快照回写：配置和逐日数据整段替换，不再二次触发事件 */
    @Synchronized
    fun applyServerSnapshot(metricsJson: JSONObject) {
        order.forEach { key ->
            val j = metricsJson.optJSONObject(key) ?: return@forEach
            val m = metrics[key] ?: return@forEach
            m.name = j.optString("name", m.name).ifBlank { m.name }
            m.unit = j.optString("unit", m.unit).ifBlank { m.unit }
            m.per = j.optInt("per", m.per)
            m.goal = j.optInt("goal", m.goal)
            m.maxGroups = j.optInt("maxGroups", m.maxGroups)
            val data = mutableMapOf<String, Double>()
            j.optJSONObject("data")?.let { dj ->
                dj.keys().forEach { d ->
                    runCatching { data[d] = dj.getDouble(d) }
                }
            }
            m.data.clear()
            m.data.putAll(data)
        }
        save()
    }
}
