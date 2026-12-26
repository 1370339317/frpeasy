package com.frpeasy.agent;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONObject;

/**
 * Root 模式（su）：把 agent 脱离 App 进程托管给 root 守护。
 *
 * 为什么需要它：没有 root 时，agent 只能是 App 的子进程，系统一旦把 App 的进程组
 * 杀掉（厂商的省电策略、用户划掉任务、OOM），agent 和 frpc 一起没了。
 *
 * 有 root 之后可以做到：
 *   1. 把二进制拷到 /data/local/tmp/frpeasy-root（普通应用的数据目录不允许 exec）
 *   2. 写入 /data/adb/service.d/frpeasy-agent.sh，Magisk / KernelSU / APatch
 *      在开机 late_start 阶段直接拉起（不经过 Android 组件调度）
 *   3. run.sh 自带「等网络 + 守护循环」：开机早期网络没就绪时先等，agent 退出就重拉
 *
 * 2026-12-19 踩过的坑：pkill -f 'frpeasy-root/frpeasy-agent' 会匹配到 su 自己的
 * cmdline（整段脚本），把自己杀掉（exit=143）。现在一律按 /proc/<pid>/cmdline
 * 的**前缀**匹配，且跳过自身。
 *
 * 2026-12-20 踩过的坑（1）：run.sh 只有一行 `exec agent`，开机时网络还没就绪，
 * agent 首次注册失败直接退出，没有守护 → 开机自启"看起来根本没跑起来"。
 * 现在 run.sh 是循环守护 + 等待默认路由。
 *
 * 2026-12-20 踩过的坑（2）：run.sh 的等网络循环里用了 `awk` 与 `getprop`——
 * 部分设备/上下文没有 awk，命令替换得到空串 → 条件永远不成立 → 白等 240 秒，
 * 表现为"点开始/重启后几分钟内面板根本看不到这台机器"。现在只用 shell 内建 +
 * cat/tr/read，不依赖 awk / getprop。
 *
 * 2026-12-20 踩过的坑（3）：0.8.0 把启动从 setsid 换成 nohup 后，守护再也没起来
 * （这台设备上 nohup 不生效），而脚本仍打印 ROOT_START_OK 骗过了调用方 → 界面
 * 显示"Root 守护：开"但完全没有进程。现在：setsid 优先，找不到才退回普通后台；
 * 找不到 agent pid 就 exit 1，不再谎报成功。
 *
 * 代价：需要用户在 Magisk 里授权 su；卸载 App 不会自动清掉 root 侧的文件。
 */
final class RootManager {

    static final String DIR = "/data/local/tmp/frpeasy-root";
    /** Root 守护已停干净，身份已同步，可以启动普通服务。 */
    static final String NORMAL_ROOT_RETIRED = "ROOT_RETIRED_OK";
    /** su 不可用（root 掉了）：无法清理 Root 残留，允许降级按普通模式启动。 */
    static final String NORMAL_NO_SU = "ROOT_NO_SU";

    // start/stop 串行化：两处同时调用（用户点开始 + 看门狗 + 开机广播）时，
    // 两份 kill→launch 脚本会交错执行，互相把对方刚拉起的进程杀掉。
    private static final Object LOCK = new Object();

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

    /**
     * 普通模式启动前处理 Root 残留。
     *
     * su 可用：必须停干净 root 守护并成功同步身份，否则不能让普通服务启动
     * （避免两个不同身份同时在线/抢占隧道）。
     *
     * su 不可用（Magisk/KernelSU 掉了、su 被拒）：旧的 Root 进程已经没法由 App 控制，
     * 不能因此把普通模式也永久锁死。返回 NORMAL_NO_SU，由调用方清掉 root_mode
     * 后降级启动普通服务。APK 的 device_id 还在，面板会按 device_id 认回同一
     * agent_id；Root 侧文件和 boot 脚本等 su 恢复后再清理。
     */
    static String prepareNormal(Context ctx) {
        synchronized (LOCK) {
            if (!available()) {
                return NORMAL_NO_SU;
            }
            String stopped = stopLocked();
            if (!stopped.contains("ROOT_STOP_OK")) {
                return "ROOT_STOP_FAILED: " + stopped;
            }
            if (!adoptRootStateToApp(ctx)) {
                return "ROOT_ADOPT_FAILED";
            }
            return NORMAL_ROOT_RETIRED;
        }
    }

    /** 是否已有 root 守护在运行（agent 的 comm 为 frpeasy-agent）。 */
    static boolean isRunning() {
        String out = execSu("""
                if [ -n "$(pidof frpeasy-agent 2>/dev/null)" ]; then
                  echo ALIVE
                else
                  echo DEAD
                fi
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
        synchronized (LOCK) {
            return startLocked(ctx, p);
        }
    }

    private static String startLocked(Context ctx, Prefs p) {
        String nativeDir = ctx.getApplicationInfo().nativeLibraryDir;
        String agent = new File(nativeDir, "libfrpeasy_agent.so").getAbsolutePath();
        String frpc = new File(nativeDir, "libfrpcexec.so").getAbsolutePath();

        if (p.server.isEmpty() || p.token.isEmpty()) {
            return "面板地址或令牌为空";
        }
        String name = p.name.replace("'", "").replace("\n", " ");
        String server = p.server.replace("'", "");
        String token = p.token.replace("'", "");
        String appState = new File(new File(ctx.getFilesDir(), "agent"), "agent.state")
                .getAbsolutePath();
        // 卸载/清数据后 root 目录可保留旧身份和 device_id；优先恢复它们，
        // 不能先生成新 UUID 把面板已绑定的设备 ID 覆盖掉。
        String savedID = execSu("if [ -s " + DIR + "/device_id ]; then cat " + DIR + "/device_id; fi");
        if (!savedID.contains("exit=0")) return "DEVICE_ID_READ_FAILED";
        String previousID = savedID.replaceAll("(?s)exit=\\d+\\s*$", "").trim();
        final String deviceId;
        try {
            if (previousID.matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                Prefs.restoreDeviceId(ctx, previousID);
            }
            deviceId = Prefs.deviceId(ctx);
        } catch (Exception e) {
            return "DEVICE_ID_ERROR: " + e.getMessage();
        }
        // Always inspect both canonical states before modifying a running root installation.
        String rootStateOutput = execSu("if [ -f " + DIR + "/data/agent.state ]; then echo __BEGIN__; cat "
                + DIR + "/data/agent.state; echo; echo __END__; fi");
        if (!rootStateOutput.contains("exit=0")) return "ROOT_STATE_READ_FAILED: " + rootStateOutput;
        String rootState = extractState(rootStateOutput);
        File localState = new File(appState);
        try {
            if (rootState != null) {
                JSONObject rootIdentity = identity(rootState);
                if (localState.exists()) {
                    JSONObject appIdentity = identity(new String(Files.readAllBytes(localState.toPath()), StandardCharsets.UTF_8));
                    if (!sameIdentity(rootIdentity, appIdentity)) return "STATE_CONFLICT: root identity retained";
                } else if (!writeState(ctx, rootState)) {
                    return "STATE_RECOVERY_FAILED";
                }
            } else if (localState.exists()) {
                identity(new String(Files.readAllBytes(localState.toPath()), StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            return "STATE_INVALID: " + e.getMessage();
        }

        // run.sh：等默认路由（只用 shell 内建 + read，不用 awk/getprop）+ 守护循环。
        // 开机 late_start 时 Wi-Fi/数据网常常还没起来，agent 首次注册会失败；
        // 这里等路由出现（最多 180s），之后循环启动 agent，退出 5s 后重来。
        String runSh =
                "#!/system/bin/sh\n" +
                "DIR=" + DIR + "\n" +
                "export FRPEASY_FRPC=$DIR/frpc\n" +
                "export FRPEASY_ANDROID_APK=1\n" +
                "[ -s $DIR/device_id ] || { echo DEVICE_ID_MISSING >> $DIR/run.log; exit 1; }\n" +
                "export FRPEASY_DEVICE_ID=$(cat $DIR/device_id)\n" +
                // 单实例锁：service.d 与 App 的 BootReceiver 会在开机时各拉起一次 run.sh，
                // 两个守护循环会各起一个 agent、互相抢 frpc。用原子 mkdir 做锁，
                // 后来的那个直接退出（锁持有者死了则清掉重来）。
                "LOCK=$DIR/run.lock\n" +
                "if ! mkdir $LOCK 2>/dev/null; then\n" +
                "  old=$(cat $LOCK/pid 2>/dev/null)\n" +
                "  if [ -z \"$old\" ]; then sleep 1; old=$(cat $LOCK/pid 2>/dev/null); fi\n" +
                "  case \"$old\" in *[!0-9]*|'') rm -rf $LOCK ;; esac\n" +
                "  if [ -d $LOCK ]; then\n" +
                "    if [ -d /proc/$old ]; then exit 0; fi\n" +
                "    rm -rf $LOCK\n" +
                "  fi\n" +
                "  mkdir $LOCK 2>/dev/null || exit 0\n" +
                "fi\n" +
                "echo $$ > $LOCK/pid\n" +
                "trap 'old=$(cat $LOCK/pid 2>/dev/null); [ \"$old\" = \"$$\" ] && rm -rf $LOCK' EXIT\n" +
                "echo \"[run.sh] start\" >> $DIR/run.log\n" +
                // Root 守护常驻：禁止 LMKD 因普通 App 的内存压力把整组回收。
                "echo -1000 > /proc/self/oom_score_adj 2>/dev/null || true\n" +
                // 不再等 /proc/net/route 的默认路由：Android 10+ 的路由在每网络独立表，
                // 主表可能根本没有 00000000 这一行 → 会把启动卡死 180 秒（实测这台就是）。
                // 网络没就绪由 agent 自己的注册重试（2s→30s 封顶）兜底，这里直接进循环。
                "while true; do\n" +
                "  $DIR/frpeasy-agent -server '" + server + "' -token '" + token +
                "' -data $DIR/data -name '" + name + "' >> $DIR/agent.log 2>&1\n" +
                "  code=$?\n" +
                "  echo \"[run.sh] agent exited code=$code, restart in 5s\" >> $DIR/run.log\n" +
                "  sleep 5\n" +
                "done\n";

        String bootSh =
                "#!/system/bin/sh\n" +
                "\n" +
                "(\n" +
                "  sleep 10\n" +
                "  if command -v setsid >/dev/null 2>&1; then\n" +
                "    setsid sh " + DIR + "/run.sh >/dev/null 2>&1 </dev/null\n" +
                "  else\n" +
                "    sh " + DIR + "/run.sh >/dev/null 2>&1 </dev/null\n" +
                "  fi\n" +
                ") &\n" +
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
        // 停旧实例时要连 run.sh 的守护 shell 一起停，否则它会把 agent 再拉起来。
        String script =
                "set -e\n" +
                "DIR=" + DIR + "\n" +
                "mkdir -p $DIR/data && chmod 700 $DIR\n" +
                "printf '%s\\n' '" + deviceId + "' > $DIR/device_id.tmp\n" +
                "mv -f $DIR/device_id.tmp $DIR/device_id\n" +
                // Never truncate an executing ELF: stage then atomically rename into place.
                "cp -f '" + agent + "' $DIR/frpeasy-agent.new\n" +
                "cp -f '" + frpc + "' $DIR/frpc.new\n" +
                "chmod 755 $DIR/frpeasy-agent.new $DIR/frpc.new\n" +
                "mv -f $DIR/frpeasy-agent.new $DIR/frpeasy-agent\n" +
                "mv -f $DIR/frpc.new $DIR/frpc\n" +
                "cp -f '" + runFile.getAbsolutePath() + "' $DIR/run.sh\n" +
                "chmod 755 $DIR/run.sh\n" +
                // 身份统一：root 侧第一次启动时沿用 App 侧已有的 agent.state。
                // 否则两套数据目录会各注册一个 agent_id → 面板里同一台手机两个
                // 客户端、绑在旧 id 上的隧道全变草稿。
                "mkdir -p $DIR/data\n" +
                // 若两处已有不同身份则拒绝启动，避免旧 root 身份与普通模式并行注册。
                // 无 root 身份时才从 App 复制；由用户明确切换模式时处理身份冲突。
                "if [ ! -f $DIR/data/agent.state ] && [ -f '" + appState + "' ]; then\n" +
                "  cp -f '" + appState + "' $DIR/data/agent.state.tmp\n" +
                "  mv -f $DIR/data/agent.state.tmp $DIR/data/agent.state\n" +
                "  echo \"[start] state adopted from app\" >> $DIR/run.log\n" +
                "fi\n" +
                // run.sh 的 pid 就在锁里；agent/frpc 的 comm 名固定，用 toybox pidof
                // 一次取回。别每轮把上千个 /proc/*/cmdline 都 fork 一个 tr —— 实测
                // 那样一次“开始”要 25 秒，因为同一批进程被反复扫 8 秒。
                "OLDRUN=\n" +
                "old=$(cat $DIR/run.lock/pid 2>/dev/null || true)\n" +
                "case \"$old\" in\n" +
                "  *[!0-9]*|'') ;;\n" +
                "  *)\n" +
                "    if [ -d /proc/$old ]; then\n" +
                "      c=$(tr '\\0' ' ' < /proc/$old/cmdline 2>/dev/null || true)\n" +
                "      case \"$c\" in\n" +
                "        \"sh $DIR/run.sh\"*|\"/system/bin/sh $DIR/run.sh\"*) OLDRUN=$old ;;\n" +
                "      esac\n" +
                "    fi\n" +
                "    ;;\n" +
                "esac\n" +
                "if [ -n \"$OLDRUN\" ]; then kill $OLDRUN 2>/dev/null || true; fi\n" +
                "PIDS=\"$(pidof frpeasy-agent 2>/dev/null || true) $(pidof frpc 2>/dev/null || true)\"\n" +
                "for p in $PIDS; do kill $p 2>/dev/null || true; done\n" +
                // 必须等旧 run.sh / agent 真正退出再起新实例。
                // 旧 run.sh 还在时新实例会读到活的 run.lock 并 exit 0；
                // 随后旧实例也退出，就出现“点开始后彻底离线、一个都不剩”。
                "i=0\n" +
                "while [ $i -lt 8 ]; do\n" +
                "  if [ -z \"$OLDRUN\" ]; then\n" +
                "    o=$(cat $DIR/run.lock/pid 2>/dev/null || true)\n" +
                "    case \"$o\" in\n" +
                "      *[!0-9]*|'') ;;\n" +
                "      *)\n" +
                "        if [ -d /proc/$o ]; then\n" +
                "          c=$(tr '\\0' ' ' < /proc/$o/cmdline 2>/dev/null || true)\n" +
                "          case \"$c\" in\n" +
                "            \"sh $DIR/run.sh\"*|\"/system/bin/sh $DIR/run.sh\"*) OLDRUN=$o ;;\n" +
                "          esac\n" +
                "        fi\n" +
                "        ;;\n" +
                "    esac\n" +
                "  fi\n" +
                "  alive=0\n" +
                "  if [ -n \"$OLDRUN\" ] && [ -d /proc/$OLDRUN ]; then\n" +
                "    c=$(tr '\\0' ' ' < /proc/$OLDRUN/cmdline 2>/dev/null || true)\n" +
                "    case \"$c\" in\n" +
                "      \"sh $DIR/run.sh\"*|\"/system/bin/sh $DIR/run.sh\"*) alive=1 ;;\n" +
                "    esac\n" +
                "  fi\n" +
                "  P1=$(pidof frpeasy-agent 2>/dev/null || true)\n" +
                "  P2=$(pidof frpc 2>/dev/null || true)\n" +
                "  if [ -n \"$P1$P2\" ]; then alive=1; fi\n" +
                "  if [ $alive -eq 0 ]; then break; fi\n" +
                "  if [ $i -ge 2 ]; then\n" +
                "    if [ -n \"$OLDRUN\" ]; then kill -9 $OLDRUN 2>/dev/null || true; fi\n" +
                "    for p in $P1 $P2; do kill -9 $p 2>/dev/null || true; done\n" +
                "  fi\n" +
                "  sleep 1\n" +
                "  i=$((i+1))\n" +
                "done\n" +
                "if [ $alive -ne 0 ]; then echo ROOT_OLD_BUSY; exit 1; fi\n" +
                "rm -rf $DIR/run.lock\n" +
                "if command -v setsid >/dev/null 2>&1; then\n" +
                "  (setsid sh $DIR/run.sh >/dev/null 2>&1 </dev/null &)\n" +
                "else\n" +
                "  (sh $DIR/run.sh >/dev/null 2>&1 </dev/null &)\n" +
                "fi\n" +
                "echo \"[start] launched\" >> $DIR/run.log\n" +
                "sleep 1\n" +
                // 等新 agent 的 comm 出现（pidof 只返回 comm 精确匹配的 pid）。
                "PID=\n" +
                "j=0\n" +
                "while [ $j -lt 10 ] && [ -z \"$PID\" ]; do\n" +
                "  for p in $(pidof frpeasy-agent 2>/dev/null || true); do PID=$p; break; done\n" +
                "  if [ -z \"$PID\" ]; then j=$((j+1)); sleep 1; fi\n" +
                "done\n" +
                "if [ -z \"$PID\" ]; then echo PID_NOT_FOUND; exit 1; fi\n" +
                "echo $PID > $DIR/agent.pid\n" +
                "echo PID=$PID\n" +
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

    /** 抓 root 侧日志与进程（「Root 日志」按钮用，不用 adb 也能看）。 */
    static String tailLog() {
        return execSu("""
                D=/data/local/tmp/frpeasy-root
                echo "--- run.log ---"
                tail -n 25 $D/run.log 2>/dev/null
                echo "--- agent.log ---"
                tail -n 30 $D/agent.log 2>/dev/null
                echo "--- proc ---"
                for p in /proc/[0-9]*; do
                  pid=${p#/proc/}
                  c=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null) || continue
                  case "$c" in
                    "$D/frpeasy-agent"*) echo "$pid $c" ;;
                    "sh $D/run.sh"*) echo "$pid $c" ;;
                    "/system/bin/sh $D/run.sh"*) echo "$pid $c" ;;
                  esac
                done 2>/dev/null
                echo "--- end ---"
                """);
    }

    /**
     * 切回普通（前台服务）模式前调用：把 root 侧的身份（agent.state）取回到
     * App 数据目录，保证换模式后仍是同一个 agent_id（隧道绑定不断）。
     *
     * 不直接让 su 写 App 私有目录（可能被 SELinux 挡）：由 su cat 出来、Java 写。
     */
    static boolean adoptRootStateToApp(Context ctx) {
        String out = execSu("D=" + DIR + "\n" +
                "if [ -f $D/data/agent.state ]; then echo __BEGIN__; cat $D/data/agent.state; echo; echo __END__; fi\n");
        if (!out.contains("exit=0")) return false;
        String body = extractState(out);
        try {
            if (body == null) {
                File local = new File(new File(ctx.getFilesDir(), "agent"), "agent.state");
                if (!local.isFile()) return true; // neither side has registered yet
                identity(new String(Files.readAllBytes(local.toPath()), StandardCharsets.UTF_8));
                return true;
            }
            identity(body);
            return writeState(ctx, body);
        } catch (Exception e) {
            return false;
        }
    }

    private static String extractState(String output) {
        int a = output.indexOf("__BEGIN__");
        int b = output.indexOf("__END__", a + 9);
        if (a < 0 || b < 0 || !output.contains("exit=0")) return null;
        String body = output.substring(a + 9, b).trim();
        return body.isEmpty() ? null : body;
    }

    private static JSONObject identity(String raw) throws Exception {
        JSONObject state = new JSONObject(raw);
        if (state.optString("agent_id").isEmpty() || state.optString("agent_token").isEmpty()) {
            throw new IllegalArgumentException("agent_id/agent_token missing");
        }
        return state;
    }

    private static boolean sameIdentity(JSONObject a, JSONObject b) {
        return a.optString("agent_id").equals(b.optString("agent_id"))
                && a.optString("agent_token").equals(b.optString("agent_token"));
    }

    private static boolean writeState(Context ctx, String body) {
        try {
            File dir = new File(ctx.getFilesDir(), "agent");
            if (!dir.exists() && !dir.mkdirs()) return false;
            File target = new File(dir, "agent.state");
            File temp = new File(dir, "agent.state.tmp");
            Files.write(temp.toPath(), body.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temp.toPath(), target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp.toPath());
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 停掉 root 守护（含 run.sh 的守护循环）并删除开机脚本。 */
    static String stop() {
        synchronized (LOCK) {
            return stopLocked();
        }
    }

    private static String stopLocked() {
        String script =
                "D=" + DIR + "\n" +
                "OLDRUN=\n" +
                "old=$(cat $D/run.lock/pid 2>/dev/null || true)\n" +
                "case \"$old\" in\n" +
                "  *[!0-9]*|'') ;;\n" +
                "  *)\n" +
                "    if [ -d /proc/$old ]; then\n" +
                "      c=$(tr '\\0' ' ' < /proc/$old/cmdline 2>/dev/null || true)\n" +
                "      case \"$c\" in\n" +
                "        \"sh $D/run.sh\"*|\"/system/bin/sh $D/run.sh\"*) OLDRUN=$old ;;\n" +
                "      esac\n" +
                "    fi\n" +
                "    ;;\n" +
                "esac\n" +
                "if [ -n \"$OLDRUN\" ]; then kill $OLDRUN 2>/dev/null || true; fi\n" +
                "PIDS=\"$(pidof frpeasy-agent 2>/dev/null || true) $(pidof frpc 2>/dev/null || true)\"\n" +
                "for p in $PIDS; do kill $p 2>/dev/null || true; done\n" +
                "rm -f /data/adb/service.d/frpeasy-agent.sh\n" +
                "rm -f $D/agent.pid\n" +
                "rm -rf $D/run.lock\n" +
                "i=0\n" +
                "while [ $i -lt 8 ]; do\n" +
                "  alive=0\n" +
                "  if [ -n \"$OLDRUN\" ] && [ -d /proc/$OLDRUN ]; then alive=1; fi\n" +
                "  P1=$(pidof frpeasy-agent 2>/dev/null || true)\n" +
                "  P2=$(pidof frpc 2>/dev/null || true)\n" +
                "  if [ -n \"$P1$P2\" ]; then alive=1; fi\n" +
                "  if [ $alive -eq 0 ]; then break; fi\n" +
                "  if [ $i -ge 2 ]; then\n" +
                "    if [ -n \"$OLDRUN\" ]; then kill -9 $OLDRUN 2>/dev/null || true; fi\n" +
                "    for p in $P1 $P2; do kill -9 $p 2>/dev/null || true; done\n" +
                "  fi\n" +
                "  sleep 1\n" +
                "  i=$((i+1))\n" +
                "done\n" +
                "if [ $alive -ne 0 ]; then echo ROOT_STOP_BUSY; exit 1; fi\n" +
                "echo ROOT_STOP_OK\n";
        return execSu(script);
    }
}
