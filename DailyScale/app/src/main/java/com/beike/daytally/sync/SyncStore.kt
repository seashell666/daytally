package com.beike.daytally.sync

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import com.beike.daytally.model.Metric
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * 同步事件队列。
 *
 * 计数类项目不能只同步“今天的总数”——两台手机各自加了几组，如果只拿最新总数覆盖，
 * 另一台的增量就丢了。这里把每次加/减/改都记成一条带时间的动作，服务端按动作求和；
 * 事件 id 保证同一条动作重复上传也只算一次。
 */
object SyncStore {

    private const val PREFS = "ds_sync"
    private const val K_CLIENT = "client_id"
    private const val K_SEQ = "seq"
    private const val K_INIT = "initialized"
    private const val K_LAST = "last_sync"
    private const val K_OK = "last_ok"
    private const val K_ERR = "last_error"
    private const val FILE = "sync_events.json"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /* ---------- 事件队列（1.4.2） ----------
       旧版每点一下：读整个 sync_events.json → 追加 → 整文件回写，还同步触发一次网络同步。
       连点时每一下都在主线程做一次文件读写，后面全堵住。
       现在：队列常驻内存，追加只动内存；150ms 内的多次追加合并成一次写盘，放后台线程。 */
    private var queue: JSONArray? = null
    private var dirty = false
    private var app: Context? = null
    private val ioThread by lazy { HandlerThread("daytally-events").apply { start() } }
    private val io by lazy { Handler(ioThread.looper) }
    private val flushTask = Runnable { flushNow() }

    private fun appOf(c: Context): Context {
        app?.let { return it }
        val a = c.applicationContext
        app = a
        return a
    }

    @Synchronized
    private fun queueOf(c: Context): JSONArray {
        queue?.let { return it }
        val q = readQueue(c)
        queue = q
        return q
    }

    private fun scheduleFlush() {
        io.removeCallbacks(flushTask)
        io.postDelayed(flushTask, 150L)
    }

    private fun flushNow() {
        val c = app ?: return
        val copy = JSONArray()
        synchronized(this) {
            if (!dirty) return
            val q = queue ?: return
            for (i in 0 until q.length()) q.optJSONObject(i)?.let { copy.put(it) }
            dirty = false
        }
        writeQueue(c, copy)
    }

    /** 立刻把事件队列写盘（桌面广播结束时用，避免进程被回收丢事件）。set 事件很少，允许主线程同步写一次。 */
    fun flushBlocking(c: Context) {
        appOf(c)
        flushNow()
    }

    data class LastResult(val ok: Boolean?, val error: String?)

    fun lastResult(c: Context): LastResult {
        val p = prefs(c)
        val ok = if (p.contains(K_OK)) p.getBoolean(K_OK, false) else {
            /* 兼容 1.2.10 只有“上次成功时间”的旧记录 */
            if (p.getLong(K_LAST, 0L) > 0L) true else null
        }
        return LastResult(ok, p.getString(K_ERR, null))
    }

    fun setLastResult(c: Context, ok: Boolean, error: String?) {
        prefs(c).edit()
            .putBoolean(K_OK, ok)
            .putString(K_ERR, error?.takeIf { it.isNotBlank() })
            .apply()
    }

    fun clearLastResult(c: Context) {
        prefs(c).edit().remove(K_OK).remove(K_ERR).remove(K_LAST).apply()
    }

    /** 换了一个服务端：上次同步时间和结果属于旧地址，不能拿来显示“已连接”。 */
    fun resetForServerChange(c: Context) {
        prefs(c).edit()
            .putBoolean(K_INIT, false)
            .remove(K_LAST)
            .remove(K_OK)
            .remove(K_ERR)
            .apply()
    }

    fun clientId(c: Context): String {
        val p = prefs(c)
        val old = p.getString(K_CLIENT, null)
        if (!old.isNullOrBlank()) return old
        val id = UUID.randomUUID().toString()
        p.edit().putString(K_CLIENT, id).apply()
        return id
    }

    fun isInitialized(c: Context): Boolean = prefs(c).getBoolean(K_INIT, false)

    fun setInitialized(c: Context, v: Boolean) {
        prefs(c).edit().putBoolean(K_INIT, v).apply()
    }

    fun lastSyncAt(c: Context): Long = prefs(c).getLong(K_LAST, 0L)

    fun setLastSyncAt(c: Context, at: Long) {
        prefs(c).edit().putLong(K_LAST, at).apply()
    }

    fun recordCounter(c: Context, metric: String, day: String, delta: Int) {
        if (!SyncConfig.enabled(c)) return
        val e = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("seq", nextSeq(c))
            .put("metric", metric)
            .put("day", day)
            .put("kind", if (delta >= 0) "add" else "remove")
            .put("delta", if (delta >= 0) 1 else -1)
            .put("occurredAt", System.currentTimeMillis())
        append(c, e)
        /* 1.4.2：这里不再每次触发同步。桌面组件点击路径会在广播结束时请求一次，
           由 SyncManager 自己的 1.8 秒窗口合并；连点时网络请求不会排队。 */
    }

    fun recordSet(c: Context, metric: String, day: String, value: Double) {
        if (!SyncConfig.enabled(c)) return
        val e = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("seq", nextSeq(c))
            .put("metric", metric)
            .put("day", day)
            .put("kind", "set")
            .put("value", value)
            .put("occurredAt", System.currentTimeMillis())
        append(c, e)
        /* 设置值不是连点高频路径，但必须扛得住进程被杀：
           OKOK 结果广播结束后日刻进程可能马上被回收，150ms 的合并写盘来不及落文件，
           下一次同步就会把这条当天数据当成“本地多余”擦掉。这里立刻把队列写盘。 */
        flushBlocking(c)
        SyncManager.request(c, "set")
    }

    fun recordConfig(c: Context, m: Metric) {
        if (!SyncConfig.enabled(c)) return
        val cfg = JSONObject()
            .put("name", m.name)
            .put("unit", m.unit)
            .put("per", m.per)
            .put("goal", m.goal)
            .put("maxGroups", m.maxGroups)
        val e = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("seq", nextSeq(c))
            .put("metric", m.key)
            .put("kind", "config")
            .put("config", cfg)
            .put("occurredAt", System.currentTimeMillis())
        append(c, e)
        SyncManager.request(c, "config")
    }

    fun recordReset(c: Context, metric: String) {
        if (!SyncConfig.enabled(c)) return
        val e = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("seq", nextSeq(c))
            .put("metric", metric)
            .put("kind", "reset")
            .put("occurredAt", System.currentTimeMillis())
        append(c, e)
        SyncManager.request(c, "reset")
    }

    /** 待上传事件：直接从内存队列拷一份（比每次读文件快，也不会漏掉刚点的那一下） */
    fun pending(c: Context): JSONArray {
        val out = JSONArray()
        synchronized(this) {
            val q = queueOf(c)
            for (i in 0 until q.length()) q.optJSONObject(i)?.let { out.put(it) }
        }
        return out
    }

    /** 生成整库快照：只用于“服务端还是空库”的第一次播种，平时不参与覆盖 */
    fun snapshot(repo: com.beike.daytally.Repo): JSONObject {
        val metrics = JSONObject()
        repo.order.forEach { key ->
            val m = repo.metric(key)
            val data = JSONObject()
            m.data.forEach { (day, value) -> data.put(day, value) }
            metrics.put(
                key,
                JSONObject()
                    .put("name", m.name)
                    .put("unit", m.unit)
                    .put("per", m.per)
                    .put("goal", m.goal)
                    .put("maxGroups", m.maxGroups)
                    .put("data", data)
            )
        }
        return JSONObject().put("metrics", metrics)
    }

    /** 把服务端已经收下的事件从队列删掉；只删这次实际发出去的 id，不误删请求期间新产生的 */
    fun ack(c: Context, ids: List<String>) {
        if (ids.isEmpty()) return
        val accept = ids.toHashSet()
        synchronized(this) {
            val old = queueOf(c)
            val out = JSONArray()
            for (i in 0 until old.length()) {
                val e = old.optJSONObject(i) ?: continue
                if (e.optString("id") !in accept) out.put(e)
            }
            queue = out
            dirty = true
        }
        io.post(flushTask)
    }

    private fun nextSeq(c: Context): Int {
        val p = prefs(c)
        val n = p.getInt(K_SEQ, 0) + 1
        p.edit().putInt(K_SEQ, n).apply()
        return n
    }

    @Synchronized
    private fun append(c: Context, e: JSONObject) {
        appOf(c)
        queueOf(c).put(e)
        dirty = true
        scheduleFlush()
    }

    @Synchronized
    private fun readQueue(c: Context): JSONArray {
        val f = c.filesDir.resolve(FILE)
        if (!f.exists()) return JSONArray()
        return runCatching { JSONArray(f.readText(Charsets.UTF_8)) }.getOrElse { JSONArray() }
    }

    @Synchronized
    private fun writeQueue(c: Context, q: JSONArray) {
        val f = c.filesDir.resolve(FILE)
        val tmp = File(f.parentFile, "$FILE.tmp")
        runCatching {
            tmp.writeText(q.toString(), Charsets.UTF_8)
            if (f.exists()) f.delete()
            if (!tmp.renameTo(f)) {
                f.writeText(q.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { android.util.Log.w("DayTallySync", "write event queue failed", it) }
    }
}
