import unittest
from unittest import mock

from release_acceptance import ensure_home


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


if __name__ == "__main__":
    unittest.main()
