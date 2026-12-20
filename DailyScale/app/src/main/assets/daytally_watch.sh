#!/system/bin/sh
# daytally-watch v2 (1.4.8)
# 日刻实时同步看门狗：MIUI 锁屏清理/相机加速把进程杀掉后，自动把 SSE 服务拉回来。
export PATH=/system/bin:/system/xbin:/vendor/bin:/data/adb/magisk
LOG=/data/local/tmp/daytally_watch.log
PKG=com.beike.daytally
SVC=com.beike.daytally/.sync.SyncPushService
DISABLE=/data/local/tmp/daytally_watch_disable
LOCK=/data/local/tmp/daytally_watch.lock
CFG=/data/data/com.beike.daytally/shared_prefs/ds_sync.xml

# 只允许一个 watchdog：app、BootReceiver、模块 service.sh 可能同时启动，
# 用目录创建做原子锁，避免多个实例互相抢着拉服务。
if [ -d "$LOCK" ]; then
  old=$(cat "$LOCK/pid" 2>/dev/null)
  if [ -n "$old" ] && [ -r "/proc/$old/cmdline" ] \
      && tr '\0' ' ' < "/proc/$old/cmdline" | grep -q 'daytally_watch.sh'; then
    exit 0
  fi
  rm -rf "$LOCK"
fi
mkdir "$LOCK" 2>/dev/null || exit 0
echo $$ > "$LOCK/pid"
trap 'rm -rf "$LOCK"' EXIT

n=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$n" -lt 120 ]; do sleep 2; n=$((n+1)); done
sleep 3
echo "=== $(date '+%F %T') watchdog start ===" >> "$LOG"

i=0
while true; do
  i=$((i+1))
  if [ -f "$DISABLE" ]; then
    sleep 10
    continue
  fi

  # 没有同步配置时不拉起服务，避免空转重启；保存配置后最多 15 秒进入下一轮检查。
  if [ ! -r "$CFG" ] || ! grep -q '<string name="base_url">http' "$CFG" 2>/dev/null; then
    sleep 15
    continue
  fi
  if [ ! -d "/data/data/$PKG" ]; then
    sleep 30
    continue
  fi

  if ! /system/bin/ps -A 2>/dev/null | grep -q '[c]om.beike.daytally'; then
    echo "$(date '+%F %T') process dead -> start service" >> "$LOG"
    /system/bin/am start-foreground-service --user 0 -n "$SVC" >> "$LOG" 2>&1
    sleep 5
    if /system/bin/ps -A 2>/dev/null | grep -q '[c]om.beike.daytally'; then
      echo "$(date '+%F %T') restarted ok" >> "$LOG"
    else
      echo "$(date '+%F %T') restart failed" >> "$LOG"
    fi
  elif [ $((i % 3)) -eq 0 ]; then
    if ! /system/bin/dumpsys activity services "$PKG" 2>/dev/null | grep -q 'SyncPushService'; then
      echo "$(date '+%F %T') process alive but service missing -> start service" >> "$LOG"
      /system/bin/am start-foreground-service --user 0 -n "$SVC" >> "$LOG" 2>&1
    fi
  fi
  sleep 5
done