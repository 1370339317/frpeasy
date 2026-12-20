#!/system/bin/sh
# 公共函数：配置读取、日志、端口监听检测。由 post-fs-data.sh / service.sh / action.sh source。

MODDIR=${MODDIR:-${0%/*}}
LOG_FILE=/data/local/tmp/dsh_adb_multidevice.log
DEFAULT_PORT=5555

# 持久配置优先于模块目录里的 config；模块更新不会覆盖它。
USER_CONF=/data/adb/dsh_adb_multidevice.conf

log() {
    printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*" >> "$LOG_FILE"
}

# 读 PORT（1024–65535，非法值回落到 5555）。
# 不要在这里用 awk：部分 Android 环境不带 awk（本仓库在 frpeasy 的 run.sh 上踩过）。
load_port() {
    PORT=$DEFAULT_PORT
    for _c in "$USER_CONF" "$MODDIR/config"; do
        [ -f "$_c" ] || continue
        _p=$(sed -n 's/^[[:space:]]*PORT[[:space:]]*=[[:space:]]*//p' "$_c" 2>/dev/null | tail -n 1 | tr -d ' \t\r')
        _p=$(printf '%s' "$_p" | sed 's/^0*//')
        if [ -n "$_p" ] && [ "$_p" -ge 1024 ] 2>/dev/null && [ "$_p" -le 65535 ] 2>/dev/null; then
            PORT=$_p
            break
        fi
    done
}

# 日志超过 256KB 时只保留最后 2000 行，避免长期开机把 /data 写满。
rotate_log() {
    [ -f "$LOG_FILE" ] || return 0
    _sz=$(wc -c < "$LOG_FILE" 2>/dev/null | tr -d ' ')
    if [ -n "$_sz" ] && [ "$_sz" -gt 262144 ] 2>/dev/null; then
        tail -n 2000 "$LOG_FILE" > "$LOG_FILE.tmp" 2>/dev/null && mv -f "$LOG_FILE.tmp" "$LOG_FILE"
    fi
    return 0
}

# 某端口是否处于 LISTEN（状态 0A）。直接读 /proc/net/tcp，不依赖 netstat/ss/awk。
port_listening() {
    _hp=$(printf '%04X' "$1")
    grep -qiE "^ *[0-9]+: [0-9A-F]+:$_hp +[0-9A-F]+:[0-9A-F]+ +0A( |$)" /proc/net/tcp /proc/net/tcp6 2>/dev/null
}

# 框架的授权线程是否连上过 adbd（AdbDebuggingManager 的 logcat 记录）。
# 只用于展示，缺 logcat 时返回 1。
auth_thread_seen() {
    command -v logcat >/dev/null 2>&1 || return 1
    logcat -d -s AdbDebuggingManager 2>/dev/null | grep -q 'adbd socket connected'
}
