#!/system/bin/sh
# service.sh（late_start service）：
#   1) 等开机完成
#   2) 让框架完整走一遍 USB 调试开关（adb_enabled 0 → 1），把 AdbDebuggingManager
#      的授权线程拉起来 —— 这是「每台新设备都弹授权框」的关键，root 只拉起 adbd
#      时该线程不存在，AUTH 包没人收，表现就是永远 unauthorized、不弹框
#   3) 保持 adbd 监听 tcp:$PORT，自检失败最多重试 3 轮

MODDIR=${0%/*}
. "$MODDIR/common.sh"
rotate_log
exec >>"$LOG_FILE" 2>&1
log "=== service.sh start ==="

# 1) 等开机完成（最多 240s）
i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$i" -lt 240 ]; do
    sleep 1
    i=$((i + 1))
done
sleep 8

load_port
log "port=$PORT"

RESETPROP=""
if command -v resetprop >/dev/null 2>&1; then
    RESETPROP=resetprop
elif [ -x /data/adb/magisk/resetprop ]; then
    RESETPROP=/data/adb/magisk/resetprop
fi

# 保留其它 USB 功能，只在缺少 adb 时追加。
apply_usb_config() {
    _cur=$(getprop persist.sys.usb.config 2>/dev/null)
    case ",$_cur," in
        *,adb,*) ;;
        "") setprop persist.sys.usb.config adb ;;
        *) setprop persist.sys.usb.config "$_cur,adb" ;;
    esac
}

# 重启 adbd 并等它真的 running。service.adb.tcp.port 必须保持非 0：
# Android 16 的 UsbDebuggingActivity 在它为 0 时会注册 USB 断开接收器把授权框关掉。
restart_adbd() {
    setprop service.adb.tcp.port "$PORT"
    setprop ctl.restart adbd 2>/dev/null || {
        stop adbd 2>/dev/null
        sleep 1
        start adbd 2>/dev/null
    }
    _j=0
    while [ "$(getprop init.svc.adbd)" != "running" ] && [ "$_j" -lt 15 ]; do
        sleep 1
        _j=$((_j + 1))
    done
    sleep 1
    if [ "$(getprop init.svc.adbd)" != "running" ]; then
        start adbd 2>/dev/null
        sleep 2
    fi
}

try=1
while [ "$try" -le 3 ]; do
    log "attempt $try"

    # 鉴权弹框的前提
    if [ -n "$RESETPROP" ]; then
        "$RESETPROP" ro.adb.secure 1 2>/dev/null
    fi

    # 已授权的 key 不要 7 天后过期
    settings put global adb_allowed_connection_time 0 2>/dev/null

    # 2) 强制 AdbService.setAdbEnabled(false → true, USB)：
    #    会调用 AdbDebuggingManager.setAdbEnabled(true, USB)，启动授权线程；
    #    同时让 UsbDeviceManager 把 USB 配置写回来。
    settings put global adb_enabled 0
    sleep 2
    apply_usb_config
    setprop service.adb.tcp.port "$PORT"
    setprop persist.adb.tcp.port "$PORT"
    settings put global adb_enabled 1
    sleep 2
    apply_usb_config

    # 3) 重启 adbd 让它读 service.adb.tcp.port
    restart_adbd

    if [ "$(getprop init.svc.adbd)" = "running" ] && port_listening "$PORT"; then
        log "attempt $try OK: adbd running, listening on $PORT"
        break
    fi
    log "attempt $try failed: adbd=$(getprop init.svc.adbd) listening=$(port_listening "$PORT" && echo yes || echo no)"
    try=$((try + 1))
    sleep 2
done

# 自检日志（/data/local/tmp/dsh_adb_multidevice.log）
log "init.svc.adbd=$(getprop init.svc.adbd)"
log "persist.sys.usb.config=$(getprop persist.sys.usb.config)"
log "service.adb.tcp.port=$(getprop service.adb.tcp.port)"
log "persist.adb.tcp.port=$(getprop persist.adb.tcp.port)"
log "adb_enabled=$(settings get global adb_enabled 2>/dev/null)"
log "listening=$(port_listening "$PORT" && echo yes || echo no)"
log "auth_thread=$(auth_thread_seen && echo connected || echo unknown)"
log "=== service.sh done ==="
exit 0
