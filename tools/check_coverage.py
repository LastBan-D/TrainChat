#!/usr/bin/env python3
"""Fail CI when the JaCoCo unit-test coverage report is missing or too low."""

from __future__ import annotations

import argparse
import xml.etree.ElementTree as ET
from pathlib import Path

COUNTER_TYPES = ("LINE", "BRANCH", "INSTRUCTION", "METHOD", "CLASS", "COMPLEXITY")


def coverage(path: Path, counter_type: str) -> float:
    root = ET.parse(path).getroot()
    counter = next(
        (item for item in root.findall("counter") if item.get("type") == counter_type),
        None,
    )
    if counter is None:
        raise ValueError(f"JaCoCo report has no {counter_type} counter: {path}")
    covered = int(counter.attrib["covered"])
    missed = int(counter.attrib["missed"])
    total = covered + missed
    if total == 0:
        label = "lines" if counter_type == "LINE" else f"{counter_type.lower()} items"
        raise ValueError(f"JaCoCo report contains no executable {label}: {path}")
    return covered * 100.0 / total


def line_coverage(path: Path) -> float:
    return coverage(path, "LINE")


def print_package_coverage(path: Path) -> None:
    packages = ET.parse(path).getroot().findall("package")
    print("\t".join(("PACKAGE", *COUNTER_TYPES)))
    for package in sorted(packages, key=lambda element: element.attrib["name"]):
        counts = {counter.attrib["type"]: counter for counter in package.findall("counter")}
        percentages = []
        for kind in COUNTER_TYPES:
            counter = counts.get(kind)
            covered = int(counter.attrib["covered"]) if counter is not None else 0
            missed = int(counter.attrib["missed"]) if counter is not None else 0
            total = covered + missed
            percentages.append(f"{covered * 100.0 / total:.2f}%" if total else "n/a")
        print("\t".join((package.attrib["name"].replace("/", "."), *percentages)))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path, help="JaCoCo XML report path")
    parser.add_argument("--by-package", action="store_true", help="print coverage counters per package")
    for counter_type in COUNTER_TYPES:
        parser.add_argument(
            f"--minimum-{counter_type.lower()}-coverage",
            type=float,
            default=None,
            help=f"minimum {counter_type} coverage in percent",
        )
    args = parser.parse_args()
    thresholds = {
        counter_type: getattr(args, f"minimum_{counter_type.lower()}_coverage")
        for counter_type in COUNTER_TYPES
    }
    if all(value is None for value in thresholds.values()):
        thresholds["LINE"] = 25.0
    ok = True
    try:
        for counter_type, minimum in thresholds.items():
            if minimum is None:
                continue
            if not 0 <= minimum <= 100:
                raise ValueError(f"{counter_type} coverage threshold must be between 0 and 100")
            actual = coverage(args.report, counter_type)
            print(
                f"JaCoCo unit-test {counter_type.lower()} coverage: "
                f"{actual:.2f}% (required {minimum:.2f}%)"
            )
            if actual < minimum:
                ok = False
        if args.by_package:
            print_package_coverage(args.report)
    except (OSError, ET.ParseError, KeyError, ValueError) as error:
        parser.error(str(error))
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
