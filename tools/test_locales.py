import tempfile
import unittest
from pathlib import Path

from tools.check_locales import find_hardcoded_ui_strings, validate_locales


class LocaleValidationTest(unittest.TestCase):
    def test_project_has_no_hardcoded_russian_ui_strings(self):
        root = Path(__file__).resolve().parents[1]
        self.assertEqual([], find_hardcoded_ui_strings(root / "app/src/main/java"))

    def test_hardcoded_ui_strings_are_reported(self):
        with tempfile.TemporaryDirectory() as temporary:
            source = Path(temporary)
            (source / "Ui.kt").write_text(
                'builder.setContentText("Новое сообщение")\n'
                '// .setLabel("Ответить") — комментарий не считается\n'
                'SystemEventKind.Join -> "$actor joined"\n'
                'ClipData.newPlainText("Код комнаты", text)\n'
                'Text(\n    text = "Заголовок"\n)\n'
                'DeviceInfo(\n    role = Role.GUEST, name = "Гость"\n)\n',
                encoding="utf-8",
            )
            errors = find_hardcoded_ui_strings(source)
            self.assertEqual([f"hardcoded UI string: Ui.kt:{line}" for line in (1, 4, 5, 8)], errors)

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
                '<resources><string name="known">Hello %1$s</string><string name="missing">Value</string>'
                '<string name="size">%1$.1f GB</string></resources>',
                encoding="utf-8",
            )
            english.write_text(
                '<resources><string name="known">Hello %1$d</string><string name="size">%1$.1f MB</string></resources>',
                encoding="utf-8",
            )
            errors = validate_locales(default, english)
            self.assertIn("format placeholders differ: known", errors)
            self.assertIn("missing string resource: missing", errors)
            self.assertNotIn("format placeholders differ: size", errors)
            english.write_text(
                '<resources><string name="size">%1$.0f MB</string></resources>',
                encoding="utf-8",
            )
            self.assertIn("format placeholders differ: size", validate_locales(default, english))

    def test_plural_rules_are_locale_specific(self):
        def plurals(*forms):
            items = "".join(f'<item quantity="{form}">%1$d</item>' for form in forms)
            return f'<resources><plurals name="count">{items}</plurals></resources>'

        with tempfile.TemporaryDirectory() as temporary:
            default = Path(temporary) / "default.xml"
            english = Path(temporary) / "english.xml"
            default.write_text(plurals("one", "few", "many", "other"), encoding="utf-8")
            english.write_text(plurals("one", "other"), encoding="utf-8")
            self.assertEqual([], validate_locales(default, english))
            english.write_text(plurals("one"), encoding="utf-8")
            self.assertIn("plural quantities differ: count", validate_locales(default, english))
