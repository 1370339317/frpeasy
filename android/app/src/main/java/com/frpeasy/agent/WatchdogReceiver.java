package com.frpeasy.agent;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 看门狗：定时检查 agent 是否还活着，不在就拉起来。
 *
 * 2026-12-20 事故（root 模式「经常掉」的真凶）：
 *   旧实现的 revive() 在 root 模式下**无条件**调用 RootManager.start()，而 start() 会先
 *   杀掉旧 agent 再重拉。WatchdogJob.onStartJob 又在主线程同步跑它（execSu 阻塞 10 秒以上），
 *   JobScheduler 判 "timed out while starting" 并重试，于是每 10~20 秒就把 root agent
 *   杀一次、重拉一次，ADB 隧道跟着反复掉线。
 *
 * 现在：
 *   1. root 模式下先 isRunning()，活着就什么都不做（绝不无谓重启）；
 *   2. 所有 su 调用都在后台线程（onReceive 用 goAsync，JobService 用线程 + jobFinished）；
 *   3. root 模式不再安排这条看门狗（run.sh 自己就是 5 秒级守护循环）。
 */
public class WatchdogReceiver extends BroadcastReceiver {

    static final String ACTION_WATCHDOG = "com.frpeasy.agent.WATCHDOG";
    private static final int ALARM_REQ = 1001;
    private static final int JOB_ID = 2001;

    @Override
    public void onReceive(Context ctx, Intent intent) {
        final Context app = ctx.getApplicationContext();
        Prefs p = Prefs.load(app);
        if (p.server.isEmpty() || p.token.isEmpty()) {
            return;
        }
        if (Prefs.rootMode(app)) {
            // su 是慢操作：必须 goAsync + 后台线程，否则进程可能在完成前被回收
            final PendingResult pr = goAsync();
            new Thread(() -> {
                try {
                    reviveRoot(app, p);
                } finally {
                    pr.finish();
                }
            }, "watchdog-root").start();
            return;
        }
        revive(app);
        schedule(app);
    }

    /** 若服务没在跑就拉起（App 被系统冻结/杀掉后由看门狗触发）。 */
    static void revive(Context ctx) {
        Prefs p = Prefs.load(ctx);
        if (p.server.isEmpty() || p.token.isEmpty()) {
            return;
        }
        if (Prefs.rootMode(ctx)) {
            reviveRoot(ctx, p);
            return;
        }
        if (AgentService.isRunning()) {
            return;
        }
        Intent svc = new Intent(ctx, AgentService.class).setAction(AgentService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(svc);
            } else {
                ctx.startService(svc);
            }
        } catch (Throwable ignored) {
            // Android 12+ 后台启动前台服务可能被系统拒绝；下一次看门狗再试
        }
    }

    /**
     * root 模式下的看门狗：**只在守护真的不在时才启动**。
     * 用 isRunning()（读 /proc cmdline）判断，活着直接返回 —— 不允许"先杀再拉"。
     */
    static void reviveRoot(Context ctx, Prefs p) {
        try {
            if (RootManager.isRunning()) {
                return;
            }
            if (!RootManager.available()) {
                // root 掉了：继续反复 su 只会一直失败；解除陈旧 root_mode 并转普通模式看门狗。
                Prefs.setRootMode(ctx, false);
                AgentService.appendLog("[root] 未检测到 su，停用 Root 模式并改用普通模式");
                WatchdogReceiver.schedule(ctx);
                revive(ctx);
                return;
            }
            RootManager.start(ctx.getApplicationContext(), p);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 安排下一次检查（刷新 AlarmManager / JobScheduler）。
     *
     * Root 模式也要保留这把「App 进程里」的兜底：run.sh 的守护循环能扛住 agent 自己退出，
     * 但如果系统把 root 进程整棵杀光，run.sh 也一起没了。JobScheduler 由系统托管、
     * 每 15 分钟只做一次 isRunning()；真的死了才拉回。不能在活着时重启。
     *
     * Root 模式不挂 5 分钟 AlarmManager（少一次无谓唤醒），只留 JobScheduler。
     */
    static void schedule(Context ctx) {
        if (!Prefs.rootMode(ctx)) {
            try {
                AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
                if (am != null) {
                    Intent i = new Intent(ctx, WatchdogReceiver.class).setAction(ACTION_WATCHDOG);
                    int f = PendingIntent.FLAG_UPDATE_CURRENT;
                    if (Build.VERSION.SDK_INT >= 23) {
                        f |= PendingIntent.FLAG_IMMUTABLE;
                    }
                    PendingIntent pi = PendingIntent.getBroadcast(ctx, ALARM_REQ, i, f);
                    long at = System.currentTimeMillis() + 5 * 60 * 1000L;
                    if (Build.VERSION.SDK_INT >= 23) {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
                    } else {
                        am.set(AlarmManager.RTC_WAKEUP, at, pi);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) {
                JobInfo ji = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, WatchdogJob.class))
                        .setPeriodic(15 * 60 * 1000L)
                        .setPersisted(true)
                        .build();
                js.schedule(ji);
            }
        } catch (Throwable ignored) {
        }
    }

    static void cancel(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                Intent i = new Intent(ctx, WatchdogReceiver.class).setAction(ACTION_WATCHDOG);
                int f = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) {
                    f |= PendingIntent.FLAG_IMMUTABLE;
                }
                PendingIntent pi = PendingIntent.getBroadcast(ctx, ALARM_REQ, i, f);
                am.cancel(pi);
            }
        } catch (Throwable ignored) {
        }
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) {
                js.cancel(JOB_ID);
            }
        } catch (Throwable ignored) {
        }
    }
}
