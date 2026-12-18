import unittest

try:
    from tools.check_slint_callbacks import (
        compare_callbacks,
        extract_appwindow_callbacks,
        extract_rust_registrations,
    )
except ModuleNotFoundError:  # unittest discover -s tools puts tools on sys.path.
    from check_slint_callbacks import (
        compare_callbacks,
        extract_appwindow_callbacks,
        extract_rust_registrations,
    )


class SlintCallbackCheckTest(unittest.TestCase):
    def test_extracts_only_exported_appwindow_callbacks(self):
        source = """
        component Button { callback clicked(); }
        export component AppWindow inherits Window {
            // callback ignored();
            callback go-home();
            Rectangle { callback nested(); }
        }
        """
        self.assertEqual(["go-home", "nested"], extract_appwindow_callbacks(source))

    def test_normalizes_kebab_case_and_requires_exact_registration(self):
        self.assertEqual([], compare_callbacks(["go-home"], ["go_home"]))
        self.assertEqual(
            ["AppWindow callback has no Rust registration: go_home"],
            compare_callbacks(["go-home"], []),
        )

    def test_rejects_duplicate_and_unmatched_callbacks(self):
        self.assertEqual(
            [
                "duplicate AppWindow callback: go_home (2)",
                "duplicate Rust registration: go_home (2)",
                "Rust registration has no AppWindow callback: extra",
            ],
            compare_callbacks(["go-home", "go-home"], ["go_home", "go_home", "extra"]),
        )

    def test_ignores_rust_comments(self):
        self.assertEqual(["go_home"], extract_rust_registrations("ui.on_go_home(|| {}); // ui.on_fake(|| {});"))


if __name__ == "__main__":
    unittest.main()
