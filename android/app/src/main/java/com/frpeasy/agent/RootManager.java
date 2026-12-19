package com.frpeasy.agent;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Root 模式（su）：把 agent 脱离 App 进程托管给 root 守护。
 *
 * 为什么需要它：没有 root 时，agent 只能是 App 的子进程，系统一旦把 App 的进程组
 * 杀掉（厂商的省电策略、用户划掉任务、OOM），agent 和 frpc 一起没了；前台服务、
 * 唤醒锁、定时看门狗都只是在"争取不要被杀"。
 *
 * 有 root 之后可以做到：
 *   1. 把二进制拷到 /data/local/tmp/frpeasy-root（普通应用的数据目录不允许 exec）
 *   2. nohup 启动，父进程退出不影响它
 *   3. 写 /data/adb/service.d/frpeasy-agent.sh，让 Magisk / KernelSU / APatch
 *      在开机时直接把它拉起来 —— 这条链路不经过任何 Android 组件调度
 *
 * 2026-12-19 踩过的坑：第一版用 `pkill -f 'frpeasy-root/frpeasy-agent'` 停旧实例，
 * 而 su 的 cmdline 就是整段脚本、本身包含这个字符串，pkill 把自己杀掉 ——
 * 表现是"只有一个结束码 143，没有任何 frpc 日志"。现在一律按 /proc/<pid>/cmdline
 * 的**前缀**匹配，且跳过自身。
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

    /** 是否已有 root 守护在运行（按 /proc 里的 cmdline 前缀判断）。 */
    static boolean isRunning() {
        String out = execSu("""
                D=/data/local/tmp/frpeasy-root
                for p in /proc/[0-9]*; do
                  cmd=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null) || continue
                  case "$cmd" in
                    $D/frpeasy-agent*) echo ALIVE; exit 0 ;;
                  esac
                done
                echo DEAD
                """);
        return out.contains("ALIVE");
    }

    /** 把 run.sh / boot.sh 写到 App 私有目录，再由 su 拷进可执行目录。 */
    private static File writeTemp(Context ctx, String name, String content) throws Exception {
        File f = new File(ctx.getFilesDir(), name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        return f;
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

        String bootSh =
                "#!/system/bin/sh\n" +
                "(sleep 15; nohup sh " + DIR + "/run.sh >/dev/null 2>&1 </dev/null) &\n" +
                "exit 0\n";

        File runFile;
        File bootFile;
        try {
            runFile = writeTemp(ctx, "root-run.sh", runSh);
            bootFile = writeTemp(ctx, "root-boot.sh", bootSh);
        } catch (Exception e) {
            return "写临时脚本失败：" + e.getMessage();
        }

        // 注意：脚本里**不能出现** pkill -f 之类的自匹配写法（见类注释）。
        String script =
                "set -e\n" +
                "DIR=" + DIR + "\n" +
                "mkdir -p $DIR && chmod 700 $DIR\n" +
                "cp -f '" + agent + "' $DIR/frpeasy-agent\n" +
                "cp -f '" + frpc + "' $DIR/frpc\n" +
                "chmod 755 $DIR/frpeasy-agent $DIR/frpc\n" +
                "cp -f '" + runFile.getAbsolutePath() + "' $DIR/run.sh\n" +
                "chmod 755 $DIR/run.sh\n" +
                // 停旧实例：只认 /proc/<pid>/cmdline 以 $DIR/frpeasy-agent 开头的进程
                "for p in /proc/[0-9]*; do\n" +
                "  pid=${p#/proc/}\n" +
                "  [ \"$pid\" = \"$$\" ] && continue\n" +
                "  cmd=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null) || continue\n" +
                "  case \"$cmd\" in $DIR/frpeasy-agent*) kill $pid 2>/dev/null || true ;; esac\n" +
                "done\n" +
                "sleep 1\n" +
                "nohup sh $DIR/run.sh >/dev/null 2>&1 </dev/null &\n" +
                "sleep 1\n" +
                // 找真实 pid
                "PID=\n" +
                "for p in /proc/[0-9]*; do\n" +
                "  pid=${p#/proc/}\n" +
                "  cmd=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null) || continue\n" +
                "  case \"$cmd\" in $DIR/frpeasy-agent*) PID=$pid; break ;; esac\n" +
                "done\n" +
                "if [ -n \"$PID\" ]; then echo $PID > $DIR/agent.pid; echo PID=$PID; else echo PID_NOT_FOUND; fi\n" +
                // 开机自启：Magisk / KernelSU / APatch 都有 service.d，在 late_start 执行
                "if [ -d /data/adb/service.d ]; then\n" +
                "  cp -f '" + bootFile.getAbsolutePath() + "' /data/adb/service.d/frpeasy-agent.sh\n" +
                "  chmod 755 /data/adb/service.d/frpeasy-agent.sh\n" +
                "  echo BOOT_SCRIPT=service.d\n" +
                "else\n" +
                "  echo BOOT_SCRIPT=none\n" +
                "fi\n" +
                "cmd deviceidle whitelist +com.frpeasy.agent 2>/dev/null && echo WHITELIST=ok || true\n" +
                "echo ROOT_START_OK\n";

        return execSu(script);
    }

    /** 停掉 root 守护并删除开机脚本。 */
    static String stop() {
        String script =
                "D=" + DIR + "\n" +
                "for p in /proc/[0-9]*; do\n" +
                "  pid=${p#/proc/}\n" +
                "  cmd=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null) || continue\n" +
                "  case \"$cmd\" in $D/frpeasy-agent*) kill $pid 2>/dev/null || true ;; esac\n" +
                "done\n" +
                "rm -f /data/adb/service.d/frpeasy-agent.sh\n" +
                "rm -f $D/agent.pid\n" +
                "echo ROOT_STOP_OK\n";
        return execSu(script);
    }
}
