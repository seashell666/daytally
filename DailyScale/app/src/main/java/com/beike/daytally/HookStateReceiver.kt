package com.beike.daytally

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 只收日刻自己的桌面钩子心跳，别的应用发同 action 也进不来（token 对不上） */
class HookStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        intent ?: return
        /* 桌面回到前台时，钩子会发一条 WARMUP 把进程叫醒。这里顺手把 SoundPool 预加载好，
           用户第一下点击就能走低延迟路径，不会先落到 188ms 深缓冲轨。 */
        if (intent.action == "com.beike.daytally.WARMUP") {
            runCatching { Sound.get(context) }
            return
        }
        if (intent.action != HookState.ACTION_ALIVE) return
        if (intent.getStringExtra("token") != HookState.TOKEN) return
        HookState.record(
            context.applicationContext,
            intent.getStringExtra("pkg"),
            intent.getBooleanExtra("hit", false)
        )
    }
}
