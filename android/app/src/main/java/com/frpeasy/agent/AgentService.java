package com.frpeasy.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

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
    private static final String CHANNEL = "frpeasy-agent";
    private static final int NOTIF_ID = 1001;

    private static final int LOG_CAP = 400;
    private static final ArrayDeque<String> LOGS = new ArrayDeque<>();
    private static volatile boolean running;

    private Process proc;
    private volatile boolean stopping;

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
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        startForegroundCompat();
        Prefs p = Prefs.load(this);
        if (p.server.isEmpty() || p.token.isEmpty()) {
            log("[app] 未配置面板地址或安装令牌，服务不会启动");
            return START_STICKY;
        }
        if (proc == null) {
            startAgent(p);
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
        startForeground(NOTIF_ID, b.build());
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
            pb.redirectErrorStream(true);
            proc = pb.start();
            running = true;
            log("[app] 已启动 agent：" + bin.getName() + " → " + p.server);

            final Process cur = proc;
            new Thread(() -> pump(cur), "agent-out").start();
            new Thread(() -> supervise(cur, p), "agent-wait").start();
        } catch (IOException e) {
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
        if (!stopping) {
            Prefs latest = Prefs.load(this);
            startAgent(latest.server.isEmpty() ? initial : latest);
        }
    }

    private void stopAgent() {
        Process cur = proc;
        if (cur != null) {
            cur.destroy();
            proc = null;
        }
        running = false;
    }

    @Override
    public void onDestroy() {
        stopAgent();
        super.onDestroy();
    }
}
