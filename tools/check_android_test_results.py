#!/usr/bin/env python3
"""Fail when connected Android instrumentation has no executed tests or any failure."""

from __future__ import annotations

import argparse
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path

SUMMARY_ATTRIBUTES = ("tests", "failures", "errors", "skipped")
RESULT_TAGS = ("failure", "error", "skipped")


@dataclass(frozen=True)
class SuiteIdentity:
    name: str
    has_testcases: bool
    devices: frozenset[str]


@dataclass(frozen=True)
class ReportInfo:
    executed: int
    failures: int
    errors: int
    skipped: int
    suites: tuple[SuiteIdentity, ...]
    classnames: frozenset[str]
    missing_classname: bool


def _declared_int(element: ET.Element, attribute: str, path: Path) -> int:
    raw = element.get(attribute)
    if raw is None:
        return 0
    try:
        value = int(raw)
    except ValueError as error:
        raise ValueError(
            f"JUnit XML has non-integer {attribute}={raw!r} in <{element.tag}>: {path}"
        ) from error
    if value < 0:
        raise ValueError(f"JUnit XML has negative {attribute}={value} in <{element.tag}>: {path}")
    return value


def _classify_case(case: ET.Element, suite_name: str, path: Path) -> str:
    failure_nodes = [node for node in case.iter() if node.tag == "failure"]
    error_nodes = [node for node in case.iter() if node.tag == "error"]
    skipped_nodes = [node for node in case.iter() if node.tag == "skipped"]
    present = [name for name, nodes in (("failure", failure_nodes), ("error", error_nodes), ("skipped", skipped_nodes)) if nodes]
    if len(present) > 1:
        raise ValueError(
            f"JUnit XML testcase '{case.get('name', '?')}' in '{suite_name}' has conflicting "
            f"result elements ({', '.join(present)}): {path}"
        )
    if failure_nodes:
        return "failure"
    if error_nodes:
        return "error"
    if skipped_nodes:
        return "skipped"
    return "passed"


def _suite_counts(
    suite: ET.Element, path: Path
) -> tuple[int, int, int, int, SuiteIdentity, set[str], bool]:
    suite_name = suite.get("name", "?")
    total = failures = errors = skipped = 0
    devices: set[str] = set()
    classnames: set[str] = set()
    missing_classname = False

    for child in suite:
        nested_containers = [
            node.tag
            for node in child.iter()
            if node is not child and node.tag in (*RESULT_TAGS, "testcase", "testsuite", "testsuites")
        ]
        if child.tag == "testsuite":
            raise ValueError(f"JUnit XML has nested <testsuite> inside '{suite_name}': {path}")
        if child.tag in RESULT_TAGS:
            raise ValueError(
                f"JUnit XML has misplaced <{child.tag}> directly inside testsuite '{suite_name}': {path}"
            )
        if child.tag == "properties":
            if nested_containers:
                raise ValueError(
                    f"JUnit XML has nested <{nested_containers[0]}> inside <properties> "
                    f"of testsuite '{suite_name}': {path}"
                )
            for prop in child:
                if prop.tag == "property" and prop.get("name") == "device":
                    value = (prop.get("value") or "").strip()
                    if value:
                        devices.add(value)
            continue
        if child.tag in ("system-out", "system-err"):
            if nested_containers:
                raise ValueError(
                    f"JUnit XML has nested <{nested_containers[0]}> inside <{child.tag}> "
                    f"of testsuite '{suite_name}': {path}"
                )
            continue
        if child.tag != "testcase":
            raise ValueError(
                f"JUnit XML has unexpected <{child.tag}> inside testsuite '{suite_name}'"
                + (f" (contains <{nested_containers[0]}>)" if nested_containers else "")
                + f": {path}"
            )
        if nested_containers and any(
            tag in ("testcase", "testsuite", "testsuites") for tag in nested_containers
        ):
            raise ValueError(
                f"JUnit XML has nested <testcase> inside '{child.get('name', '?')}': {path}"
            )
        class_name = (child.get("classname") or "").strip()
        if class_name:
            classnames.add(class_name)
        else:
            missing_classname = True
        total += 1
        result = _classify_case(child, suite_name, path)
        if result == "failure":
            failures += 1
        elif result == "error":
            errors += 1
        elif result == "skipped":
            skipped += 1

    observed = {
        "tests": total,
        "failures": failures,
        "errors": errors,
        "skipped": skipped,
    }
    for attribute in SUMMARY_ATTRIBUTES:
        declared = _declared_int(suite, attribute, path)
        if declared != observed[attribute]:
            raise ValueError(
                f"JUnit XML testsuite '{suite_name}' declares {attribute}={declared} "
                f"but child testcases show {observed[attribute]}: {path}"
            )
    identity = SuiteIdentity(suite_name, total > 0, frozenset(devices))
    return total, failures, errors, skipped, identity, classnames, missing_classname


def _parse_report(path: Path) -> ReportInfo:
    root = ET.parse(path).getroot()
    if root.tag == "testsuite":
        suite_elements = [root]
        root_summary: dict[str, int] | None = None
    elif root.tag == "testsuites":
        suite_elements = []
        for child in root:
            if child.tag != "testsuite":
                raise ValueError(
                    f"JUnit XML has unexpected <{child.tag}> under <testsuites>: {path}"
                )
            suite_elements.append(child)
        root_summary = {attribute: _declared_int(root, attribute, path) for attribute in SUMMARY_ATTRIBUTES}
    else:
        raise ValueError(f"JUnit XML root must be <testsuites> or <testsuite>, got <{root.tag}>: {path}")

    totals = [0, 0, 0, 0]
    suites: list[SuiteIdentity] = []
    classnames: set[str] = set()
    missing_classname = False
    for suite in suite_elements:
        counts = _suite_counts(suite, path)
        for index in range(4):
            totals[index] += counts[index]
        suites.append(counts[4])
        classnames.update(counts[5])
        missing_classname = missing_classname or counts[6]

    if root_summary is not None:
        observed = {
            "tests": totals[0],
            "failures": totals[1],
            "errors": totals[2],
            "skipped": totals[3],
        }
        for attribute in SUMMARY_ATTRIBUTES:
            if root_summary[attribute] != observed[attribute]:
                raise ValueError(
                    f"JUnit XML root declares {attribute}={root_summary[attribute]} "
                    f"but child testsuites show {observed[attribute]}: {path}"
                )

    total, failures, errors, skipped = totals
    executed = total - skipped
    if total <= 0 or executed <= 0:
        raise ValueError(f"JUnit XML has no executed test cases: {path}")
    if failures or errors:
        raise ValueError(f"JUnit XML contains failures={failures} errors={errors}: {path}")
    return ReportInfo(
        executed,
        failures,
        errors,
        skipped,
        tuple(suites),
        frozenset(classnames),
        missing_classname,
    )


def result_counts(path: Path) -> tuple[int, int, int, int]:
    info = _parse_report(path)
    return info.executed, info.failures, info.errors, info.skipped


def verify_results(
    directory: Path,
    *,
    expected_serial: str | None = None,
    expected_package: str | None = None,
    newer_than: float | None = None,
) -> tuple[int, int]:
    reports = sorted(directory.glob("TEST-*.xml"))
    if not reports:
        raise ValueError(f"No connected Android JUnit XML reports found in {directory}")

    executed = 0
    for report in reports:
        if newer_than is not None and report.stat().st_mtime < newer_than:
            raise ValueError(f"Stale JUnit XML report {report.name} is older than the current run: {report}")
        info = _parse_report(report)
        if expected_serial is not None:
            for suite in info.suites:
                if not suite.has_testcases:
                    continue
                if not suite.devices:
                    raise ValueError(
                        f"JUnit XML report {report.name} testsuite '{suite.name}' has no device property "
                        f"(expected serial {expected_serial})"
                    )
                if len(suite.devices) > 1:
                    raise ValueError(
                        f"JUnit XML report {report.name} testsuite '{suite.name}' has conflicting devices "
                        f"{', '.join(sorted(suite.devices))} (expected {expected_serial})"
                    )
                foreign = sorted(device for device in suite.devices if device != expected_serial)
                if foreign:
                    raise ValueError(
                        f"JUnit XML report {report.name} testsuite '{suite.name}' belongs to device "
                        f"{', '.join(foreign)} but expected {expected_serial}"
                    )
        if expected_package is not None:
            if info.missing_classname:
                raise ValueError(
                    f"JUnit XML report {report.name} has a testcase without classname "
                    f"(expected package {expected_package})"
                )
            if not info.classnames:
                raise ValueError(f"JUnit XML report {report.name} has no testcase classname")
            foreign_tests = sorted(
                classname
                for classname in info.classnames
                if classname != expected_package and not classname.startswith(expected_package + ".")
            )
            if foreign_tests:
                raise ValueError(
                    f"JUnit XML report {report.name} contains tests from foreign package "
                    f"{', '.join(foreign_tests)} (expected {expected_package})"
                )
        executed += info.executed
    return len(reports), executed


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", type=Path, help="connected Android test result directory")
    parser.add_argument("--serial", help="expected ADB serial recorded in every testsuite")
    parser.add_argument("--package", help="expected application package of testcase classnames")
    parser.add_argument(
        "--newer-than",
        type=Path,
        help="run marker file; reject TEST-*.xml reports older than this file",
    )
    args = parser.parse_args()
    try:
        newer_than = args.newer_than.stat().st_mtime if args.newer_than is not None else None
        reports, tests = verify_results(
            args.results,
            expected_serial=args.serial,
            expected_package=args.package,
            newer_than=newer_than,
        )
    except (OSError, ET.ParseError, KeyError, ValueError) as error:
        parser.error(str(error))
    print(f"Android instrumentation: {tests} executed tests across {reports} device reports")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
