package com.beike.daytally

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.SoundPool
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.sign
import kotlin.math.sin

/**
 * 音效与震动：加组 / 退组 / 保存 / 错误 四种反馈。
 *
 * 1.4.4 音效改为「多路叠加」：
 *  - 每一下点击新建一条独立短音轨，完整播完 988Hz 85ms + 34ms 静默 + 1319Hz 70ms；
 *  - 新声音不 pause/flush 上一条，旧尾音继续响，最多 6 条同时叠加；
 *  - 每条轨道音量 1.0，波形本身是 0.15 振幅，6 条峰值约 0.9，不会把系统混音推到爆音；
 *  - 单条音频线程负责创建/播放/延时释放，20 连点也不会像旧版那样排 20 条线程；
 *  - 每条播放前检查 state、写入返回值，失败就重建并打 DTSND 日志。
 *
 * 1.4.2 的「一条常驻轨 + 新声音打断旧声音」是单轨限制，会把尾音切掉；
 * 1.4.1 每下其实是两条独立轨（988 和 1319 分开），所以天然叠加。这里恢复叠加，
 * 但把两条合成一条 189ms 缓冲，减少轨道数量。
 */
class Sound private constructor(ctx: Context) {

    private val app = ctx.applicationContext

    /** 一条音频线程，所有创建/播放/释放都在这条线程上排队 */
    private val audioThread = HandlerThread("daytally-audio").apply { start() }
    private val audio = Handler(audioThread.looper)

    /** 正在响的短音轨（只在音频线程读写） */
    private class Voice(val track: AudioTrack, val endAt: Long, val id: Int)
    private val voices = ArrayList<Voice>(MAX_VOICES)

    /** 加组/退组音效优先走 SoundPool：预加载、低延迟、系统负责混音，深缓冲不会拖到 320ms */
    private var pool: SoundPool? = null
    private var addSound = 0
    private var removeSound = 0
    @Volatile private var poolReady = false
    @Volatile private var removeReady = false

    init {
        /* 只预热波形（纯内存计算，不建轨）。不预热 AudioTrack：
           1.4.3 提前建好的常驻轨在系统混音里是 -inf 静音电平，属于本次要修的问题。 */
        audio.post {
            runCatching {
                toneBuf()
                tickBuf()
            }
            initPool()
        }
    }

    private fun initPool() {
        val p = runCatching {
            SoundPool.Builder()
                .setMaxStreams(MAX_VOICES)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                        .build()
                )
                .build()
        }.getOrNull()
        if (p == null) {
            Log.w(TAG, "pool build failed")
            return
        }
        p.setOnLoadCompleteListener { _, sampleId, status ->
            if (status != 0) {
                Log.w(TAG, "pool load failed id=$sampleId status=$status")
            } else if (sampleId == addSound) {
                poolReady = true
                Log.i(TAG, "pool ready add id=$sampleId")
            } else if (sampleId == removeSound) {
                removeReady = true
                Log.i(TAG, "pool ready remove id=$sampleId")
            }
        }
        addSound = p.load(app, R.raw.dt_add, 1)
        removeSound = p.load(app, R.raw.dt_remove, 1)
        pool = p
        Log.i(TAG, "pool load add=$addSound remove=$removeSound")
    }

    private val vib: Vibrator? = runCatching {
        if (Build.VERSION.SDK_INT >= 31) {
            (app.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }.getOrNull()

    companion object {
        private const val TAG = "DTSND"
        private const val SR = 44100
        /** 正常 3~4 下/秒只会重叠 1~2 条；6 条是极端保护 */
        private const val MAX_VOICES = 6
        /** 每条音量 1.0；波形本身 0.15 振幅，6 条峰值约 0.9，留出系统混音余量 */
        private const val TRACK_VOL = 1.0f

        @Volatile private var inst: Sound? = null
        fun get(ctx: Context): Sound = inst ?: synchronized(this) {
            inst ?: Sound(ctx.applicationContext).also { inst = it }
        }
    }

    // ---------- 波形（只算一次，之后反复复用） ----------

    private val cache = ConcurrentHashMap<String, ShortArray>()

    private fun buf(key: String, build: () -> ShortArray): ShortArray =
        cache[key] ?: build().also { cache[key] = it }

    private fun fade(buf: ShortArray, ms: Int = 2): ShortArray {
        val n = (SR * ms / 1000).coerceAtLeast(1).coerceAtMost(buf.size / 2)
        for (i in 0 until n) {
            val f = i.toFloat() / n
            buf[i] = (buf[i] * f).toInt().toShort()
            val j = buf.size - 1 - i
            buf[j] = (buf[j] * f).toInt().toShort()
        }
        return buf
    }

    private fun tone(freq: Double, durMs: Int, vol: Double, type: String = "triangle"): ShortArray {
        val n = (SR * durMs / 1000.0).toInt().coerceAtLeast(1)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toDouble() / SR
            val s = when (type) {
                "sine" -> sin(2 * PI * freq * t)
                "square" -> sign(sin(2 * PI * freq * t))
                else -> (sin(2 * PI * freq * t) + 0.5 * sin(4 * PI * freq * t)) / 1.5
            }
            out[i] = (s * vol * Short.MAX_VALUE).toInt().coerceIn(-32768, 32767).toShort()
        }
        return fade(out)
    }

    private fun silence(durMs: Int): ShortArray = ShortArray((SR * durMs / 1000.0).toInt().coerceAtLeast(1))

    private fun cat(vararg parts: ShortArray): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var at = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, at, p.size)
            at += p.size
        }
        return fade(out)
    }

    private fun toneBuf(): ShortArray = buf("add2") {
        /* 完整两连音：988Hz 85ms + 停 34ms + 1319Hz 70ms，跟旧版听感一致 */
        cat(tone(988.0, 85, 0.15), silence(34), tone(1319.0, 70, 0.09))
    }

    private fun tickBuf(): ShortArray = buf("tick") { tone(988.0, 55, 0.14) }

    // ---------- 播放 ----------

    /**
     * 创建一条独立短轨。buffer 必须能容纳整段数据，否则 write 在 play 之前会卡住。
     * 这里刻意走 1.4.1 能出声的 legacy 构造：STREAM_MUSIC + 默认属性，不额外 setVolume。
     * 1.4.2 起给 track 又设了 0.15 音量，波形本身已经是 0.15 振幅，两层衰减后只剩 0.02，
     * 在真机上听起来就是「压根没声」。现在只保留波形振幅，轨道音量保持 1.0。
     */
    @Suppress("DEPRECATION")
    private fun createTrack(samples: Int): AudioTrack? {
        val min = AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) {
            Log.w(TAG, "createTrack: minBufferSize=$min")
            return null
        }
        val bytes = maxOf(min, samples * 2 + 1024)
        val t = runCatching {
            AudioTrack(
                AudioManager.STREAM_MUSIC,
                SR,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bytes,
                AudioTrack.MODE_STREAM
            )
        }.getOrNull()
        if (t == null) {
            Log.w(TAG, "createTrack: constructor null")
            return null
        }
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            Log.w(TAG, "createTrack: state=${t.state}")
            runCatching { t.release() }
            return null
        }
        return t
    }

    /** 释放一条轨；调用方保证不再使用 */
    private fun release(v: Voice?) {
        v ?: return
        runCatching { if (v.track.playState == AudioTrack.PLAYSTATE_PLAYING) v.track.pause() }
        runCatching { v.track.flush() }
        runCatching { v.track.release() }
    }

    private fun cleanup(now: Long) {
        val it = voices.iterator()
        while (it.hasNext()) {
            val v = it.next()
            if (now >= v.endAt) {
                release(v)
                it.remove()
            }
        }
    }

    /** 极端连点（人手几乎到不了 6 条同时响）才淡出最老的一条，避免硬切爆音 */
    private fun stealOldest() {
        val oldest = voices.minByOrNull { it.endAt } ?: return
        runCatching { oldest.track.setVolume(0f) }
        release(oldest)
        voices.remove(oldest)
        Log.i(TAG, "steal id=${oldest.id} remaining=${voices.size}")
    }

    private fun playNow(buf: ShortArray, retry: Boolean) {
        val now = SystemClock.uptimeMillis()
        cleanup(now)
        if (voices.size >= MAX_VOICES) stealOldest()

        val t = createTrack(buf.size)
        if (t == null) {
            Log.w(TAG, "playNow: createTrack failed retry=$retry")
            if (retry) audio.postDelayed({ playNow(buf, false) }, 30L)
            return
        }

        var written = 0
        val ok = runCatching {
            while (written < buf.size) {
                val n = t.write(buf, written, buf.size - written)
                if (n <= 0) break
                written += n
            }
            if (written >= buf.size) t.play()
        }.isSuccess && written >= buf.size

        if (!ok) {
            Log.w(TAG, "playNow: write/play failed write=$written/${buf.size} state=${t.state}")
            runCatching { t.release() }
            if (retry) audio.postDelayed({ playNow(buf, false) }, 30L)
            return
        }

        val id = (voices.maxOfOrNull { it.id } ?: 0) + 1
        val durMs = buf.size * 1000L / SR
        val v = Voice(t, now + durMs + 30L, id)
        voices.add(v)
        Log.i(
            TAG,
            "play id=$id voices=${voices.size} write=$written dur=${durMs}ms " +
                "state=${t.state} play=${t.playState} vol=$TRACK_VOL"
        )

        /* 播完自己停/释放；不碰其他轨，所以尾音不会被新点击切断 */
        audio.postDelayed({
            if (voices.remove(v)) {
                release(v)
                Log.i(TAG, "done id=$id remaining=${voices.size}")
            }
        }, durMs + 80L)
    }

    private fun play(buf: ShortArray) {
        audio.post { playNow(buf, true) }
    }

    /**
     * 加组：SoundPool 已加载就交给系统混音；加载完成前/播放失败时才回退到独立短轨。
     * 这样连点时不再为每一下付出 16.8ms 建轨成本，也不会因深缓冲拖到 320ms。
     */
    private fun playAdd() {
        val p = pool
        val id = addSound
        if (poolReady && p != null && id != 0) {
            val stream = runCatching { p.play(id, 1.0f, 1.0f, 1, 0, 1.0f) }.getOrDefault(0)
            if (stream != 0) {
                Log.i(TAG, "pool play stream=$stream")
                return
            }
            Log.w(TAG, "pool play returned 0, fallback track")
        }
        playNow(toneBuf(), true)
    }

    /** 退组音效同样交给 SoundPool；旧版 1.4.1 这里本来就有 440Hz/90ms 的短音 */
    private fun playRemove() {
        val p = pool
        val id = removeSound
        if (removeReady && p != null && id != 0) {
            val stream = runCatching { p.play(id, 1.0f, 1.0f, 1, 0, 1.0f) }.getOrDefault(0)
            if (stream != 0) {
                Log.i(TAG, "pool play remove stream=$stream")
                return
            }
            Log.w(TAG, "remove pool play returned 0, fallback track")
        }
        playNow(buf("remove") { tone(440.0, 90, 0.12, "sine") }, true)
    }

    // ---------- 震动（缓存 effect，不再每次 new） ----------

    private val effectCache = HashMap<Long, VibrationEffect>()

    private fun vibrate(ms: Int, amplitude: Int = VibrationEffect.DEFAULT_AMPLITUDE) {
        val v = vib ?: return
        if (!v.hasVibrator()) return
        val amp = if (v.hasAmplitudeControl()) amplitude else VibrationEffect.DEFAULT_AMPLITUDE
        val e = effectCache.getOrPut(ms * 1000L + amp) {
            VibrationEffect.createOneShot(ms.toLong(), amp)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_TOUCH)
                    .build()
                v.vibrate(e, attrs)
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(e)
            }
        }
    }

    // ---------- 对外接口（原样保留，调用方不用改） ----------

    fun tap() = vibrate(6)

    /** 「去记录」弹窗打开：轻震 + 一记短促提示音，今日页与桌面大卡共用同一手感 */
    fun sheetOpen() {
        vibrate(10)
        play(buf("chime") { tone(784.0, 55, 0.09, "sine") })
    }

    /** 只出声不震：项目卡片已经被 tap() 震过一次，弹窗再震就成了连震两下 */
    fun sheetChime() {
        play(buf("chime") { tone(784.0, 55, 0.09, "sine") })
    }

    /** 底栏 tab 单击：复用「加一组」那下 12ms 手感，不出声 */
    fun tabTap() = vibrate(12)

    /**
     * 加一组。withHaptic=false 用于桌面组件：那里由 WidgetProvider 发 36ms 的 USAGE_ALARM 震动，
     * 原来这里再震 12ms 就成了每次点两下、前后错开，手感发飘。
     *
     * 1.4.4：不再有「150ms 内只放 55ms 嘀」的截短分支；每一下都是完整两连音，尾巴叠加。
     */
    fun add(withHaptic: Boolean = true) {
        if (withHaptic) vibrate(12)
        audio.post { playAdd() }
    }

    fun remove() {
        vibrate(20)
        audio.post { playRemove() }
    }

    fun save() {
        vibrate(25)
        play(buf("save") {
            cat(tone(660.0, 100, 0.13), silence(90), tone(990.0, 120, 0.13))
        })
    }

    fun error() {
        vibrate(30)
        play(buf("error") { tone(220.0, 160, 0.14, "square") })
    }

    /** 项目页清空重置：对应原型 haptic(25) + beep(300, .12) */
    fun reset() {
        vibrate(25)
        play(buf("reset") { tone(300.0, 120, 0.13, "sine") })
    }
}
