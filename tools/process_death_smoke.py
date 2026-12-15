#!/usr/bin/env python3
"""Force-stop and relaunch the debug app on an attached emulator, then assert Home is usable."""

from __future__ import annotations

import argparse
import subprocess
import time


def adb(args: argparse.Namespace, *command: str, check: bool = True) -> str:
    invocation = [args.adb]
    if args.serial:
        invocation += ["-s", args.serial]
    invocation += list(command)
    result = subprocess.run(invocation, check=check, capture_output=True, text=True, encoding="utf-8")
    return result.stdout.strip()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", help="ADB device serial (omit when exactly one device is attached)")
    parser.add_argument("--package", default="dev.trainchat.debug")
    args = parser.parse_args()

    adb(args, "shell", "am", "force-stop", args.package)
    started = adb(args, "shell", "am", "start", "-W", "-n", f"{args.package}/dev.trainchat.MainActivity")
    if "Status: ok" not in started:
        raise SystemExit(f"MainActivity failed to start after process death:\n{started}")

    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        if adb(args, "shell", "pidof", args.package, check=False):
            break
        time.sleep(0.5)
    else:
        raise SystemExit(f"Process {args.package} did not return after launch")

    adb(args, "shell", "uiautomator", "dump", "--compressed", "/sdcard/trainchat-window.xml")
    hierarchy = adb(args, "shell", "cat", "/sdcard/trainchat-window.xml")
    home_actions = ("Смотреть вместе", "Watch together")
    message_actions = ("Отправить", "Send")
    if not any(label in hierarchy for label in home_actions):
        raise SystemExit("Home did not appear after process death; expected a localized 'Watch together' action")
    if any(label in hierarchy for label in message_actions):
        raise SystemExit("Chat composer appeared after process death without a ready room")
    print("Process-death smoke passed: app relaunched to Home without an empty chat")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
