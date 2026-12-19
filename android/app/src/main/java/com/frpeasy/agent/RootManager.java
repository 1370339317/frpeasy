package com.frpeasy.agent;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;

/**
 * Root 模式（su）：把 agent 脱离 App 进程托管给 root 守护。
 *
 * 为什么需要它：没有 root 时，agent 只能是 App 的子进程，系统一旦把 App 的进程组
 * 杀掉（厂商的省电策略、用户划掉任务、OOM），agent 和 frpc 一起没了；前台服务、
 * 唤醒锁、定时看门狗都只是在"争取不要被杀"。
 *
 * 有 root 之后可以做到：
 *   1. 把二进制拷到 /data/local/tmp/frpeasy-root（普通应用的数据目录不允许 exec）
 *   2. setsid 脱离会话 + nohup，父进程退出不影响它
 *   3. 写 /data/adb/service.d/frpeasy-agent.sh，让 Magisk / KernelSU / APatch
 *      在开机时直接把它拉起来 —— 这条链路不经过任何 Android 组件调度
 *
 * 代价：需要用户在 Magisk 里授权 su；卸载 App 不会自动清掉 root 侧的文件。
 */
final class RootManager {

    static final String DIR = "/data/local/tmp/frpeasy-root";

    private RootManager() {}

    /** 执行一段以 root 身份运行的脚本，返回合并后的输出。 */
    static String execSu(String script) {
        try {
            Process p = new ProcessBuilder("su", "-c", script)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            p.waitFor();
            sb.append("exit=").append(p.exitValue());
            return sb.toString();
        } catch (Exception e) {
            return "su 不可用：" + e.getMessage();
        }
    }

    /** 检查设备是否有可用的 su（root）。注意：首次调用可能触发 Magisk 授权弹窗。 */
    static boolean available() {
        String out = execSu("id");
        return out.contains("uid=0");
    }

    /** 是否已有 root 守护在运行（读 pid 文件并确认进程活着）。 */
    static boolean isRunning() {
        String out = execSu("D=" + DIR + "; " +
                "if [ -f $D/agent.pid ]; then P=$(cat $D/agent.pid); " +
                "if kill -0 $P 2>/dev/null; then echo ALIVE; else echo DEAD; fi; " +
                "else echo NONE; fi");
        return out.contains("ALIVE");
    }

    /** 把二进制放到可执行目录、生成 run.sh、拉起守护并写入开机脚本。 */
    static String start(Context ctx, Prefs p) {
        String nativeDir = ctx.getApplicationInfo().nativeLibraryDir;
        String agent = new File(nativeDir, "libfrpeasy_agent.so").getAbsolutePath();
        String frpc = new File(nativeDir, "libfrpcexec.so").getAbsolutePath();

        if (p.server.isEmpty() || p.token.isEmpty()) {
            return "面板地址或令牌为空";
        }
        String name = p.name.replace("'", "").replace("\n", " ");
        String server = p.server.replace("'", "");

        // run.sh 里用单引号包参数（令牌是 hex，不含单引号；地址/名称已过滤）
        String runSh =
                "#!/system/bin/sh\n" +
                "DIR=" + DIR + "\n" +
                "export FRPEASY_FRPC=$DIR/frpc\n" +
                "exec $DIR/frpeasy-agent -server '" + server + "' -token '" + p.token +
                "' -data $DIR/data -name '" + name + "' >> $DIR/agent.log 2>&1\n";

        String script =
                "set -e\n" +
                "DIR=" + DIR + "\n" +
                "mkdir -p $DIR && chmod 700 $DIR\n" +
                "cp -f '" + agent + "' $DIR/frpeasy-agent\n" +
                "cp -f '" + frpc + "' $DIR/frpc\n" +
                "cp -f '" + agent + "' $DIR/frpeasy-agent 2>/dev/null || true\n" +
                "chmod 755 $DIR/frpeasy-agent $DIR/frpc\n" +
                "cat > $DIR/run.sh <<'EOS'\n" + runSh + "EOS\n" +
                "chmod 755 $DIR/run.sh\n" +
                // 停掉旧的 root 守护（只杀这个路径的进程）
                "[ -f $DIR/agent.pid ] && kill $(cat $DIR/agent.pid) 2>/dev/null || true\n" +
                "pkill -f 'frpeasy-root/frpeasy-agent' 2>/dev/null || true\n" +
                "sleep 1\n" +
                // setsid + nohup：脱离 App 的进程组/会话，父进程死了它照样活着
                "(setsid sh $DIR/run.sh >/dev/null 2>&1 </dev/null &) ; sleep 1\n" +
                "ps -A | grep 'frpeasy-agent' | grep -v grep | head -1 | awk '{print $2}' > $DIR/agent.pid\n" +
                "cat $DIR/agent.pid\n" +
                // 开机自启：Magisk / KernelSU / APatch 都有 service.d，在 late_start 执行
                "if [ -d /data/adb/service.d ]; then\n" +
                "  printf '#!/system/bin/sh\\n(sleep 15; setsid sh %s/run.sh >/dev/null 2>&1 </dev/null) &\\nexit 0\\n' $DIR > /data/adb/service.d/frpeasy-agent.sh\n" +
                "  chmod 755 /data/adb/service.d/frpeasy-agent.sh\n" +
                "  echo BOOT_SCRIPT=service.d\n" +
                "else\n" +
                "  echo BOOT_SCRIPT=none\n" +
                "fi\n" +
                // 同时把 App 加进 Doze 白名单（root 直接改，不用弹框）
                "cmd deviceidle whitelist +com.frpeasy.agent 2>/dev/null && echo WHITELIST=ok || true\n" +
                "echo ROOT_START_OK\n";

        return execSu(script);
    }

    /** 停掉 root 守护并删除开机脚本。 */
    static String stop() {
        String script =
                "D=" + DIR + "\n" +
                "[ -f $D/agent.pid ] && kill $(cat $D/agent.pid) 2>/dev/null || true\n" +
                "pkill -f 'frpeasy-root/frpeasy-agent' 2>/dev/null || true\n" +
                "rm -f /data/adb/service.d/frpeasy-agent.sh\n" +
                "rm -f $D/agent.pid\n" +
                "echo ROOT_STOP_OK\n";
        return execSu(script);
    }
}
