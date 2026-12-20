#!/system/bin/sh
# DayTally root one-shot helper (1.4.8).
# Executed once through `su -c sh <file>`; prints DT_* lines consumed by RootKeepAlive.kt.
# Everything that needs root happens inside this single su process, so Magisk only sees
# one request instead of 3-10 separate `su -c` processes.
export PATH=/system/bin:/system/xbin:/vendor/bin:/data/adb/magisk:$PATH

SRC=__SRC__
ZIP=__ZIP__
WANT=__WANT__
TMP=/data/local/tmp
MODPROP=/data/adb/modules/daytally_watch/module.prop

id_out=$(id 2>/dev/null)
case "$id_out" in
  *uid=0*) echo "DT_ROOT=1" ;;
  *) echo "DT_ROOT=0"; echo "DT_DONE=0"; exit 1 ;;
esac

if cp "$SRC" "$TMP/daytally_watch.sh" 2>/dev/null && chmod 755 "$TMP/daytally_watch.sh" 2>/dev/null; then
  echo "DT_SCRIPT=1"
else
  echo "DT_SCRIPT=0"
fi

cur=$(sed -n 's/^versionCode=//p' "$MODPROP" 2>/dev/null | tr -d '\r')
echo "DT_MODULE_BEFORE=$cur"
if [ "$cur" != "$WANT" ]; then
  if cp "$ZIP" "$TMP/daytally_watch.zip" 2>/dev/null && chmod 644 "$TMP/daytally_watch.zip" 2>/dev/null; then
    magisk --install-module "$TMP/daytally_watch.zip" > "$TMP/daytally_watch_install.log" 2>&1
    rc=$?
    tail -n 4 "$TMP/daytally_watch_install.log" 2>/dev/null
    echo "DT_INSTALL_RC=$rc"
  else
    echo "DT_INSTALL_RC=98"
  fi

  # Stop any old watchdog (1.4.7 v1 had no lock file) before the new 5s script starts.
  old=$(cat "$TMP/daytally_watch.lock/pid" 2>/dev/null)
  case "$old" in
    ''|*[!0-9]*) ;;
    *)
      if [ -r "/proc/$old/cmdline" ] && tr '\0' ' ' < "/proc/$old/cmdline" | grep -q 'daytally_watch.sh'; then
        kill -9 "$old" 2>/dev/null
      fi
      ;;
  esac
  pkill -9 -f 'daytally_watch.sh' 2>/dev/null
  sleep 1
  rm -rf "$TMP/daytally_watch.lock"
fi

is_alive() {
  p=$(cat "$TMP/daytally_watch.lock/pid" 2>/dev/null)
  case "$p" in
    ''|*[!0-9]*) return 1 ;;
  esac
  [ -r "/proc/$p/cmdline" ] && tr '\0' ' ' < "/proc/$p/cmdline" | grep -q 'daytally_watch.sh'
}

alive=0
if is_alive; then
  alive=1
else
  if [ -f "$TMP/daytally_watch.sh" ]; then
    nohup /system/bin/sh "$TMP/daytally_watch.sh" >/dev/null 2>&1 &
    sleep 1
  fi
  if is_alive; then alive=1; fi
fi
echo "DT_ALIVE=$alive"
echo "DT_DONE=1"
exit 0