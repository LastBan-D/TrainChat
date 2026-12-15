"""Validate that each translated Android resource has a matching fallback key."""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

PLACEHOLDER = re.compile(r"%(?:\d+\$)?[sd]")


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


def main() -> int:
    root = Path(__file__).resolve().parents[1]
    default_xml = root / "app/src/main/res/values/strings.xml"
    english_xml = root / "app/src/main/res/values-en/strings.xml"
    errors = validate_locales(default_xml, english_xml)
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print("Locale resource parity and format placeholders are valid.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
