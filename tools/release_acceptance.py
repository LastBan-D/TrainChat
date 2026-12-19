#!/usr/bin/env python3
"""Drive the signed APK upgrade on two disposable English-language Android emulators."""

import argparse
import json
from pathlib import Path
import re
import shlex
import subprocess
import time
import xml.etree.ElementTree as ET

from release_manifest import artifact

PACKAGE = "dev.trainchat"
WINDOW = "/sdcard/trainchat-release-acceptance.xml"


class Device:
    def __init__(self, adb, serial):
        self.command = [adb, "-s", serial]
        self.serial = serial
        if self.shell("getprop", "ro.kernel.qemu") != "1":
            raise RuntimeError("Acceptance requires disposable emulators")
        if self.shell("getprop", "sys.boot_completed") != "1":
            raise RuntimeError(f"{serial}: wait for the emulator to finish booting")
        self.api = int(self.shell("getprop", "ro.build.version.sdk"))

    def run(self, *args, optional=False):
        result = subprocess.run(self.command + list(args), capture_output=True, text=True,
                                encoding="utf-8", timeout=45)
        if result.returncode and not optional:
            raise RuntimeError(f"{self.serial}: adb {args[0]} failed ({result.returncode})")
        return result.stdout.strip()

    def shell(self, *args, optional=False):
        return self.run("shell", *args, optional=optional)

    def window(self):
        for _ in range(3):
            self.shell("uiautomator", "dump", "--compressed", WINDOW, optional=True)
            try:
                xml = self.shell("cat", WINDOW, optional=True)
                if xml.startswith("<?xml"):
                    return list(ET.fromstring(xml).iter("node"))
            finally:
                self.shell("rm", "-f", WINDOW, optional=True)
        raise RuntimeError(f"{self.serial}: could not inspect UI")

    def find(self, match, label, *, attempts=8, scroll=False):
        for _ in range(attempts):
            for node in self.window():
                if match(node):
                    return node
            if scroll:
                self.shell("input", "swipe", "550", "1860", "550", "740", "350")
            else:
                time.sleep(0.5)
        raise RuntimeError(f"{self.serial}: missing {label}")

    def label(self, *labels, **options):
        return self.find(lambda node: node.get("text") in labels or node.get("content-desc") in labels,
                         "/".join(labels), **options)

    def tap(self, node):
        left, top, right, bottom = map(int, re.findall(r"-?\d+", node.get("bounds")))
        self.shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def click(self, *labels, **options):
        self.tap(self.label(*labels, **options))

    def enter(self, value):
        self.shell("input text " + shlex.quote(value))

    def enter_room_code(self, code):
        self.click("Room code", scroll=True)
        self.find(lambda node: node.get("class") == "android.widget.EditText" and node.get("focused") == "true",
                  "focused room code input", attempts=3)
        for _ in range(3):
            self.shell("input", "keycombination", "113", "29")
            self.shell("input", "keyevent", "67")
            for start in range(0, len(code), 24):
                self.enter(code[start:start + 24])
            if any(node.get("text") == code for node in self.window()):
                self.shell("input", "keyevent", "4")
                return
        raise RuntimeError("Room code was changed by UI input")

    def launch(self):
        launch = self.shell("am", "start", "-W", "-n", f"{PACKAGE}/dev.trainchat.MainActivity")
        if "Status: ok" not in launch:
            raise RuntimeError(f"{self.serial}: release activity failed to launch")

    def stop(self):
        self.shell("am", "force-stop", PACKAGE)
        if self.shell("pidof", PACKAGE, optional=True):
            raise RuntimeError(f"{self.serial}: process survived force-stop")

    def install(self, path, *, upgrade=False):
        flags = ["-r"] if upgrade else []
        if "Success" not in self.run("install", *flags, str(path.resolve())):
            raise RuntimeError(f"{self.serial}: install failed")

    def seed_permissions(self):
        permissions = (["ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION"] if self.api == 31
                       else ["NEARBY_WIFI_DEVICES", "POST_NOTIFICATIONS"])
        for permission in permissions:
            self.shell("pm", "grant", PACKAGE, f"android.permission.{permission}")

    def version_code(self, expected):
        packages = self.shell("dumpsys", "package", PACKAGE)
        if not re.search(rf"\bversionCode={expected}\b", packages):
            raise RuntimeError(f"{self.serial}: expected installed versionCode {expected}")

    def composer(self):
        return self.find(lambda node: node.get("class") == "android.widget.EditText", "chat composer")


def chat(host, guest):
    host.click("Open room", scroll=True)
    host.click("Chat", scroll=True)
    guest.click("Chat", scroll=True)


def exchange(sender, recipient, message):
    sender.tap(sender.composer())
    sender.enter(message)
    sender.click("Send message")
    recipient.label(message)


def connect(host, guest):
    host.click("Rooms")
    host.click("Create a room")
    host.click("Use a shared network")
    host.click("Show code", scroll=True)
    code = host.find(lambda node: bool(re.fullmatch(r"5\|[A-Za-z0-9+/=_|\-]{50,450}",
                                                    node.get("text", ""))),
                     "room code", scroll=True).get("text")
    host.click("Hide code")
    guest.click("Rooms")
    guest.click("Join")
    guest.click("Don’t allow", "Don't allow")
    guest.enter_room_code(code)
    guest.click("Connect using code", scroll=True)
    host.click("Approve")
    chat(host, guest)


def restore(host, guest, *, restart_host):
    if restart_host:
        host.launch()
        host.click("Return to room")
        host.label("The room is open", "Guest is connected")
    guest.launch()
    guest.click("Return to room")
    for _ in range(10):
        for node in guest.window():
            if node.get("text") in ("Don’t allow", "Don't allow"):
                guest.tap(node)
                break
            if node.get("text") == "Chat":
                if restart_host:
                    host.click("Open room", scroll=True)
                    host.click("Chat", scroll=True)
                guest.tap(node)
                return
        for node in host.window():
            if node.get("text") == "Approve":
                host.tap(node)
                break
    raise RuntimeError("Restored guest never reached the connected room")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--host", required=True)
    parser.add_argument("--guest", required=True)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--baseline-code", type=int, default=37)
    parser.add_argument("--candidate-code", type=int, required=True)
    parser.add_argument("--first", choices=("host", "guest"), required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.host == args.guest or args.candidate_code <= args.baseline_code:
        parser.error("expected two distinct emulators and a higher candidate versionCode")
    host, guest = (Device(args.adb, serial) for serial in (args.host, args.guest))
    if {host.api, guest.api} != {31, 36}:
        parser.error("expected one API 31 emulator and one API 36 emulator")
    for device in (host, guest):
        if device.shell("pm", "path", PACKAGE, optional=True):
            parser.error(f"{device.serial} already contains {PACKAGE}; use a fresh emulator")
    report = {"baseline": artifact(args.baseline), "candidate": artifact(args.candidate),
              "devices": {"host": {"serial": host.serial, "api": host.api},
                          "guest": {"serial": guest.serial, "api": guest.api}},
              "first_upgrade": args.first, "checks": [], "result": "failed"}

    def passed(check):
        report["checks"].append(check)
        print(check, flush=True)

    try:
        for device in (host, guest):
            device.install(args.baseline)
            device.version_code(args.baseline_code)
            device.seed_permissions()
            device.launch()
            device.label("Watch together")
        connect(host, guest)
        exchange(host, guest, "acceptance-before-upgrade-host")
        exchange(guest, host, "acceptance-before-upgrade-guest")
        # Force-stop bypasses Activity pause, so wait for both stores' normal debounce.
        time.sleep(5)
        passed("baseline: room created, camera denied, code accepted, approval and text in both directions")
        if args.first == "host":
            guest.stop()
            host.install(args.candidate, upgrade=True)
            host.version_code(args.candidate_code)
            restore(host, guest, restart_host=True)
        else:
            guest.install(args.candidate, upgrade=True)
            guest.version_code(args.candidate_code)
            restore(host, guest, restart_host=False)
        for device in (host, guest):
            device.label("acceptance-before-upgrade-host")
            device.label("acceptance-before-upgrade-guest")
        exchange(host, guest, "acceptance-mixed-host")
        exchange(guest, host, "acceptance-mixed-guest")
        passed("signed upgrade: previous chat restored and mixed versions exchanged text in both directions")
        time.sleep(5)
        host.stop()
        guest.stop()
        other = guest if args.first == "host" else host
        other.install(args.candidate, upgrade=True)
        other.version_code(args.candidate_code)
        restore(host, guest, restart_host=True)
        for device in (host, guest):
            device.label("acceptance-mixed-host")
            device.label("acceptance-mixed-guest")
        exchange(host, guest, "acceptance-after-process-death")
        passed("process death: active chat restored via Return to room on both candidate installations")
        report["result"] = "passed"
    except (RuntimeError, subprocess.TimeoutExpired) as error:
        report["error"] = "ADB timed out" if isinstance(error, subprocess.TimeoutExpired) else str(error)
        raise SystemExit(report["error"])
    finally:
        args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
