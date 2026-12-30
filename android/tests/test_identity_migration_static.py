"""Phone-free Android identity migration regression gates.

Run: python -m unittest discover -s android/tests -p 'test_*.py' -v
These source assertions intentionally fail against code that can start a second identity.
"""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
JAVA = ROOT / "android/app/src/main/java/com/frpeasy/agent"


def source(name):
    return (JAVA / name).read_text(encoding="utf-8")


def method(text, signature):
    """Locate a Java method body, balancing braces (including quoted strings)."""
    start = re.search(signature, text)
    if start is None:
        raise AssertionError("method not found: " + signature)
    brace = text.find("{", start.start())
    if brace < 0:
        raise AssertionError("method has no body: " + signature)
    depth = 0
    quoted = None
    escaped = False
    for i in range(brace, len(text)):
        ch = text[i]
        if quoted:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == quoted:
                quoted = None
        elif ch in ('"', "'"):
            quoted = ch
        elif ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return text[brace + 1:i]
    raise AssertionError("unbalanced method: " + signature)


class IdentityMigrationStaticTest(unittest.TestCase):
    def test_conflicting_existing_root_state_must_not_launch(self):
        body = method(source("RootManager.java"), r"\bstartLocked\s*\(\s*Context\s+\w+\s*,\s*Prefs\s+\w+\s*\)")
        validation = body.find("sameIdentity(rootIdentity, appIdentity)")
        launch = body.find("(setsid sh $DIR/run.sh")
        self.assertTrue(0 <= validation < launch,
                        "parsed identity comparison must precede daemon launch")
        self.assertIn('return "STATE_CONFLICT:', body[validation:launch])
        comparison = method(source("RootManager.java"), r"private\s+static\s+boolean\s+sameIdentity\s*\(")
        self.assertIn('optString("agent_id")', comparison)
        self.assertIn('optString("agent_token")', comparison)
        self.assertNotIn('optString("server")', comparison)

    def test_prepare_normal_is_strict_when_su_works_and_degrades_when_it_is_gone(self):
        body = method(source("RootManager.java"),
                      r"static\s+String\s+prepareNormal\s*\(\s*Context\s+\w+\s*\)")
        avail = body.find("!available()")
        no_su = body.find("NORMAL_NO_SU", avail)
        stop = body.find("stopLocked()")
        stop_check = body.find("ROOT_STOP_OK", stop)
        adopt = body.find("adoptRootStateToApp(", stop_check)
        ok = body.find("NORMAL_ROOT_RETIRED", adopt)
        self.assertTrue(0 <= avail < no_su < stop < stop_check < adopt < ok,
                        "su 可用时必须 stop -> ROOT_STOP_OK -> adopt 全部成功才返回 RETIRED")
        self.assertRegex(body[stop:ok], r"if\s*\(!stopped\.contains\(\"ROOT_STOP_OK\"\)\)",
                         "root stop failure must not clear root_mode")
        self.assertRegex(body[stop_check:ok], r"if\s*\(!adoptRootStateToApp\(",
                         "adoption failure must not clear root_mode")
        self.assertIn('return "ROOT_ADOPT_FAILED"', body)
        self.assertIn("return NORMAL_NO_SU;", body[avail:stop],
                      "su 不可用时必须明确返回可降级结果，而不是伪装清理成功")

    def test_normal_start_clears_root_mode_only_after_verified_retirement_or_no_su(self):
        start = method(source("MainActivity.java"), r"private\s+void\s+startAgent\s*\(\s*\)")
        self.assertIn("applyRootMode(true)", start)
        self.assertIn("startNormalMode()", start)
        body = method(source("MainActivity.java"),
                      r"private\s+void\s+startNormalMode\s*\(\s*\)")
        prep = body.find("RootManager.prepareNormal(")
        no_su = body.find("NORMAL_NO_SU", prep)
        retired = body.find("NORMAL_ROOT_RETIRED", prep)
        clear = body.find("Prefs.setRootMode(", retired)
        service = body.find("launchNormalService(", clear)
        self.assertTrue(0 <= prep < no_su < retired < clear < service,
                        "prepareNormal -> clear root_mode -> launch normal service required")
        self.assertRegex(body[prep:clear],
                         r"if\s*\(!noSu\s*&&\s*!RootManager\.NORMAL_ROOT_RETIRED\.equals\(prepared\)\)",
                         "su 可用但迁移失败时必须中止并报错，不能清 root_mode 启动")
        self.assertRegex(body[prep:clear], r"toast\(\"Root 身份迁移失败")

    def test_root_start_without_su_switches_to_normal_and_starts_mapping(self):
        body = method(source("MainActivity.java"),
                      r"private\s+void\s+applyRootMode\s*\(\s*final\s+boolean\s+\w+\s*\)")
        no_su = body.find("if (!RootManager.available())")
        clear = body.find("Prefs.setRootMode(", no_su)
        schedule = body.find("WatchdogReceiver.schedule(", clear)
        start = body.find("if (fromStart)", schedule)
        launch = body.find("launchNormalService(", start)
        self.assertTrue(0 <= no_su < clear < schedule < start < launch,
                        "root 启动时 su 不可用必须清陈旧 root_mode、改普通看门狗并启动普通服务")
        self.assertIn("cbRoot.setChecked(false)", body[no_su:launch])

    def test_boot_and_watchdog_degrade_after_root_is_lost(self):
        boot = method(source("BootReceiver.java"),
                      r"\bonReceive\s*\(\s*Context\s+\w+\s*,\s*Intent\s+\w+\s*\)")
        self.assertIn("RootManager.prepareNormal(", boot)
        self.assertIn("RootManager.NORMAL_NO_SU", boot)
        self.assertIn('if (!RootManager.available())', boot)
        wd = method(source("WatchdogReceiver.java"),
                    r"static\s+void\s+reviveRoot\s*\(\s*Context\s+\w+\s*,\s*Prefs\s+\w+\s*\)")
        avail = wd.find("!RootManager.available()")
        mode = wd.find("Prefs.setRootMode(", avail)
        revive = wd.find("revive(ctx)", mode)
        self.assertTrue(0 <= avail < mode < revive,
                        "root 看门狗发现无 su 后要清 root_mode 并走普通模式复活")

    def test_root_adoption_failure_must_be_reported_to_caller(self):
        body = method(source("RootManager.java"), r"\badoptRootStateToApp\s*\(\s*Context\s+\w+\s*\)")
        declaration = source("RootManager.java").split("adoptRootStateToApp(", 1)[0].splitlines()[-1]
        self.assertNotRegex(declaration, r"\bvoid\b", "caller cannot gate service startup on void result")
        self.assertNotRegex(body, r"catch\s*\([^)]*\)\s*\{\s*\}",
                            "I/O failure cannot silently look like successful adoption")

    def test_root_enable_failure_does_not_clear_previous_root_mode(self):
        body = method(source("MainActivity.java"),
                      r"private\s+void\s+applyRootMode\s*\(\s*final\s+boolean\s+\w+\s*\)")
        self.assertNotRegex(body, r"Prefs\.setRootMode\([^;]*,\s*ok\s*\)",
                            "failed root start must not erase a still-active previous root mode")

    def test_restart_waits_for_old_daemon_before_replacing_lock(self):
        body = method(source("RootManager.java"), r"\bstartLocked\s*\(\s*Context\s+\w+\s*,\s*Prefs\s+\w+\s*\)")
        wait = body.find("ROOT_OLD_BUSY")
        lock_clear = body.find("rm -rf $DIR/run.lock", wait)
        launch = body.find("(setsid sh $DIR/run.sh", wait)
        self.assertTrue(0 <= wait < lock_clear < launch,
                        "old run.sh/agent must be waited out and stale lock cleared before launch")
        self.assertIn("kill -9", body[:launch],
                      "unresponsive old daemon must not be allowed to race the replacement")
        self.assertIn("pidof frpc", body[:launch],
                      "orphan frpc must be reaped with the old daemon")
        self.assertIn("pidof frpeasy-agent", body[:launch],
                      "agent lookup must use comm, not a full /proc scan")
        self.assertNotIn("/proc/[0-9]*", body[:launch],
                         "restart wait must not fork a tr for every /proc entry each second")
        self.assertIn("echo -1000 > /proc/self/oom_score_adj", body,
                      "root daemon must opt out of ordinary app LMKD reclaim")

    def test_stale_empty_runner_lock_is_recovered(self):
        body = method(source("RootManager.java"), r"\bstartLocked\s*\(\s*Context\s+\w+\s*,\s*Prefs\s+\w+\s*\)")
        self.assertIn("*[!0-9]*|'') rm -rf $LOCK", body,
                      "empty/non-numeric run.lock must be removed instead of exiting forever")

    def test_manual_start_forces_fresh_agent_process(self):
        launch = method(source("MainActivity.java"),
                        r"private\s+void\s+launchNormalService\s*\(\s*String\s+\w+\s*\)")
        self.assertIn("AgentService.ACTION_RESTART", launch,
                      "手动点开始必须用 RESTART，不能因旧进程还活着就当没听见")
        svc = source("AgentService.java")
        self.assertIn("ACTION_RESTART", svc)
        on = method(svc, r"public\s+int\s+onStartCommand\s*\(")
        restart = on.find("ACTION_RESTART.equals")
        stop = on.find("stopAgent()", restart)
        start = on.find("startAgent(", stop)
        self.assertTrue(0 <= restart < stop < start,
                        "手动开始必须 stopAgent -> startAgent 重建进程")
        self.assertRegex(on[restart:stop], r"new\s+Thread\(",
                         "停旧进程可能等待，不能在主线程阻塞")
        self.assertIn("if (restarting)", on)
        self.assertRegex(svc, r"private\s+volatile\s+Process\s+proc",
                         "proc 必须 volatile，后台 supervise 才能看到手动替换")
        sup = method(svc, r"private\s+void\s+supervise\s*\(")
        wait = sup.find("cur.waitFor()")
        guard = sup.find("proc != cur", wait)
        self.assertGreater(guard, wait,
                           "旧 supervise 线程不能覆盖手动重启后的新进程")
        self.assertIn("proc == null", sup[guard:],
                      "退出重启前还要确认没有另一个 agent 进程")

    def test_root_mode_keeps_system_managed_watchdog(self):
        body = method(source("MainActivity.java"),
                      r"private\s+void\s+applyRootMode\s*\(\s*final\s+boolean\s+\w+\s*\)")
        start = body.find("RootManager.start(")
        mode = body.find("Prefs.setRootMode(", start)
        schedule = body.find("WatchdogReceiver.schedule(", mode)
        cancel = body.find("WatchdogReceiver.cancel(", mode)
        self.assertTrue(0 <= start < mode < schedule,
                        "root startup must install the JobScheduler fallback")
        self.assertTrue(cancel < 0 or cancel > schedule,
                        "successful root start must not cancel its watchdog")
        boot = method(source("BootReceiver.java"), r"\bonReceive\s*\(\s*Context\s+\w+\s*,\s*Intent\s+\w+\s*\)")
        root_branch = boot.find("if (rootMode)")
        self.assertGreaterEqual(boot.find("WatchdogReceiver.schedule(ctx)", root_branch), 0,
                                "BOOT_COMPLETED / package replacement must re-arm root watchdog")


if __name__ == "__main__":
    unittest.main()
