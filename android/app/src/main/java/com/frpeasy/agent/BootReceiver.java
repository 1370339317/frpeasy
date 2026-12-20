package com.frpeasy.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 开机 / 应用升级后自启：仅在用户勾选了"开机自启"且已配置时拉起前台服务。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        Prefs p = Prefs.load(ctx);
        if (!p.autoStart || p.server.isEmpty() || p.token.isEmpty()) {
            return;
        }
        WatchdogReceiver.schedule(ctx);
        if (Prefs.rootMode(ctx)) {
            final android.content.Context app = ctx.getApplicationContext();
            final Prefs cfg = p;
            new Thread(() -> RootManager.start(app, cfg), "root-boot").start();
            return;
        }
        // 普通模式：先清掉可能残留的 root 守护/service.d（无 su 时立即返回），
        // 并同步 root 侧 state 到 App，再拉起前台服务 —— 保证只有一个 agent 身份。
        final android.content.Context app = ctx.getApplicationContext();
        new Thread(() -> {
            RootManager.stop();
            RootManager.adoptRootStateToApp(app);
            WatchdogReceiver.revive(app);
        }, "boot-service").start();
    }
}
