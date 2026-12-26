from types import SimpleNamespace
import unittest
from unittest import mock

import process_death_smoke


class ProcessDeathSmokeTest(unittest.TestCase):
    def args(self):
        return SimpleNamespace(adb="adb", serial="emulator-1", package="dev.trainchat.debug")

    def test_dump_uses_unique_path_and_cleans_up(self):
        calls = []
        dump_paths = []
        xml = '<?xml version="1.0"?><hierarchy><node text="Watch together"/></hierarchy>'

        def fake_adb(args, *command, check=True):
            calls.append(command)
            if command[:3] == ("shell", "am", "start"):
                return "Status: ok"
            if command[:2] == ("shell", "pidof"):
                return "1234"
            if command[:3] == ("shell", "uiautomator", "dump"):
                dump_paths.append(command[-1])
                return f"UI hierchary dumped to: {command[-1]}"
            if command[:2] == ("shell", "cat"):
                self.assertEqual(dump_paths[-1], command[-1])
                return xml
            return ""

        with mock.patch("builtins.print"):
            self.assertEqual(0, process_death_smoke.run(self.args(), fake_adb))
        self.assertEqual(1, len(dump_paths))
        self.assertNotEqual("/sdcard/trainchat-window.xml", dump_paths[0])
        self.assertTrue(dump_paths[0].startswith("/sdcard/trainchat-window-"))
        self.assertIn(("shell", "rm", "-f", dump_paths[0]), calls)

    def test_failed_dump_never_reads_stale_xml(self):
        calls = []

        def fake_adb(args, *command, check=True):
            calls.append(command)
            if command[:3] == ("shell", "am", "start"):
                return "Status: ok"
            if command[:2] == ("shell", "pidof"):
                return "1234"
            if command[:3] == ("shell", "uiautomator", "dump"):
                return "ERROR: could not dump window"
            if command[:2] == ("shell", "cat"):
                return '<?xml version="1.0"?><hierarchy><node text="Watch together"/></hierarchy>'
            return ""

        with self.assertRaisesRegex(SystemExit, "uiautomator dump failed"):
            process_death_smoke.run(self.args(), fake_adb)
        self.assertFalse(any(command[:2] == ("shell", "cat") for command in calls))
        self.assertTrue(any(command[:2] == ("shell", "rm") for command in calls))

    def test_non_xml_hierarchy_is_rejected(self):
        def fake_adb(args, *command, check=True):
            if command[:3] == ("shell", "am", "start"):
                return "Status: ok"
            if command[:2] == ("shell", "pidof"):
                return "1234"
            if command[:3] == ("shell", "uiautomator", "dump"):
                return "UI hierchary dumped to: /sdcard/x.xml"
            if command[:2] == ("shell", "cat"):
                return "stale non-xml content"
            return ""

        with self.assertRaisesRegex(SystemExit, "XML hierarchy"):
            process_death_smoke.run(self.args(), fake_adb)


if __name__ == "__main__":
    unittest.main()
