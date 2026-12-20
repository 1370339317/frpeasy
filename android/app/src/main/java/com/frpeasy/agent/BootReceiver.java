package com.frpeasy.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 开机 / 应用升级后自启。
 *
 * 两种模式必须走不同的同步性：
 *   - Root 模式：启动守护要调 su，属于慢操作（首次可能弹 Magisk 授权），
 *     必须 goAsync() + 后台线程，否则 onReceive 返回后进程可能被回收。
 *   - 普通模式：startForegroundService 必须**就在 onReceive 里同步调用**——
 *     BOOT_COMPLETED 给的"后台启动前台服务"豁免只在广播处理期间有效；
 *     以前把它丢进后台线程、还先跑两次 su，等于把启动挂在 su 上，
 *     普通手机上表现为"开机后有时候起不来"。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        Prefs p = Prefs.load(ctx);
        if (!p.autoStart || p.server.isEmpty() || p.token.isEmpty()) {
            return;
        }
        if (Prefs.rootMode(ctx)) {
            final PendingResult pr = goAsync();
            final Context app = ctx.getApplicationContext();
            new Thread(() -> {
                try {
                    RootManager.start(app, p);
                } finally {
                    pr.finish();
                }
            }, "root-boot").start();
            return;
        }

        // 普通模式：同步拉起前台服务（用 BOOT_COMPLETED 的豁免）。
        // 只有曾用过 Root 守护的设备才需要先清理(root) + 同步身份，
        // 那种情况走 goAsync 后台线程，清完再启动，保证同一 agent_id。
        if (Prefs.rootEver(ctx)) {
            final PendingResult pr = goAsync();
            final Context app = ctx.getApplicationContext();
            new Thread(() -> {
                try {
                    RootManager.stop();
                    RootManager.adoptRootStateToApp(app);
                    WatchdogReceiver.schedule(app);
                    startService(ctx, app);
                } finally {
                    pr.finish();
                }
            }, "boot-cleanup").start();
            return;
        }
        WatchdogReceiver.schedule(ctx);
        startService(ctx, ctx.getApplicationContext());
    }

    private static void startService(Context ctx, Context app) {
        Intent svc = new Intent(ctx, AgentService.class).setAction(AgentService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(svc);
            } else {
                ctx.startService(svc);
            }
        } catch (Throwable e) {
            // 失败原因写进日志区：常见于厂商拦截后台启动（自启动未放行）
            AgentService.appendLog("[boot] 开机拉起前台服务失败：" + e);
        }
    }
}
