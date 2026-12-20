package com.beike.daytally.sync

import android.content.Context
import android.util.Log
import com.beike.daytally.widget.WidgetRefresh
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * 1.4.8：把 root 保活收进 APK，并且只问一次 root。
 *
 * 用户只装一个 APK；首次打开时 App 自己用一次 `su` 批量完成三件事：
 * 1. 把 assets 里的 watchdog 脚本放到 /data/local/tmp；
 * 2. 把 assets 里的 Magisk 模块交给 magisk 安装（用于开机自启）；
 * 3. 立刻启动 watchdog，不打开 App 也能在进程被 MIUI 杀掉后 5 秒内拉回 SyncPushService。
 *
 * 不再每次打开 App、每次兜底任务都重复 su：模块版本记在 SharedPreferences 里，
 * 一致就直接返回，完全不碰 root；后台 Job / 开机广播也不会请求 root，
 * 避免 Magisk 在屏幕底部反复弹出“日刻正在获取超级用户权限”。
 *
 * 没有 root 或用户拒绝授权时，这里静默失败；App 仍然有代码层的亮屏/网络重连兜底。
 */
object RootKeepAlive {

    private const val TAG = "DayTallyRoot"
    const val PREFS_NAME = "ds_root"
    private const val K_MODULE_VERSION = "module_version"
    private const val K_LAST_STATUS = "last_status"

    private const val WATCH_SCRIPT = "daytally_watch.sh"
    private const val WATCH_ZIP = "daytally_watch.zip"
    private const val ROOT_SCRIPT_ASSET = "daytally_root_ensure.sh"

    private const val STATUS_INSTALLING = "正在安装…"
    private const val STATUS_RUNNING = "守护运行中"
    private const val STATUS_NO_ROOT = "未授权 root"
    private const val STATUS_SCRIPT_FAILED = "脚本写入失败"
    private const val STATUS_MODULE_FAILED = "模块安装失败"
    private const val STATUS_START_FAILED = "守护启动失败"

    private data class ModuleInfo(val versionCode: Int, val version: String)

    private val running = AtomicBoolean(false)

    /**
     * 幂等且省 root：
     * - 已经安装过当前模块版本时直接返回，不启动线程、不调用 su；
     * - 只有首次打开、覆盖升级了内置模块、或 App 数据被清空后才做一次批量 root 安装。
     * 后台 JobScheduler / BootReceiver 不调用这里，避免后台弹 root 授权提示。
     */
    fun ensure(context: Context) {
        val app = context.applicationContext
        val info = readModuleInfo(app) ?: run {
            status(app, "模块资源缺失")
            return
        }
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getInt(K_MODULE_VERSION, 0) == info.versionCode) return
        if (!running.compareAndSet(false, true)) return
        Thread({
            try {
                doEnsure(app, info)
            } catch (t: Throwable) {
                Log.w(TAG, "ensure failed", t)
                status(app, "安装失败")
            } finally {
                running.set(false)
            }
        }, "daytally-root").start()
    }

    fun statusText(context: Context): String {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val expected = readModuleInfo(app)?.versionCode ?: return "未安装"
        if (prefs.getInt(K_MODULE_VERSION, 0) == expected) return STATUS_RUNNING
        val last = prefs.getString(K_LAST_STATUS, "").orEmpty()
        return when (last) {
            STATUS_INSTALLING, STATUS_NO_ROOT, STATUS_SCRIPT_FAILED,
            STATUS_MODULE_FAILED, STATUS_START_FAILED, "模块资源缺失" -> last
            else -> "未安装"
        }
    }

    private fun doEnsure(app: Context, info: ModuleInfo) {
        status(app, STATUS_INSTALLING)

        val script = copyAsset(app, WATCH_SCRIPT)
        val zip = copyAsset(app, WATCH_ZIP)
        if (script == null || zip == null) {
            status(app, STATUS_SCRIPT_FAILED)
            return
        }

        val helper = File(app.cacheDir, "daytally_root_ensure.sh")
        val template = app.assets.open(ROOT_SCRIPT_ASSET).bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        val body = template
            .replace("__SRC__", shellSingleQuote(script.absolutePath))
            .replace("__ZIP__", shellSingleQuote(zip.absolutePath))
            .replace("__WANT__", info.versionCode.toString())
        helper.writeText(body, Charsets.UTF_8)

        /* 只开一次 su：脚本里完成 root 检查、复制守护、安装模块、启动守护。
           runSu 用独立读线程消费输出，waitFor 超时真正生效，避免被授权弹窗卡死。 */
        val out = runSu("sh ${shellSingleQuote(helper.absolutePath)}", timeoutSec = 60)
        val marks = parseMarks(out.output)
        Log.i(TAG, "root ensure exit=${out.code} marks=$marks")

        if (marks["DT_ROOT"] != "1") {
            status(app, STATUS_NO_ROOT)
            return
        }
        if (marks["DT_SCRIPT"] != "1") {
            status(app, STATUS_SCRIPT_FAILED)
            return
        }
        val installRc = marks["DT_INSTALL_RC"]
        if (installRc != null && installRc != "0") {
            Log.w(TAG, "watchdog module install failed rc=$installRc out=${out.output.takeLast(500)}")
            status(app, STATUS_MODULE_FAILED)
            return
        }
        if (marks["DT_ALIVE"] != "1") {
            status(app, STATUS_START_FAILED)
            return
        }

        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(K_MODULE_VERSION, info.versionCode)
            .putString(K_LAST_STATUS, STATUS_RUNNING)
            .apply()
        Log.i(TAG, "watchdog module ${info.version}/${info.versionCode} installed and running")
        /* 进程刚回来时顺手把组件刷一遍，避免旧值停到下一次服务器 change。 */
        WidgetRefresh.refreshAll(app)
    }

    /** 读取内置模块 zip 里的 module.prop，模块版本号只有一个来源，不再和 Kotlin 常量两处手写。 */
    private fun readModuleInfo(app: Context): ModuleInfo? = runCatching {
        app.assets.open(WATCH_ZIP).use { raw ->
            ZipInputStream(BufferedInputStream(raw)).use { zis ->
                var info: ModuleInfo? = null
                var entry = zis.nextEntry
                while (entry != null) {
                    if (entry.name == "module.prop" || entry.name.endsWith("/module.prop")) {
                        val text = readEntryText(zis)
                        val map = text.lineSequence().mapNotNull { line ->
                            val i = line.indexOf('=')
                            if (i <= 0) null
                            else line.substring(0, i).trim() to line.substring(i + 1).trim()
                        }.toMap()
                        val code = map["versionCode"]?.toIntOrNull()
                        if (code != null) info = ModuleInfo(code, map["version"] ?: "")
                    }
                    zis.closeEntry()
                    if (info != null) break
                    entry = zis.nextEntry
                }
                info
            }
        }
    }.onFailure { Log.w(TAG, "read module info failed", it) }.getOrNull()

    private fun readEntryText(zis: ZipInputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (true) {
            val n = zis.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toString("UTF-8")
    }

    private fun parseMarks(output: String): Map<String, String> =
        output.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("DT_") && it.contains('=') }
            .associate { line ->
                val i = line.indexOf('=')
                line.substring(0, i) to line.substring(i + 1)
            }

    private fun copyAsset(app: Context, name: String): File? = runCatching {
        val f = File(app.cacheDir, name)
        app.assets.open(name).use { input ->
            f.outputStream().use { output -> input.copyTo(output) }
        }
        f
    }.onFailure { Log.w(TAG, "copy asset $name failed", it) }.getOrNull()

    private fun shellSingleQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private data class SuResult(val code: Int, val output: String)

    /**
     * 1.4.8 修超时：旧实现先 readText() 再 waitFor(timeout)，su 若停在 Magisk 授权界面，
     * 读管道会一直阻塞，超时永远走不到。现在输出由后台线程持续读，主线程 waitFor 到点
     * 强杀进程并返回 timeout。
     */
    private fun runSu(command: String, timeoutSec: Long = 15): SuResult {
        return try {
            val p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            val buf = StringBuilder()
            val reader = Thread({
                try {
                    p.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                        val chunk = CharArray(2048)
                        while (true) {
                            val n = r.read(chunk)
                            if (n < 0) break
                            synchronized(buf) { buf.append(chunk, 0, n) }
                        }
                    }
                } catch (_: Throwable) {
                }
            }, "daytally-su-read").apply {
                isDaemon = true
                start()
            }
            val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!done) {
                Log.w(TAG, "su command timed out after ${timeoutSec}s")
                p.destroyForcibly()
            }
            reader.join(1000)
            runCatching { p.inputStream.close() }
            val text = synchronized(buf) { buf.toString() }
            if (done) SuResult(p.exitValue(), text) else SuResult(-1, "$text\n(timeout)")
        } catch (t: Throwable) {
            SuResult(-1, t.message ?: "su failed")
        }
    }

    private fun status(app: Context, text: String) {
        Log.i(TAG, text)
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(K_LAST_STATUS, text).apply()
    }
}