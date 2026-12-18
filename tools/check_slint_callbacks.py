#!/usr/bin/env python3
"""Check that every AppWindow callback in Slint is registered by the Rust app."""

from __future__ import annotations

import re
import sys
from collections import Counter
from pathlib import Path


def _without_comments(source: str) -> str:
    source = re.sub(r"/\*.*?\*/", "", source, flags=re.DOTALL)
    return re.sub(r"//[^\n]*", "", source)


def _component_body(source: str, component: str) -> str:
    source = _without_comments(source)
    match = re.search(rf"\bexport\s+component\s+{re.escape(component)}\b[^{{]*{{", source)
    if not match:
        raise ValueError(f"export component {component} was not found")
    start = match.end() - 1
    depth = 0
    for index in range(start, len(source)):
        if source[index] == "{":
            depth += 1
        elif source[index] == "}":
            depth -= 1
            if depth == 0:
                return source[start + 1 : index]
    raise ValueError(f"export component {component} has unbalanced braces")


def extract_appwindow_callbacks(slint_source: str) -> list[str]:
    body = _component_body(slint_source, "AppWindow")
    return re.findall(r"\bcallback\s+([a-zA-Z][a-zA-Z0-9-]*)\s*\(", body)


def extract_rust_registrations(rust_source: str) -> list[str]:
    source = _without_comments(rust_source)
    return re.findall(r"\bui\s*\.\s*on_([a-zA-Z][a-zA-Z0-9_]*)\s*\(", source)


def compare_callbacks(callbacks: list[str], registrations: list[str]) -> list[str]:
    normalized = [name.replace("-", "_") for name in callbacks]
    callback_counts = Counter(normalized)
    registration_counts = Counter(registrations)
    errors = []
    for name, count in sorted(callback_counts.items()):
        if count > 1:
            errors.append(f"duplicate AppWindow callback: {name} ({count})")
    for name, count in sorted(registration_counts.items()):
        if count > 1:
            errors.append(f"duplicate Rust registration: {name} ({count})")
    for name in sorted(callback_counts.keys() - registration_counts.keys()):
        errors.append(f"AppWindow callback has no Rust registration: {name}")
    for name in sorted(registration_counts.keys() - callback_counts.keys()):
        errors.append(f"Rust registration has no AppWindow callback: {name}")
    return errors


def main() -> int:
    root = Path(__file__).resolve().parents[1]
    slint_path = root / "crates/trainchat-app/ui/app.slint"
    rust_path = root / "crates/trainchat-app/src/lib.rs"
    try:
        callbacks = extract_appwindow_callbacks(slint_path.read_text(encoding="utf-8"))
        registrations = extract_rust_registrations(rust_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        print(f"Slint callback check failed: {error}", file=sys.stderr)
        return 1
    errors = compare_callbacks(callbacks, registrations)
    if errors:
        print("Slint callback check failed:", file=sys.stderr)
        for error in errors:
            print(f"- {error}", file=sys.stderr)
        return 1
    print(f"Slint callback check passed: {len(callbacks)} AppWindow callbacks registered once")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
