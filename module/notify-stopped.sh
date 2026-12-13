#!/system/bin/sh
# 只在服务确定停止后发一次设备本地提醒。参数仅选择固定文案。
moddir=${0%/*}
if [ -e "$moddir/disable" ] || [ -e "$moddir/remove" ]; then exit 0; fi
case "$1" in
  unlock_timeout) message="等待首次解锁已超时。请打开 KsuWebUI 或 Magisk 操作菜单查看状态。" ;;
  init_failed) message="后台初始化失败，服务已停止。请打开 smsrelay 查看诊断。" ;;
  crash_limit) message="后台多次异常退出，已停止重试。请打开 smsrelay 查看诊断。" ;;
  *) exit 1 ;;
esac
# 用同一标签更新通知，不向企业微信或 SMTP 发消息。通知失败不改变退出结果。
exec /system/bin/timeout -k 1 5 su 2000 -c "exec cmd notification post -t smsrelay smsrelay-status '$message'" >/dev/null 2>&1
