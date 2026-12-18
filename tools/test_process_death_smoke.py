import io
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

import process_death_smoke as smoke
from process_death_smoke import (
    COMPOSER_MARKERS,
    DEFAULT_ACTIVITY,
    DEFAULT_PACKAGE,
    HOME_ACTIONS,
    KOTLIN_PROFILE,
    PROFILES,
    RUST_PROFILE,
    ApkInfo,
    component_name,
    contains_any,
    hierarchy_texts,
    parse_badging,
    parse_installed_version_name,
    parse_pidof,
    validate_apk_info,
    validate_hierarchy,
    verify_installed_package,
    wait_for_new_pid,
)

FIXTURES = Path(__file__).resolve().parent / "fixtures" / "process_death"

KOTLIN_BADGING = """\
package: name='dev.trainchat.debug' versionCode='37' versionName='2.4.1-dev' platformBuildVersionName='16' platformBuildVersionCode='36' compileSdkVersion='37' compileSdkVersionCodename='16'
sdkVersion:'31'
targetSdkVersion:'36'
launchable-activity: name='dev.trainchat.MainActivity'  label='TrainChat'  icon=''
application-debuggable
"""

RUST_BADGING = """\
package: name='dev.trainchat.app' versionCode='1' versionName='3.0.0' platformBuildVersionName='16' platformBuildVersionCode='36' compileSdkVersion='36' compileSdkVersionCodename='16'
sdkVersion:'31'
targetSdkVersion:'36'
launchable-activity: name='dev.trainchat.app.TrainChatActivity'  label='TrainChat'  icon=''
application-debuggable
"""


def fixture(name: str) -> str:
    return (FIXTURES / f"{name}.xml").read_text(encoding="utf-8")


def dump(*labels: str, package: str = RUST_PROFILE.package) -> str:
    nodes = "".join(
        f'<node class="android.widget.TextView" text="{label}" content-desc="" package="{package}" />'
        for label in labels
    )
    return f'<?xml version="1.0" encoding="UTF-8"?><hierarchy rotation="0">{nodes}</hierarchy>'


def badging(package: str, activity: str, version_code: str = "1", version_name: str = "3.0.0") -> str:
    return (
        f"package: name='{package}' versionCode='{version_code}' versionName='{version_name}' "
        "platformBuildVersionName='16' compileSdkVersion='36'\n"
        "sdkVersion:'31'\n"
        f"launchable-activity: name='{activity}'  label='TrainChat'  icon=''\n"
    )


class ConstantsTest(unittest.TestCase):
    def test_profiles_own_identity_and_markers(self):
        self.assertEqual(set(PROFILES), {"kotlin", "rust"})
        self.assertEqual(KOTLIN_PROFILE.package, "dev.trainchat.debug")
        self.assertEqual(KOTLIN_PROFILE.activity, "dev.trainchat.MainActivity")
        self.assertEqual(RUST_PROFILE.package, "dev.trainchat.app")
        self.assertEqual(RUST_PROFILE.activity, "dev.trainchat.app.TrainChatActivity")
        for profile in (KOTLIN_PROFILE, RUST_PROFILE):
            self.assertIn("Смотреть вместе", profile.home_actions)
            self.assertIn("Watch together", profile.home_actions)
            self.assertEqual(
                set(profile.composer_markers),
                {"Сообщение", "Message", "Отправить «Привет!»", 'Send "Hello!"'},
            )

    def test_rust_defaults_are_preserved(self):
        self.assertEqual(DEFAULT_PACKAGE, "dev.trainchat.app")
        self.assertEqual(DEFAULT_ACTIVITY, "dev.trainchat.app.TrainChatActivity")
        self.assertEqual(HOME_ACTIONS, RUST_PROFILE.home_actions)
        self.assertEqual(COMPOSER_MARKERS, RUST_PROFILE.composer_markers)

    def test_component_name_forms(self):
        self.assertEqual(
            component_name(KOTLIN_PROFILE.package, KOTLIN_PROFILE.activity),
            "dev.trainchat.debug/dev.trainchat.MainActivity",
        )
        self.assertEqual(
            component_name(RUST_PROFILE.package, RUST_PROFILE.activity),
            "dev.trainchat.app/dev.trainchat.app.TrainChatActivity",
        )
        self.assertEqual(component_name("dev.trainchat.app", ".TrainChatActivity"), "dev.trainchat.app/dev.trainchat.app.TrainChatActivity")

    def test_unknown_profile_fails_with_clear_choices(self):
        with redirect_stderr(io.StringIO()) as stderr:
            with self.assertRaises(SystemExit) as raised:
                smoke.main(["--profile", "bogus"])
        self.assertEqual(raised.exception.code, 2)
        self.assertIn("invalid choice: 'bogus'", stderr.getvalue())
        self.assertIn("kotlin", stderr.getvalue())
        self.assertIn("rust", stderr.getvalue())


class FixtureMatchingTest(unittest.TestCase):
    """Two recorded Home dumps and two Chat dumps per stack and locale."""

    def test_two_home_dumps_accepted_per_stack_and_locale(self):
        for stack in ("kotlin", "rust"):
            profile = PROFILES[stack]
            for locale in ("ru", "en"):
                for screen in ("home_1", "home_2_movie"):
                    name = f"{stack}_{locale}_{screen}"
                    with self.subTest(fixture=name):
                        validate_hierarchy(fixture(name), profile)

    def test_two_chat_dumps_rejected_per_stack_and_locale(self):
        for stack in ("kotlin", "rust"):
            profile = PROFILES[stack]
            for locale in ("ru", "en"):
                for screen in ("chat_1_empty", "chat_2_messages"):
                    name = f"{stack}_{locale}_{screen}"
                    with self.subTest(fixture=name):
                        with self.assertRaisesRegex(ValueError, "composer"):
                            validate_hierarchy(fixture(name), profile)

    def test_similar_movie_title_is_not_a_composer(self):
        # Home movie title "Сообщение с Марса" / "Message from Mars" must not
        # match the exact composer marker "Сообщение" / "Message".
        validate_hierarchy(fixture("rust_ru_home_2_movie"), RUST_PROFILE)
        validate_hierarchy(fixture("kotlin_en_home_2_movie"), KOTLIN_PROFILE)
        validate_hierarchy(dump("Watch together", "Message from Mars"), RUST_PROFILE)
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy(dump("Watch together", "Message"), RUST_PROFILE)

    def test_home_of_another_package_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "another package.*dev.trainchat.app"):
            validate_hierarchy(fixture("rust_ru_home_1"), KOTLIN_PROFILE)
        with self.assertRaisesRegex(ValueError, "another package.*dev.trainchat.debug"):
            validate_hierarchy(fixture("kotlin_en_home_1"), RUST_PROFILE)

    def test_mixed_package_overlay_is_rejected(self):
        mixed = (
            '<hierarchy rotation="0">'
            f'<node text="Watch together" package="{RUST_PROFILE.package}" />'
            '<node text="System dialog" package="com.android.systemui" />'
            "</hierarchy>"
        )
        with self.assertRaisesRegex(ValueError, "another package.*com.android.systemui"):
            validate_hierarchy(mixed, RUST_PROFILE)

    def test_parsed_dump_without_package_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "no package attribute"):
            validate_hierarchy('<hierarchy rotation="0"><node text="Watch together" /></hierarchy>', RUST_PROFILE)

    def test_empty_xml_rejected(self):
        with self.assertRaisesRegex(ValueError, "Home did not appear"):
            validate_hierarchy("", RUST_PROFILE)
        with self.assertRaisesRegex(ValueError, "no package attribute|Home did not appear"):
            validate_hierarchy('<hierarchy rotation="0"></hierarchy>', RUST_PROFILE)

    def test_content_desc_is_matched(self):
        hierarchy = (
            f'<hierarchy><node text="" content-desc="Watch together" package="{RUST_PROFILE.package}" />'
            f'<node text="1234" content-desc="" package="{RUST_PROFILE.package}" /></hierarchy>'
        )
        validate_hierarchy(hierarchy, RUST_PROFILE)

    def test_en_composer_rejected_despite_xml_escaping(self):
        hierarchy = dump("Watch together", "Send &quot;Hello!&quot;", package=RUST_PROFILE.package)
        self.assertIn('Send "Hello!"', hierarchy_texts(hierarchy))
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy(hierarchy, RUST_PROFILE)

    def test_malformed_xml_falls_back_to_raw_text(self):
        profile = KOTLIN_PROFILE
        validate_hierarchy(f'garbage <not closed Смотреть вместе package="{profile.package}"', profile)
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy("broken <<< Сообщение", profile)

    def test_composer_markers_cover_both_actions(self):
        for marker in ("Сообщение", "Message", "Отправить «Привет!»", 'Send "Hello!"'):
            self.assertIn(marker, COMPOSER_MARKERS)


class ApkProfileTest(unittest.TestCase):
    def test_parse_badging_extracts_identity(self):
        kotlin = parse_badging(KOTLIN_BADGING)
        self.assertEqual(kotlin.package, "dev.trainchat.debug")
        self.assertEqual(kotlin.version_code, "37")
        self.assertEqual(kotlin.version_name, "2.4.1-dev")
        self.assertEqual(kotlin.launchable_activity, "dev.trainchat.MainActivity")
        rust = parse_badging(RUST_BADGING)
        self.assertEqual(rust.package, "dev.trainchat.app")
        self.assertEqual(rust.version_code, "1")
        self.assertEqual(rust.version_name, "3.0.0")
        self.assertEqual(rust.launchable_activity, "dev.trainchat.app.TrainChatActivity")

    def test_matching_apks_pass_validation(self):
        validate_apk_info(parse_badging(KOTLIN_BADGING), KOTLIN_PROFILE)
        validate_apk_info(parse_badging(RUST_BADGING), RUST_PROFILE)

    def test_wrong_package_is_rejected_with_profile_name(self):
        with self.assertRaisesRegex(
            ValueError,
            "APK package 'dev.trainchat.app' does not match profile 'kotlin' \\(expected 'dev.trainchat.debug'\\)",
        ):
            validate_apk_info(parse_badging(RUST_BADGING), KOTLIN_PROFILE)
        with self.assertRaisesRegex(
            ValueError, "APK package 'dev.trainchat.debug' does not match profile 'rust'.*dev.trainchat.app"
        ):
            validate_apk_info(parse_badging(KOTLIN_BADGING), RUST_PROFILE)

    def test_wrong_launcher_is_rejected(self):
        wrong = parse_badging(badging("dev.trainchat.app", "dev.trainchat.app.OtherActivity"))
        with self.assertRaisesRegex(ValueError, "launcher.*OtherActivity.*profile 'rust'"):
            validate_apk_info(wrong, RUST_PROFILE)

    def test_badging_without_identity_lines_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "no package line"):
            parse_badging("sdkVersion:'31'\n")
        with self.assertRaisesRegex(ValueError, "no launchable-activity line"):
            parse_badging("package: name='dev.trainchat.app' versionCode='1' versionName='3.0.0'\n")

    def test_check_apk_mismatch_exits_2_without_touching_adb(self):
        rust_info = parse_badging(RUST_BADGING)
        adb_calls = []
        with mock.patch.object(smoke, "read_apk_info", return_value=rust_info), mock.patch.object(
            smoke, "adb", lambda *a, **k: adb_calls.append(a)
        ), redirect_stderr(io.StringIO()) as stderr:
            code = smoke.main(["--profile", "kotlin", "--apk", "app-debug.apk"])
        self.assertEqual(code, 2)
        self.assertIn("Profile check failed for 'kotlin'", stderr.getvalue())
        self.assertIn("does not match profile 'kotlin'", stderr.getvalue())
        self.assertEqual(adb_calls, [])

    def test_check_apk_success_prints_identity_only(self):
        rust_info = parse_badging(RUST_BADGING)
        with mock.patch.object(smoke, "read_apk_info", return_value=rust_info), redirect_stdout(io.StringIO()) as stdout:
            code = smoke.main(["--profile", "rust", "--apk", "app-debug.apk", "--check-apk"])
        self.assertEqual(code, 0)
        output = stdout.getvalue()
        self.assertIn("matches profile 'rust'", output)
        self.assertIn("package=dev.trainchat.app", output)
        self.assertIn("launcher=dev.trainchat.app.TrainChatActivity", output)

    def test_check_apk_requires_apk_argument(self):
        with redirect_stderr(io.StringIO()) as stderr:
            code = smoke.main(["--profile", "rust", "--check-apk"])
        self.assertEqual(code, 2)
        self.assertIn("--check-apk requires --apk", stderr.getvalue())


class InstalledPackageTest(unittest.TestCase):
    def _args(self, serial: str | None = "emulator-5554"):
        return SimpleNamespace(adb="adb", serial=serial)

    def test_installed_version_name_parser(self):
        self.assertEqual(parse_installed_version_name("Packages:\n  versionName=2.4.1-dev\n"), "2.4.1-dev")
        self.assertIsNone(parse_installed_version_name("Packages:\n  versionName=null\n"))
        self.assertIsNone(parse_installed_version_name("Packages:\n"))

    def test_missing_package_fails_with_serial_and_path(self):
        with mock.patch.object(smoke, "adb", lambda *a, **k: ""):
            with self.assertRaisesRegex(ValueError, "package dev.trainchat.debug is not installed on emulator-5554"):
                verify_installed_package(self._args(), KOTLIN_PROFILE, parse_badging(KOTLIN_BADGING))

    def test_stale_installed_version_is_rejected(self):
        outputs = iter(
            [
                "package:/data/app/~~abc/dev.trainchat.debug-1/base.apk",
                "Packages:\n  versionName=2.4.0\n",
            ]
        )
        with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)):
            with self.assertRaisesRegex(ValueError, "versionName '2.4.0'.*APK has '2.4.1-dev'.*stale"):
                verify_installed_package(self._args(), KOTLIN_PROFILE, parse_badging(KOTLIN_BADGING))

    def test_matching_installed_package_passes(self):
        outputs = iter(
            [
                "package:/data/app/~~abc/dev.trainchat.app-1/base.apk",
                "Packages:\n  versionName=3.0.0\n",
            ]
        )
        with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)):
            verify_installed_package(self._args(), RUST_PROFILE, parse_badging(RUST_BADGING))

    def test_main_stops_before_force_stop_when_package_missing(self):
        calls = []

        def fake_adb(args, *command, check=True):
            calls.append(command)
            if command[:3] == ("shell", "pm", "path"):
                return ""
            raise AssertionError(f"unexpected adb call after install check: {command}")

        with mock.patch.object(smoke, "adb", fake_adb):
            with self.assertRaisesRegex(SystemExit, "not installed on emulator-5554"):
                smoke.main(["--profile", "kotlin", "--serial", "emulator-5554"])
        self.assertFalse(any("force-stop" in call for call in calls), calls)


class PidParsingTest(unittest.TestCase):
    def test_parse_pidof(self):
        self.assertEqual(parse_pidof("4242\n"), 4242)
        self.assertEqual(parse_pidof("4242 5171"), 4242)
        self.assertIsNone(parse_pidof(""))
        self.assertIsNone(parse_pidof("  \n "))
        self.assertIsNone(parse_pidof("abc"))
        self.assertIsNone(parse_pidof("0"))
        self.assertIsNone(parse_pidof("-1"))
        self.assertEqual(parse_pidof("0 4242"), 4242)


class WaitForNewPidTest(unittest.TestCase):
    def _args(self):
        return SimpleNamespace(adb="adb", serial=None)

    def _fake_clock(self):
        clock = SimpleNamespace(t=0.0)
        clock.monotonic = lambda: clock.t

        def sleep(seconds):
            clock.t += seconds

        clock.sleep = sleep
        return clock

    def test_returns_when_pid_changes(self):
        outputs = iter(["111", "111", "222"])
        with mock.patch.object(smoke, "adb", lambda *a, **kw: next(outputs)), mock.patch.object(
            smoke, "time", self._fake_clock()
        ):
            pid = wait_for_new_pid(self._args(), DEFAULT_PACKAGE, old_pid=111, timeout=10)
        self.assertEqual(pid, 222)

    def test_times_out_when_pid_never_changes(self):
        clock = self._fake_clock()
        with mock.patch.object(smoke, "adb", lambda *a, **kw: "111"), mock.patch.object(smoke, "time", clock):
            with self.assertRaises(SystemExit):
                wait_for_new_pid(self._args(), DEFAULT_PACKAGE, old_pid=111, timeout=2)


if __name__ == "__main__":
    unittest.main()
