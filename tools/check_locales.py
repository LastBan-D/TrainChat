"""Validate localization parity for the Kotlin app and the Rust + Slint app."""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

PLACEHOLDER = re.compile(r"%(?:\d+\$)?[sd]")
CYRILLIC = re.compile(r"[А-Яа-яЁё]")
CYRILLIC_STRING = r'"[^"\n]*[А-Яа-яЁё][^"\n]*"'
HARDCODED_UI_PATTERNS = (
    # Android UI/notification APIs that must take strings from resources.
    re.compile(
        r"\.(?:setContentText|setContentTitle|setLabel|setName|setDisplayName|setChannelName)"
        r"\(\s*" + CYRILLIC_STRING,
    ),
    re.compile(r"NotificationChannel\(\s*[^,\n]+,\s*" + CYRILLIC_STRING),
    re.compile(r"SystemEventKind\.\w+\s*->\s*" + CYRILLIC_STRING),
    re.compile(r"setFailure\([^)\n]*" + CYRILLIC_STRING),
)


def find_hardcoded_ui_strings(source_root: Path) -> list[str]:
    """Find Russian literals passed directly to user-visible Android UI APIs."""
    errors: list[str] = []
    for path in sorted(source_root.rglob("*.kt")):
        text = path.read_text(encoding="utf-8")
        for number, line in enumerate(text.splitlines(), start=1):
            stripped = line.lstrip()
            if stripped.startswith("//") or stripped.startswith("*"):
                continue
            if any(pattern.search(line) for pattern in HARDCODED_UI_PATTERNS):
                errors.append(f"hardcoded UI string: {path.relative_to(source_root)}:{number}")
    return errors


def read_resources(path: Path) -> dict[tuple[str, str], tuple[str, dict[str, str]]]:
    root = ET.parse(path).getroot()
    resources: dict[tuple[str, str], tuple[str, dict[str, str]]] = {}
    for element in root:
        name = element.attrib.get("name", "")
        if element.tag == "string":
            resources[(element.tag, name)] = (element.text or "", {})
        elif element.tag == "plurals":
            quantities = {item.attrib["quantity"]: item.text or "" for item in element}
            resources[(element.tag, name)] = ("", quantities)
    return resources


def validate_locales(default_xml: Path, english_xml: Path) -> list[str]:
    default = read_resources(default_xml)
    english = read_resources(english_xml)
    errors: list[str] = []
    for key, (default_text, default_quantities) in default.items():
        if key not in english:
            errors.append(f"missing {key[0]} resource: {key[1]}")
            continue
        english_text, english_quantities = english[key]
        if default_quantities.keys() != english_quantities.keys():
            errors.append(f"plural quantities differ: {key[1]}")
            continue
        pairs = [(default_text, english_text)] if key[0] == "string" else [
            (default_quantities[q], english_quantities[q]) for q in default_quantities
        ]
        for source, translation in pairs:
            if sorted(PLACEHOLDER.findall(source)) != sorted(PLACEHOLDER.findall(translation)):
                errors.append(f"format placeholders differ: {key[1]}")
                break
    extras = english.keys() - default.keys()
    errors.extend(f"English-only resource: {kind} {name}" for kind, name in sorted(extras))
    return errors


def _read_quoted(text: str, index: int) -> tuple[str, int]:
    """Read a double-quoted string literal starting at ``index``."""
    if index >= len(text) or text[index] != '"':
        raise ValueError("expected string literal")
    out: list[str] = []
    i = index + 1
    escapes = {
        "n": "\n",
        "t": "\t",
        "r": "\r",
        '"': '"',
        "\\": "\\",
        "0": "\0",
    }
    while i < len(text):
        char = text[i]
        if char == "\\":
            if i + 1 >= len(text):
                break
            escaped = text[i + 1]
            out.append(escapes.get(escaped, escaped))
            i += 2
        elif char == '"':
            return "".join(out), i + 1
        else:
            out.append(char)
            i += 1
    raise ValueError("unterminated string literal")


def _placeholders(text: str) -> list[str]:
    return re.findall(r"\{[^{}]*\}", text)


def parse_slint_tr_keys(text: str) -> list[tuple[str, str, int]]:
    """Extract ``(context, msgid, line)`` for each ``@tr(...)`` in Slint source."""
    keys: list[tuple[str, str, int]] = []
    position = 0
    while True:
        index = text.find("@tr(", position)
        if index < 0:
            break
        line = text.count("\n", 0, index) + 1
        i = index + len("@tr(")
        while i < len(text) and text[i].isspace():
            i += 1
        if i >= len(text) or text[i] != '"':
            position = index + len("@tr(")
            continue
        first, end = _read_quoted(text, i)
        j = end
        while j < len(text) and text[j].isspace():
            j += 1
        context = ""
        msgid = first
        if text.startswith("=>", j):
            context = first
            j += 2
            while j < len(text) and text[j].isspace():
                j += 1
            if j >= len(text) or text[j] != '"':
                position = end
                continue
            msgid, end = _read_quoted(text, j)
        keys.append((context, msgid, line))
        position = end
    return keys


def parse_po(text: str) -> dict[tuple[str, str], str]:
    """Read a gettext ``.po`` file into ``(msgctxt, msgid) -> msgstr``."""
    entries: dict[tuple[str, str], str] = {}
    context: str | None = None
    msgid: str | None = None
    msgstr: str | None = None
    state: str | None = None

    def flush() -> None:
        if msgid is not None and msgstr is not None and msgid != "":
            entries[(context or "", msgid)] = msgstr

    for raw in text.splitlines():
        line = raw.strip()
        if not line:
            flush()
            context = msgid = msgstr = None
            state = None
            continue
        if line.startswith("#"):
            continue
        if line.startswith("msgctxt "):
            context, _ = _read_quoted(line, len("msgctxt "))
            state = "context"
        elif line.startswith("msgid "):
            msgid, _ = _read_quoted(line, len("msgid "))
            state = "msgid"
        elif line.startswith("msgstr "):
            msgstr, _ = _read_quoted(line, len("msgstr "))
            state = "msgstr"
        elif line.startswith('"'):
            part, _ = _read_quoted(line, 0)
            if state == "context":
                context = (context or "") + part
            elif state == "msgid":
                msgid = (msgid or "") + part
            elif state == "msgstr":
                msgstr = (msgstr or "") + part
    flush()
    return entries


def validate_slint_locales(slint_path: Path, po_path: Path) -> list[str]:
    """Check that every Slint ``@tr`` string has a full English translation."""
    slint_text = slint_path.read_text(encoding="utf-8")
    keys = parse_slint_tr_keys(slint_text)
    translations = parse_po(po_path.read_text(encoding="utf-8"))
    errors: list[str] = []
    seen: set[tuple[str, str]] = set()
    for context, msgid, line in keys:
        key = (context, msgid)
        if key in seen:
            continue
        seen.add(key)
        label = msgid if not context else f"[{context}] {msgid}"
        if key not in translations or not translations[key].strip():
            errors.append(f"missing English Slint translation: {label} (app.slint:{line})")
            continue
        translation = translations[key]
        if _placeholders(msgid) != _placeholders(translation):
            errors.append(f"Slint format placeholders differ: {label}")
    for context, msgid in sorted(translations.keys() - seen):
        label = msgid if not context else f"[{context}] {msgid}"
        errors.append(f"English-only Slint translation: {label}")
    return errors


def find_hardcoded_slint_strings(slint_path: Path) -> list[str]:
    """Find Russian string literals in Slint source that are not wrapped in ``@tr``."""
    text = slint_path.read_text(encoding="utf-8")
    errors: list[str] = []
    stripped_comments = re.sub(r"/\*.*?\*/", "", text, flags=re.DOTALL)
    lines = stripped_comments.splitlines()
    for number, line in enumerate(lines, start=1):
        if line.lstrip().startswith("//"):
            continue
        code = line.split("//", 1)[0]
        # Remove the source-string argument of every @tr(...) call, including nested ones.
        code = re.sub(r'@tr\(\s*"[^"\\]*(?:\\.[^"\\]*)*"', "@tr(", code)
        for match in re.finditer(r'"((?:[^"\\]|\\.)*)"', code):
            if CYRILLIC.search(match.group(1)):
                errors.append(f"hardcoded UI string: {slint_path.name}:{number}")
                break
    return errors


def parse_rust_tr_pairs(text: str) -> list[tuple[str, str, int]]:
    """Extract ``(russian, english, line)`` pairs from ``tr!("...", "...")`` macros."""
    pairs: list[tuple[str, str, int]] = []
    marker = "tr!("
    position = 0
    while True:
        index = text.find(marker, position)
        if index < 0:
            break
        line_start = text.rfind("\n", 0, index) + 1
        if "//" in text[line_start:index]:
            position = index + len(marker)
            continue
        i = index + len(marker)
        while i < len(text) and text[i].isspace():
            i += 1
        if i >= len(text) or text[i] != '"':
            position = index + len(marker)
            continue
        russian, end = _read_quoted(text, i)
        i = end
        while i < len(text) and text[i].isspace():
            i += 1
        if i >= len(text) or text[i] != ",":
            position = end
            continue
        i += 1
        while i < len(text) and text[i].isspace():
            i += 1
        if i >= len(text) or text[i] != '"':
            position = end
            continue
        english, end = _read_quoted(text, i)
        line = text.count("\n", 0, index) + 1
        pairs.append((russian, english, line))
        position = end
    return pairs


def validate_rust_locales(lib_path: Path) -> list[str]:
    """Check RU/EN parity of ``tr!`` pairs in the Rust UI controller."""
    text = lib_path.read_text(encoding="utf-8")
    errors: list[str] = []
    for russian, english, line in parse_rust_tr_pairs(text):
        if not russian.strip() or not english.strip():
            errors.append(f"empty tr! translation at lib.rs:{line}")
            continue
        if not CYRILLIC.search(russian):
            errors.append(f"tr! Russian string has no Cyrillic at lib.rs:{line}: {russian!r}")
        if CYRILLIC.search(english):
            errors.append(f"tr! English string contains Cyrillic at lib.rs:{line}: {english!r}")
        if _placeholders(russian) != _placeholders(english):
            errors.append(
                f"tr! format placeholders differ at lib.rs:{line}: "
                f"{russian!r} vs {english!r}"
            )
    return errors


def main() -> int:
    root = Path(__file__).resolve().parents[1]
    errors: list[str] = []
    errors.extend(
        validate_locales(
            root / "app/src/main/res/values/strings.xml",
            root / "app/src/main/res/values-en/strings.xml",
        )
    )
    errors.extend(find_hardcoded_ui_strings(root / "app/src/main/java"))
    slint_path = root / "crates/trainchat-app/ui/app.slint"
    po_path = root / "crates/trainchat-app/ui/i18n/en/LC_MESSAGES/trainchat-app.po"
    lib_path = root / "crates/trainchat-app/src/lib.rs"
    errors.extend(validate_slint_locales(slint_path, po_path))
    errors.extend(find_hardcoded_slint_strings(slint_path))
    errors.extend(validate_rust_locales(lib_path))
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    slint_keys = len({(c, m) for c, m, _ in parse_slint_tr_keys(slint_path.read_text(encoding="utf-8"))})
    rust_pairs = len(parse_rust_tr_pairs(lib_path.read_text(encoding="utf-8")))
    print(
        "Locale resource parity, placeholders and no hardcoded UI strings are valid "
        f"(Slint keys: {slint_keys}, Rust tr! pairs: {rust_pairs})."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
