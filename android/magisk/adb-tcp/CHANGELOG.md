# Changelog

## v2.1.0

- 端口可配置：`/data/adb/dsh_adb_multidevice.conf` 里的 `PORT=`（默认 5555，范围 1024–65535；模块目录内的 `config` 作为回落）。
- 新增 `action.sh`：Magisk/KernelSU 管理器里点「执行」直接打印 adbd / 端口 / `adb_enabled` / 授权线程状态和最近日志。
- `service.sh`：开机后最多重试 3 轮自检（adbd running + 端口 LISTEN），失败才放弃；`post-fs-data` 与 `service.sh` 改为保留其它 USB 功能（mtp 等），只追加 `adb`。
- 监听检测改用 `grep /proc/net/tcp`，不依赖 `awk`/`netstat`/`ss`（部分 Android 环境缺 awk）。
- 日志超 256KB 自动轮转；卸载时清掉 TCP 端口属性并重启 adbd。
- 纳入 frpeasy 仓库：源码在 `android/magisk/adb-tcp/`，`make adb-module` 产可刷 zip，`make dist` 自动带上。

## v2.0.0

- 改为多设备方案：不再预置公钥，而是保证系统对**每台新设备**弹出「允许 USB 调试吗？」。
- 修复根因：开机时框架的 `AdbDebuggingManager` 授权线程未启动（只 root 启动 adbd 时它不存在）；
  现在 `post-fs-data` 写 `persist.sys.usb.config` 含 `adb`，`service.sh` 让 `adb_enabled` 走一次
  `0 → 1`，触发 `AdbService.setAdbEnabled(true, USB)` 启动授权线程；同时重启 adbd 并保持
  `service.adb.tcp.port` 非 0。
- `settings put global adb_allowed_connection_time 0` 防止已授权 key 在 7 天后被清理。

## v1.0.0

- 早期方案：把单把主机公钥写进 `/data/misc/adb/adb_keys`。只能放行那一台设备，已废弃。
