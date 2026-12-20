#!/system/bin/sh
# post-fs-data：尽早把 USB 调试状态写进 persist.sys.usb.config。
# AdbService.systemReady() 靠它决定 mIsAdbUsbEnabled，bootCompleted() 再据此
# 启动 AdbDebuggingManager 的授权线程（每设备弹框依赖这条线程）。

MODDIR=${0%/*}
. "$MODDIR/common.sh"
load_port

# 保留其它 USB 功能（如 mtp），只在缺少 adb 时追加。
CUR=$(getprop persist.sys.usb.config 2>/dev/null)
case ",$CUR," in
    *,adb,*) ;;
    "") setprop persist.sys.usb.config adb ;;
    *) setprop persist.sys.usb.config "$CUR,adb" ;;
esac

setprop persist.adb.tcp.port "$PORT"
setprop service.adb.tcp.port "$PORT"

# 多设备弹框的前提是 ro.adb.secure=1；防止残留脚本把它关掉。
RESETPROP=""
if command -v resetprop >/dev/null 2>&1; then
    RESETPROP=resetprop
elif [ -x /data/adb/magisk/resetprop ]; then
    RESETPROP=/data/adb/magisk/resetprop
fi
if [ -n "$RESETPROP" ]; then
    "$RESETPROP" ro.adb.secure 1 2>/dev/null
fi

exit 0
