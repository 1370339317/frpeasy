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
        Intent svc = new Intent(ctx, AgentService.class).setAction(AgentService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.startForegroundService(svc);
        } else {
            ctx.startService(svc);
        }
    }
}
