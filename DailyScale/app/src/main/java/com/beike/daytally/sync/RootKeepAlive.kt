package com.beike.daytally.sync

import android.content.Context
import android.util.Log
import com.beike.daytally.widget.WidgetRefresh
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 1.4.7：把 root 保活收进 APK。
 *
 * 用户只装一个 APK；首次打开时 App 自己用 su 做三件事：
 * 1. 把 assets 里的 watchdog 脚本放到 /data/local/tmp；
 * 2. 把 assets 里的 Magisk 模块交给 magisk 安装（用于开机自启）；
 * 3. 立刻启动 watchdog，不打开 App 也能在进程被 MIUI 杀掉后 5 秒内拉回 SyncPushService。
 *
 * 没有 root 或用户拒绝授权时，这里静默失败；App 仍然有代码层的亮屏/网络重连兜底。
 */
object RootKeepAlive {

    private const val TAG = "DayTallyRoot"
    private const val PREFS = "ds_root"
    private const val K_MODULE_VERSION = "module_version"
    private const val K_LAST_STATUS = "last_status"

    /* 模块自身的 versionCode，和 APK 的 versionCode 解耦：
       只改守护脚本/模块时必须能触发重装，不能因为 APK 版本没变就一直跑旧模块。
       当前 assets/daytally_watch.zip 的 module.prop 为 1.2 / versionCode 3。 */
    private const val MODULE_VERSION_CODE = 3

    private const val WATCH_SCRIPT = "daytally_watch.sh"
    private const val WATCH_ZIP = "daytally_watch.zip"
    private const val TMP_SCRIPT = "/data/local/tmp/daytally_watch.sh"
    private const val TMP_ZIP = "/data/local/tmp/daytally_watch.zip"
    private const val MODULE_PATH = "/data/adb/modules/daytally_watch/daytally_watch.sh"
    private const val MODULE_UPDATE_PATH = "/data/adb/modules_update/daytally_watch/daytally_watch.sh"

    private val running = AtomicBoolean(false)

    /** 幂等：同一时间只跑一个检查线程；重复调用不会重复弹 root、不会重复装模块。 */
    fun ensure(context: Context) {
        val app = context.applicationContext
        if (!SyncConfig.enabled(app)) return
        if (!running.compareAndSet(false, true)) return
        Thread({
            try {
                doEnsure(app)
            } catch (t: Throwable) {
                Log.w(TAG, "ensure failed", t)
            } finally {
                running.set(false)
            }
        }, "daytally-root").start()
    }

    fun statusText(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(K_LAST_STATUS, "未检查")
            .orEmpty()

    private fun doEnsure(app: Context) {
        if (!hasRoot()) {
            status(app, "未授权 root")
            return
        }

        val script = copyAsset(app, WATCH_SCRIPT)
        val zip = copyAsset(app, WATCH_ZIP)

        /* 当前会话先能跑：脚本放 /data/local/tmp 是 shell_data_file，root 可直接执行。 */
        if (script != null) {
            val cp = runSu("cp ${quote(script.absolutePath)} $TMP_SCRIPT && chmod 755 $TMP_SCRIPT")
            if (!cp.isSuccess) Log.w(TAG, "copy watchdog failed: ${cp.output}")
        }

        /* 开机自启：按“模块版本”而不是 APK 版本判断，旧模块必须能被新 APK 替换。
           装完先放 modules_update，重启后生效。 */
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val needsModuleUpgrade = prefs.getInt(K_MODULE_VERSION, 0) != MODULE_VERSION_CODE
        if (zip != null && needsModuleUpgrade) {
            val zipPath = if (copyToTmp(zip)) TMP_ZIP else zip.absolutePath
            val out = runSu("magisk --install-module ${quote(zipPath)}", timeoutSec = 40)
            if (out.isSuccess) {
                prefs.edit().putInt(K_MODULE_VERSION, MODULE_VERSION_CODE).apply()
                Log.i(TAG, "watchdog module installed")
            } else {
                Log.w(TAG, "watchdog module install failed: ${out.output}")
            }
        }

        /* 旧模块的进程可能还在跑 60 秒轮询版本；安装新模块后先停掉它，
           让当前会话立刻切到 assets 里 5 秒轮询的新脚本，不必等重启。 */
        if (needsModuleUpgrade) {
            stopWatchdog()
        }

        if (!watchdogRunning()) {
            val candidates = listOf(TMP_SCRIPT, MODULE_UPDATE_PATH, MODULE_PATH)
            var started = false
            for (path in candidates) {
                val out = runSu("test -f $path && nohup /system/bin/sh $path >/dev/null 2>&1 &")
                if (out.isSuccess) {
                    started = true
                    Log.i(TAG, "watchdog started from $path")
                    break
                }
            }
            status(app, if (started) "守护已启动" else "守护启动失败")
        } else {
            status(app, "守护运行中")
        }

        /* 进程刚回来时顺手把组件刷一遍，避免旧值停到下一次服务器 change。 */
        WidgetRefresh.refreshAll(app)
    }

    private fun hasRoot(): Boolean =
        runSu("id", timeoutSec = 12).output.contains("uid=0")

    private fun stopWatchdog() {
        val pid = runSu("cat /data/local/tmp/daytally_watch.lock/pid 2>/dev/null").output.trim()
        if (!pid.matches(Regex("^[0-9]+$"))) return
        val out = runSu("ps -p $pid -o ARGS 2>/dev/null")
        if (!out.isSuccess || !out.output.contains("daytally_watch.sh")) return
        Log.i(TAG, "stopping old watchdog pid=$pid")
        runSu("kill -9 $pid 2>/dev/null; rm -rf /data/local/tmp/daytally_watch.lock")
    }

    private fun watchdogRunning(): Boolean {
        /* 不能直接 grep ps 全量命令行：Magisk 的 su 日志进程会把 "daytally_watch.sh"
           带进自己的命令行，造成“没守护却显示运行中”的假阳性。这里只认锁文件里的
           PID，并核对该 PID 确实是 watchdog 脚本。 */
        val pid = runSu("cat /data/local/tmp/daytally_watch.lock/pid 2>/dev/null").output.trim()
        if (!pid.matches(Regex("^[0-9]+$"))) return false
        val out = runSu("ps -p $pid -o ARGS 2>/dev/null")
        return out.isSuccess && out.output.contains("daytally_watch.sh")
    }

    private fun copyAsset(app: Context, name: String): File? = runCatching {
        val f = File(app.cacheDir, name)
        app.assets.open(name).use { input ->
            f.outputStream().use { output -> input.copyTo(output) }
        }
        f
    }.onFailure { Log.w(TAG, "copy asset $name failed", it) }.getOrNull()

    private fun copyToTmp(f: File): Boolean =
        runSu("cp ${quote(f.absolutePath)} $TMP_ZIP && chmod 644 $TMP_ZIP").isSuccess

    private fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private data class SuResult(val code: Int, val output: String) {
        val isSuccess: Boolean get() = code == 0
    }

    private fun runSu(command: String, timeoutSec: Long = 15): SuResult {
        return try {
            val p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!done) {
                p.destroyForcibly()
                SuResult(-1, out + "\n(timeout)")
            } else {
                SuResult(p.exitValue(), out)
            }
        } catch (t: Throwable) {
            SuResult(-1, t.message ?: "su failed")
        }
    }

    private fun status(app: Context, text: String) {
        Log.i(TAG, text)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(K_LAST_STATUS, text).apply()
    }
}
