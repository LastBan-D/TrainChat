import tempfile
import unittest
from pathlib import Path

from tools.check_locales import (
    find_hardcoded_slint_strings,
    find_hardcoded_ui_strings,
    parse_rust_tr_pairs,
    validate_locales,
    validate_rust_locales,
    validate_slint_locales,
)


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
                'SystemEventKind.Join -> "$actor joined"\n',
                encoding="utf-8",
            )
            errors = find_hardcoded_ui_strings(source)
            self.assertEqual(["hardcoded UI string: Ui.kt:1"], errors)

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

    def test_project_slint_translations_and_rust_tr_pairs_are_valid(self):
        root = Path(__file__).resolve().parents[1]
        slint_path = root / "crates/trainchat-app/ui/app.slint"
        po_path = root / "crates/trainchat-app/ui/i18n/en/LC_MESSAGES/trainchat-app.po"
        lib_path = root / "crates/trainchat-app/src/lib.rs"
        self.assertEqual([], validate_slint_locales(slint_path, po_path))
        self.assertEqual([], find_hardcoded_slint_strings(slint_path))
        self.assertEqual([], validate_rust_locales(lib_path))
        self.assertGreater(len(parse_rust_tr_pairs(lib_path.read_text(encoding="utf-8"))), 100)

    def test_hardcoded_slint_strings_are_reported(self):
        with tempfile.TemporaryDirectory() as temporary:
            slint_path = Path(temporary) / "app.slint"
            slint_path.write_text(
                'Text { text: @tr("Кнопка"); }\n'
                'Text { text: "Захардкожено"; }\n'
                '// Комментарий с "русским" литералом\n',
                encoding="utf-8",
            )
            self.assertEqual(
                ["hardcoded UI string: app.slint:2"],
                find_hardcoded_slint_strings(slint_path),
            )

    def test_slint_translation_gaps_and_placeholders_are_reported(self):
        with tempfile.TemporaryDirectory() as temporary:
            slint_path = Path(temporary) / "app.slint"
            po_path = Path(temporary) / "en.po"
            slint_path.write_text(
                'property <string> a: @tr("Привет, {}", name);\n'
                'property <string> b: @tr("Нет перевода");\n'
                'property <string> c: @tr("Есть перевод");\n',
                encoding="utf-8",
            )
            po_path.write_text(
                'msgid "Привет, {}"\n'
                'msgstr "Hello {} {}"\n'
                '\n'
                'msgid "Есть перевод"\n'
                'msgstr "Translated"\n'
                '\n'
                'msgid "Лишний ключ"\n'
                'msgstr "Extra"\n',
                encoding="utf-8",
            )
            errors = validate_slint_locales(slint_path, po_path)
            self.assertTrue(any("missing English Slint translation" in e for e in errors))
            self.assertIn("Slint format placeholders differ: Привет, {}", errors)
            self.assertEqual(
                1, sum(e.startswith("English-only Slint translation:") for e in errors)
            )

    def test_rust_tr_pairs_report_parity_problems(self):
        with tempfile.TemporaryDirectory() as temporary:
            lib_path = Path(temporary) / "lib.rs"
            lib_path.write_text(
                'let ok = tr!("Привет", "Hello");\n'
                'let bad_en = tr!("Пока", "Пока");\n'
                'let bad_ru = tr!("Hello", "Hello");\n'
                'let bad_ph = tr!("Получено {} из {}", "Received {}");\n',
                encoding="utf-8",
            )
            errors = validate_rust_locales(lib_path)
            self.assertEqual(3, len(errors))
            self.assertTrue(any("English string contains Cyrillic" in e for e in errors))
            self.assertTrue(any("Russian string has no Cyrillic" in e for e in errors))
            self.assertTrue(any("format placeholders differ" in e for e in errors))
