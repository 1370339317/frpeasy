package com.frpeasy.agent;

import android.app.job.JobParameters;
import android.app.job.JobService;

/**
 * JobScheduler 看门狗：比 AlarmManager 更耐系统清理（persisted job 重启后仍在）。
 * JobScheduler 的周期下限是 15 分钟，所以只作为"最后的兜底"。
 */
public class WatchdogJob extends JobService {

    @Override
    public boolean onStartJob(JobParameters params) {
        WatchdogReceiver.revive(this);
        WatchdogReceiver.schedule(this);
        return false; // 同步完成，不需要 reschedule
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
