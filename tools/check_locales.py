"""Validate that each translated Android resource has a matching fallback key."""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

PLACEHOLDER = re.compile(r"%%|%(?:\d+\$)?(?:\.\d+)?[sdf]")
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
    re.compile(r"ClipData\.newPlainText\(\s*" + CYRILLIC_STRING),
    re.compile(r"\bText\(\s*(?:text\s*=\s*)?" + CYRILLIC_STRING),
    re.compile(r"\bDeviceInfo\([^)]*?\bname\s*=\s*" + CYRILLIC_STRING),
    re.compile(r"\blocalName\s*(?::\s*String\s*)?=\s*" + CYRILLIC_STRING),
)


def find_hardcoded_ui_strings(source_root: Path) -> list[str]:
    """Find Russian literals at the Android and Compose call sites listed above."""
    errors: list[str] = []
    for path in sorted(source_root.rglob("*.kt")):
        text = path.read_text(encoding="utf-8")
        source = "\n".join(
            "" if line.lstrip().startswith(("//", "*", "/*")) else line
            for line in text.splitlines()
        )
        lines = {source.count("\n", 0, match.start()) + 1
                 for pattern in HARDCODED_UI_PATTERNS for match in pattern.finditer(source)}
        errors.extend(f"hardcoded UI string: {path.relative_to(source_root)}:{number}" for number in sorted(lines))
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
        if key[0] == "plurals" and (
            set(default_quantities) != {"one", "few", "many", "other"}
            or set(english_quantities) != {"one", "other"}
        ):
            errors.append(f"plural quantities differ: {key[1]}")
            continue
        pairs = [(default_text, english_text)] if key[0] == "string" else [
            (default_quantities[q], english_quantities.get(q, english_quantities["other"])) for q in default_quantities
        ]
        for source, translation in pairs:
            if sorted(PLACEHOLDER.findall(source)) != sorted(PLACEHOLDER.findall(translation)):
                errors.append(f"format placeholders differ: {key[1]}")
                break
    extras = english.keys() - default.keys()
    errors.extend(f"English-only resource: {kind} {name}" for kind, name in sorted(extras))
    return errors


def main() -> int:
    root = Path(__file__).resolve().parents[1]
    default_xml = root / "app/src/main/res/values/strings.xml"
    english_xml = root / "app/src/main/res/values-en/strings.xml"
    errors = validate_locales(default_xml, english_xml)
    errors.extend(find_hardcoded_ui_strings(root / "app/src/main/java"))
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print("Locale resource parity, placeholders and no hardcoded UI strings are valid.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
