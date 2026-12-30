package com.frpeasy.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * 前台服务：把打包在 APK 里的 Go agent（libfrpeasy_agent.so）跑起来。
 *
 * 为什么必须以 .so 形式执行：Android 10+ 的 W^X 策略禁止应用从自己的数据目录
 * 执行二进制（execve 返回 EACCES），只有 applicationInfo.nativeLibraryDir 下的
 * 文件是可执行的。所以 agent 被当作 native library 打进 APK，运行时从该目录 exec。
 */
public class AgentService extends Service {

    public static final String ACTION_START = "com.frpeasy.agent.START";
    public static final String ACTION_STOP = "com.frpeasy.agent.STOP";
    /** 用户手动点「开始」：即使旧 agent 还活着也换一个新进程，强制重建连接。 */
    public static final String ACTION_RESTART = "com.frpeasy.agent.RESTART";
    private static final String CHANNEL = "frpeasy-agent";
    private static final int NOTIF_ID = 1001;

    private static final int LOG_CAP = 400;
    private static final ArrayDeque<String> LOGS = new ArrayDeque<>();
    private static volatile boolean running;

    private volatile Process proc;
    private volatile boolean stopping;
    private volatile boolean restarting;
    private static volatile boolean switchingToRoot;

    /** 阻止看门狗/退出重启，并等待旧 App agent 真正退出及写完 state。 */
    static boolean stopForRoot(Context context) {
        switchingToRoot = true;
        WatchdogReceiver.cancel(context);
        try {
            context.startService(new Intent(context, AgentService.class).setAction(ACTION_STOP));
        } catch (Exception e) {
            if (isRunning()) return false;
        }
        long deadline = android.os.SystemClock.elapsedRealtime() + 10000;
        while (isRunning() && android.os.SystemClock.elapsedRealtime() < deadline) {
            try { Thread.sleep(100); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !isRunning();
    }

    static void endRootTransition() { switchingToRoot = false; }
    private static volatile boolean foregroundOk;
    private static volatile String foregroundError = "";

    /** 前台服务是否真的进入了前台状态（false 时进程会被系统当缓存进程冻结）。 */
    public static boolean isForegroundOk() {
        return foregroundOk;
    }

    public static String foregroundError() {
        return foregroundError == null ? "" : foregroundError;
    }
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static boolean isRunning() {
        return running;
    }

    public static List<String> tail(int n) {
        synchronized (LOGS) {
            List<String> out = new ArrayList<>(LOGS);
            int from = Math.max(0, out.size() - n);
            return out.subList(from, out.size());
        }
    }

    private static void log(String line) {
        synchronized (LOGS) {
            LOGS.addLast(line);
            while (LOGS.size() > LOG_CAP) {
                LOGS.removeFirst();
            }
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopping = true;
            stopAgent();
            foregroundOk = false;
            WatchdogReceiver.cancel(this);
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        // Root 守护已启用时，前台服务不该再起一份 agent：
        // 两套数据目录 → 两个 agent_id → 面板出现重复客户端、隧道绑定错乱。
        if (switchingToRoot || Prefs.rootMode(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            startForegroundCompat();
        } catch (Throwable e) {
            // 前台服务没起来 = 离开前台必被冻结（cached process）。
            // 把异常站成可见状态，界面直接显示，不再静默。
            foregroundOk = false;
            foregroundError = e.getClass().getSimpleName() + ": " + e.getMessage();
            log("[app] 启动前台服务失败：" + foregroundError);
            return START_STICKY;
        }
        // 看门狗：定时自检 + 复活（应用被冻结/杀掉后尽力拉回）
        WatchdogReceiver.schedule(this);

        Prefs p = Prefs.load(this);
        if (p.server.isEmpty() || p.token.isEmpty()) {
            log("[app] 未配置面板地址或安装令牌，服务不会启动");
            return START_STICKY;
        }
        boolean restart = intent != null && ACTION_RESTART.equals(intent.getAction());
        if (restarting) {
            return START_STICKY;
        }
        if (proc == null) {
            startAgent(p);
        } else if (restart) {
            // 旧 agent 可能还在重试退避里。用户重新打开 App 并点「开始」时，
            // 必须给一个全新进程，而不是因为 proc != null 就当没听见。
            restarting = true;
            log("[app] 用户点击开始：强制重启 agent，重建到面板的连接");
            new Thread(() -> {
                try {
                    stopAgent();
                    Prefs latest = Prefs.load(this);
                    if (!stopping && !switchingToRoot && !Prefs.rootMode(this)
                            && !latest.server.isEmpty() && !latest.token.isEmpty()) {
                        startAgent(latest);
                    }
                } finally {
                    restarting = false;
                }
            }, "agent-restart").start();
        }
        return START_STICKY;
    }

    private void startForegroundCompat() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "端口映射", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        int flags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        Intent stop = new Intent(this, AgentService.class).setAction(ACTION_STOP);
        PendingIntent psi = PendingIntent.getService(this, 1, stop, flags);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle("frpeasy 端口映射")
                .setContentText("正在后台保持隧道连接")
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(
                                this, android.R.drawable.ic_menu_close_clear_cancel),
                        "停止", psi).build());
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 34) {
            // Android 14+：必须显式传 type，且 manifest 要声明 specialUse + 对应权限。
            startForeground(NOTIF_ID, n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            // Android 10–13 不认识 SPECIAL_USE 这个位；传进去在部分 ROM 上会被判成
            // 非法类型而抛异常（Service 起不来 -> 离开前台立刻被冻结）。
            // 这些版本本来也不要求传 type，用两参数版本最稳。
            startForeground(NOTIF_ID, n);
        }
        foregroundOk = true;
        foregroundError = "";
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    /** agent 二进制：nativeLibraryDir 里的 lib*.so 是唯一可执行位置。 */
    private File agentBinary() {
        return new File(getApplicationInfo().nativeLibraryDir, "libfrpeasy_agent.so");
    }

    private File dataDir() {
        File d = new File(getFilesDir(), "agent");
        if (!d.exists() && !d.mkdirs()) {
            log("[app] 无法创建数据目录，将使用应用私有目录");
        }
        return d;
    }

    private void startAgent(Prefs p) {
        File bin = agentBinary();
        if (!bin.exists() || !bin.canExecute()) {
            log("[app] 找不到可执行的 agent：" + bin.getAbsolutePath()
                    + "（请确认 APK 内含 arm64-v8a / armeabi-v7a 的 libfrpeasy_agent.so）");
            return;
        }
        File data = dataDir();
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    bin.getAbsolutePath(),
                    "-server", p.server,
                    "-token", p.token,
                    "-data", data.getAbsolutePath(),
                    "-name", p.name);
            pb.environment().put("FRPEASY_ANDROID_APK", "1");
            pb.environment().put("FRPEASY_DEVICE_ID", Prefs.deviceId(this));
            // frpc 同样是二进制：Android 禁止从应用数据目录 exec，所以它也被打进
            // APK，以 libfrpcexec.so 的形式放在 nativeLibraryDir。这里通过环境变量
            // 告诉 agent "别下载、直接执行这个路径"。
            File frpc = new File(getApplicationInfo().nativeLibraryDir, "libfrpcexec.so");
            if (frpc.exists()) {
                pb.environment().put("FRPEASY_FRPC", frpc.getAbsolutePath());
                log("[app] 使用内置 frpc：" + frpc.getAbsolutePath());
            } else {
                log("[app] 未内置 frpc，agent 将尝试自行下载（Android 上大概率无法执行）");
            }
            pb.redirectErrorStream(true);
            acquireLocks();
            proc = pb.start();
            running = true;
            log("[app] 已启动 agent：" + bin.getName() + " → " + p.server);

            final Process cur = proc;
            new Thread(() -> pump(cur), "agent-out").start();
            new Thread(() -> supervise(cur, p), "agent-wait").start();
        } catch (Exception e) {
            log("[app] 启动失败：" + e.getMessage());
            running = false;
        }
    }

    private void pump(Process cur) {
        File logFile = new File(dataDir(), "app.log");
        try (BufferedReader r = new BufferedReader(new InputStreamReader(cur.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) {
                log(line);
                try (FileWriter w = new FileWriter(logFile, true)) {
                    w.write(line);
                    w.write('\n');
                } catch (IOException ignored) {
                    // 日志写盘失败不应影响隧道本身
                }
            }
        } catch (IOException ignored) {
        }
    }

    /** 进程退出后按退避重启；用户主动停止时不重启。 */
    private void supervise(Process cur, Prefs initial) {
        int backoff = 2;
        try {
            cur.waitFor();
        } catch (InterruptedException ignored) {
            return;
        }
        // 手动重启会把 proc 换成新进程；stopAgent() 会把它置空。
        // 不是当前 proc 就说明已经被替换/主动收走，不能再把新进程的状态清掉或重复拉起。
        if (proc != cur) {
            return;
        }
        proc = null;
        running = false;
        if (stopping) {
            log("[app] 已停止");
            return;
        }
        log("[app] agent 退出（code=" + cur.exitValue() + "），" + backoff + " 秒后重启");
        try {
            Thread.sleep(backoff * 1000L);
        } catch (InterruptedException ignored) {
            return;
        }
        if (!stopping && !switchingToRoot && !Prefs.rootMode(this) && proc == null && !restarting) {
            Prefs latest = Prefs.load(this);
            startAgent(latest.server.isEmpty() ? initial : latest);
        }
    }

    private void stopAgent() {
        Process cur = proc;
        if (cur != null) {
            cur.destroy();
            try {
                if (!cur.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    cur.destroyForcibly();
                    cur.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!cur.isAlive()) proc = null;
        }
        running = cur != null && cur.isAlive();
        releaseLocks();
    }

    /**
     * 拿住 CPU 与 Wi-Fi 的唤醒锁。
     *
     * 「不在前台就断」最常见的原因不是进程被杀，而是息屏后 CPU 进 Doze、Wi-Fi 进
     * 省电模式，TCP 连接静默卡死 —— 进程还活着，但隧道已经几年没收到包了。
     * PARTIAL_WAKE_LOCK 保住 CPU，WIFI_MODE_FULL_HIGH_PERF 保住 Wi-Fi 不休眠。
     */
    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "frpeasy:agent");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Throwable e) {
            log("[app] 获取 WakeLock 失败：" + e.getMessage());
        }
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "frpeasy:agent");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Throwable e) {
            log("[app] 获取 WifiLock 失败：" + e.getMessage());
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {
        }
    }

    /** 供界面把 Root/看门狗的结果写进同一个日志区。 */
    public static void appendLog(String line) {
        log(line);
    }

    /**
     * 用户从最近任务里划掉 App 时，前台服务在部分 ROM 上会被一起杀掉。
     * 这里立刻把它拉回来（stopWithTask=false 已保证不会被系统主动停止）。
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!stopping) {
            Intent restart = new Intent(getApplicationContext(), AgentService.class)
                    .setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) {
                getApplicationContext().startForegroundService(restart);
            } else {
                getApplicationContext().startService(restart);
            }
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        stopAgent();
        super.onDestroy();
    }
}
