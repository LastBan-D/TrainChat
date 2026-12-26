#!/usr/bin/env python3
"""Force-stop and relaunch the debug app on an attached emulator, then assert Home is usable."""

from __future__ import annotations

import argparse
import os
import subprocess
import time
import xml.etree.ElementTree as ET


def adb(args: argparse.Namespace, *command: str, check: bool = True) -> str:
    invocation = [args.adb]
    if args.serial:
        invocation += ["-s", args.serial]
    invocation += list(command)
    result = subprocess.run(invocation, check=check, capture_output=True, text=True, encoding="utf-8")
    return result.stdout.strip()


def unique_dump_path() -> str:
    return f"/sdcard/trainchat-window-{os.getpid()}-{time.time_ns()}.xml"


def read_window_labels(args, adb_func):
    dump = unique_dump_path()
    try:
        dumped = adb_func(args, "shell", "uiautomator", "dump", "--compressed", dump, check=False)
        if "dumped" not in dumped.lower():
            raise ValueError(f"uiautomator dump failed:\n{dumped}")
        hierarchy = adb_func(args, "shell", "cat", dump, check=False)
        try:
            root = ET.fromstring(hierarchy)
        except ET.ParseError as error:
            raise ValueError("uiautomator dump did not produce an XML hierarchy") from error
        if root.tag != "hierarchy":
            raise ValueError("uiautomator dump did not produce an XML hierarchy")
        return {node.get(attribute) for node in root.iter("node") for attribute in ("text", "content-desc")}
    finally:
        adb_func(args, "shell", "rm", "-f", dump, check=False)


def run(args: argparse.Namespace, adb_func=adb) -> int:
    adb_func(args, "shell", "am", "force-stop", args.package)
    started = adb_func(args, "shell", "am", "start", "-W", "-n", f"{args.package}/dev.trainchat.MainActivity")
    if "Status: ok" not in started:
        raise SystemExit(f"MainActivity failed to start after process death:\n{started}")

    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        if adb_func(args, "shell", "pidof", args.package, check=False):
            break
        time.sleep(0.5)
    else:
        raise SystemExit(f"Process {args.package} did not return after launch")

    for attempt in range(3):
        if attempt:
            time.sleep(0.5)
        try:
            labels = read_window_labels(args, adb_func)
        except ValueError as error:
            failure = str(error)
            continue
        if labels.intersection(("Отправить", "Send")):
            raise SystemExit("Chat composer appeared after process death without a ready room")
        if labels.intersection(("Смотреть вместе", "Watch together")):
            print("Process-death smoke passed: app relaunched to Home without an empty chat")
            return 0
        failure = "Home did not appear after process death; expected a localized 'Watch together' action"
    raise SystemExit(failure)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", help="ADB device serial (omit when exactly one device is attached)")
    parser.add_argument("--package", default="dev.trainchat.debug")
    args = parser.parse_args()
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
