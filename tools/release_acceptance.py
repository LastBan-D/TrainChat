#!/usr/bin/env python3
"""Drive the signed APK upgrade on two disposable English-language Android emulators."""

import argparse
import base64
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import struct
import subprocess
import time
import xml.etree.ElementTree as ET

from release_manifest import artifact
from release_report import ReportError, UPGRADE_SCHEMA, validate_photo_content

PACKAGE = "dev.trainchat"
COMMIT_RE = re.compile(r"[0-9a-f]{40}")


def unique_window_path():
    return f"/sdcard/trainchat-release-acceptance-{os.getpid()}-{time.time_ns()}.xml"


def resolve_source_commit():
    for name in ("TRAINCHAT_SOURCE_COMMIT", "GITHUB_SHA"):
        value = os.environ.get(name, "").strip().lower()
        if COMMIT_RE.fullmatch(value):
            return value
    try:
        value = subprocess.check_output(
            ["git", "rev-parse", "HEAD"], text=True, encoding="utf-8").strip().lower()
    except (OSError, subprocess.CalledProcessError):
        value = ""
    if not COMMIT_RE.fullmatch(value):
        raise ValueError("a full 40-character source commit is required for upgrade evidence")
    return value


def write_report(path, report):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


class Device:
    def __init__(self, adb, serial):
        self.command = [adb, "-s", serial]
        self.serial = serial
        if self.shell("getprop", "ro.kernel.qemu") != "1":
            raise RuntimeError("Acceptance requires disposable emulators")
        if self.shell("getprop", "sys.boot_completed") != "1":
            raise RuntimeError(f"{serial}: wait for the emulator to finish booting")
        self.api = int(self.shell("getprop", "ro.build.version.sdk"))

    def run(self, *args, optional=False, timeout=45):
        result = subprocess.run(self.command + list(args), capture_output=True, text=True,
                                encoding="utf-8", timeout=timeout)
        if result.returncode and not optional:
            raise RuntimeError(f"{self.serial}: adb {args[0]} failed ({result.returncode})")
        return result.stdout.strip()

    def shell(self, *args, optional=False, timeout=45):
        return self.run("shell", *args, optional=optional, timeout=timeout)

    def window(self, *, compressed=True):
        options = ("--compressed",) if compressed else ()
        failure = "uiautomator dump returned no result"
        for _ in range(3):
            path = unique_window_path()
            try:
                dumped = self.shell("uiautomator", "dump", *options, path, optional=True)
                if "dumped" not in dumped.lower():
                    failure = dumped.strip() or "uiautomator dump returned no result"
                    continue
                xml = self.shell("cat", path, optional=True)
                if xml.lstrip().startswith("<?xml"):
                    try:
                        nodes = list(ET.fromstring(xml).iter("node"))
                        parents = {child: parent for parent in nodes for child in parent}
                        for node in nodes:
                            if node.get("bounds") != "[0,0][0,0]" or not node.get("text"):
                                continue
                            parent = parents.get(node)
                            while parent is not None:
                                if parent.get("clickable") == "true" and parent.get("bounds") != "[0,0][0,0]":
                                    node.set("bounds", parent.get("bounds"))
                                    break
                                parent = parents.get(parent)
                        return nodes
                    except ET.ParseError as error:
                        failure = f"invalid UI hierarchy: {error}"
                else:
                    failure = "uiautomator dump did not produce an XML hierarchy"
            finally:
                self.shell("rm", "-f", path, optional=True)
        raise RuntimeError(f"{self.serial}: could not inspect UI ({failure})")

    def find(self, match, label, *, attempts=8, scroll=False):
        for _ in range(attempts):
            nodes = self.window()
            for node in nodes:
                if match(node):
                    return node
            if scroll and nodes:
                current = self.window() if self.hide_keyboard() else nodes
                areas = [self.bounds(node) for node in current if node.get("scrollable") == "true"]
                left, top, right, bottom = max(areas, key=lambda area: area[3] - area[1],
                                               default=self.bounds(current[0]))
                x = str((left + right) // 2)
                height = bottom - top
                start, end = top + height * 4 // 5, top + height * 2 // 5
                if scroll == "older":
                    start, end = end, start
                self.shell("input", "swipe", x, str(start), x, str(end), "350")
            else:
                time.sleep(0.5)
        raise RuntimeError(f"{self.serial}: missing {label}")

    def label(self, *labels, **options):
        return self.find(lambda node: node.get("text") in labels or node.get("content-desc") in labels,
                         "/".join(labels), **options)

    def tap(self, node):
        left, top, right, bottom = self.bounds(node)
        self.shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def long_press(self, node, duration_ms=800):
        left, top, right, bottom = self.bounds(node)
        x, y = str((left + right) // 2), str((top + bottom) // 2)
        self.shell("input", "swipe", x, y, x, y, str(duration_ms))

    @staticmethod
    def bounds(node):
        return tuple(map(int, re.findall(r"-?\d+", node.get("bounds"))))

    def click(self, *labels, **options):
        self.tap(self.label(*labels, **options))

    def key(self, code):
        self.shell("input", "keyevent", str(code))

    def hide_keyboard(self):
        shown = "mInputShown=true" in self.shell("dumpsys", "input_method")
        if shown:
            self.key(4)
        return shown

    def has_label(self, *labels):
        return any(node.get("text") in labels or node.get("content-desc") in labels
                   for node in self.window())

    def enter(self, value):
        self.shell("input text " + shlex.quote(value))

    def enter_room_code(self, code):
        try:
            self.click("Room code", "Код комнаты", scroll=True, attempts=2)
        except RuntimeError:
            self.click("Enter room code", "Ввести код комнаты", "Other connection methods", "Другие способы подключения", scroll=True)
            self.click("Room code", "Код комнаты", scroll=True)
        self.find(lambda node: node.get("class") == "android.widget.EditText" and node.get("focused") == "true",
                  "focused room code input", attempts=3)
        for _ in range(3):
            # API 31 can ignore Ctrl+A and append the new code to the old one.
            field = self.find(lambda node: node.get("class") == "android.widget.EditText"
                              and node.get("focused") == "true", "focused room code input", attempts=3)
            size = len(field.get("text", ""))
            if size:
                self.shell("input", "keyevent", "KEYCODE_MOVE_END")
                for offset in range(0, size, 100):
                    self.shell("input", "keyevent", *(["67"] * min(100, size - offset)))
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

    def uses_ble(self):
        # The installed baseline may still use Wi-Fi, including builds with v5 room codes.
        return "android.permission.BLUETOOTH_SCAN" in self.shell("dumpsys", "package", PACKAGE)

    def seed_permissions(self):
        if self.uses_ble():
            self.grant("BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "BLUETOOTH_ADVERTISE")
            if self.api >= 33:
                self.grant("POST_NOTIFICATIONS")
            return
        permissions = (["ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION"] if self.api == 31
                       else ["NEARBY_WIFI_DEVICES", "POST_NOTIFICATIONS"])
        self.grant(*permissions)

    def grant(self, *permissions):
        for permission in permissions:
            self.shell("pm", "grant", PACKAGE, f"android.permission.{permission}")

    def version_code(self, expected):
        packages = self.shell("dumpsys", "package", PACKAGE)
        if not re.search(rf"\bversionCode={expected}\b", packages):
            raise RuntimeError(f"{self.serial}: expected installed versionCode {expected}")

    def installed_sha256(self, expected):
        paths = self.shell("pm", "path", PACKAGE).splitlines()
        if len(paths) != 1 or not paths[0].startswith("package:"):
            raise RuntimeError(f"{self.serial}: expected one installed release APK")
        path = paths[0].removeprefix("package:")
        result = self.shell("sha256sum " + shlex.quote(path))
        if not result.startswith(f"{expected} "):
            raise RuntimeError(f"{self.serial}: installed APK SHA-256 mismatch")

    def composer(self):
        return self.find(lambda node: node.get("class") == "android.widget.EditText", "chat composer")

    def photo_pixels(self, node):
        capture = subprocess.run(self.command + ["exec-out", "screencap"], capture_output=True, timeout=15)
        screen = capture.stdout
        if capture.returncode or len(screen) < 16:
            raise RuntimeError(f"{self.serial}: screenshot capture failed")
        width, height, pixel_format = struct.unpack_from("<III", screen)
        stride = width * 4
        header_bytes = len(screen) - stride * height
        left, top, right, bottom = self.bounds(node)
        if (pixel_format not in (1, 2) or header_bytes not in (12, 16) or
                not (0 <= left < right <= width and 0 <= top < bottom <= height)):
            raise RuntimeError(f"{self.serial}: cannot sample screenshot pixels in photo bounds")
        offsets = [
            header_bytes + (top + (bottom - top) * row // 6) * stride + (left + (right - left) * col // 6) * 4
            for row in (2, 3, 4) for col in (2, 3, 4)
        ]
        return [list(screen[offset:offset + 3]) for offset in offsets]


def observe_photo(device, caption):
    caption_node = device.label(caption, scroll=True)
    target = None
    for group in reversed(device.window(compressed=False)):
        if not any(node.get("text") == caption and node.get("bounds") == caption_node.get("bounds")
                   for node in group.iter()):
            continue
        photos = [node for node in group.iter() if node.get("content-desc") == "Photo"]
        if len(photos) == 1:
            target = photos[0]
            break
    if target is None:
        raise RuntimeError(f"{device.serial}: photo and caption were not rendered together")
    signal = {"caption": caption, "rgb_samples": device.photo_pixels(target)}
    validate_photo_content(signal, caption, f"{device.serial} rendered attachment")
    return signal


def room_identity_digest(short_key):
    return hashlib.sha256(short_key.lower().encode("ascii")).hexdigest()


def seeded_room_identity(code):
    # Match the released RoomId of the synthetic room without persisting its code or key.
    key = hashlib.sha256(base64.b64decode(code.split("|")[2], validate=True)).hexdigest()[:8]
    return room_identity_digest(key)


def seed_media(device, path, folder):
    if not path.is_file():
        raise RuntimeError("Missing media fixture")
    if not re.fullmatch(r"[a-zA-Z0-9_.-]+", path.name):
        raise RuntimeError("Fixture name may contain only ASCII letters, digits, underscores, dots and hyphens")
    remote = f"/sdcard/{folder}/{path.name}"
    device.shell("mkdir", "-p", f"/sdcard/{folder}")
    device.run("push", str(path.resolve()), remote)
    device.shell("am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                 "-d", f"file://{remote}")


def send_photo(sender, recipient, caption, fixture):
    sender.tap(sender.composer())
    sender.enter(caption)
    sender.hide_keyboard()
    sender.click("Attach photo", "📎")
    node = sender.find(lambda node: fixture.name in " ".join(node.attrib.values())
                       or node.get("content-desc", "").startswith("Photo taken on ")
                       or fixture.stem in " ".join(node.attrib.values())
                       or node.get("class") == "android.widget.ImageView"
                       and any(marker in node.get("resource-id", "")
                               for marker in ("icon_thumbnail", "image_thumbnail", "photo_thumbnail")),
                       "photo fixture", attempts=10)
    sender.tap(node)
    if sender.has_label("Add", "Done"):
        sender.click("Add", "Done")
    recipient.hide_keyboard()
    recipient.label("Photo", "Фото")
    recipient.label(caption, scroll=True)


def chat(host, guest):
    host.click("Open room", "Открыть комнату", scroll=True)
    host.click("Chat", "Чат", scroll=True)
    guest.click("Chat", "Чат", scroll=True)


SEND_LABELS = ("Send message", "Send", "Отправить сообщение", "Отправить", "→")


def ensure_send_control(device):
    """Expand the chat panel until its send action is actually visible."""
    for _ in range(8):
        if device.has_label(*SEND_LABELS):
            return
        for label in ("Open full chat", "Open chat", "Expand chat", "Chat", "Чат"):
            if device.has_label(label):
                device.click(label)
                break
        else:
            try:
                device.tap(device.composer())
            except RuntimeError:
                pass
        time.sleep(0.5)
    raise RuntimeError(f"{device.serial}: send control is not visible")


def exchange(sender, recipient, message):
    ensure_send_control(sender)
    sender.tap(sender.composer())
    sender.enter(message)
    ensure_send_control(sender)
    sender.click(*SEND_LABELS)
    sender.hide_keyboard()
    recipient.label(message)


def create_room(host, *, code_prefix="5"):
    host.click("Rooms", "Комнаты")
    host.click("Create a room", "Создать комнату")
    if host.uses_ble():
        host.click("Create BLE room", "Создать комнату BLE")
    else:
        host.click("Use a shared network", "Использовать общую сеть")
    if code_prefix == "5":
        host.label("QR code for connection", scroll=True)
    host.click("Show code", "Показать код", scroll=True)
    code = host.find(lambda node: bool(re.fullmatch(rf"{code_prefix}\|[A-Za-z0-9+/=_|\-]{{50,450}}",
                                                    node.get("text", ""))),
                     "room code", scroll=True).get("text")
    host.click("Hide code", "Скрыть код")
    return code


def open_join(guest):
    guest.click("Rooms", "Комнаты")
    guest.click("Join", "Присоединиться")
    denied = False
    deadline = time.monotonic() + 4
    while time.monotonic() < deadline:
        if guest.has_label("Don’t allow", "Don't allow", "Не разрешать"):
            guest.click("Don’t allow", "Don't allow", "Не разрешать")
            denied = True
            time.sleep(0.5)
            break
        if guest.has_label("Enter room code", "Ввести код комнаты", "Room code", "Код комнаты", "Other connection methods",
                           "Другие способы подключения", "Hide additional methods",
                           "Скрыть дополнительные способы"):
            break
        time.sleep(0.25)
    return denied


def request_join(guest, code, *, retry=False):
    if retry and guest.has_label("Try again", "Повторить"):
        guest.click("Try again", "Повторить")
        return
    guest.enter_room_code(code)
    guest.click("Connect using code", "Подключиться по коду", scroll=True)


def connect(host, guest, *, legacy=False):
    code = create_room(host, code_prefix="4" if legacy else "5")
    open_join(guest)
    request_join(guest, code)
    host.click("Approve", "Пустить")
    chat(host, guest)
    return seeded_room_identity(code)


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


def preference_switch(device, *labels):
    # The settings list remembers its scroll position between visits; return
    # to the top so the downward search cannot miss an earlier section.
    for _ in range(3):
        areas = [device.bounds(node) for node in device.window() if node.get("scrollable") == "true"]
        if not areas:
            break
        left, top, right, bottom = max(areas, key=lambda area: area[3] - area[1])
        x = str((left + right) // 2)
        device.shell("input", "swipe", x, str(top + (bottom - top) // 5),
                     x, str(top + (bottom - top) * 4 // 5), "250")
    return device.find(
        lambda node: node.get("checkable") == "true" and any(
            child.get("text") in labels for child in node.iter()
        ),
        "/".join(labels) + " switch", scroll=True,
    )


def seed_upgrade_data(host, guest, photo):
    for device in (host, guest):
        seed_media(device, photo, "DCIM")
        device.click("Settings", "Настройки")
        switch = preference_switch(device, "Pause in the background", "Пауза в фоне")
        if switch.get("checked") != "true":
            device.tap(switch)
            if preference_switch(device, "Pause in the background", "Пауза в фоне").get("checked") != "true":
                raise RuntimeError(f"{device.serial}: preference did not turn on")


def pss(device):
    pid = device.shell("pidof", PACKAGE)
    if not pid.isdecimal():
        raise RuntimeError(f"{device.serial}: missing app process")
    result = device.shell("dumpsys", "meminfo", pid)
    total = re.search(r"TOTAL PSS:\s+(\d+)", result) or re.search(r"^\s*TOTAL\s+(\d+)", result, re.M)
    if total is None:
        raise RuntimeError(f"{device.serial}: missing TOTAL PSS")
    return {"pid": int(pid), "pss_kib": int(total[1])}


def ensure_home(device):
    # am start keeps the current Compose route when MainActivity is already on top,
    # so leave Chat/Create/Join explicitly before looking for root tabs.
    for _ in range(6):
        if device.has_label("Settings"):
            return
        if device.has_label("Back"):
            device.click("Back")
        else:
            device.key(4)
        time.sleep(0.5)
    if not device.has_label("Settings"):
        raise RuntimeError(f"{device.serial}: could not return to Home")


def observe_recent_room(device, role, expected):
    device.hide_keyboard()
    device.label("Recent rooms", scroll=True, attempts=16)
    role_label = "You were the host" if role == "host" else "You were a guest"

    def saved_identity(node):
        text = node.get("text", "")
        match = re.search(r"#([0-9a-f]{8})\b", text, re.I) if text.startswith(role_label) else None
        return room_identity_digest(match[1]) if match else None

    row = device.find(lambda node: saved_identity(node) == expected, "seeded recent room",
                      scroll=True, attempts=16)
    return saved_identity(row)


def check_upgraded_data(device, role, expected_room):
    device.launch()
    ensure_home(device)
    device.click("Settings")
    if preference_switch(device, "Pause in the background").get("checked") != "true":
        raise RuntimeError(f"{device.serial}: installed version lost the pause-in-background preference")
    device.click("Rooms")
    observed_room = observe_recent_room(device, role, expected_room)
    device.key(4)
    device.label("Return to room", "The room is open")
    return {
        "settings_reopened": True,
        "rooms_reopened": True,
        "setting": "pause_in_background=true",
        "recent_room_sha256": observed_room,
    }


def has_chat_composer(nodes):
    """A chat composer, not the Library search field or a room-code input."""
    return (any(node.get("class") == "android.widget.EditText" for node in nodes)
            and any((node.get("content-desc") or "") in
                    ("Send message", "Send", "Отправить сообщение", "Отправить")
                    or node.get("text") == "→" for node in nodes))


def reopen_chat_after_data_check(device, role):
    """Return to a chat composer from Home/Rooms/Settings or the player dock.

    One dump per action: every ``has_label`` call is a fresh dump, and the
    player controls auto-hide, so acting on stale bounds loses taps. A
    composer seen only inside the player dock is expanded to the full chat
    when its expand control is visible, but is accepted after a few tries
    because some callers only need a working composer.
    """
    dock_attempts = 0
    for attempt in range(25):
        nodes = device.window(compressed=False)
        actions = {value: node for node in nodes
                   for value in (node.get("text"), node.get("content-desc")) if value}
        player_visible = any((node.get("resource-id") or "").startswith("trainchat_video_frame_")
                             for node in nodes)
        if has_chat_composer(nodes) and not player_visible:
            return
        if "Library Search" in actions or "Add a movie" in actions:
            device.key(4)
            time.sleep(0.3)
            continue
        target = next((actions[label] for label in
                       ("Open full chat", "Open chat", "Expand chat") if label in actions), None)
        if target is not None:
            device.tap(target)
            time.sleep(0.4)
            continue
        if has_chat_composer(nodes):
            # Player dock composer: reveal controls, then expand next round.
            dock_attempts += 1
            if dock_attempts >= 4:
                return
            frame = next((node for node in nodes
                          if (node.get("resource-id") or "").startswith("trainchat_video_frame_")), None)
            if frame is not None:
                device.tap(frame)
                time.sleep(0.4)
                continue
        if "Return to room" in actions:
            device.tap(actions["Return to room"])
            time.sleep(0.7)
            continue
        if "Chat" in actions or "Чат" in actions:
            device.tap(actions["Chat"] if "Chat" in actions else actions["Чат"])
            time.sleep(0.4)
            continue
        if "Watch" in actions:
            device.tap(actions["Watch"])
            time.sleep(0.4)
            continue
        if "Open room" in actions:
            device.tap(actions["Open room"])
            time.sleep(0.4)
            continue
        if "Approve" in actions:
            device.tap(actions["Approve"])
            time.sleep(0.4)
            continue
        if player_visible:
            frame = next(node for node in nodes
                         if (node.get("resource-id") or "").startswith("trainchat_video_frame_"))
            device.tap(frame)
            time.sleep(0.4)
            continue
        # Return to room may sit above the scrolled Home list.
        if attempt % 6 == 5:
            try:
                node = device.find(
                    lambda node: node.get("text") == "Return to room"
                    or node.get("content-desc") == "Return to room",
                    "Return to room", attempts=3, scroll="older")
            except RuntimeError:
                pass
            else:
                device.tap(node)
                time.sleep(0.7)
                continue
        # Rooms and Settings have no visible Back label; the system Back key
        # returns to Home, where Return to room reconnects the session.
        device.key(4)
        time.sleep(0.3)
    if has_chat_composer(device.window(compressed=False)):
        return
    raise RuntimeError(f"{device.serial}: did not return to restored chat after Settings/Rooms ({role})")


def check_history(host, guest, photo):
    preserved = {}
    observations = {}
    for role, device in zip(("host", "guest"), (host, guest), strict=True):
        verified = set()
        markers = ["acceptance-before-upgrade-host", "acceptance-before-upgrade-guest"]
        for marker, direction in ((markers[0], "older"), (markers[1], True)):
            device.label(marker, scroll=direction)
            if sum(node.get("text") == marker for node in device.window()) != 1:
                raise RuntimeError(f"{device.serial}: duplicate {marker}")
        verified.add("text")
        observation = {
            "seeded_texts": markers,
        }
        if photo:
            device.label("acceptance-upgrade-photo", scroll=True)
            if sum(node.get("text") == "acceptance-upgrade-photo" for node in device.window()) != 1:
                raise RuntimeError(f"{device.serial}: duplicate upgrade photo caption")
            observation["attachment"] = observe_photo(device, "acceptance-upgrade-photo")
            device.find(lambda node: "\U0001F44D" in node.get("text", ""), "persisted reaction", scroll=True)
            verified.update(("photos", "reactions"))
            observation["reaction"] = True
        preserved[role] = verified
        observations[role] = observation
    return preserved, observations


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--host", required=True)
    parser.add_argument("--guest", required=True)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--baseline-code", type=int, default=37)
    parser.add_argument("--candidate-code", type=int, required=True)
    parser.add_argument("--first", choices=("host", "guest"))
    parser.add_argument("--legacy", action="store_true", help="upgrade both 2.3.3 peers together")
    parser.add_argument("--photo", type=Path, help="seed and verify photo, reaction, settings and recent rooms")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args(argv)
    started_at = datetime.now().astimezone().isoformat()
    report = {"schema": UPGRADE_SCHEMA, "started_at": started_at, "result": "failed",
              "error": "acceptance run did not finish"}
    # Replace any stale passing report immediately; SIGKILL/timeout cannot leave it behind.
    write_report(args.output, report)
    try:
        report["source_commit"] = resolve_source_commit()
    except ValueError as error:
        report["error"] = str(error)
        write_report(args.output, report)
        raise SystemExit(str(error))
    write_report(args.output, report)
    if args.host == args.guest or args.candidate_code <= args.baseline_code:
        parser.error("expected two distinct emulators and a higher candidate versionCode")
    if args.legacy == bool(args.first):
        parser.error("choose --first host/guest for compatible builds or --legacy for 2.3.3")
    host, guest = (Device(args.adb, serial) for serial in (args.host, args.guest))
    if {host.api, guest.api} != {31, 36}:
        parser.error("expected one API 31 emulator and one API 36 emulator")
    for device in (host, guest):
        if device.shell("pm", "path", PACKAGE, optional=True):
            parser.error(f"{device.serial} already contains {PACKAGE}; use a fresh emulator")
    report.update({
        "baseline": artifact(args.baseline), "candidate": artifact(args.candidate),
        "devices": {"host": {"serial": host.serial, "api": host.api},
                    "guest": {"serial": guest.serial, "api": guest.api}},
        "first_upgrade": args.first, "legacy_233": args.legacy,
        "candidate_code": args.candidate_code, "baseline_code": args.baseline_code,
        "preserved_data": [], "checks": [], "phases": {},
    })
    report.pop("error", None)
    write_report(args.output, report)

    def passed(check):
        report["checks"].append(check)
        print(check, flush=True)

    def installed(device, code, artifact_record):
        device.version_code(code)
        device.installed_sha256(artifact_record["sha256"])
        return {"installed_code": code, "installed_sha256": artifact_record["sha256"]}

    def record_phase(name, identities, *, data_items=None, exchanges=None,
                     observations=None, pids=None):
        roles = {}
        for role in ("host", "guest"):
            roles[role] = dict(identities[role])
            roles[role]["data_items"] = sorted((data_items or {}).get(role, set()))
            if observations is not None and role in observations:
                roles[role]["observations"] = observations[role]
            if pids is not None and role in pids:
                roles[role]["pid"] = pids[role]
        phase = {"roles": roles}
        if exchanges is not None:
            phase["exchanges"] = exchanges
        report["phases"][name] = phase

    def label_count(device, message):
        for _ in range(8):
            count = sum(node.get("text") == message for node in device.window())
            if count >= 1:
                time.sleep(0.3)
                return sum(node.get("text") == message for node in device.window())
            time.sleep(0.25)
        return 0

    def mixed_exchanges(identities):
        recorded = []
        for sender_role, sender, recipient_role, recipient, marker in (
            ("host", host, "guest", guest, "acceptance-mixed-host"),
            ("guest", guest, "host", host, "acceptance-mixed-guest"),
        ):
            exchange(sender, recipient, marker)
            marker_count = label_count(recipient, marker)
            if marker_count != 1:
                raise RuntimeError(
                    f"{recipient.serial}: mixed marker {marker} observed {marker_count} times",
                )
            recorded.append({
                "from": sender_role, "to": recipient_role, "marker": marker,
                "delivered": marker_count == 1,
                "recipient_marker_count": marker_count,
                "sender_code": identities[sender_role]["installed_code"],
                "sender_sha256": identities[sender_role]["installed_sha256"],
                "receiver_code": identities[recipient_role]["installed_code"],
                "receiver_sha256": identities[recipient_role]["installed_sha256"],
            })
        return recorded

    device_checks = {"host": set(), "guest": set()}

    def record_preserved(history_checks):
        for role in ("host", "guest"):
            device_checks[role].update(history_checks.get(role, set()))
        available = device_checks["host"] & device_checks["guest"]
        report["preserved_data"] = [kind for kind in data_kinds(True) if kind in available]
        report["per_device_checks"] = {role: sorted(device_checks[role]) for role in ("host", "guest")}

    def observe_phase(phase_name):
        data, history_observations = check_history(host, guest, args.photo)
        observations = {role: dict(history_observations[role]) for role in ("host", "guest")}
        for role, device in (("host", host), ("guest", guest)):
            observations[role].update(check_upgraded_data(device, role, report["seeded_room_sha256"]))
            observations[role]["phase"] = phase_name
            reopen_chat_after_data_check(device, role)
            data[role] = set(data[role]) | {"settings", "recent rooms"}
            print(f"{role}: reopened Settings and the seeded recent room, then returned to Chat", flush=True)
        pids = {role: pss(device)["pid"] for role, device in (("host", host), ("guest", guest))}
        return data, observations, pids

    try:
        for device in (host, guest):
            device.install(args.baseline)
            device.version_code(args.baseline_code)
            device.installed_sha256(report["baseline"]["sha256"])
            device.seed_permissions()
            device.launch()
            device.label("Watch together", "Смотреть вместе")
        if args.photo:
            seed_upgrade_data(host, guest, args.photo)
        report["seeded_room_sha256"] = connect(host, guest, legacy=args.legacy)
        exchange(host, guest, "acceptance-before-upgrade-host")
        exchange(guest, host, "acceptance-before-upgrade-guest")
        if args.photo:
            send_photo(host, guest, "acceptance-upgrade-photo", args.photo)
            guest.click("acceptance-upgrade-photo")
            if not guest.has_label("👍"):
                guest.long_press(guest.label("acceptance-upgrade-photo"))
            guest.click("👍")
            host.find(lambda node: "👍" in node.get("text", ""), "baseline reaction")
        # Force-stop bypasses Activity pause, so wait for both stores' normal debounce.
        time.sleep(5)
        passed("baseline: room created, camera denied, code accepted, approval and text in both directions")
        if args.legacy:
            for role, device in (("host", host), ("guest", guest)):
                device.stop()
                device.install(args.candidate, upgrade=True)
                if device.uses_ble():
                    device.seed_permissions()
                installed(device, args.candidate_code, report["candidate"])
            restore(host, guest, restart_host=True)
            phase_data, phase_observations, phase_pids = observe_phase("reopen")
            record_preserved(phase_data)
            exchange(host, guest, "acceptance-after-legacy-migration")
            identities = {role: installed(device, args.candidate_code, report["candidate"])
                          for role, device in (("host", host), ("guest", guest))}
            record_phase("reopen", identities, data_items=phase_data,
                         observations=phase_observations, pids=phase_pids)
            time.sleep(5)
            host.stop()
            guest.stop()
            restore(host, guest, restart_host=True)
            restart_data, restart_observations, restart_pids = observe_phase("restart")
            record_preserved(restart_data)
            identities = {role: installed(device, args.candidate_code, report["candidate"])
                          for role, device in (("host", host), ("guest", guest))}
            record_phase("restart", identities, data_items=restart_data,
                         observations=restart_observations, pids=restart_pids)
            passed("signed 2.3.3 migration: restored the original room and exchanged new text")
            report["result"] = "passed"
            return
        if args.first == "host":
            guest.stop()
            host.install(args.candidate, upgrade=True)
            if host.uses_ble():
                host.seed_permissions()
            host.version_code(args.candidate_code)
            host.installed_sha256(report["candidate"]["sha256"])
            restore(host, guest, restart_host=True)
            upgraded, other = host, guest
            other_role = "guest"
        else:
            guest.install(args.candidate, upgrade=True)
            if guest.uses_ble():
                guest.seed_permissions()
            guest.version_code(args.candidate_code)
            guest.installed_sha256(report["candidate"]["sha256"])
            restore(host, guest, restart_host=False)
            upgraded, other = guest, host
            other_role = "host"
        # Assert installed identities at exchange time on both mixed-version peers.
        mixed_identities = {
            "host": installed(host, args.candidate_code if upgraded is host else args.baseline_code,
                              report["candidate"] if upgraded is host else report["baseline"]),
            "guest": installed(guest, args.candidate_code if upgraded is guest else args.baseline_code,
                               report["candidate"] if upgraded is guest else report["baseline"]),
        }
        mixed_data, _ = check_history(host, guest, args.photo)
        record_preserved(mixed_data)
        mixed = mixed_exchanges(mixed_identities)
        record_phase("mixed", mixed_identities, exchanges=mixed)
        passed("signed upgrade: previous chat restored and mixed versions exchanged text in both directions")
        time.sleep(5)
        host.stop()
        guest.stop()
        # A mixed-phase check alone leaves the second upgraded device unverified.
        other.install(args.candidate, upgrade=True)
        if other.uses_ble():
            other.seed_permissions()
        installed(other, args.candidate_code, report["candidate"])
        restore(host, guest, restart_host=True)
        for role, device in (("host", host), ("guest", guest)):
            installed(device, args.candidate_code, report["candidate"])
        reopen_data, reopen_observations, reopen_pids = observe_phase("reopen")
        record_preserved(reopen_data)
        identities = {role: installed(device, args.candidate_code, report["candidate"])
                      for role, device in (("host", host), ("guest", guest))}
        record_phase("reopen", identities, data_items=reopen_data,
                     observations=reopen_observations, pids=reopen_pids)
        time.sleep(5)
        host.stop()
        guest.stop()
        restore(host, guest, restart_host=True)
        restart_data, restart_observations, restart_pids = observe_phase("restart")
        record_preserved(restart_data)
        identities = {role: installed(device, args.candidate_code, report["candidate"])
                      for role, device in (("host", host), ("guest", guest))}
        record_phase("restart", identities, data_items=restart_data,
                     observations=restart_observations, pids=restart_pids)
        for device in (host, guest):
            device.label("acceptance-mixed-host")
            device.label("acceptance-mixed-guest")
        exchange(host, guest, "acceptance-after-process-death")
        passed("process death: active chat restored via Return to room on both candidate installations")
        report["result"] = "passed"
    except (RuntimeError, ReportError, subprocess.TimeoutExpired) as error:
        report["error"] = "ADB timed out" if isinstance(error, subprocess.TimeoutExpired) else str(error)
        raise SystemExit(report["error"])
    finally:
        if report.get("result") != "passed" and not report.get("error"):
            report["error"] = "acceptance run did not finish"
        write_report(args.output, report)


def data_kinds(photo):
    return ["text", "photos", "reactions", "settings", "recent rooms"] if photo else ["text"]


if __name__ == "__main__":
    main()
