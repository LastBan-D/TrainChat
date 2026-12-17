#!/usr/bin/env python3
"""Force-stop and relaunch the Rust debug app on an attached emulator, then assert Home is usable.

Targets the Rust/Slint application (``dev.trainchat.app``): the Gradle config
(``android/app/build.gradle.kts``) sets no ``applicationIdSuffix`` for debug,
so debug and release share the applicationId. The launcher activity is the
``NativeActivity`` subclass ``dev.trainchat.app.TrainChatActivity``.

After the process death the app must come back to its Home/waiting screen: the
localized "Watch together" action (``Смотреть вместе`` / ``Watch together``)
is present and no chat composer (message placeholder / greeting button) is
shown without a ready room.
"""

from __future__ import annotations

import argparse
import html
import subprocess
import time
import xml.etree.ElementTree as ET

# No applicationIdSuffix for debug in android/app/build.gradle.kts (checked
# 2026-12-17): the installed package is exactly dev.trainchat.app.
DEFAULT_PACKAGE = "dev.trainchat.app"
DEFAULT_ACTIVITY = "dev.trainchat.app.TrainChatActivity"

# Main-screen action in both emulator locales (ui/app.slint, i18n .po).
HOME_ACTIONS = ("Смотреть вместе", "Watch together")

# Chat composer markers: the message field placeholder and the connected-only
# greeting button (ui/app.slint). These are exact texts of individual nodes,
# so they are matched against whole node values, not substrings: a Home-screen
# movie title containing e.g. "Message" must not read as a composer.
COMPOSER_MARKERS = (
    "Сообщение",
    "Message",
    "Отправить «Привет!»",
    'Send "Hello!"',
)

DUMP_PATH = "/sdcard/trainchat-window.xml"


def adb(args: argparse.Namespace, *command: str, check: bool = True) -> str:
    invocation = [args.adb]
    if args.serial:
        invocation += ["-s", args.serial]
    invocation += list(command)
    result = subprocess.run(invocation, check=check, capture_output=True, text=True, encoding="utf-8")
    return result.stdout.strip()


def component_name(package: str, activity: str = DEFAULT_ACTIVITY) -> str:
    """Build the ``package/activity`` component for ``am start -n``."""
    if "/" in activity:
        return activity
    if activity.startswith("."):
        return f"{package}/{package}{activity}"
    return f"{package}/{activity}"


def parse_pidof(output: str) -> int | None:
    """Parse ``pidof`` output: first PID token, or None when absent/garbage."""
    for token in output.split():
        try:
            pid = int(token)
        except ValueError:
            continue
        if pid > 0:
            return pid
    return None


def _parse_hierarchy(hierarchy_xml: str) -> tuple[list[str], bool]:
    """Extract visible texts (``text``/``content-desc``) from a uiautomator dump.

    Attribute values come back XML-unescaped by the parser (``&quot;`` becomes
    ``"``), so labels containing quotes match. Malformed dumps fall back to
    the unescaped raw document as a single haystack (second result element
    flags the fallback, where only substring matching is possible).

    The document is encoded to bytes first: some CPython versions reject
    unicode strings carrying an ``encoding=`` declaration.
    """
    try:
        root = ET.fromstring(hierarchy_xml.encode("utf-8"))
    except (ET.ParseError, ValueError):
        return ([html.unescape(hierarchy_xml)] if hierarchy_xml else []), True
    texts: list[str] = []
    for node in root.iter():
        for attribute in ("text", "content-desc"):
            value = node.get(attribute)
            if value:
                texts.append(value)
    return texts, False


def hierarchy_texts(hierarchy_xml: str) -> list[str]:
    return _parse_hierarchy(hierarchy_xml)[0]


def contains_any(texts: list[str], labels: tuple[str, ...]) -> bool:
    return any(label in text for text in texts for label in labels)


def contains_exact(texts: list[str], labels: tuple[str, ...]) -> bool:
    return any(text.strip() == label for text in texts for label in labels)


def validate_hierarchy(hierarchy_xml: str) -> None:
    """Assert a relaunch landed on Home without an empty chat composer."""
    texts, fallback = _parse_hierarchy(hierarchy_xml)
    composer = contains_any(texts, COMPOSER_MARKERS) if fallback else contains_exact(texts, COMPOSER_MARKERS)
    if composer:
        raise ValueError("Chat composer appeared after process death without a ready room")
    if not contains_any(texts, HOME_ACTIONS):
        raise ValueError(
            "Home did not appear after process death; expected a localized 'Watch together' action"
        )


def wait_for_new_pid(args: argparse.Namespace, package: str, old_pid: int | None, timeout: float) -> int:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        pid = parse_pidof(adb(args, "shell", "pidof", package, check=False))
        if pid is not None and pid != old_pid:
            return pid
        time.sleep(0.5)
    raise SystemExit(f"Process {package} did not return (new pid) after launch")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", help="ADB device serial (omit when exactly one device is attached)")
    parser.add_argument("--package", default=DEFAULT_PACKAGE)
    parser.add_argument("--activity", default=DEFAULT_ACTIVITY)
    parser.add_argument("--timeout", type=float, default=20.0, help="seconds to wait for pid/Home")
    args = parser.parse_args(argv)

    old_pid = parse_pidof(adb(args, "shell", "pidof", args.package, check=False))
    adb(args, "shell", "am", "force-stop", args.package)
    started = adb(
        args, "shell", "am", "start", "-W", "-n", component_name(args.package, args.activity)
    )
    if "Status: ok" not in started:
        raise SystemExit(f"{args.activity} failed to start after process death:\n{started}")

    wait_for_new_pid(args, args.package, old_pid, args.timeout)

    # Cold start may still show the previous screen/launcher on the first
    # dump; retry until Home appears (or the composer-without-room bug does).
    deadline = time.monotonic() + args.timeout
    last_error: ValueError | None = None
    while time.monotonic() < deadline:
        # A cold-start dump can fail transiently ("null root node"): treat a
        # failed/empty dump as retryable instead of dying with a traceback.
        # Remove any stale dump first, or a failed dump would leave cat()
        # reading the previous run's hierarchy.
        adb(args, "shell", "rm", "-f", DUMP_PATH, check=False)
        adb(args, "shell", "uiautomator", "dump", "--compressed", DUMP_PATH, check=False)
        hierarchy = adb(args, "shell", "cat", DUMP_PATH, check=False)
        try:
            validate_hierarchy(hierarchy)
        except ValueError as error:
            last_error = error
            if "composer" in str(error):
                raise SystemExit(str(error)) from error
            time.sleep(1.0)
            continue
        print("Process-death smoke passed: app relaunched to Home without an empty chat")
        return 0
    raise SystemExit(str(last_error) if last_error else "Home did not appear after process death")


if __name__ == "__main__":
    raise SystemExit(main())
