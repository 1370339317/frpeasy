package com.frpeasy.agent;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * 图形界面：填面板地址与安装令牌 → 启动 → 前台服务常驻。
 *
 * 面向不熟悉命令行的用户：不需要装终端、不需要敲命令，也不依赖 root。
 * 支持深链预填（frpeasy://setup?server=...&token=...），面板可以生成二维码直接扫码。
 */
public class MainActivity extends Activity {

    private EditText edServer;
    private EditText edToken;
    private EditText edName;
    private CheckBox cbAuto;
    private CheckBox cbRoot;
    private TextView tvStatus;
    private TextView tvPerm;
    private TextView tvLog;
    // 权限请求码 + 一次性标志（避免"拒绝 -> 再要"死循环）
    private static final int REQ_PERM = 9001;
    private boolean askedNotifOnce;
    private boolean pendingStart;
    private ScrollView logScroll;
    // 日志每秒刷新会把 TextView 的选区清掉，导致"选不中、复制不了"。
    // 暂停刷新 + 一键复制，两条路都能拿到文本。
    private boolean logPaused;
    // Root 守护的后台探活（isRunning 走 su，放线程里，10 秒一次）
    private volatile int rootAlive = -1; // -1 未知 / 0 未运行 / 1 运行中
    private volatile boolean rootProbeBusy;
    private int pumpTick;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        loadPrefs();
        applyDeepLink(getIntent());

        // 启动时：列出权限状态，缺的自动申请（通知）；省电白名单在首次「开始」时提示
        refreshPerm();
        requestMissingPermissions(false);
        startLogPump();
    }

    @Override
    protected void onResume() {
        super.onResume();
        maybeFillFromClipboard();
        refreshPerm();
    }

    // ---------------------------- 权限 ----------------------------

    private boolean notifGranted() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private boolean batteryWhitelisted() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable e) {
            return false;
        }
    }

    /** 权限清单：哪些需要用户授权、哪些安装即授予。 */
    private String permSummary() {
        StringBuilder b = new StringBuilder("权限清单：\n");
        b.append("· 通知（POST_NOTIFICATIONS）：")
                .append(Build.VERSION.SDK_INT < 33 ? "系统版本 <13，无需授权"
                        : (notifGranted() ? "已授权" : "未授权 — 缺它前台服务通知不显示"))
                .append("\n");
        b.append("· 忽略电池优化：")
                .append(batteryWhitelisted() ? "已加入" : "未加入 — 未加入时息屏/后台可能被冻结")
                .append("\n");
        b.append("· 网络 / 前台服务 / 唤醒锁 / Wi-Fi / 开机广播：安装时自动授予，无需手动\n");
        b.append("· 自启动 / 后台运行：厂商系统设置项，程序无法检测 — 点「应用设置」手动放行");
        return b.toString();
    }

    private void refreshPerm() {
        if (tvPerm != null) {
            tvPerm.setText(permSummary());
        }
    }

    /**
     * 申请缺失的运行时权限。
     * @param includeBattery 是否顺带打开「忽略电池优化」的授权页
     */
    private void requestMissingPermissions(boolean includeBattery) {
        refreshPerm();
        boolean needNotif = Build.VERSION.SDK_INT >= 33 && !notifGranted();
        if (needNotif) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_PERM);
        }
        if (includeBattery && !batteryWhitelisted()) {
            askBattery();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERM) {
            return;
        }
        refreshPerm();
        boolean ok = grantResults.length > 0
                && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
        toast(ok ? "通知权限已授予" : "未授予通知权限：服务仍可运行，但通知栏不显示常驻通知");
        // 用户点「开始」触发的授权：无论允许与否都继续启动，不把流程卡死
        if (pendingStart) {
            pendingStart = false;
            askedNotifOnce = true;
            startAgent();
        }
    }

    /** 使用前检查：缺通知权限先要；省电白名单未加则提示（不阻塞启动）。 */
    private boolean checkPermissionsBeforeUse() {
        refreshPerm();
        if (Build.VERSION.SDK_INT >= 33 && !notifGranted() && !askedNotifOnce) {
            pendingStart = true;
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_PERM);
            return false;
        }
        if (!batteryWhitelisted()) {
            toast("建议加入省电白名单，否则切到后台可能被系统冻结");
            askBattery();
        }
        return true;
    }

    /**
     * 回前台时看一眼剪贴板：如果里面是 frpeasy://setup?... 或含 server=/token= 的文本，
     * 就自动填好。Android 10+ 只允许有焦点的前台应用读剪贴板，onResume 正好满足。
     *
     * 这条路径的意义：用户从微信/浏览器复制了安装地址后，不需要回来一个字段一个字段地粘。
     */
    private void maybeFillFromClipboard() {
        if (!edServer.getText().toString().trim().isEmpty()
                && !edToken.getText().toString().trim().isEmpty()) {
            return;
        }
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null
                    || cm.getPrimaryClip().getItemCount() == 0) {
                return;
            }
            CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            String text = cs == null ? "" : cs.toString().trim();
            int q = text.indexOf("server=");
            if (q < 0) {
                return;
            }
            Uri u = Uri.parse("frpeasy://setup?" + text.substring(q));
            String server = u.getQueryParameter("server");
            String token = u.getQueryParameter("token");
            if (server != null && !server.trim().isEmpty()) {
                edServer.setText(Prefs.normalizeServer(server));
            }
            if (token != null && !token.trim().isEmpty()) {
                edToken.setText(token.trim());
            }
            toast("已从剪贴板填入面板地址与令牌");
        } catch (Exception ignored) {
            // 读不到就算了，用户仍可手动粘贴
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        applyDeepLink(intent);
    }

    private View buildUi() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("frpeasy 端口映射  v" + appVersion());
        title.setTextSize(20);
        title.setPadding(0, 0, 0, dp(8));
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("填入面板地址与安装令牌（面板「客户端」页可复制），点开始即可在后台保持连接。不需要 root。");
        hint.setTextSize(13);
        hint.setPadding(0, 0, 0, dp(12));
        root.addView(hint);

        edServer = field(root, "面板地址，如 http://1.2.3.4:28080", InputType.TYPE_TEXT_VARIATION_URI);
        edToken = field(root, "安装令牌", InputType.TYPE_CLASS_TEXT);
        edName = field(root, "本机名称（面板上显示用）", InputType.TYPE_CLASS_TEXT);

        cbAuto = new CheckBox(this);
        cbAuto.setText("开机自动启动");
        cbAuto.setChecked(true);
        root.addView(cbAuto);

        cbRoot = new CheckBox(this);
        cbRoot.setText("Root 守护（su，强保活，重启后仍生效）");
        root.addView(cbRoot);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(12), 0, dp(8));
        row.addView(button("开始", v -> {
            askedNotifOnce = false;
            startAgent();
        }));
        row.addView(button("停止", v -> stopAgent()));
        row.addView(button("应用 Root 守护", v -> applyRootMode()));
        root.addView(row);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, 0, 0, dp(12));
        row2.addView(button("省电白名单", v -> askBattery()));
        row2.addView(button("暂停日志", v -> {
            logPaused = !logPaused;
            toast(logPaused ? "日志已暂停，可长按选择复制" : "日志已恢复刷新");
        }));
        row2.addView(button("复制日志", v -> copyLog()));
        row2.addView(button("权限检查", v -> {
            askedNotifOnce = false;
            requestMissingPermissions(true);
        }));
        row2.addView(button("Root 日志", v -> dumpRootLog()));
        row2.addView(button("应用设置", v -> openAppSettings()));
        root.addView(row2);

        tvStatus = new TextView(this);
        tvStatus.setTextSize(14);
        tvStatus.setPadding(0, 0, 0, dp(8));
        root.addView(tvStatus);

        tvPerm = new TextView(this);
        tvPerm.setTextSize(12);
        tvPerm.setPadding(0, 0, 0, dp(8));
        root.addView(tvPerm);

        tvLog = new TextView(this);
        tvLog.setTextSize(11);
        tvLog.setTextIsSelectable(true);
        tvLog.setGravity(Gravity.START);

        logScroll = new ScrollView(this);
        logScroll.addView(tvLog);
        root.addView(logScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private EditText field(LinearLayout parent, String hint, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(inputType);
        e.setSingleLine(true);
        parent.addView(e, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        return b;
    }

    private void loadPrefs() {
        Prefs p = Prefs.load(this);
        edServer.setText(p.server);
        edToken.setText(p.token);
        edName.setText(p.name);
        cbAuto.setChecked(p.autoStart);
        cbRoot.setChecked(Prefs.rootMode(this));
    }

    /** 深链预填：frpeasy://setup?server=http://x:28080&token=abc */
    private void applyDeepLink(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        if (data == null) {
            return;
        }
        String server = data.getQueryParameter("server");
        String token = data.getQueryParameter("token");
        String name = data.getQueryParameter("name");
        if (server != null) {
            edServer.setText(Prefs.normalizeServer(server));
        }
        if (token != null) {
            edToken.setText(token.trim());
        }
        if (name != null && !name.trim().isEmpty()) {
            edName.setText(name.trim());
        }
    }

    private void startAgent() {
        String server = Prefs.normalizeServer(edServer.getText().toString());
        String token = edToken.getText().toString().trim();
        String name = edName.getText().toString().trim();
        if (server.isEmpty() || token.isEmpty()) {
            toast("请先填写面板地址与安装令牌");
            return;
        }
        if (!server.startsWith("http://") && !server.startsWith("https://")) {
            toast("面板地址必须以 http:// 或 https:// 开头");
            return;
        }
        if (name.isEmpty()) {
            name = Prefs.defaultName();
            edName.setText(name);
        }
        Prefs.save(this, server, token, name, cbAuto.isChecked());

        if (!checkPermissionsBeforeUse()) {
            return; // 等用户在系统弹窗里授权，回调里会继续
        }

        if (cbRoot.isChecked()) {
            // 交给 root 守护：它脱离 App 进程，App 被杀也不受影响
            // fromStart=true：若本机 su 已不可用，直接降级启动普通模式，
            // 不让「Root 掉了 → 普通模式也启动不了」把设备锁死。
            applyRootMode(true);
            return;
        }
        startNormalMode();
    }

    /**
     * 普通（前台服务）模式：
     *  1) su 可用：停掉 root 守护并把 root 侧 agent.state 取回 App 数据目录，
     *     沿用同一个 agent_id；任一步失败仍不启动，避免两个身份同时在线。
     *  2) su 不可用（root 掉了）：跳过无法执行的清理，清掉 root_mode 后按普通
     *     模式启动；APK 的 device_id / 本地 state 仍在，面板按 device_id 认回
     *     原 agent_id，已绑定隧道可以继续用。
     */
    private void startNormalMode() {
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            if (Prefs.rootMode(app) || Prefs.rootEver(app)) {
                String prepared = RootManager.prepareNormal(app);
                boolean noSu = RootManager.NORMAL_NO_SU.equals(prepared);
                if (!noSu && !RootManager.NORMAL_ROOT_RETIRED.equals(prepared)) {
                    AgentService.appendLog("[app] Root 身份迁移失败，未启动普通模式: " + prepared);
                    runOnUiThread(() -> toast("Root 身份迁移失败，未启动普通模式；请查看 Root 日志"));
                    return;
                }
                // 只有 root 已停且身份同步成功，或明确确认 su 不可用降级时才解除防重保护。
                Prefs.setRootMode(app, false);
                if (noSu) {
                    AgentService.appendLog("[app] 未检测到 su，跳过旧 Root 清理，按普通模式启动（沿用本机设备身份）");
                }
            }
            runOnUiThread(() -> launchNormalService("已启动，正在连接面板"));
        }, "prep-service").start();
    }

    private void launchNormalService(String message) {
        // 手动点「开始」用 ACTION_RESTART：旧 agent 即使还活着也换新进程，
        // 否则它卡在重试退避里时，用户重新打开 App 点开始也没有任何效果。
        Intent svc = new Intent(this, AgentService.class).setAction(AgentService.ACTION_RESTART);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
        toast(message);
    }

    /**
     * 启用 / 停用 Root 守护（su）。
     *
     * 所有 su 调用都在后台线程：首次调用会弹 Magisk 授权框，在 UI 线程等会 ANR。
     */
    private void applyRootMode() {
        applyRootMode(false);
    }

    private void applyRootMode(final boolean fromStart) {
        final boolean want = cbRoot.isChecked();
        toast(want
                ? (fromStart ? "正在检测 Root 环境…" : "正在重启 Root 守护…")
                : "正在停止 Root 守护…");
        if (!want) {
            new Thread(() -> {
                if (!RootManager.available()) {
                    Prefs.setRootMode(MainActivity.this, false);
                    WatchdogReceiver.cancel(MainActivity.this);
                    AgentService.appendLog("[root] 未检测到 su，无法清理 Root 守护；已清除陈旧的 Root 模式开关");
                    runOnUiThread(() -> {
                        cbRoot.setChecked(false);
                        toast("未检测到 su，已清除 Root 模式");
                    });
                    return;
                }
                String out = RootManager.stop();
                boolean ok = out.contains("ROOT_STOP_OK") && RootManager.adoptRootStateToApp(this);
                if (ok) {
                    Prefs.setRootMode(this, false);
                    WatchdogReceiver.cancel(this);
                }
                runOnUiThread(() -> {
                    appendLog(out);
                    toast(ok ? "已停止 Root 守护并同步身份" : "Root 停止/身份同步失败");
                });
            }, "root-stop").start();
            return;
        }
        new Thread(() -> {
            if (!RootManager.available()) {
                // root 掉了：root_mode 是陈旧开关，必须清掉，否则普通服务会被
                // AgentService.onStartCommand 里的 root_mode 防重保护直接挡掉。
                Prefs.setRootMode(MainActivity.this, false);
                WatchdogReceiver.schedule(MainActivity.this); // 改回普通模式看门狗
                AgentService.appendLog("[root] 未检测到 su（需要 Magisk / KernelSU 授权），停用 Root 模式"
                        + (fromStart ? "并改用普通模式启动" : ""));
                runOnUiThread(() -> {
                    cbRoot.setChecked(false);
                    if (fromStart) {
                        launchNormalService("未检测到 su，已改用普通模式启动");
                    } else {
                        toast("未检测到 su（需要 Magisk / KernelSU 授权）");
                    }
                });
                return;
            }
            Prefs p = Prefs.load(MainActivity.this);
            if (p.server.isEmpty() || p.token.isEmpty()) {
                runOnUiThread(() -> toast("请先填写面板地址与安装令牌"));
                return;
            }
            if (!AgentService.stopForRoot(this)) {
                AgentService.endRootTransition();
                runOnUiThread(() -> toast("App agent 未退出，未启动 Root 守护"));
                return;
            }
            String out = RootManager.start(MainActivity.this, p);
            boolean ok = out.contains("ROOT_START_OK");
            if (ok) {
                Prefs.setRootMode(MainActivity.this, true);
                // 系统可能把整棵 root 进程树（run.sh/agent/frpc）一起清掉。
                // JobScheduler 只做 isRunning() 检查，真死了才拉回，活着绝不会打断隧道。
                WatchdogReceiver.schedule(MainActivity.this);
            }
            AgentService.endRootTransition();
            runOnUiThread(() -> {
                appendLog(out);
                toast(ok ? "Root 守护已启动" : "Root 守护启动失败，见日志");
            });
        }, "root-start").start();
    }

    private void appendLog(String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        for (String line : text.split("\n")) {
            AgentService.appendLog("[root] " + line);
        }
    }

    private void stopAgent() {
        // Root 模式下正在跑的是 su 守护（不是 App 的前台服务）：
        // 只发 ACTION_STOP 停 AgentService 根本停不掉它 —— 以前按「停止」没反应。
        if (Prefs.rootMode(this) || cbRoot.isChecked()) {
            new Thread(() -> {
                if (!RootManager.available()) {
                    Prefs.setRootMode(MainActivity.this, false);
                    WatchdogReceiver.cancel(MainActivity.this);
                    AgentService.appendLog("[root] 未检测到 su，已清除陈旧的 Root 模式并停止");
                    runOnUiThread(() -> {
                        cbRoot.setChecked(false);
                        rootAlive = 0;
                        stopService(new Intent(MainActivity.this, AgentService.class));
                        toast("未检测到 su，已清除 Root 模式并停止");
                    });
                    return;
                }
                String out = RootManager.stop();
                boolean ok = out.contains("ROOT_STOP_OK") && RootManager.adoptRootStateToApp(this);
                if (ok) {
                    Prefs.setRootMode(this, false);
                    WatchdogReceiver.cancel(this);
                }
                runOnUiThread(() -> {
                    if (ok) { cbRoot.setChecked(false); rootAlive = 0; }
                    appendLog(out);
                    toast(ok ? "已停止 Root 守护（开机自启也已移除）" : "Root 停止/身份同步失败");
                });
            }, "root-stop").start();
            return;
        }
        Intent svc = new Intent(this, AgentService.class).setAction(AgentService.ACTION_STOP);
        startService(svc);
        toast("已停止");
    }

    /** 省电优化是本类应用最大的隐性杀手：不加白名单，锁屏后会被系统冻结。 */
    private void askBattery() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                toast("已在本机省电白名单中");
                return;
            }
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            // 部分定制 ROM 没有这个入口，退回到设置页
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                toast("请手动在系统设置中允许后台运行");
            }
        }
    }

    /** 打开系统「应用信息」页：自启动 / 后台限制 / 电池策略 都在这里改。 */
    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            toast("打不开应用设置：" + e.getMessage());
        }
    }

    private void clearLog() {
        tvLog.setText("");
    }

    /** 一键把当前日志写进剪贴板 —— 用户排错时最需要的就是"能贴出来"。 */
    private void copyLog() {
        StringBuilder sb = new StringBuilder();
        for (String l : AgentService.tail(400)) {
            sb.append(l).append('\n');
        }
        if (sb.length() == 0) {
            toast("暂无日志");
            return;
        }
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null) {
            toast("剪贴板不可用");
            return;
        }
        cm.setPrimaryClip(android.content.ClipData.newPlainText("frpeasy log", sb.toString()));
        toast("日志已复制（" + sb.length() + " 字符）");
    }

    private void startLogPump() {
        final android.os.Handler h = new android.os.Handler(getMainLooper());
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (logPaused) {
                    tvStatus.setText(AgentService.isRunning() ? "状态：运行中（日志已暂停）" : "状态：未运行（日志已暂停）");
                    h.postDelayed(this, 1000);
                    return;
                }
                List<String> lines = AgentService.tail(120);
                StringBuilder sb = new StringBuilder();
                for (String l : lines) {
                    sb.append(l).append('\n');
                }
                tvLog.setText(sb.toString());
                pumpTick++;
                if (Prefs.rootMode(MainActivity.this) && pumpTick % 30 == 0 && !rootProbeBusy) {
                    rootProbeBusy = true;
                    new Thread(() -> {
                        rootAlive = RootManager.isRunning() ? 1 : 0;
                        rootProbeBusy = false;
                    }, "root-probe").start();
                }
                tvStatus.setText(buildStatusLine());
                logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
                h.postDelayed(this, 1000);
            }
        }, 300);
    }

    private String buildStatusLine() {
        StringBuilder b = new StringBuilder();
        boolean root = Prefs.rootMode(this);
        if (root) {
            // Root 模式下 App 自己的前台服务本来就不跑，"agent：未运行"只会误导
            b.append("Root 守护进程：")
                    .append(rootAlive == 1 ? "运行中" : rootAlive == 0 ? "未运行（看「Root 日志」）" : "检测中…");
        } else {
            b.append(AgentService.isRunning() ? "agent：运行中" : "agent：未运行");
            if (AgentService.isForegroundOk()) {
                b.append(" · 前台服务：已进入前台");
            } else {
                String e = AgentService.foregroundError();
                b.append(" · 前台服务：").append(e.isEmpty() ? "未启动" : "失败(" + e + ")");
            }
        }
        try {
            boolean notif = Build.VERSION.SDK_INT < 33
                    || checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            b.append(" · 通知：").append(notif ? "已授权" : "未授权");
        } catch (Throwable ignored) {
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            boolean bat = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            b.append(" · 省电白名单：").append(bat ? "已加入" : "未加入");
        } catch (Throwable ignored) {
        }
        return b.toString();
    }

    /** 把 root 侧 run.log / agent.log / 进程列表抓回来贴进日志区（不用 adb 也能看）。 */
    private void dumpRootLog() {
        new Thread(() -> {
            String out = RootManager.tailLog();
            runOnUiThread(() -> {
                appendLog(out);
                toast("已抓取 Root 日志，见上方日志区");
            });
        }, "root-log").start();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /** 当前安装包版本（来自 AndroidManifest versionName，CI 由 -PappVersion 注入）。 */
    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
