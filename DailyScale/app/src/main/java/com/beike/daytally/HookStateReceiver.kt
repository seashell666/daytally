package com.beike.daytally

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 只收日刻自己的桌面钩子心跳，别的应用发同 action 也进不来（token 对不上） */
class HookStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        intent ?: return
        /* 桌面回到前台/摸方块时，钩子会发一条 WARMUP 把进程叫醒；这里除了预加载
           SoundPool，还顺手续一次带节流的心跳（只有开关开着、token 对得上才记）。 */
        if (intent.action == "com.beike.daytally.WARMUP") {
            runCatching { Sound.get(context) }
            if (intent.getStringExtra("token") == HookState.TOKEN &&
                intent.getBooleanExtra("heartbeat", false) &&
                intent.getBooleanExtra("enabled", false)
            ) {
                HookState.touch(context.applicationContext, intent.getStringExtra("pkg"))
            }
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
