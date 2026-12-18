"""Hermetic checks for the Rust Android instrumentation CI gate script."""

from __future__ import annotations

import os
import shutil
import stat
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / ".github" / "scripts" / "rust-android-instrumentation-ci.sh"
VALIDATOR = ROOT / "tools" / "check_android_test_results.py"


def find_bash() -> str | None:
    found = shutil.which("bash")
    if found:
        return found
    if os.name == "nt":
        for candidate in (
            r"C:\Program Files\Git\bin\bash.exe",
            r"C:\Program Files\Git\usr\bin\bash.exe",
        ):
            if os.path.isfile(candidate):
                return candidate
    return None


BASH = find_bash()

FAKE_ADB = r"""#!/usr/bin/env bash
set -euo pipefail
state="${FAKE_STATE:?}"
printf 'adb %s\n' "$*" >> "$state/calls.log"
while [[ "${1:-}" == "-s" ]]; do shift 2; done
cmd="${1:-}"
shift || true
case "$cmd" in
  get-state)
    mode="${FAKE_ADB_GET_STATE:-device}"
    if [[ "$mode" == "sleep" ]]; then sleep 30; fi
    if [[ "$mode" == "fail" ]]; then exit 1; fi
    printf '%s\n' "$mode"
    ;;
  shell)
    args="$*"
    case "$args" in
      *"getprop sys.boot_completed"*) printf '%s\n' "${FAKE_BOOT:-1}" ;;
      *"getprop ro.build.version.sdk"*) printf '%s\n' "${FAKE_SDK:-36}" ;;
      *"getprop ro.product.cpu.abi"*) printf '%s\n' "${FAKE_ABI:-x86_64}" ;;
      *"pm path android"*) printf 'package:/system/framework/framework-res.apk\n' ;;
      *"df -k /data"*) printf 'Filesystem 1024-blocks Used Available Capacity Mounted on\n/dev/block/dm-1 1000000 100000 %s 10%% /data\n' "${FAKE_FREE:-900000}" ;;
      *) echo "unexpected shell command: $args" >&2; exit 1 ;;
    esac
    ;;
  logcat)
    if [[ " $* " == *" -c "* ]]; then
      : > "$state/logcat.txt"
    else
      cat "$state/logcat.txt" 2>/dev/null || true
    fi
    ;;
  exec-out)
    printf 'PNG\r\n'
    ;;
  *)
    echo "unexpected adb command: $cmd $*" >&2
    exit 1
    ;;
esac
"""

FAKE_GRADLEW = r"""#!/usr/bin/env bash
set -euo pipefail
state="${FAKE_STATE:?}"
printf 'gradle %s\n' "$*" >> "$state/calls.log"
if [[ "${FAKE_GRADLE_MODE:-success}" == "fail" ]]; then
  exit "${FAKE_GRADLE_EXIT:-7}"
fi
dir="app/build/outputs/androidTest-results/connected/debug"
mkdir -p "$dir"
serial="${FAKE_REPORT_SERIAL:-${ANDROID_SERIAL:-emulator-5554}}"
pkg="${FAKE_REPORT_PACKAGE:-dev.trainchat.app}"
tests="${FAKE_REPORT_TESTS:-2}"
if [[ "${FAKE_GRADLE_WRITE_REPORT:-1}" == 1 ]]; then
  report="$dir/TEST-device.xml"
  {
    echo '<?xml version="1.0" encoding="UTF-8"?>'
    echo "<testsuites tests=\"$tests\" failures=\"0\" errors=\"0\" skipped=\"0\">"
    echo "  <testsuite name=\"$pkg.FakeTest\" tests=\"$tests\" failures=\"0\" errors=\"0\" skipped=\"0\">"
    echo "    <properties><property name=\"device\" value=\"$serial\"/></properties>"
    for i in $(seq 1 "$tests"); do
      echo "    <testcase name=\"case$i\" classname=\"$pkg.FakeTest\" time=\"0.1\"/>"
    done
    echo "  </testsuite>"
    echo "</testsuites>"
  } > "$report"
  if [[ "${FAKE_REPORT_OLD:-0}" == 1 ]]; then
    touch -t 202001010000 "$report"
  fi
fi
if [[ "${FAKE_GRADLE_LOG_RUNNER:-1}" == 1 ]]; then
  for i in $(seq 1 "$tests"); do
    echo "12-18 10:00:0$i.000 100 200 I TestRunner: started: case$i($pkg.FakeTest)" >> "$state/logcat.txt"
    echo "12-18 10:00:0$i.500 100 200 I TestRunner: finished: case$i($pkg.FakeTest)" >> "$state/logcat.txt"
  done
fi
if [[ -n "${FAKE_EXTRA_LOGCAT:-}" ]]; then
  printf '%s\n' "$FAKE_EXTRA_LOGCAT" >> "$state/logcat.txt"
fi
"""

FAKE_BUILD = r"""#!/usr/bin/env bash
set -euo pipefail
printf 'build %s\n' "$*" >> "$FAKE_STATE/calls.log"
exit "${FAKE_BUILD_EXIT:-0}"
"""


@unittest.skipIf(BASH is None, "bash is not installed")
class RustAndroidInstrumentationCiTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.fixture = Path(cls.tmp.name)
        cls.bin_dir = cls.fixture / "bin"
        cls.state_dir = cls.fixture / "state"
        cls.bin_dir.mkdir()
        cls.state_dir.mkdir()
        (cls.fixture / "tools").mkdir()
        (cls.fixture / "scripts").mkdir()
        (cls.fixture / "android").mkdir()
        shutil.copyfile(VALIDATOR, cls.fixture / "tools" / "check_android_test_results.py")
        for path, content in (
            (cls.bin_dir / "adb", FAKE_ADB),
            (cls.fixture / "android" / "gradlew", FAKE_GRADLEW),
            (cls.fixture / "scripts" / "build-android.sh", FAKE_BUILD),
        ):
            path.write_text(content, encoding="utf-8", newline="\n")
            path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def setUp(self):
        artifacts = self.fixture / ".github" / "artifacts"
        if artifacts.exists():
            shutil.rmtree(artifacts)
        build = self.fixture / "android" / "app" / "build"
        if build.exists():
            shutil.rmtree(build)
        for name in ("calls.log", "logcat.txt"):
            path = self.state_dir / name
            if path.exists():
                path.unlink()
            path.write_text("", encoding="utf-8")

    def run_script(
        self, *args: str, env: dict[str, str] | None = None, timeout: float = 30
    ) -> subprocess.CompletedProcess[str]:
        merged = os.environ.copy()
        for key in (
            "ANDROID_SERIAL",
            "ADB_TIMEOUT",
            "BOOT_TIMEOUT_SECONDS",
            "GRADLE_TIMEOUT",
        ):
            merged.pop(key, None)
        merged["PATH"] = str(self.bin_dir) + os.pathsep + merged.get("PATH", "")
        merged["FAKE_STATE"] = str(self.state_dir)
        if env:
            merged.update(env)
        return subprocess.run(
            [BASH, str(SCRIPT), *args],
            cwd=self.fixture,
            env=merged,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )

    def calls(self) -> list[str]:
        return (self.state_dir / "calls.log").read_text(encoding="utf-8").splitlines()

    def artifact_dir(self, api: str = "36") -> Path:
        return self.fixture / ".github" / "artifacts" / f"android-api{api}"

    def device_info(self, api: str = "36") -> dict[str, str]:
        text = (self.artifact_dir(api) / "device.txt").read_text(encoding="utf-8")
        return dict(line.split("=", 1) for line in text.splitlines() if "=" in line)

    def test_script_syntax(self):
        result = subprocess.run(
            [BASH, "-n", str(SCRIPT)],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_positive_run_requires_runner_and_collects_artifacts(self):
        result = self.run_script("36", env={"ANDROID_SERIAL": "emulator-5560"})
        self.assertEqual(result.returncode, 0, result.stderr + result.stdout)
        self.assertIn("passed on API 36 serial emulator-5560: 2 executed test(s)", result.stdout)
        artifact = self.artifact_dir("36")
        self.assertTrue((artifact / "test-results" / "TEST-device.xml").is_file())
        filtered = (artifact / "logcat-filtered.txt").read_text(encoding="utf-8")
        self.assertIn("TestRunner: started: case1(dev.trainchat.app.FakeTest)", filtered)
        info = self.device_info("36")
        self.assertEqual(info["stage"], "done")
        self.assertEqual(info["exit_code"], "0")
        self.assertEqual(info["serial"], "emulator-5560")
        self.assertEqual(info["actual_api"], "36")
        self.assertEqual(info["abi"], "x86_64")
        self.assertEqual(info["crash_detected"], "0")
        calls = self.calls()
        clear_index = next(i for i, call in enumerate(calls) if call.startswith("adb ") and " logcat " in call and " -c" in call)
        gradle_index = next(i for i, call in enumerate(calls) if call.startswith("gradle "))
        self.assertLess(clear_index, gradle_index, calls)
        self.assertTrue(any("scripts/build-android.sh" not in c and c.startswith("build ") for c in calls))

    def test_unavailable_serial_fails_fast_before_build(self):
        for mode in ("fail", "offline", "sleep"):
            with self.subTest(mode=mode):
                started = time.monotonic()
                result = self.run_script(
                    "36",
                    env={"FAKE_ADB_GET_STATE": mode, "ADB_TIMEOUT": "1"},
                )
                elapsed = time.monotonic() - started
                self.assertEqual(result.returncode, 23, result.stderr)
                self.assertLess(elapsed, 15.0)
                self.assertIn("emulator-5554", result.stderr)
                self.assertIn("unavailable" if mode in ("fail", "sleep") else "not ready", result.stderr)
                self.assertFalse(any(c.startswith("build ") or c.startswith("gradle ") for c in self.calls()))
                info = self.device_info("36")
                self.assertEqual(info["stage"], "avd_boot")
                self.assertEqual(info["exit_code"], "23")

    def test_wrong_api_fails_before_native_build(self):
        result = self.run_script(
            "36",
            env={"ANDROID_SERIAL": "emulator-5560", "FAKE_SDK": "31"},
        )
        self.assertEqual(result.returncode, 24, result.stderr)
        self.assertIn("expected API 36", result.stderr)
        self.assertIn("got '31'", result.stderr)
        self.assertFalse(any(c.startswith("build ") or c.startswith("gradle ") for c in self.calls()))
        info = self.device_info("36")
        self.assertEqual(info["stage"], "api_check")
        self.assertEqual(info["exit_code"], "24")

    def test_wrong_abi_and_low_space_are_rejected(self):
        with self.subTest(case="abi"):
            result = self.run_script("36", env={"FAKE_ABI": "arm64-v8a"})
            self.assertEqual(result.returncode, 21, result.stderr)
            self.assertIn("expected x86_64", result.stderr)
            self.assertEqual(self.device_info("36")["stage"], "abi_check")
        self.setUp()
        with self.subTest(case="space"):
            result = self.run_script("36", env={"FAKE_FREE": "100"})
            self.assertEqual(result.returncode, 22, result.stderr)
            self.assertIn("less than 500000 KiB", result.stderr)
            self.assertEqual(self.device_info("36")["stage"], "free_space")

    def test_boot_timeout_is_bounded(self):
        started = time.monotonic()
        result = self.run_script(
            "36",
            env={"FAKE_BOOT": "0", "BOOT_TIMEOUT_SECONDS": "1"},
        )
        self.assertEqual(result.returncode, 20, result.stderr)
        self.assertLess(time.monotonic() - started, 15.0)
        self.assertIn("did not boot within 1 seconds", result.stderr)
        self.assertEqual(self.device_info("36")["stage"], "avd_boot")

    def test_gradle_failure_propagates_exit_code_and_diagnostics(self):
        result = self.run_script(
            "36",
            env={"FAKE_GRADLE_MODE": "fail", "FAKE_GRADLE_EXIT": "7"},
        )
        self.assertEqual(result.returncode, 7, result.stderr)
        self.assertIn("Gradle connectedDebugAndroidTest failed with exit code 7", result.stderr)
        artifact = self.artifact_dir("36")
        info = self.device_info("36")
        self.assertEqual(info["stage"], "instrumentation")
        self.assertEqual(info["exit_code"], "7")
        self.assertTrue((artifact / "logcat-filtered.txt").is_file())
        self.assertTrue((artifact / "failure.png").is_file())

    def test_foreign_device_report_is_rejected(self):
        result = self.run_script(
            "36",
            env={"ANDROID_SERIAL": "emulator-5560", "FAKE_REPORT_SERIAL": "emulator-9999"},
        )
        self.assertEqual(result.returncode, 25, result.stderr)
        self.assertIn("belongs to device emulator-9999 but expected emulator-5560", result.stderr)
        info = self.device_info("36")
        self.assertEqual(info["stage"], "report_validation")
        self.assertEqual(info["exit_code"], "25")

    def test_foreign_package_report_is_rejected(self):
        result = self.run_script(
            "36",
            env={"ANDROID_SERIAL": "emulator-5560", "FAKE_REPORT_PACKAGE": "dev.trainchat.debug"},
        )
        self.assertEqual(result.returncode, 25, result.stderr)
        self.assertIn("foreign package", result.stderr)
        self.assertIn("dev.trainchat.debug", result.stderr)

    def test_stale_report_is_rejected(self):
        result = self.run_script(
            "36",
            env={"ANDROID_SERIAL": "emulator-5560", "FAKE_REPORT_OLD": "1"},
        )
        self.assertEqual(result.returncode, 25, result.stderr)
        self.assertIn("Stale JUnit XML report", result.stderr)
        self.assertEqual(self.device_info("36")["stage"], "report_validation")

    def test_missing_report_is_rejected(self):
        result = self.run_script(
            "36",
            env={"ANDROID_SERIAL": "emulator-5560", "FAKE_GRADLE_WRITE_REPORT": "0"},
        )
        self.assertEqual(result.returncode, 25, result.stderr)
        self.assertIn("No connected Android JUnit XML reports", result.stderr)

    def test_missing_runner_log_evidence_is_rejected(self):
        result = self.run_script(
            "36",
            env={"ANDROID_SERIAL": "emulator-5560", "FAKE_GRADLE_LOG_RUNNER": "0"},
        )
        self.assertEqual(result.returncode, 27, result.stderr)
        self.assertIn("AndroidJUnitRunner did not confirm 2 executed test(s)", result.stderr)
        info = self.device_info("36")
        self.assertEqual(info["stage"], "runner_check")
        self.assertEqual(info["exit_code"], "27")

    def test_target_crash_or_anr_is_rejected_even_with_green_report(self):
        cases = {
            "anr": "12-18 10:00:05.000 100 200 I am_anr: [0,1234,10123,dev.trainchat.app,0,Input dispatching timed out]",
            "fatal": "12-18 10:00:06.000 1234 1234 E AndroidRuntime: Process: dev.trainchat.app, PID: 1234",
            "explicit_anr": "12-18 10:00:07.000 100 200 E ActivityManager: ANR in dev.trainchat.app (pid 1234)",
            "native_crash_event": "12-18 10:00:08.000 100 200 I am_native_crash: [0,1234,10123,dev.trainchat.app,0,SIGSEGV]",
            "native_tombstone": "12-18 10:00:09.000 1234 1234 F DEBUG: pid: 1234, tid: 1234, name: main  >>> dev.trainchat.app <<<",
            "native_fatal_signal": "12-18 10:00:10.000 1234 1234 F libc: Fatal signal 11 (SIGSEGV) in dev.trainchat.app",
        }
        for name, line in cases.items():
            with self.subTest(case=name):
                self.setUp()
                result = self.run_script(
                    "36",
                    env={"ANDROID_SERIAL": "emulator-5560", "FAKE_EXTRA_LOGCAT": line},
                )
                self.assertEqual(result.returncode, 26, result.stderr)
                self.assertIn("Target process dev.trainchat.app crashed or ANR", result.stderr)
                info = self.device_info("36")
                self.assertEqual(info["stage"], "crash_check")
                self.assertEqual(info["exit_code"], "26")
                self.assertEqual(info["crash_detected"], "1")

    def test_unknown_api_argument_is_rejected(self):
        result = self.run_script("35")
        self.assertEqual(result.returncode, 2)
        self.assertIn("unsupported Android API level: 35", result.stderr)


if __name__ == "__main__":
    unittest.main()
