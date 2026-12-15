import tempfile
import unittest
from pathlib import Path

from tools.check_locales import validate_locales


class LocaleValidationTest(unittest.TestCase):
    def test_project_english_resources_match_russian_keys_and_placeholders(self):
        root = Path(__file__).resolve().parents[1]
        errors = validate_locales(
            root / "app/src/main/res/values/strings.xml",
            root / "app/src/main/res/values-en/strings.xml",
        )
        self.assertEqual([], errors)

    def test_missing_resource_and_changed_placeholder_are_reported(self):
        with tempfile.TemporaryDirectory() as temporary:
            default = Path(temporary) / "default.xml"
            english = Path(temporary) / "english.xml"
            default.write_text(
                '<resources><string name="known">Hello %1$s</string><string name="missing">Value</string></resources>',
                encoding="utf-8",
            )
            english.write_text(
                '<resources><string name="known">Hello %1$d</string></resources>',
                encoding="utf-8",
            )
            errors = validate_locales(default, english)
            self.assertIn("format placeholders differ: known", errors)
            self.assertIn("missing string resource: missing", errors)
