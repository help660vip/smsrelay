#!/system/bin/sh
MODDIR=${0%/*}
umask 077
if [ -f "$MODDIR/disable" ] || [ -f "$MODDIR/remove" ]; then exit 0; fi
mkdir -p /data/adb/smsrelay/run
chmod 700 /data/adb/smsrelay /data/adb/smsrelay/run
# 监督进程通过只读属性等待与文件事件处理开机、首次解锁和停止；没有三分钟退出边界。
# 主动停止标记保留至用户明确启动，不由守护或下一次开机擅自清除。
[ -f /data/adb/smsrelay/run/user-stopped ] && exit 0
export CLASSPATH="$MODDIR/smsrelay.jar"
nohup /system/bin/app_process /system/bin --nice-name=smsrelay-supervise dev.smsrelay.Main supervise /data/adb/smsrelay >/dev/null 2>&1 </dev/null &
