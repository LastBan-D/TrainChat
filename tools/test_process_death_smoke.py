import io
import os
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

import process_death_smoke as smoke
from process_death_smoke import (
    AdbError,
    COMPOSER_MARKERS,
    DEFAULT_ACTIVITY,
    DEFAULT_PACKAGE,
    HOME_ACTIONS,
    KOTLIN_PROFILE,
    PROFILES,
    RUST_PROFILE,
    ApkInfo,
    adb,
    candidate_apk_hashes,
    component_name,
    contains_any,
    file_sha256,
    hierarchy_texts,
    parse_badging,
    parse_installed_version_code,
    parse_installed_version_name,
    parse_pidof,
    unique_dump_path,
    validate_apk_info,
    validate_hierarchy,
    verify_installed_package,
    wait_for_new_pid,
    wait_for_old_pid_exit,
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


def dump(*labels: str, package: str = RUST_PROFILE.package, with_home_id: bool = True) -> str:
    nodes = []
    for label in labels:
        resource_id = ""
        if package == RUST_PROFILE.package:
            if with_home_id and label in ("Watch together", "Смотреть вместе"):
                resource_id = "dev.trainchat.app:id/home_start"
            elif label in ("Message", "Сообщение"):
                resource_id = "dev.trainchat.app:id/chat_message"
        nodes.append(
            f'<node class="android.widget.TextView" text="{label}" content-desc="" '
            f'resource-id="{resource_id}" package="{package}" />'
        )
    return f'<?xml version="1.0" encoding="UTF-8"?><hierarchy rotation="0">{"".join(nodes)}</hierarchy>'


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
        self.assertEqual(RUST_PROFILE.home_resource_ids, ("home_start",))
        self.assertEqual(RUST_PROFILE.composer_resource_ids, ("chat_message",))
        self.assertEqual(KOTLIN_PROFILE.home_resource_ids, ())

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
        self.assertEqual(
            component_name("dev.trainchat.app", ".TrainChatActivity"),
            "dev.trainchat.app/dev.trainchat.app.TrainChatActivity",
        )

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
            f'<node text="Watch together" resource-id="dev.trainchat.app:id/home_start" package="{RUST_PROFILE.package}" />'
            '<node text="System dialog" package="com.android.systemui" />'
            "</hierarchy>"
        )
        with self.assertRaisesRegex(ValueError, "another package.*com.android.systemui"):
            validate_hierarchy(mixed, RUST_PROFILE)

    def test_parsed_dump_without_package_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "no package attribute"):
            validate_hierarchy('<hierarchy rotation="0"><node text="Watch together" /></hierarchy>', RUST_PROFILE)

    def test_missing_package_on_any_node_is_rejected(self):
        hierarchy = (
            '<hierarchy rotation="0">'
            f'<node text="Watch together" resource-id="dev.trainchat.app:id/home_start" package="{RUST_PROFILE.package}" />'
            '<node text="extra" />'
            "</hierarchy>"
        )
        with self.assertRaisesRegex(ValueError, "no package attribute"):
            validate_hierarchy(hierarchy, RUST_PROFILE)

    def test_empty_xml_rejected(self):
        with self.assertRaisesRegex(ValueError, "UI hierarchy dump is empty"):
            validate_hierarchy("", RUST_PROFILE)
        with self.assertRaisesRegex(ValueError, "UI hierarchy is empty"):
            validate_hierarchy('<hierarchy rotation="0"></hierarchy>', RUST_PROFILE)
        with self.assertRaisesRegex(ValueError, "UI hierarchy is empty"):
            validate_hierarchy('<hierarchy rotation="0" />', RUST_PROFILE)

    def test_malformed_or_truncated_xml_is_rejected(self):
        for broken in (
            'garbage <not closed Смотреть вместе package="dev.trainchat.app"',
            "broken <<< Сообщение",
            '<hierarchy><node text="Watch together" resource-id="dev.trainchat.app:id/home_start" package="dev.trainchat.app"',
            '<hierarchy><node text="Watch together" resource-id="dev.trainchat.app:id/home_start" package="dev.trainchat.app"></hierarchy>',
        ):
            with self.subTest(xml=broken):
                with self.assertRaisesRegex(ValueError, "Malformed UI hierarchy XML"):
                    validate_hierarchy(broken, RUST_PROFILE)

    def test_non_hierarchy_root_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "root must be <hierarchy>"):
            validate_hierarchy("<project><node /></project>", RUST_PROFILE)

    def test_wrong_screen_without_home_marker_is_rejected(self):
        for labels in (("Library", "Settings"), ("Watch together now", "Message from Mars")):
            with self.subTest(labels=labels):
                with self.assertRaisesRegex(ValueError, "Home did not appear"):
                    validate_hierarchy(dump(*labels), RUST_PROFILE)

    def test_rust_home_requires_stable_resource_id(self):
        with self.assertRaisesRegex(ValueError, "Home did not appear.*resource-id"):
            validate_hierarchy(dump("Watch together", "Start", with_home_id=False), RUST_PROFILE)
        validate_hierarchy(dump("Watch together", with_home_id=True), RUST_PROFILE)

    def test_rust_composer_id_alone_is_rejected(self):
        hierarchy = (
            '<hierarchy rotation="0">'
            f'<node text="Watch together" resource-id="dev.trainchat.app:id/home_start" package="{RUST_PROFILE.package}" />'
            f'<node text="" content-desc="Send" resource-id="dev.trainchat.app:id/chat_message" package="{RUST_PROFILE.package}" />'
            "</hierarchy>"
        )
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy(hierarchy, RUST_PROFILE)

    def test_content_desc_is_matched(self):
        hierarchy = (
            '<hierarchy>'
            f'<node text="" content-desc="Watch together" resource-id="dev.trainchat.app:id/home_start" package="{RUST_PROFILE.package}" />'
            f'<node text="1234" content-desc="" package="{RUST_PROFILE.package}" />'
            "</hierarchy>"
        )
        validate_hierarchy(hierarchy, RUST_PROFILE)

    def test_en_composer_rejected_despite_xml_escaping(self):
        hierarchy = dump("Watch together", "Send &quot;Hello!&quot;", package=RUST_PROFILE.package)
        self.assertIn('Send "Hello!"', hierarchy_texts(hierarchy))
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy(hierarchy, RUST_PROFILE)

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

    def test_check_apk_uses_base_apk_from_split_candidate_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory) / "base.apk"
            split = Path(directory) / "split_config.x86_64.apk"
            base.write_bytes(b"base")
            split.write_bytes(b"split")
            rust_info = parse_badging(RUST_BADGING)
            seen = []
            with mock.patch.object(
                smoke, "read_apk_info", side_effect=lambda path, aapt2=None: seen.append(path) or rust_info
            ), redirect_stdout(io.StringIO()):
                code = smoke.main(["--profile", "rust", "--apk", directory, "--check-apk"])
            self.assertEqual(code, 0)
            self.assertEqual(seen, [str(base)])
        with tempfile.TemporaryDirectory() as directory:
            (Path(directory) / "one.apk").write_bytes(b"one")
            (Path(directory) / "two.apk").write_bytes(b"two")
            with redirect_stderr(io.StringIO()) as stderr:
                code = smoke.main(["--profile", "rust", "--apk", directory, "--check-apk"])
            self.assertEqual(code, 2)
            self.assertIn("must contain base.apk", stderr.getvalue())


class InstalledPackageTest(unittest.TestCase):
    def _args(self, serial: str | None = "emulator-5554"):
        return SimpleNamespace(adb="adb", serial=serial, adb_timeout=5.0)

    def test_installed_version_parsers(self):
        dump_text = "Packages:\n  versionCode=1 minSdk=31 targetSdk=36\n  versionName=2.4.1-dev\n"
        self.assertEqual(parse_installed_version_name(dump_text), "2.4.1-dev")
        self.assertEqual(parse_installed_version_code(dump_text), "1")
        self.assertIsNone(parse_installed_version_name("Packages:\n  versionName=null\n"))
        self.assertIsNone(parse_installed_version_name("Packages:\n"))
        self.assertIsNone(parse_installed_version_code("Packages:\n"))

    def test_missing_package_fails_with_serial_and_path(self):
        with mock.patch.object(smoke, "adb", lambda *a, **k: ""):
            with self.assertRaisesRegex(ValueError, "package dev.trainchat.debug is not installed on emulator-5554"):
                verify_installed_package(self._args(), KOTLIN_PROFILE, parse_badging(KOTLIN_BADGING))

    def test_stale_installed_version_is_rejected(self):
        outputs = iter(
            [
                "package:/data/app/~~abc/dev.trainchat.debug-1/base.apk",
                "Packages:\n  versionCode=36\n  versionName=2.4.0\n",
            ]
        )
        with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)):
            with self.assertRaisesRegex(ValueError, "versionName '2.4.0'.*APK has '2.4.1-dev'.*stale"):
                verify_installed_package(self._args(), KOTLIN_PROFILE, parse_badging(KOTLIN_BADGING))

    def test_same_version_name_with_different_version_code_is_rejected(self):
        outputs = iter(
            [
                "package:/data/app/~~abc/dev.trainchat.app-1/base.apk",
                "Packages:\n  versionCode=2\n  versionName=3.0.0\n",
            ]
        )
        with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)):
            with self.assertRaisesRegex(ValueError, "versionCode '2'.*APK has '1'.*stale"):
                verify_installed_package(self._args(), RUST_PROFILE, parse_badging(RUST_BADGING))

    def test_missing_installed_version_fields_are_rejected(self):
        with self.subTest(field="versionName"):
            outputs = iter(["package:/data/app/base.apk", "Packages:\n  versionCode=1\n"])
            with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)):
                with self.assertRaisesRegex(ValueError, "could not read installed versionName"):
                    verify_installed_package(self._args(), RUST_PROFILE, parse_badging(RUST_BADGING))
        with self.subTest(field="versionCode"):
            outputs = iter(["package:/data/app/base.apk", "Packages:\n  versionName=3.0.0\n"])
            with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)):
                with self.assertRaisesRegex(ValueError, "could not read installed versionCode"):
                    verify_installed_package(self._args(), RUST_PROFILE, parse_badging(RUST_BADGING))

    def test_matching_installed_package_passes(self):
        outputs = iter(
            [
                "package:/data/app/~~abc/dev.trainchat.app-1/base.apk",
                "Packages:\n  versionCode=1 minSdk=31 targetSdk=36\n  versionName=3.0.0\n",
            ]
        )
        with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)):
            verify_installed_package(self._args(), RUST_PROFILE, parse_badging(RUST_BADGING))

    def test_installed_apk_hash_must_match_candidate(self):
        with tempfile.TemporaryDirectory() as directory:
            candidate = Path(directory) / "app-debug.apk"
            candidate.write_bytes(b"candidate-apk-bytes")
            hashes = candidate_apk_hashes(str(candidate))
            self.assertEqual(hashes, (file_sha256(str(candidate)),))
            outputs = iter(
                [
                    "package:/data/app/~~abc/dev.trainchat.app-1/base.apk",
                    "Packages:\n  versionCode=1\n  versionName=3.0.0\n",
                ]
            )
            with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)), mock.patch.object(
                smoke, "adb_bytes", lambda *a, **k: b"candidate-apk-bytes"
            ):
                verify_installed_package(
                    self._args(), RUST_PROFILE, parse_badging(RUST_BADGING), hashes
                )
            outputs = iter(
                [
                    "package:/data/app/~~abc/dev.trainchat.app-1/base.apk",
                    "Packages:\n  versionCode=1\n  versionName=3.0.0\n",
                ]
            )
            with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)), mock.patch.object(
                smoke, "adb_bytes", lambda *a, **k: b"another-build-bytes"
            ):
                with self.assertRaisesRegex(ValueError, "do not match the candidate APK.*stale"):
                    verify_installed_package(
                        self._args(), RUST_PROFILE, parse_badging(RUST_BADGING), hashes
                    )

    def test_split_apk_installed_set_must_match_candidate_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory) / "base.apk"
            split = Path(directory) / "split_config.x86_64.apk"
            base.write_bytes(b"base-apk")
            split.write_bytes(b"split-apk")
            hashes = candidate_apk_hashes(directory)
            self.assertEqual(len(hashes), 2)
            outputs = iter(
                [
                    "package:/data/app/base.apk\npackage:/data/app/split_config.x86_64.apk",
                    "Packages:\n  versionCode=1\n  versionName=3.0.0\n",
                ]
            )
            payloads = iter([b"base-apk", b"split-apk"])
            with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)), mock.patch.object(
                smoke, "adb_bytes", lambda *a, **k: next(payloads)
            ):
                verify_installed_package(
                    self._args(), RUST_PROFILE, parse_badging(RUST_BADGING), hashes
                )
            outputs = iter(
                [
                    "package:/data/app/base.apk\npackage:/data/app/split_config.x86_64.apk",
                    "Packages:\n  versionCode=1\n  versionName=3.0.0\n",
                ]
            )
            payloads = iter([b"base-apk", b"unexpected-split"])
            with mock.patch.object(smoke, "adb", lambda *a, **k: next(outputs)), mock.patch.object(
                smoke, "adb_bytes", lambda *a, **k: next(payloads)
            ):
                with self.assertRaisesRegex(ValueError, "installed files: 2, candidate files: 2"):
                    verify_installed_package(
                        self._args(), RUST_PROFILE, parse_badging(RUST_BADGING), hashes
                    )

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

    def test_adb_error_is_reported_with_serial_and_timeout(self):
        args = self._args("emulator-5554")
        with mock.patch.object(smoke.subprocess, "run", side_effect=smoke.subprocess.TimeoutExpired(["adb"], 5.0)):
            with self.assertRaisesRegex(AdbError, "adb shell pm path dev.trainchat.app on emulator-5554 timed out after 5s"):
                adb(args, "shell", "pm", "path", "dev.trainchat.app")

    def test_adb_passes_bounded_timeout_to_subprocess(self):
        args = self._args("emulator-5554")
        completed = SimpleNamespace(returncode=0, stdout="ok\n", stderr="")
        with mock.patch.object(smoke.subprocess, "run", return_value=completed) as run:
            self.assertEqual(adb(args, "shell", "getprop", "sys.boot_completed"), "ok")
        self.assertEqual(run.call_args.kwargs["timeout"], 5.0)

    def test_adb_check_false_allows_empty_pidof_miss_but_raises_on_transport_error(self):
        args = self._args("emulator-5554")
        miss = SimpleNamespace(returncode=1, stdout="", stderr="")
        with mock.patch.object(smoke.subprocess, "run", return_value=miss):
            self.assertEqual(adb(args, "shell", "pidof", "dev.trainchat.app", check=False), "")
        transport = SimpleNamespace(
            returncode=1,
            stdout="",
            stderr="adb: device 'emulator-5554' not found",
        )
        with mock.patch.object(smoke.subprocess, "run", return_value=transport):
            with self.assertRaisesRegex(AdbError, "device 'emulator-5554' not found"):
                adb(args, "shell", "pidof", "dev.trainchat.app", check=False)
        with mock.patch.object(smoke.subprocess, "run", return_value=transport):
            with self.assertRaisesRegex(AdbError, "adb exec-out cat .* device 'emulator-5554' not found"):
                smoke.adb_bytes(args, "exec-out", "cat", "/data/app/base.apk")
        shell_error = SimpleNamespace(
            returncode=1,
            stdout="",
            stderr="Error: package manager unavailable",
        )
        with mock.patch.object(smoke.subprocess, "run", return_value=shell_error):
            with self.assertRaisesRegex(AdbError, "package manager unavailable"):
                adb(args, "shell", "pm", "path", "dev.trainchat.app", check=False)
        with mock.patch.object(smoke.subprocess, "run", return_value=shell_error):
            # uiautomator failure is retried by the caller rather than fatal.
            self.assertEqual(
                adb(args, "shell", "uiautomator", "dump", "/data/local/tmp/x.xml", check=False),
                "",
            )

    def test_wait_for_old_pid_exit_propagates_adb_transport_error(self):
        def failing_adb(args, *command, check=True):
            raise AdbError("adb shell pidof on emulator-5554 failed: device offline")

        with mock.patch.object(smoke, "adb", failing_adb):
            with self.assertRaisesRegex(AdbError, "device offline"):
                wait_for_old_pid_exit(self._args(), RUST_PROFILE.package, old_pid=111, timeout=5)

    def test_main_reports_adb_failure_without_traceback(self):
        def failing_adb(args, *command, check=True):
            raise AdbError("adb shell pm path dev.trainchat.app on emulator-5554 timed out after 5s")

        with mock.patch.object(smoke, "adb", failing_adb):
            with self.assertRaisesRegex(SystemExit, "Installed package check failed for profile 'rust': .*timed out"):
                smoke.main(["--profile", "rust", "--serial", "emulator-5554", "--adb-timeout", "5"])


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
        return SimpleNamespace(adb="adb", serial=None, adb_timeout=5.0)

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

    def test_old_pid_exit_is_observed_before_launch(self):
        outputs = iter(["111", "111", ""])
        with mock.patch.object(smoke, "adb", lambda *a, **kw: next(outputs)), mock.patch.object(
            smoke, "time", self._fake_clock()
        ):
            wait_for_old_pid_exit(self._args(), DEFAULT_PACKAGE, old_pid=111, timeout=10)

    def test_old_pid_that_never_exits_fails(self):
        clock = self._fake_clock()
        with mock.patch.object(smoke, "adb", lambda *a, **kw: "111"), mock.patch.object(smoke, "time", clock):
            with self.assertRaisesRegex(SystemExit, "still alive"):
                wait_for_old_pid_exit(self._args(), DEFAULT_PACKAGE, old_pid=111, timeout=2)


class SmokeRunTest(unittest.TestCase):
    def test_unique_dump_path_per_run(self):
        first = unique_dump_path(RUST_PROFILE)
        second = unique_dump_path(RUST_PROFILE)
        self.assertNotEqual(first, second)
        self.assertTrue(first.startswith("/data/local/tmp/trainchat-window-rust-"))
        self.assertTrue(first.endswith(".xml"))
        self.assertNotEqual(first, "/sdcard/trainchat-window.xml")

    def test_home_run_waits_for_old_pid_and_uses_unique_dump_path(self):
        calls = []
        state = {"pid": "111", "pidof_after_stop": 0, "dump_path": None}
        home_xml = fixture("rust_en_home_1")

        def fake_adb(args, *command, check=True):
            calls.append(command)
            if command[:3] == ("shell", "pm", "path"):
                return "package:/data/app/~~abc/dev.trainchat.app-1/base.apk"
            if command[:2] == ("shell", "pidof"):
                if state["pidof_after_stop"] >= 2:
                    return state["pid"]
                state["pidof_after_stop"] += 1
                return "111"
            if command[:3] == ("shell", "am", "force-stop"):
                state["pid"] = ""
                return ""
            if command[:3] == ("shell", "am", "start"):
                state["pid"] = "222"
                return "Status: ok"
            if command[:3] == ("shell", "rm", "-f"):
                return ""
            if command[:3] == ("shell", "uiautomator", "dump"):
                state["dump_path"] = command[-1]
                return "UI hier dumped to /data/local/tmp/file.xml"
            if command[:2] == ("shell", "cat"):
                assert command[-1] == state["dump_path"]
                return home_xml
            raise AssertionError(f"unexpected adb call: {command}")

        with mock.patch.object(smoke, "adb", fake_adb), redirect_stdout(io.StringIO()) as stdout:
            code = smoke.main(["--profile", "rust", "--serial", "emulator-5554", "--timeout", "5"])
        self.assertEqual(code, 0)
        self.assertIn("Process-death smoke passed (rust)", stdout.getvalue())
        dump_path = state["dump_path"]
        self.assertIsNotNone(dump_path)
        self.assertTrue(dump_path.startswith("/data/local/tmp/trainchat-window-rust-"))
        force_stop = next(i for i, call in enumerate(calls) if "force-stop" in call)
        start = next(i for i, call in enumerate(calls) if call[:3] == ("shell", "am", "start"))
        pidof_between = [
            call for call in calls[force_stop + 1 : start] if call[:2] == ("shell", "pidof")
        ]
        self.assertGreaterEqual(len(pidof_between), 2, calls)
        self.assertIn(("shell", "rm", "-f", dump_path), calls)


if __name__ == "__main__":
    unittest.main()
