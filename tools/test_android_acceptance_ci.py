"""Checks for the Android acceptance shell entrypoint (explicit stack profiles)."""

from __future__ import annotations

import os
import shutil
import subprocess
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / ".github" / "scripts" / "android-acceptance-ci.sh"
CI_WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"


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


@unittest.skipIf(BASH is None, "bash is not installed")
class AndroidAcceptanceScriptTest(unittest.TestCase):
    def run_script(self, *args: str, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
        merged = os.environ.copy()
        merged.pop("ANDROID_SERIAL", None)
        if env:
            merged.update(env)
        return subprocess.run(
            [BASH, str(SCRIPT), *args],
            cwd=ROOT,
            env=merged,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )

    def test_script_syntax(self):
        result = subprocess.run(
            [BASH, "-n", str(SCRIPT)], capture_output=True, text=True, encoding="utf-8", errors="replace"
        )
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_unknown_profile_fails_with_clear_error(self):
        result = self.run_script("36", "bogus")
        self.assertEqual(result.returncode, 2)
        self.assertIn("Неизвестный профиль 'bogus'", result.stderr)
        self.assertIn("kotlin", result.stderr)
        self.assertIn("rust", result.stderr)

    def test_missing_profile_is_rejected(self):
        result = self.run_script("36")
        self.assertEqual(result.returncode, 2)
        self.assertIn("Использование:", result.stderr)
        self.assertIn("<kotlin|rust>", result.stderr)

    def test_known_profile_requires_explicit_serial(self):
        for profile in ("kotlin", "rust"):
            with self.subTest(profile=profile):
                result = self.run_script("36", profile)
                self.assertEqual(result.returncode, 2)
                self.assertIn("ANDROID_SERIAL", result.stderr)
                self.assertIn(profile, result.stderr)

    def test_apk_profile_check_runs_before_install(self):
        text = SCRIPT.read_text(encoding="utf-8")
        check_offset = text.index("--check-apk")
        install_offset = text.index('install -r "$apk"')
        force_stop_offset = text.index('am force-stop dev.trainchat')
        self.assertLess(check_offset, install_offset)
        self.assertLess(install_offset, force_stop_offset)

    def test_legacy_ci_passes_kotlin_profile_explicitly(self):
        workflow = CI_WORKFLOW.read_text(encoding="utf-8")
        invocations = [
            line.strip()
            for line in workflow.splitlines()
            if "android-acceptance-ci.sh" in line and not line.strip().startswith("#")
        ]
        self.assertTrue(invocations)
        for line in invocations:
            self.assertRegex(line, r'android-acceptance-ci\.sh "\$\{\{ matrix\.api-level \}\}" kotlin$')


if __name__ == "__main__":
    unittest.main()
