package com.frpeasy.agent;

import android.app.job.JobParameters;
import android.app.job.JobService;

/**
 * JobScheduler 看门狗：比 AlarmManager 更耐系统清理（persisted job 重启后仍在）。
 * JobScheduler 的周期下限是 15 分钟，所以只作为"最后的兜底"。
 *
 * 必须在后台线程做复活检查：root 模式下 isRunning()/start() 要走 su，
 * 在主线程阻塞超过 ~10 秒会被系统判 "timed out while starting" 并不断重试 ——
 * 那正是 2026-12-20 「root agent 每 10 秒被杀一次」事故的放大器。
 * 因此 onStartJob 立即返回 true，做完后调 jobFinished。
 */
public class WatchdogJob extends JobService {

    @Override
    public boolean onStartJob(JobParameters params) {
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            try {
                if (Prefs.rootMode(app)) {
                    WatchdogReceiver.reviveRoot(app, Prefs.load(app));
                } else {
                    WatchdogReceiver.revive(app);
                    WatchdogReceiver.schedule(app);
                }
            } catch (Throwable ignored) {
            } finally {
                jobFinished(params, false);
            }
        }, "watchdog-job").start();
        return true; // 异步完成
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
