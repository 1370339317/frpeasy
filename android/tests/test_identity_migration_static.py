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

    def test_normal_start_requires_successful_adoption_and_clears_mode_before_service(self):
        body = method(source("MainActivity.java"), r"private\s+void\s+startAgent\s*\(\s*\)")
        stop = body.find("RootManager.stop()")
        adopt = body.find("RootManager.adoptRootStateToApp(")
        clear = body.find("Prefs.setRootMode(", stop)
        service = body.find("startForegroundService(svc)", stop)
        self.assertTrue(0 <= stop < adopt < clear < service,
                        "stop -> verified adoption -> clear root_mode -> service start required")
        self.assertRegex(body[stop:clear], r"if\s*\([^;]*!RootManager\.adoptRootStateToApp\(",
                         "adoption result must be checked before clearing root_mode")
        self.assertRegex(body[stop:clear], r"if\s*\([^;]*!stopped\.contains\(",
                         "root stop result must be checked before adoption")

    def test_root_adoption_failure_must_be_reported_to_caller(self):
        body = method(source("RootManager.java"), r"\badoptRootStateToApp\s*\(\s*Context\s+\w+\s*\)")
        declaration = source("RootManager.java").split("adoptRootStateToApp(", 1)[0].splitlines()[-1]
        self.assertNotRegex(declaration, r"\bvoid\b", "caller cannot gate service startup on void result")
        self.assertNotRegex(body, r"catch\s*\([^)]*\)\s*\{\s*\}",
                            "I/O failure cannot silently look like successful adoption")

    def test_root_enable_failure_does_not_clear_previous_root_mode(self):
        body = method(source("MainActivity.java"), r"private\s+void\s+applyRootMode\s*\(\s*\)")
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

    def test_root_mode_keeps_system_managed_watchdog(self):
        body = method(source("MainActivity.java"), r"private\s+void\s+applyRootMode\s*\(\s*\)")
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
