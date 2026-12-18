#!/usr/bin/env python3
"""Force-stop and relaunch a TrainChat app on an attached emulator, then assert Home is usable.

Two stacks share the smoke but not the same Android identity, so each stack is
described by one explicit :class:`StackProfile`:

* ``kotlin`` -- legacy Kotlin app, debug package ``dev.trainchat.debug`` with
  launcher ``dev.trainchat.MainActivity``;
* ``rust`` -- Rust + Slint app, package ``dev.trainchat.app`` with launcher
  ``dev.trainchat.app.TrainChatActivity``.

The profile owns the package, the launcher activity, the localized Home and
Chat-composer markers and, where available, stable Slint resource ids. Before
installing, ``--check-apk`` compares the APK package and launchable activity
from ``aapt2 dump badging`` with the profile. Before ``force-stop`` the
installed package on the selected serial is compared with the APK
applicationId, versionCode, versionName and installed APK file hashes. A wrong
profile, stale installation or adb failure stops with a clear diagnostic before
any destructive ``adb`` command.

After the process death the app must come back to its Home/waiting screen: the
localized "Watch together" action (``Смотреть вместе`` / ``Watch together``)
is present in a well-formed hierarchy of the target package, the Rust profile
requires its stable ``home_start`` resource id, and no chat composer (message
placeholder / greeting button / ``chat_message`` id) is shown without a ready
room. Truncated or foreign XML never falls back to raw substring matching.
Every adb command has a bounded timeout and each run uses its own dump path.
"""

from __future__ import annotations

import argparse
import glob
import hashlib
import os
import re
import subprocess
import sys
import time
import uuid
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
    home_resource_ids: tuple[str, ...] = ()
    composer_resource_ids: tuple[str, ...] = ()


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
    # Stable resource ids exposed by the Slint accessibility bridge (B02).
    home_resource_ids=("home_start",),
    composer_resource_ids=("chat_message",),
)

PROFILES = {profile.key: profile for profile in (KOTLIN_PROFILE, RUST_PROFILE)}
DEFAULT_PROFILE = "rust"
DEFAULT_PACKAGE = RUST_PROFILE.package
DEFAULT_ACTIVITY = RUST_PROFILE.activity
HOME_ACTIONS = RUST_PROFILE.home_actions
COMPOSER_MARKERS = RUST_PROFILE.composer_markers
DEFAULT_ADB_TIMEOUT = 20.0
DUMP_DIRECTORY = "/data/local/tmp"


class AdbError(RuntimeError):
    """Bounded adb invocation failed or timed out."""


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
    resource_ids: frozenset[str]
    node_count: int
    missing_package: bool


def _adb_timeout(args: argparse.Namespace) -> float:
    value = getattr(args, "adb_timeout", DEFAULT_ADB_TIMEOUT)
    try:
        return max(0.1, float(value))
    except (TypeError, ValueError):
        return DEFAULT_ADB_TIMEOUT


def _adb_invocation(args: argparse.Namespace, command: tuple[str, ...]) -> list[str]:
    invocation = [args.adb]
    if getattr(args, "serial", None):
        invocation += ["-s", args.serial]
    invocation += list(command)
    return invocation


def _adb_description(args: argparse.Namespace, command: tuple[str, ...]) -> str:
    where = getattr(args, "serial", None) or "(default device)"
    return f"adb {' '.join(command)} on {where}"


_ADB_TRANSPORT_MARKERS = (
    "adb: ",
    "error: device",
    "error: closed",
    "error: no devices",
    "no devices/emulators found",
    "cannot connect to daemon",
    "protocol fault",
    "device offline",
    "device unauthorized",
    "device not found",
    "failed to get feature set",
    "more than one device",
    "adb server",
    "daemon not running",
)


def _looks_like_adb_transport_error(text: str) -> bool:
    lowered = (text or "").lower()
    return any(marker in lowered for marker in _ADB_TRANSPORT_MARKERS)


def adb(args: argparse.Namespace, *command: str, check: bool = True) -> str:
    timeout = _adb_timeout(args)
    try:
        result = subprocess.run(
            _adb_invocation(args, command),
            check=False,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )
    except subprocess.TimeoutExpired as error:
        raise AdbError(f"{_adb_description(args, command)} timed out after {timeout:g}s") from error
    except OSError as error:
        raise AdbError(f"{_adb_description(args, command)} failed to start adb: {error}") from error
    returncode = getattr(result, "returncode", 0)
    stdout = (result.stdout or "").strip()
    stderr = (result.stderr or "").strip()
    # uiautomator/cat/rm failures are retried by the caller; their Android-side
    # stderr ("ERROR: null root node") is not an adb transport failure.
    tolerant_shell = command[:2] in (("shell", "uiautomator"), ("shell", "cat"), ("shell", "rm"))
    if returncode != 0 and (
        check
        or (stderr and not tolerant_shell)
        or _looks_like_adb_transport_error(stderr or stdout)
    ):
        detail = stderr or stdout
        raise AdbError(
            f"{_adb_description(args, command)} failed with exit {returncode}"
            + (f": {detail}" if detail else "")
        )
    return stdout


def adb_bytes(args: argparse.Namespace, *command: str) -> bytes:
    timeout = _adb_timeout(args)
    try:
        result = subprocess.run(
            _adb_invocation(args, command),
            check=False,
            capture_output=True,
            timeout=timeout,
        )
    except subprocess.TimeoutExpired as error:
        raise AdbError(f"{_adb_description(args, command)} timed out after {timeout:g}s") from error
    except OSError as error:
        raise AdbError(f"{_adb_description(args, command)} failed to start adb: {error}") from error
    if result.returncode != 0:
        raw = result.stderr or b""
        detail = (raw.decode("utf-8", "replace") if isinstance(raw, bytes) else str(raw)).strip()
        raise AdbError(
            f"{_adb_description(args, command)} failed with exit {result.returncode}"
            + (f": {detail}" if detail else "")
        )
    return result.stdout


def unique_dump_path(profile: StackProfile) -> str:
    """Return a per-run remote dump path so parallel or stale runs cannot collide."""
    token = uuid.uuid4().hex[:10]
    return f"{DUMP_DIRECTORY}/trainchat-window-{profile.key}-{os.getpid()}-{token}.xml"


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
    """Parse a uiautomator dump strictly.

    Attribute values come back XML-unescaped by the parser (``&quot;`` becomes
    ``"``), so labels containing quotes match. Truncated or non-hierarchy XML
    is rejected rather than treated as a raw haystack: a broken tree must never
    satisfy the smoke by substring alone.
    """
    if not hierarchy_xml.strip():
        raise ValueError("UI hierarchy dump is empty")
    try:
        root = ET.fromstring(hierarchy_xml.encode("utf-8"))
    except (ET.ParseError, ValueError) as error:
        raise ValueError(f"Malformed UI hierarchy XML: {error}") from error
    if root.tag != "hierarchy":
        raise ValueError(f"UI hierarchy root must be <hierarchy>, got <{root.tag}>")
    texts: list[str] = []
    packages: set[str] = set()
    resource_ids: set[str] = set()
    node_count = 0
    missing_package = False
    for node in root.iter():
        if node.tag != "node":
            continue
        node_count += 1
        package = (node.get("package") or "").strip()
        if package:
            packages.add(package)
        else:
            missing_package = True
        resource_id = (node.get("resource-id") or "").strip()
        if resource_id:
            resource_ids.add(resource_id)
        for attribute in ("text", "content-desc"):
            value = node.get(attribute)
            if value:
                texts.append(value)
    return Hierarchy(
        tuple(texts),
        frozenset(packages),
        frozenset(resource_ids),
        node_count,
        missing_package,
    )


def hierarchy_texts(hierarchy_xml: str) -> list[str]:
    return list(_parse_hierarchy(hierarchy_xml).texts)


def contains_any(texts: list[str] | tuple[str, ...], labels: tuple[str, ...]) -> bool:
    return any(label in text for text in texts for label in labels)


def contains_exact(texts: list[str] | tuple[str, ...], labels: tuple[str, ...]) -> bool:
    return any(text.strip() == label for text in texts for label in labels)


def has_resource_id(resource_ids: frozenset[str], expected: tuple[str, ...]) -> bool:
    """Match short ids (``home_start``) against full ``pkg:id/home_start`` values."""
    return any(
        resource_id == name or resource_id.endswith(f":id/{name}")
        for resource_id in resource_ids
        for name in expected
    )


def validate_hierarchy(hierarchy_xml: str, profile: StackProfile = RUST_PROFILE) -> None:
    """Assert a relaunch landed on this profile's Home without an empty composer."""
    hierarchy = _parse_hierarchy(hierarchy_xml)
    if hierarchy.node_count == 0:
        raise ValueError(
            f"Home did not appear after process death; UI hierarchy is empty "
            f"(profile '{profile.key}', package {profile.package})"
        )
    if hierarchy.missing_package or not hierarchy.packages:
        raise ValueError(
            f"UI dump has no package attribute for profile '{profile.key}'; "
            f"expected package {profile.package}"
        )
    foreign = sorted(package for package in hierarchy.packages if package != profile.package)
    if foreign:
        raise ValueError(
            f"Home of another package ({', '.join(foreign)}) for profile '{profile.key}'; "
            f"expected package {profile.package}"
        )
    texts = hierarchy.texts
    composer = contains_exact(texts, profile.composer_markers) or (
        bool(profile.composer_resource_ids)
        and has_resource_id(hierarchy.resource_ids, profile.composer_resource_ids)
    )
    if composer:
        raise ValueError(
            f"Chat composer appeared after process death without a ready room "
            f"(profile '{profile.key}', package {profile.package})"
        )
    home_text = contains_exact(texts, profile.home_actions)
    home_ids = not profile.home_resource_ids or has_resource_id(
        hierarchy.resource_ids, profile.home_resource_ids
    )
    if not home_text or not home_ids:
        missing = []
        if not home_text:
            missing.append("localized Home marker")
        if not home_ids:
            missing.append(f"resource-id {profile.home_resource_ids}")
        raise ValueError(
            f"Home did not appear after process death; expected a localized 'Watch together' action "
            f"for profile '{profile.key}' (package {profile.package}); missing {', '.join(missing)}"
        )


_PACKAGE_LINE = re.compile(r"^package: name='([^']*)' versionCode='([^']*)' versionName='([^']*)'", re.MULTILINE)
_LAUNCHABLE_LINE = re.compile(r"^launchable-activity: name='([^']*)'", re.MULTILINE)
_VERSION_NAME = re.compile(r"^\s*versionName=(\S+)", re.MULTILINE)
_VERSION_CODE = re.compile(r"^\s*versionCode=(\d+)\b", re.MULTILINE)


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


def parse_installed_version_code(dump: str) -> str | None:
    match = _VERSION_CODE.search(dump)
    if match is None:
        return None
    value = match.group(1).strip()
    return value or None


def file_sha256(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def candidate_apk_hashes(apk_path: str) -> tuple[str, ...]:
    """Hash the candidate APK file or every APK of a split-APK candidate directory."""
    files = candidate_apk_files(apk_path)
    return tuple(sorted(file_sha256(path) for path in files))


def candidate_apk_files(apk_path: str) -> list[str]:
    if os.path.isdir(apk_path):
        files = sorted(glob.glob(os.path.join(apk_path, "*.apk")))
        if not files:
            raise ValueError(f"candidate directory has no APK files: {apk_path}")
        return files
    if os.path.isfile(apk_path):
        return [apk_path]
    raise ValueError(f"candidate APK not found: {apk_path}")


def resolve_candidate_badging_apk(apk_path: str) -> str:
    """Pick the base APK for ``aapt2 dump badging`` from a file or split-APK directory."""
    if not os.path.isdir(apk_path):
        return apk_path
    files = candidate_apk_files(apk_path)
    if len(files) == 1:
        return files[0]
    bases = [
        path
        for path in files
        if os.path.basename(path).lower() == "base.apk"
        or not os.path.basename(path).lower().startswith("split_")
    ]
    if len(bases) == 1:
        return bases[0]
    raise ValueError(
        f"candidate split-APK directory {apk_path} must contain base.apk "
        f"or exactly one non-split APK (found {len(bases)} candidates)"
    )


def installed_package_paths(args: argparse.Namespace, profile: StackProfile) -> tuple[list[str], str]:
    output = adb(args, "shell", "pm", "path", profile.package, check=False)
    paths = [
        line.strip()[len("package:"):]
        for line in output.splitlines()
        if line.strip().startswith("package:")
    ]
    return paths, output


def verify_installed_package(
    args: argparse.Namespace,
    profile: StackProfile,
    apk_info: ApkInfo | None = None,
    candidate_hashes: tuple[str, ...] | None = None,
) -> None:
    """Stop before force-stop unless the installed package matches the candidate APK."""
    where = args.serial or "(default device)"
    paths, paths_output = installed_package_paths(args, profile)
    if not paths:
        raise ValueError(
            f"package {profile.package} is not installed on {where} "
            f"(profile '{profile.key}', package expected by the APK/profiles); "
            f"adb pm path output: {paths_output!r}"
        )
    if apk_info is None:
        return
    if not apk_info.version_name or not apk_info.version_code:
        raise ValueError(
            f"candidate APK info for {profile.package} has no versionName/versionCode; "
            "refusing to force-stop"
        )
    package_dump = adb(args, "shell", "dumpsys", "package", profile.package, check=False)
    dump_detail = (package_dump or "").strip()[:200]
    installed_version = parse_installed_version_name(package_dump)
    if installed_version is None:
        raise ValueError(
            f"could not read installed versionName of {profile.package} on {where} "
            f"(profile '{profile.key}'; dumpsys output: {dump_detail!r}); refusing to force-stop"
        )
    if installed_version != apk_info.version_name:
        raise ValueError(
            f"installed package {profile.package} on {where} has versionName '{installed_version}', "
            f"but APK has '{apk_info.version_name}' (profile '{profile.key}'); "
            "refusing to force-stop a stale installation"
        )
    installed_code = parse_installed_version_code(package_dump)
    if installed_code is None:
        raise ValueError(
            f"could not read installed versionCode of {profile.package} on {where} "
            f"(profile '{profile.key}'; dumpsys output: {dump_detail!r}); refusing to force-stop"
        )
    if installed_code != apk_info.version_code:
        raise ValueError(
            f"installed package {profile.package} on {where} has versionCode '{installed_code}', "
            f"but APK has '{apk_info.version_code}' (profile '{profile.key}'); "
            "refusing to force-stop a stale installation"
        )
    if candidate_hashes is not None:
        installed_hashes: list[str] = []
        for remote_path in paths:
            installed_bytes = adb_bytes(args, "exec-out", "cat", remote_path)
            installed_hashes.append(hashlib.sha256(installed_bytes).hexdigest())
        if sorted(installed_hashes) != sorted(candidate_hashes):
            installed_short = ", ".join(value[:12] for value in installed_hashes)
            candidate_short = ", ".join(value[:12] for value in candidate_hashes)
            raise ValueError(
                f"installed APK files of {profile.package} on {where} do not match the candidate APK "
                f"(installed sha256: [{installed_short}], candidate sha256: [{candidate_short}], "
                f"installed files: {len(paths)}, candidate files: {len(candidate_hashes)}); "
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


def wait_for_old_pid_exit(args: argparse.Namespace, package: str, old_pid: int | None, timeout: float) -> None:
    """Confirm the pre-force-stop process actually disappeared before launching a new one."""
    if old_pid is None:
        return
    deadline = time.monotonic() + timeout
    while True:
        current = parse_pidof(adb(args, "shell", "pidof", package, check=False))
        if current is None or current != old_pid:
            return
        if time.monotonic() >= deadline:
            raise SystemExit(
                f"Process {package} (pid {old_pid}) was still alive {timeout:g}s after force-stop"
            )
        time.sleep(0.5)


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
    parser.add_argument("--apk", help="APK whose applicationId/launcher/version/hash must match the profile")
    parser.add_argument("--aapt2", help="path to aapt2 (default: AAPT2, ANDROID_HOME build-tools 37.0.0, PATH)")
    parser.add_argument(
        "--check-apk",
        action="store_true",
        help="only validate --apk against the profile and exit without touching adb",
    )
    parser.add_argument("--timeout", type=float, default=20.0, help="seconds to wait for pid/Home")
    parser.add_argument(
        "--adb-timeout",
        type=float,
        default=DEFAULT_ADB_TIMEOUT,
        help="seconds allowed for each individual adb invocation",
    )
    args = parser.parse_args(argv)

    profile = PROFILES[args.profile]

    apk_info: ApkInfo | None = None
    if args.check_apk and not args.apk:
        print("--check-apk requires --apk", file=sys.stderr)
        return 2
    if args.apk:
        try:
            apk_info = read_apk_info(resolve_candidate_badging_apk(args.apk), args.aapt2)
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

    candidate_hashes: tuple[str, ...] | None = None
    if apk_info is not None and args.apk:
        try:
            candidate_hashes = candidate_apk_hashes(args.apk)
        except (OSError, ValueError) as error:
            print(f"Candidate APK check failed for '{profile.key}': {error}", file=sys.stderr)
            return 2

    try:
        try:
            verify_installed_package(args, profile, apk_info, candidate_hashes)
        except (AdbError, ValueError) as error:
            raise SystemExit(
                f"Installed package check failed for profile '{profile.key}': {error}"
            ) from error

        old_pid = parse_pidof(adb(args, "shell", "pidof", profile.package, check=False))
        adb(args, "shell", "am", "force-stop", profile.package)
        wait_for_old_pid_exit(args, profile.package, old_pid, args.timeout)
        started = adb(
            args, "shell", "am", "start", "-W", "-n", component_name(profile.package, profile.activity)
        )
        if "Status: ok" not in started:
            raise SystemExit(
                f"{profile.activity} failed to start after process death (profile '{profile.key}'):\n{started}"
            )

        wait_for_new_pid(args, profile.package, old_pid, args.timeout)

        dump_path = unique_dump_path(profile)
        try:
            # Cold start may still show the previous screen/launcher on the first
            # dump; retry until Home appears (or the composer-without-room bug does).
            deadline = time.monotonic() + args.timeout
            last_error: ValueError | None = None
            while time.monotonic() < deadline:
                # A cold-start dump can fail transiently ("null root node"): treat a
                # failed/empty dump as retryable instead of dying with a traceback.
                # Remove any stale dump first, or a failed dump would leave cat()
                # reading the previous run's hierarchy.
                adb(args, "shell", "rm", "-f", dump_path, check=False)
                adb(args, "shell", "uiautomator", "dump", "--compressed", dump_path, check=False)
                hierarchy = adb(args, "shell", "cat", dump_path, check=False)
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
        finally:
            try:
                adb(args, "shell", "rm", "-f", dump_path, check=False)
            except AdbError:
                pass
    except AdbError as error:
        raise SystemExit(f"ADB failure for profile '{profile.key}': {error}") from error


if __name__ == "__main__":
    raise SystemExit(main())
