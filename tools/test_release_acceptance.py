import unittest
from unittest import mock

from release_acceptance import Device, ensure_home, pss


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


if __name__ == "__main__":
    unittest.main()
