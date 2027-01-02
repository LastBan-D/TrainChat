import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

from release_acceptance import Device, ensure_home, main, pss


class FakeDevice:
    serial = "emulator-0000"

    def __init__(self, stack):
        self.stack = list(stack)
        self.clicks = []
        self.keys = []

    def has_label(self, *labels):
        current = self.stack[-1]
        if current == "Home":
            return "Settings" in labels
        if current in ("Chat", "Create", "Join"):
            return "Back" in labels
        return False

    def click(self, *labels):
        self.clicks.append(labels)
        if "Back" in labels and self.stack[-1] != "Home":
            self.stack.pop()

    def key(self, code):
        self.keys.append(code)
        if self.stack and self.stack[-1] != "Home":
            self.stack.pop()


class ReleaseAcceptanceTest(unittest.TestCase):
    def test_permissions_follow_installed_transport_across_upgrade(self):
        device = Device.__new__(Device)
        device.api = 31
        device.shell = mock.Mock(return_value="android.permission.ACCESS_FINE_LOCATION")
        device.grant = mock.Mock()
        device.seed_permissions()
        device.grant.assert_called_once_with("ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION")
        device.grant.reset_mock()
        device.shell.return_value = "android.permission.BLUETOOTH_SCAN"
        device.seed_permissions()
        device.grant.assert_called_once_with("BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "BLUETOOTH_ADVERTISE")
        device.api = 36
        device.seed_permissions()
        device.grant.assert_called_with("POST_NOTIFICATIONS")


    def test_ensure_home_leaves_nested_chat_route(self):
        device = FakeDevice(["Home", "Create", "Chat"])
        with mock.patch("release_acceptance.time.sleep"):
            ensure_home(device)
        self.assertEqual(device.stack, ["Home"])
        self.assertEqual(device.clicks, [("Back",), ("Back",)])
        self.assertEqual(device.keys, [])

    def test_ensure_home_fails_when_root_tab_never_appears(self):
        device = FakeDevice(["Home", "Chat"])
        device.has_label = lambda *labels: False
        with mock.patch("release_acceptance.time.sleep"), \
                self.assertRaisesRegex(RuntimeError, "could not return to Home"):
            ensure_home(device)

    def test_pss_parses_pid_and_total(self):
        device = FakeDevice(["Home"])
        device.shell = lambda *args: "4242" if args[0] == "pidof" else "  TOTAL PSS:   12345  TOTAL RSS: 1"
        self.assertEqual(pss(device), {"pid": 4242, "pss_kib": 12345})

    def test_long_press_uses_same_point_swipe(self):
        calls = []
        device = type("LongPressDevice", (), {})()
        device.bounds = staticmethod(Device.bounds)
        device.shell = lambda *args: calls.append(args)
        Device.long_press(device, {"bounds": "[10,20][30,40]"})
        self.assertEqual(calls, [("input", "swipe", "20", "30", "20", "30", "800")])

    def test_window_uses_unique_dump_path_and_requires_dump_result(self):
        calls = []

        class DumpDevice:
            serial = "emulator-0000"

            def __init__(self, results):
                self.results = list(results)

            def shell(self, *args, optional=False):
                calls.append((args, optional))
                if args[:2] == ("uiautomator", "dump"):
                    return self.results.pop(0)
                if args[0] == "cat":
                    return '<?xml version="1.0"?><hierarchy><node text="Home"/></hierarchy>'
                return ""

        device = DumpDevice(["UI hierchary dumped to: /sdcard/a.xml",
                             "UI hierchary dumped to: /sdcard/b.xml"])
        with mock.patch("release_acceptance.time.time_ns", side_effect=[1, 2]):
            first = Device.window(device)
            second = Device.window(device)
        self.assertEqual(["Home"], [node.get("text") for node in first])
        self.assertEqual(["Home"], [node.get("text") for node in second])
        dump_paths = [args[-1] for args, _ in calls if args[:2] == ("uiautomator", "dump")]
        self.assertEqual(2, len(dump_paths))
        self.assertNotEqual(dump_paths[0], dump_paths[1])
        removed = [args[-1] for args, _ in calls if args[:2] == ("rm", "-f")]
        self.assertEqual(dump_paths, removed)

        calls.clear()
        broken = DumpDevice(["ERROR: could not dump"] * 3)
        with mock.patch("release_acceptance.time.time_ns", side_effect=[3, 4, 5]):
            with self.assertRaisesRegex(RuntimeError, "could not inspect UI"):
                Device.window(broken)
        self.assertFalse([args for args, _ in calls if args[0] == "cat"])

    def test_interrupted_run_replaces_stale_passing_output(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            baseline = root / "baseline.apk"
            candidate = root / "candidate.apk"
            baseline.write_bytes(b"baseline")
            candidate.write_bytes(b"candidate")
            output = root / "upgrade.json"
            output.write_text(json.dumps({"result": "passed", "schema": 2}), encoding="utf-8")
            with mock.patch.dict(os.environ, {"TRAINCHAT_SOURCE_COMMIT": "a" * 40}), \
                    mock.patch("release_acceptance.Device", side_effect=RuntimeError("device failure")):
                with self.assertRaisesRegex(RuntimeError, "device failure"):
                    main(["--host", "host", "--guest", "guest",
                          "--baseline", str(baseline), "--candidate", str(candidate),
                          "--candidate-code", "38", "--first", "host", "--output", str(output)])
            report = json.loads(output.read_text(encoding="utf-8"))
            self.assertEqual("failed", report["result"])
            self.assertEqual("a" * 40, report["source_commit"])
            self.assertIn("started_at", report)
            self.assertTrue(report.get("error"))
            self.assertFalse(output.with_suffix(output.suffix + ".tmp").exists())


if __name__ == "__main__":
    unittest.main()
