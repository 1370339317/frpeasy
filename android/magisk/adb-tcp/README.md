# ADB over TCP 5555 · 每设备授权弹框

Magisk / KernelSU 模块。刷入重启后：

- 手机在 `tcp:5555` 上持续提供经典 ADB（不依赖 USB）；
- **任意一台新设备** `adb connect 手机IP:5555` 时，手机 SystemUI 弹出
  「允许 USB 调试吗？」，在手机上点「允许」即可；点过「一律允许」的设备会被记住；
- **不预置任何公钥**。不是「预先往 `/data/misc/adb/adb_keys` 塞一把 key」的单设备方案。

## 为什么需要它

Android 16 的 `adbd` 只有在 `ro.adb.secure=1` 时才会要求主机公钥，并把 `PK` 包发给框架的
`AdbDebuggingManager`。这个管理器里那条连 `adbd` seqpacket socket 的授权线程，**只在
`AdbService.setAdbEnabled(true, USB)` 时才启动**；而 `AdbService` 认为「USB 调试已启用」
的依据只有两个：

1. 开机时 `persist.sys.usb.config` 里含 `adb`（`AdbService.systemReady()` 据此设置
   `mIsAdbUsbEnabled`，`bootCompleted()` 再据此启动授权线程）；
2. `Settings.Global.ADB_ENABLED` 这个设置发生变化（设置页开关 / `settings put`）。

只用 root 手动 `setprop service.adb.tcp.port 5555; start adbd`，adbd 是起来了，但框架侧的授权
线程没有启动 —— `PK` 没人收，不弹框，主机永远 `unauthorized`。本模块在开机时把这两件事都做对。

## 工作流程

| 阶段 | 脚本 | 动作 |
|---|---|---|
| post-fs-data | `post-fs-data.sh` | 把 `adb` 追加进 `persist.sys.usb.config`（保留 mtp 等已有功能）；写 `persist.adb.tcp.port` / `service.adb.tcp.port`；`resetprop ro.adb.secure 1` |
| late_start service | `service.sh` | 等 `sys.boot_completed`；`settings put global adb_enabled 0` → 等 2s → `1`，让框架走完整的 `setAdbEnabled(false→true, USB)`，启动 `AdbDebuggingManager` 授权线程；`settings put global adb_allowed_connection_time 0` 防止已授权 key 7 天后被清理；重启 adbd 并在最多 3 轮内自检「running + 端口 LISTEN」 |
| 点「执行」按钮 | `action.sh` | 打印当前 adbd / 端口 / `adb_enabled` / 授权线程状态和最近日志 |
| 卸载 | `uninstall.sh` | 清空 `persist.adb.tcp.port`、`service.adb.tcp.port` 并重启 adbd；不动 `adb_keys` 和已授权设备 |

日志：`/data/local/tmp/dsh_adb_multidevice.log`（超过 256KB 自动只留最后 2000 行）。

## 安装

1. Magisk（20.4+）或 KernelSU 管理器 → 模块 → 从本地安装 → 选
   `frpeasy-adb-tcp-<版本>.zip`；
2. 重启；
3. 解锁并亮屏；
4. 在一台**没连过**的电脑上执行 `adb connect 手机IP:5555` → 手机上点「允许」。
   换另一台电脑再连一次，会再弹一次；同一台电脑以后不再弹。

## 验证

- 管理器里点模块的「执行」（`action.sh`），或看日志：

  ```sh
  tail -n 20 /data/local/tmp/dsh_adb_multidevice.log
  # 期望看到：
  # attempt 1 OK: adbd running, listening on 5555
  # init.svc.adbd=running
  # service.adb.tcp.port=5555
  # adb_enabled=1
  # listening=yes
  # auth_thread=connected
  ```

- 框架侧日志：

  ```sh
  logcat -d -s AdbDebuggingManager | tail -n 10
  # adbd socket connected        ← 授权线程已连上（弹框线程在跑）
  # Received public key: ...     ← 某台新设备来请求授权（紧接着手机就该弹框）
  ```

- 弹框组件自检：

  ```sh
  cmd package resolve-activity --brief --user 0 \
    -n com.android.systemui/com.android.systemui.usb.UsbDebuggingActivity
  ```

## 配置

端口默认 5555。要改端口，写 `/data/adb/dsh_adb_multidevice.conf`：

```
PORT=5555
```

- 文件名是持久的，模块升级不会覆盖（写在模块目录里的 `config` 会被升级覆盖）；
- 改完重启生效；别忘了把隧道/映射的目标端口一起改；
- 有效范围 1024–65535，非法值回落到 5555。

示例见同目录 `dsh_adb_multidevice.conf.example`。

## 故障排查

| 现象 | 检查 |
|---|---|
| 不弹框，主机一直 `unauthorized` | 日志里 `auth_thread=` 是否 `connected`；`logcat -d -s AdbDebuggingManager` 里有没有 `Received public key`。有 `Received` 却没有界面 → 屏幕锁着 / 组件被 ROM 禁了 |
| `auth_thread=unknown` | 确认 `adb_enabled=1` 且 `persist.sys.usb.config` 含 `adb`；本模块启动时已经做过 0→1 切换，若仍不行看是否有 ROM 屏蔽 `AdbDebuggingManager` |
| `listening=no` | `getprop init.svc.adbd` 是否 `running`；`service.adb.tcp.port` 是否是 `PORT`；端口是否被别的进程占了 |
| 以前装过单 key 版模块（`dsh-adb-authorizer`） | 卸载它，否则那把 key 对应的电脑会被免弹框放行 |
| 别处有脚本设过 `ro.adb.secure=0` | 删掉；本模块每次开机强制 `ro.adb.secure=1` |

## 兼容性

- 按 AOSP / LineageOS **Android 13–16** 源码核对：`AdbService`、`AdbDebuggingManager`、
  `UsbDebuggingActivity`、`packages/modules/adb` 的 `adbd_auth`；
- 在小米 11（Android 16，Magisk）实测：刷入重启后，新电脑连接会弹系统授权框，点允许后 ADB 正常；
- 依赖 root（Magisk 20.4+ / KernelSU）；不需要 LSPosed、不需要 WiFi。

## 安全

ADB 就是手机的完全控制权（`shell` 起步，root 手机还能 `su`）。把 5555 暴露到公网时，
请只通过带强制认证的隧道（如 frp stcp / 有访问控制的隧道）暴露，不要把 `adbd` 直接暴露在公网。
每个新设备第一次连接都必须在手机上亲手点「允许」，这是本模块刻意保留的行为。
