import unittest
from types import SimpleNamespace
from unittest import mock

import process_death_smoke as smoke
from process_death_smoke import (
    COMPOSER_MARKERS,
    DEFAULT_ACTIVITY,
    DEFAULT_PACKAGE,
    HOME_ACTIONS,
    component_name,
    contains_any,
    hierarchy_texts,
    parse_pidof,
    validate_hierarchy,
    wait_for_new_pid,
)


def dump(*labels: str) -> str:
    nodes = "".join(
        f'<node class="android.widget.TextView" text="{label}" content-desc="" />' for label in labels
    )
    return f'<?xml version="1.0" encoding="UTF-8"?><hierarchy rotation="0">{nodes}</hierarchy>'


class ConstantsTest(unittest.TestCase):
    def test_rust_app_package_and_activity(self):
        # android/app/build.gradle.kts: applicationId dev.trainchat.app, no
        # debug applicationIdSuffix; NativeActivity subclass TrainChatActivity.
        self.assertEqual(DEFAULT_PACKAGE, "dev.trainchat.app")
        self.assertEqual(DEFAULT_ACTIVITY, "dev.trainchat.app.TrainChatActivity")
        self.assertEqual(
            component_name(DEFAULT_PACKAGE),
            "dev.trainchat.app/dev.trainchat.app.TrainChatActivity",
        )

    def test_component_name_forms(self):
        self.assertEqual(component_name("dev.trainchat.app", ".TrainChatActivity"), "dev.trainchat.app/dev.trainchat.app.TrainChatActivity")
        self.assertEqual(component_name("dev.trainchat.app", "other/pkg.Activity"), "other/pkg.Activity")

    def test_home_actions_cover_ru_and_en(self):
        self.assertIn("Смотреть вместе", HOME_ACTIONS)
        self.assertIn("Watch together", HOME_ACTIONS)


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


class HierarchyMatchingTest(unittest.TestCase):
    def test_ru_home_accepted(self):
        validate_hierarchy(dump("Смотреть вместе", "Локальная Wi-Fi-сеть · интернет не нужен"))

    def test_en_home_accepted(self):
        validate_hierarchy(dump("Watch together", "Local Wi-Fi network · no internet needed"))

    def test_missing_home_rejected(self):
        with self.assertRaisesRegex(ValueError, "Home did not appear"):
            validate_hierarchy(dump("Комната открыта"))
        with self.assertRaisesRegex(ValueError, "Home did not appear"):
            validate_hierarchy("")

    def test_ru_composer_rejected_even_with_home(self):
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy(dump("Смотреть вместе", "Сообщение"))
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy(dump("Watch together", "Отправить «Привет!»"))

    def test_en_composer_rejected_despite_xml_escaping(self):
        # Real uiautomator dumps escape quotes inside attributes (&quot;);
        # the matcher must see the unescaped 'Send "Hello!"' label.
        hierarchy = dump("Watch together", "Send &quot;Hello!&quot;")
        self.assertTrue(contains_any(hierarchy_texts(hierarchy), ('Send "Hello!"',)))
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy(hierarchy)
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy(dump("Watch together", "Message"))

    def test_content_desc_is_matched(self):
        hierarchy = (
            '<hierarchy><node text="" content-desc="Watch together" />'
            '<node text="1234" content-desc="" /></hierarchy>'
        )
        validate_hierarchy(hierarchy)

    def test_malformed_xml_falls_back_to_raw_text(self):
        validate_hierarchy("garbage <not closed Смотреть вместе")
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy("broken <<< Сообщение")

    def test_composer_markers_include_bilingual_labels(self):
        for marker in ("Сообщение", "Message"):
            self.assertIn(marker, COMPOSER_MARKERS)

    def test_home_title_containing_marker_substring_is_not_a_composer(self):
        # Composer markers are whole node texts: a movie title mentioning
        # "Message" on the Home screen must not fail the smoke.
        validate_hierarchy(dump("Watch together", "Message from Mars"))
        with self.assertRaisesRegex(ValueError, "composer"):
            validate_hierarchy(dump("Watch together", "Message"))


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
