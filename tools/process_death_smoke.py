#!/usr/bin/env python3
"""Force-stop and relaunch a TrainChat app on an attached emulator, then assert Home is usable.

Two stacks share the smoke but not the same Android identity, so each stack is
described by one explicit :class:`StackProfile`:

* ``kotlin`` -- legacy Kotlin app, debug package ``dev.trainchat.debug`` with
  launcher ``dev.trainchat.MainActivity``;
* ``rust`` -- Rust + Slint app, package ``dev.trainchat.app`` with launcher
  ``dev.trainchat.app.TrainChatActivity``.

The profile owns the package, the launcher activity and the localized Home and
Chat-composer markers. Before installing, ``--check-apk`` compares the APK
package and launchable activity from ``aapt2 dump badging`` with the profile.
Before ``force-stop`` the installed package on the selected serial is compared
with the APK applicationId/versionName. A wrong profile fails with a clear
message before any destructive ``adb`` command.

After the process death the app must come back to its Home/waiting screen: the
localized "Watch together" action (``Смотреть вместе`` / ``Watch together``)
is present and no chat composer (message placeholder / greeting button) is
shown without a ready room.
"""

from __future__ import annotations

import argparse
import html
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from dataclasses import dataclass


@dataclass(frozen=True)
class StackProfile:
    """Android identity and UI markers of one TrainChat stack."""

    key: str
    package: str
    activity: str
    home_actions: tuple[str, ...]
    composer_markers: tuple[str, ...]


KOTLIN_PROFILE = StackProfile(
    key="kotlin",
    package="dev.trainchat.debug",
    activity="dev.trainchat.MainActivity",
    # Main-screen action in both emulator locales (strings.xml / values-en).
    home_actions=("Смотреть вместе", "Watch together"),
    # Chat composer markers: the message field placeholder and the
    # connected-only greeting button. Exact texts of individual nodes, so they
    # are matched against whole node values, not substrings: a Home-screen
    # movie title containing e.g. "Message" must not read as a composer.
    composer_markers=(
        "Сообщение",
        "Message",
        "Отправить «Привет!»",
        'Send "Hello!"',
    ),
)

RUST_PROFILE = StackProfile(
    key="rust",
    package="dev.trainchat.app",
    activity="dev.trainchat.app.TrainChatActivity",
    # ui/app.slint + embedded .po translations: the same RU/EN labels.
    home_actions=("Смотреть вместе", "Watch together"),
    composer_markers=(
        "Сообщение",
        "Message",
        "Отправить «Привет!»",
        'Send "Hello!"',
    ),
)

PROFILES = {profile.key: profile for profile in (KOTLIN_PROFILE, RUST_PROFILE)}
DEFAULT_PROFILE = "rust"
DEFAULT_PACKAGE = RUST_PROFILE.package
DEFAULT_ACTIVITY = RUST_PROFILE.activity
HOME_ACTIONS = RUST_PROFILE.home_actions
COMPOSER_MARKERS = RUST_PROFILE.composer_markers

DUMP_PATH = "/sdcard/trainchat-window.xml"


@dataclass(frozen=True)
class ApkInfo:
    package: str
    version_code: str
    version_name: str
    launchable_activity: str


@dataclass(frozen=True)
class Hierarchy:
    texts: tuple[str, ...]
    packages: frozenset[str]
    fallback: bool


def adb(args: argparse.Namespace, *command: str, check: bool = True) -> str:
    invocation = [args.adb]
    if args.serial:
        invocation += ["-s", args.serial]
    invocation += list(command)
    result = subprocess.run(invocation, check=check, capture_output=True, text=True, encoding="utf-8")
    return result.stdout.strip()


def normalize_activity(package: str, activity: str) -> str:
    """Resolve ``.Activity`` / bare ``Activity`` against the package."""
    if activity.startswith("."):
        return f"{package}{activity}"
    if "." not in activity:
        return f"{package}.{activity}"
    return activity


def component_name(package: str, activity: str = DEFAULT_ACTIVITY) -> str:
    """Build the ``package/activity`` component for ``am start -n``."""
    if "/" in activity:
        return activity
    return f"{package}/{normalize_activity(package, activity)}"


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


def _parse_hierarchy(hierarchy_xml: str) -> Hierarchy:
    """Extract visible texts and owning packages from a uiautomator dump.

    Attribute values come back XML-unescaped by the parser (``&quot;`` becomes
    ``"``), so labels containing quotes match. Malformed dumps fall back to
    the unescaped raw document as a single haystack (the fallback flag means
    package attributes are unavailable and only substring matching is possible).

    The document is encoded to bytes first: some CPython versions reject
    unicode strings carrying an ``encoding=`` declaration.
    """
    try:
        root = ET.fromstring(hierarchy_xml.encode("utf-8"))
    except (ET.ParseError, ValueError):
        raw = (html.unescape(hierarchy_xml),) if hierarchy_xml else ()
        return Hierarchy(raw, frozenset(), fallback=True)
    texts: list[str] = []
    packages: set[str] = set()
    for node in root.iter():
        for attribute in ("text", "content-desc"):
            value = node.get(attribute)
            if value:
                texts.append(value)
        package = node.get("package")
        if package:
            packages.add(package)
    return Hierarchy(tuple(texts), frozenset(packages), fallback=False)


def hierarchy_texts(hierarchy_xml: str) -> list[str]:
    return list(_parse_hierarchy(hierarchy_xml).texts)


def contains_any(texts: list[str] | tuple[str, ...], labels: tuple[str, ...]) -> bool:
    return any(label in text for text in texts for label in labels)


def contains_exact(texts: list[str] | tuple[str, ...], labels: tuple[str, ...]) -> bool:
    return any(text.strip() == label for text in texts for label in labels)


def validate_hierarchy(hierarchy_xml: str, profile: StackProfile = RUST_PROFILE) -> None:
    """Assert a relaunch landed on this profile's Home without an empty composer."""
    hierarchy = _parse_hierarchy(hierarchy_xml)
    texts = hierarchy.texts
    if hierarchy.fallback:
        composer = contains_any(texts, profile.composer_markers)
        home = contains_any(texts, profile.home_actions)
    else:
        foreign = sorted(package for package in hierarchy.packages if package != profile.package)
        if foreign:
            raise ValueError(
                f"Home of another package ({', '.join(foreign)}) for profile '{profile.key}'; "
                f"expected package {profile.package}"
            )
        if not hierarchy.packages:
            raise ValueError(
                f"UI dump has no package attribute for profile '{profile.key}'; "
                f"expected package {profile.package}"
            )
        composer = contains_exact(texts, profile.composer_markers)
        home = contains_exact(texts, profile.home_actions)
    if composer:
        raise ValueError(
            f"Chat composer appeared after process death without a ready room "
            f"(profile '{profile.key}', package {profile.package})"
        )
    if not home:
        raise ValueError(
            f"Home did not appear after process death; expected a localized 'Watch together' action "
            f"for profile '{profile.key}' (package {profile.package})"
        )


_PACKAGE_LINE = re.compile(r"^package: name='([^']*)' versionCode='([^']*)' versionName='([^']*)'", re.MULTILINE)
_LAUNCHABLE_LINE = re.compile(r"^launchable-activity: name='([^']*)'", re.MULTILINE)
_VERSION_NAME = re.compile(r"^\s*versionName=(\S+)", re.MULTILINE)


def parse_badging(output: str) -> ApkInfo:
    """Parse ``aapt2 dump badging`` output for package, versions and launcher."""
    package_match = _PACKAGE_LINE.search(output)
    if package_match is None:
        raise ValueError("aapt2 badging has no package line")
    launchable_match = _LAUNCHABLE_LINE.search(output)
    if launchable_match is None:
        raise ValueError("aapt2 badging has no launchable-activity line")
    return ApkInfo(
        package=package_match.group(1),
        version_code=package_match.group(2),
        version_name=package_match.group(3),
        launchable_activity=launchable_match.group(1),
    )


def validate_apk_info(info: ApkInfo, profile: StackProfile) -> None:
    """Reject an APK whose applicationId or launcher does not match the profile."""
    if info.package != profile.package:
        raise ValueError(
            f"APK package '{info.package}' does not match profile '{profile.key}' "
            f"(expected '{profile.package}')"
        )
    expected_activity = normalize_activity(profile.package, profile.activity)
    actual_activity = normalize_activity(info.package, info.launchable_activity)
    if actual_activity != expected_activity:
        raise ValueError(
            f"APK launcher '{info.launchable_activity}' does not match profile '{profile.key}' "
            f"(expected '{profile.activity}')"
        )


def resolve_aapt2(explicit: str | None = None) -> str:
    """Locate aapt2: explicit argument, AAPT2 env, SDK build-tools, then PATH."""
    if explicit:
        return explicit
    configured = os.environ.get("AAPT2")
    if configured:
        return configured
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(variable)
        if not sdk:
            continue
        for filename in ("build-tools/37.0.0/aapt2", "build-tools/37.0.0/aapt2.exe"):
            candidate = os.path.join(sdk, *filename.split("/"))
            if os.path.isfile(candidate):
                return candidate
    return "aapt2"


def read_apk_info(apk: str, aapt2: str | None = None) -> ApkInfo:
    tool = resolve_aapt2(aapt2)
    try:
        result = subprocess.run(
            [tool, "dump", "badging", apk],
            check=True,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    except FileNotFoundError as error:
        raise ValueError(f"aapt2 not found: {tool}") from error
    except subprocess.CalledProcessError as error:
        detail = (error.stderr or error.stdout or "").strip()
        raise ValueError(f"aapt2 dump badging failed for {apk}: {detail}") from error
    return parse_badging(result.stdout)


def parse_installed_version_name(dump: str) -> str | None:
    match = _VERSION_NAME.search(dump)
    if match is None:
        return None
    value = match.group(1).strip()
    return None if value in ("", "null") else value


def verify_installed_package(args: argparse.Namespace, profile: StackProfile, apk_info: ApkInfo | None = None) -> None:
    """Stop before force-stop when the profile package is not installed on the serial.

    When ``apk_info`` is given (the APK just installed) the installed
    versionName must match the APK, so a stale build of the same package is
    not mistaken for the candidate.
    """
    where = args.serial or "(default device)"
    paths = adb(args, "shell", "pm", "path", profile.package, check=False)
    installed = [line.strip() for line in paths.splitlines() if line.strip().startswith("package:")]
    if not installed:
        raise ValueError(
            f"package {profile.package} is not installed on {where} "
            f"(profile '{profile.key}', package expected by the APK/profiles); "
            f"adb pm path output: {paths!r}"
        )
    if apk_info is None or not apk_info.version_name:
        return
    package_dump = adb(args, "shell", "dumpsys", "package", profile.package, check=False)
    installed_version = parse_installed_version_name(package_dump)
    if installed_version is not None and installed_version != apk_info.version_name:
        raise ValueError(
            f"installed package {profile.package} on {where} has versionName '{installed_version}', "
            f"but APK has '{apk_info.version_name}' (profile '{profile.key}'); "
            "refusing to force-stop a stale installation"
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
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", help="ADB device serial (omit when exactly one device is attached)")
    parser.add_argument(
        "--profile",
        choices=sorted(PROFILES),
        default=DEFAULT_PROFILE,
        help="explicit stack profile: kotlin (dev.trainchat.debug) or rust (dev.trainchat.app)",
    )
    parser.add_argument("--apk", help="APK whose applicationId/launcher must match the profile")
    parser.add_argument("--aapt2", help="path to aapt2 (default: AAPT2, ANDROID_HOME build-tools 37.0.0, PATH)")
    parser.add_argument(
        "--check-apk",
        action="store_true",
        help="only validate --apk against the profile and exit without touching adb",
    )
    parser.add_argument("--timeout", type=float, default=20.0, help="seconds to wait for pid/Home")
    args = parser.parse_args(argv)

    profile = PROFILES[args.profile]

    apk_info: ApkInfo | None = None
    if args.check_apk and not args.apk:
        print("--check-apk requires --apk", file=sys.stderr)
        return 2
    if args.apk:
        try:
            apk_info = read_apk_info(args.apk, args.aapt2)
            validate_apk_info(apk_info, profile)
        except ValueError as error:
            print(f"Profile check failed for '{profile.key}': {error}", file=sys.stderr)
            return 2

    if args.check_apk:
        assert apk_info is not None
        print(
            f"APK matches profile '{profile.key}': package={apk_info.package} "
            f"launcher={apk_info.launchable_activity} versionCode={apk_info.version_code} "
            f"versionName={apk_info.version_name}"
        )
        return 0

    try:
        verify_installed_package(args, profile, apk_info)
    except ValueError as error:
        raise SystemExit(f"Installed package check failed for profile '{profile.key}': {error}") from error

    old_pid = parse_pidof(adb(args, "shell", "pidof", profile.package, check=False))
    adb(args, "shell", "am", "force-stop", profile.package)
    started = adb(
        args, "shell", "am", "start", "-W", "-n", component_name(profile.package, profile.activity)
    )
    if "Status: ok" not in started:
        raise SystemExit(f"{profile.activity} failed to start after process death (profile '{profile.key}'):\n{started}")

    wait_for_new_pid(args, profile.package, old_pid, args.timeout)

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
            validate_hierarchy(hierarchy, profile)
        except ValueError as error:
            last_error = error
            if "composer" in str(error):
                raise SystemExit(str(error)) from error
            time.sleep(1.0)
            continue
        print(f"Process-death smoke passed ({profile.key}): app relaunched to Home without an empty chat")
        return 0
    raise SystemExit(str(last_error) if last_error else "Home did not appear after process death")


if __name__ == "__main__":
    raise SystemExit(main())
