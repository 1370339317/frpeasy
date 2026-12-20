#!/system/bin/sh
# Magisk / KernelSU 管理器里点模块的「执行」按钮时运行：打印当前状态与最近日志。
MODDIR=${0%/*}
. "$MODDIR/common.sh"
load_port

VER=$(sed -n 's/^version=//p' "$MODDIR/module.prop" 2>/dev/null | head -n 1)
echo "ADB over TCP · 每设备授权弹框"
echo "module version: $VER"
echo "port: $PORT (service.adb.tcp.port=$(getprop service.adb.tcp.port))"
echo "adbd: $(getprop init.svc.adbd), pid=$(pidof adbd)"
echo "adb_enabled: $(settings get global adb_enabled 2>/dev/null)"
echo "persist.sys.usb.config: $(getprop persist.sys.usb.config)"
echo "ro.adb.secure: $(getprop ro.adb.secure)"
echo "listening on $PORT: $(port_listening "$PORT" && echo yes || echo no)"
echo "auth thread: $(auth_thread_seen && echo connected || echo 'unknown (see logcat -s AdbDebuggingManager)')"
echo "--- recent log ---"
tail -n 12 "$LOG_FILE" 2>/dev/null
exit 0
