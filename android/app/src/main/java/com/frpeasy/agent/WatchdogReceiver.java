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
 * 两条独立链路，任意一条能跑起来就够：
 *   1. AlarmManager.setAndAllowWhileIdle（5 分钟一次，Doze 下也允许唤醒）
 *   2. JobScheduler 周期任务（15 分钟一次，setPersisted 重启后仍有效）
 *
 * 它们只是在"争取复活"。真正的保活仍然依赖：
 *   前台服务 + 唤醒锁 + Wi-Fi 锁 + Doze 白名单 + 厂商自启动白名单。
 */
public class WatchdogReceiver extends BroadcastReceiver {

    static final String ACTION_WATCHDOG = "com.frpeasy.agent.WATCHDOG";
    private static final int ALARM_REQ = 1001;
    private static final int JOB_ID = 2001;

    @Override
    public void onReceive(Context ctx, Intent intent) {
        revive(ctx);
        schedule(ctx);
    }

    /** 若服务没在跑就拉起（App 被系统冻结/杀掉后由看门狗触发）。 */
    static void revive(Context ctx) {
        Prefs p = Prefs.load(ctx);
        if (p.server.isEmpty() || p.token.isEmpty()) {
            return;
        }
        if (Prefs.rootMode(ctx)) {
            RootManager.start(ctx, p);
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

    /** 安排下一次检查（同时刷新 JobScheduler）。 */
    static void schedule(Context ctx) {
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
