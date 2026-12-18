#!/usr/bin/env python3
"""Fail when connected Android instrumentation has no executed tests or any failure."""

from __future__ import annotations

import argparse
import xml.etree.ElementTree as ET
from pathlib import Path


def result_counts(path: Path) -> tuple[int, int, int, int]:
    root = ET.parse(path).getroot()
    suites = root.findall("testsuite") if root.tag == "testsuites" else [root]
    if not suites or any(suite.tag != "testsuite" for suite in suites):
        raise ValueError(f"JUnit XML has no testsuite: {path}")

    tests = failures = errors = skipped = 0
    cases = 0
    for suite in suites:
        tests += int(suite.get("tests", "0"))
        failures += int(suite.get("failures", "0"))
        errors += int(suite.get("errors", "0"))
        skipped += int(suite.get("skipped", "0"))
        cases += len(suite.findall("testcase"))

    if tests <= 0 or cases <= 0 or tests <= skipped:
        raise ValueError(f"JUnit XML has no executed test cases: {path}")
    if failures or errors:
        raise ValueError(f"JUnit XML contains failures={failures} errors={errors}: {path}")
    return tests, failures, errors, skipped


def verify_results(directory: Path) -> tuple[int, int]:
    reports = sorted(directory.glob("TEST-*.xml"))
    if not reports:
        raise ValueError(f"No connected Android JUnit XML reports found in {directory}")

    tests = 0
    for report in reports:
        report_tests, _, _, _ = result_counts(report)
        tests += report_tests
    return len(reports), tests


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", type=Path, help="connected Android test result directory")
    args = parser.parse_args()
    try:
        reports, tests = verify_results(args.results)
    except (OSError, ET.ParseError, KeyError, ValueError) as error:
        parser.error(str(error))
    print(f"Android instrumentation: {tests} executed tests across {reports} device reports")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
