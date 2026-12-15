#!/usr/bin/env python3
"""Fail CI when the JaCoCo unit-test line coverage report is missing or too low."""

from __future__ import annotations

import argparse
import xml.etree.ElementTree as ET
from pathlib import Path


def line_coverage(path: Path) -> float:
    root = ET.parse(path).getroot()
    counter = next((item for item in root.findall("counter") if item.get("type") == "LINE"), None)
    if counter is None:
        raise ValueError(f"JaCoCo report has no LINE counter: {path}")
    covered = int(counter.attrib["covered"])
    missed = int(counter.attrib["missed"])
    total = covered + missed
    if total == 0:
        raise ValueError(f"JaCoCo report contains no executable lines: {path}")
    return covered * 100.0 / total


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path, help="JaCoCo XML report path")
    parser.add_argument("--minimum-line-coverage", type=float, default=25.0)
    args = parser.parse_args()
    try:
        actual = line_coverage(args.report)
    except (OSError, ET.ParseError, KeyError, ValueError) as error:
        parser.error(str(error))
    print(f"JaCoCo unit-test line coverage: {actual:.2f}% (required {args.minimum_line_coverage:.2f}%)")
    return 0 if actual >= args.minimum_line_coverage else 1


if __name__ == "__main__":
    raise SystemExit(main())
