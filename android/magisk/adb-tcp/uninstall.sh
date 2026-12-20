#!/system/bin/sh
# 卸载：清掉 TCP 端口属性并重启 adbd，回到没有本模块时的默认状态。
# 不动 /data/misc/adb/adb_keys，也不动 adb_enabled / adb_allowed_connection_time。
setprop persist.adb.tcp.port ""
setprop service.adb.tcp.port ""
setprop ctl.restart adbd 2>/dev/null
exit 0
