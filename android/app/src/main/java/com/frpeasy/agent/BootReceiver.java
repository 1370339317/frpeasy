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
        final String action = intent == null ? null : intent.getAction();
        final boolean packageReplaced = Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
        final boolean bootCompleted = Intent.ACTION_BOOT_COMPLETED.equals(action);
        if (!packageReplaced && !bootCompleted) {
            return;
        }

        Prefs p = Prefs.load(ctx);
        if (p.server.isEmpty() || p.token.isEmpty()) {
            return;
        }
        final boolean rootMode = Prefs.rootMode(ctx);
        // 升级仅刷新已启用的 Root 守护；用户点「停止」会清除 root_mode，
        // 不能因为 auto_start 尚为 true 就在升级广播中启动普通服务。
        // 开机广播仍严格遵守 auto_start，保持普通模式原有自启行为。
        if (packageReplaced ? !rootMode : !p.autoStart) {
            return;
        }
        if (rootMode) {
            // 系统托管兜底：即使系统把 service.d 拉起的整棵 root 进程树杀掉，
            // 15 分钟级 JobScheduler 也会检查并在确实没运行时恢复。
            WatchdogReceiver.schedule(ctx);
            // 区分两种广播：
            //  · MY_PACKAGE_REPLACED（覆盖安装新 APK）：必须强制重来一次，
            //    让 RootManager 把 /data/local/tmp 下的二进制换成新包里的版本；
            //  · BOOT_COMPLETED：service.d 已经在（或马上会）拉起 run.sh，
            //    这里只在「确实没在跑」时才启动，绝不无条件先杀再拉 ——
            //    否则每次开机都会把刚起的 agent 打断一次。
            final boolean force = packageReplaced;
            final PendingResult pr = goAsync();
            final Context app = ctx.getApplicationContext();
            new Thread(() -> {
                try {
                    if (force || !RootManager.isRunning()) {
                        if (!RootManager.available()) {
                            // root 掉了的机器重启后不能只尝试 Root 然后静默失败：
                            // 清掉陈旧 root_mode，降级拉起普通前台服务。
                            Prefs.setRootMode(app, false);
                            AgentService.appendLog("[boot] 未检测到 su，Root 模式不可用，改用普通模式启动");
                            WatchdogReceiver.schedule(app);
                            startService(ctx, app);
                        } else {
                            RootManager.start(app, p);
                        }
                    }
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
                    String prepared = RootManager.prepareNormal(app);
                    boolean noSu = RootManager.NORMAL_NO_SU.equals(prepared);
                    if (!noSu && !RootManager.NORMAL_ROOT_RETIRED.equals(prepared)) {
                        AgentService.appendLog("[boot] Root 身份迁移失败，未启动普通模式: " + prepared);
                        return;
                    }
                    Prefs.setRootMode(app, false);
                    if (noSu) {
                        AgentService.appendLog("[boot] 未检测到 su，跳过旧 Root 清理，按普通模式启动");
                    }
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
