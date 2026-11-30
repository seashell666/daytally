package com.beike.daytally.sync

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.beike.daytally.BuildConfig
import com.beike.daytally.Repo
import com.beike.daytally.bodyfat.BodyFatRecord
import com.beike.daytally.bodyfat.BodyFatStore
import com.beike.daytally.muscle.MusclePolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 局域网同步总入口。
 *
 * 触发：App 打开、Wi-Fi 重新连上、每次本地改动后（1.8 秒合并成一次请求）。
 * 语义：先把本地动作推给服务端，服务端按动作时间/事件 id 合并，再把权威快照回写本机。
 * 地址和 Token 从设置页运行时读取，不再依赖编译时注入。
 */
object SyncManager {

    const val ACTION_SYNCED = "com.beike.daytally.SYNCED"
    const val ACTION_SYNC_STATE = "com.beike.daytally.SYNC_STATE"
    private const val TAG = "DayTallySync"
    private const val MIN_GAP_MS = 1800L

    private val lock = Any()
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "daytally-sync").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    private var running = false
    private var scheduled = false
    private var pendingAgain = false
    private var pendingUrgent = false
    private var lastStart = 0L
    private val waiters = ArrayList<() -> Unit>()

    /**
     * 请求一次同步。onDone 只用于桌面组件 receiver 的 goAsync 生命周期：
     * 网络请求结束后才让系统回收这次广播，避免进程在回包前被杀掉。
     * urgent=true 用于桌面组件点击：这是用户刚做的一次动作，不能被 1.8 秒合并窗口拖住。
     */
    fun request(c: Context, reason: String, onDone: (() -> Unit)? = null, urgent: Boolean = false) {
        val app = c.applicationContext
        val cfg = SyncConfig.endpoint(app) ?: run {
            onDone?.invoke()
            return
        }
        if (!cfg.enabled) {
            onDone?.invoke()
            return
        }
        if (!SyncNetwork.isOnWifi(app)) {
            onDone?.invoke()
            return
        }

        synchronized(lock) {
            if (onDone != null) waiters.add(onDone)
            if (running || scheduled) {
                pendingAgain = true
                if (urgent) pendingUrgent = true
                return
            }
            val now = SystemClock.elapsedRealtime()
            val wait = if (urgent) 0L else (MIN_GAP_MS - (now - lastStart)).coerceAtLeast(0L)
            if (wait == 0L) {
                start(app, reason)
            } else {
                scheduled = true
                main.postDelayed({
                    synchronized(lock) {
                        scheduled = false
                        if (running) {
                            pendingAgain = true
                            if (urgent) pendingUrgent = true
                        } else {
                            start(app, reason)
                        }
                    }
                }, wait)
            }
        }
    }

    private fun start(app: Context, reason: String) {
        /* 排队期间用户可能已经改了地址/Token，真正开始时再读一次当前配置 */
        val cfg = SyncConfig.endpoint(app)
        if (cfg == null || !cfg.enabled) {
            synchronized(lock) {
                running = false
                drainWaiters()
            }
            return
        }
        running = true
        lastStart = SystemClock.elapsedRealtime()
        io.execute { doSync(app, reason, cfg) }
    }

    private fun drainWaiters(): List<() -> Unit> {
        val out = ArrayList<() -> Unit>(waiters)
        waiters.clear()
        return out
    }

    private fun finish(
        app: Context,
        ok: Boolean,
        reason: String,
        error: String?,
        cfg: SyncConfig.Endpoint
    ) {
        Log.i(TAG, "sync $reason ${if (ok) "ok" else "failed"}: ${error.orEmpty()}")
        /* 只有地址/Token 还是同一套时才写结果；换了服务器，旧响应不能污染新状态 */
        if (SyncConfig.same(app, cfg)) {
            SyncStore.setLastResult(app, ok, error)
        }
        val action = if (ok) ACTION_SYNCED else ACTION_SYNC_STATE
        runCatching {
            app.sendBroadcast(
                Intent(action).setPackage(app.packageName)
                    .putExtra("ok", ok)
                    .putExtra("error", error.orEmpty())
            )
        }
        val callbacks: List<() -> Unit>
        var followupUrgent = false
        synchronized(lock) {
            running = false
            callbacks = drainWaiters()
            if (pendingAgain) {
                pendingAgain = false
                followupUrgent = pendingUrgent
                pendingUrgent = false
                request(app, "followup", urgent = followupUrgent)
            }
        }
        callbacks.forEach { runCatching { it() } }
    }

    private fun doSync(ctx: Context, reason: String, cfg: SyncConfig.Endpoint) {
        try {
            val repo = Repo.get(ctx).also { it.ensureToday() }
            val clientId = SyncStore.clientId(ctx)
            val sentIds = ArrayList<String>()
            val sentById = HashMap<String, JSONObject>()
            val body: JSONObject = synchronized(repo) {
                val pending = SyncStore.pending(ctx)
                for (i in 0 until pending.length()) {
                    val e = pending.optJSONObject(i) ?: continue
                    val id = e.optString("id").takeIf { it.isNotBlank() } ?: continue
                    sentIds.add(id)
                    sentById[id] = e
                }
                JSONObject()
                    .put("clientId", clientId)
                    .put("deviceName", Build.MODEL ?: "android")
                    .put("appVersion", BuildConfig.VERSION_NAME)
                    .put("reason", reason)
                    .put("seed", true)
                    .put("snapshot", SyncStore.snapshot(repo))
                    .put("events", pending)
                    // 旧服务端会忽略这两个顶层字段：不会让原来的五项目同步失败。
                    .put("bodyFatRecords", BodyFatStore.outboxJson(ctx))
                    .put("bodyFatSnapshot", BodyFatStore.snapshotJson(ctx))
            }

            val resp = post(cfg, body)
            val seeded = resp.optBoolean("seeded", false)
            val ackedRaw = if (seeded) {
                sentIds
            } else {
                val list = jsonList(resp.optJSONArray("acked"))
                if (list.isEmpty()) sentIds else list
            }
            val metrics = resp.optJSONObject("metrics")
            /* 服务端说“收下了”不等于快照里已经有这一天。set 事件只在快照真看到
               同一天、同一数值后才销账；否则继续留在队列里重发，避免旧快照擦掉当天值。 */
            val acked = ackedRaw.filter { id ->
                val e = sentById[id] ?: return@filter true
                if (e.optString("kind") != "set") return@filter true
                val key = e.optString("metric")
                val day = e.optString("day")
                val value = e.optDouble("value", Double.NaN)
                val d = metrics?.optJSONObject(key)?.optJSONObject("data")
                d != null && d.has(day) &&
                    runCatching { kotlin.math.abs(d.getDouble(day) - value) < 0.05 }
                        .getOrDefault(false)
            }
            val bodyFatSupported = resp.has("bodyFatRecords")
            val bodyFatRemote = if (bodyFatSupported) {
                parseBodyFatRecords(resp.optJSONArray("bodyFatRecords"))
            } else {
                emptyList()
            }
            val bodyFatClearAt = resp.optLong("bodyFatClearAt", 0L)

            main.post {
                if (!SyncConfig.same(ctx, cfg)) {
                    finish(ctx, false, reason, "同步配置已更换", cfg)
                    return@post
                }
                runCatching {
                    if (metrics != null) {
                        repo.applyServerSnapshot(metrics)
                        /* 服务端快照可能是这次请求发出前生成的：里面还没有刚测完的当天肌肉值。
                           此时本地还有未 ack 的 set 事件，不能让它被旧快照擦掉；
                           只补“服务端完全没有这一天”的缺口，服务端已有值仍以服务端为准。 */
                        restorePendingMuscleSets(ctx, repo)
                    }
                    if (bodyFatSupported) {
                        BodyFatStore.applyServer(ctx, bodyFatRemote, bodyFatClearAt)
                    }
                    SyncStore.ack(ctx, acked)
                    SyncStore.setInitialized(ctx, true)
                    SyncStore.setLastSyncAt(ctx, System.currentTimeMillis())
                    /* App 没打开时也要让桌面组件吃到这次拉取到的数据 */
                    com.beike.daytally.widget.WidgetRefresh.refreshAll(ctx)
                }.onFailure { Log.w(TAG, "apply snapshot failed", it) }
                finish(ctx, true, reason, null, cfg)
            }
        } catch (e: Exception) {
            Log.w(TAG, "sync failed: ${e.message}", e)
            finish(ctx, false, reason, e.message ?: "连接失败", cfg)
        }
    }

    /**
     * 服务端快照缺少某天肌肉值时，用本地尚未 ack 的 set 事件补回来。
     * 只补“服务端没有这一天”的缺口；服务端已有值时不覆盖，避免把别的新数据压旧。
     */
    private fun restorePendingMuscleSets(ctx: Context, repo: Repo) {
        val pending = SyncStore.pending(ctx)
        if (pending.length() == 0) return
        val muscle = runCatching { repo.metric(MusclePolicy.METRIC) }.getOrNull() ?: return
        var restored = 0
        for (i in 0 until pending.length()) {
            val e = pending.optJSONObject(i) ?: continue
            if (e.optString("kind") != "set") continue
            if (e.optString("metric") != MusclePolicy.METRIC) continue
            val day = e.optString("day")
            if (day.isBlank() || muscle.data.containsKey(day)) continue
            val value = e.optDouble("value", Double.NaN)
            if (!MusclePolicy.isValidValue(value)) continue
            muscle.data[day] = MusclePolicy.round1(value)
            restored++
        }
        if (restored > 0) {
            Log.i(TAG, "restore $restored pending muscle set(s) missing from snapshot")
            repo.save()
        }
    }

    private fun post(cfg: SyncConfig.Endpoint, body: JSONObject): JSONObject {
        val url = URL(cfg.baseUrl + "/api/v1/sync")
        var conn: HttpURLConnection? = null
        try {
            val c = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 6000
                readTimeout = 20000
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer " + cfg.token)
            }
            conn = c
            c.outputStream.use { out ->
                out.write(body.toString().toByteArray(Charsets.UTF_8))
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("HTTP $code $text")
            return JSONObject(text)
        } finally {
            conn?.disconnect()
        }
    }

    private fun jsonList(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        val out = ArrayList<String>(a.length())
        for (i in 0 until a.length()) a.optString(i)?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        return out
    }

    private fun parseBodyFatRecords(a: JSONArray?): List<BodyFatRecord> {
        if (a == null) return emptyList()
        val out = ArrayList<BodyFatRecord>(a.length())
        for (i in 0 until a.length()) {
            a.optJSONObject(i)?.let { raw ->
                BodyFatRecord.fromJson(raw)?.let { out.add(it) }
            }
        }
        return out
    }
}
