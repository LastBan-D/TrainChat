"""Disposable Linux CI runner for two real Android Bluetooth stacks."""
import concurrent.futures
import hashlib
import json
import math
import statistics
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess as sp
import time
import xml.etree.ElementTree as ET

PORTS = {"host": 5554, "guest": 5556}
PACKAGE = "dev.trainchat.debug"
API = {role: int(os.getenv(role.upper() + "_API", "36")) for role in PORTS}
IMAGES = {role: f"system-images;android-{api};google_apis;x86_64" for role, api in API.items()}
EXTENDED = all(api == 36 for api in API.values())
APK = Path("app/build/outputs/apk")
DEBUG = APK / "debug/app-debug.apk"
TEST = APK / "androidTest/debug/app-debug-androidTest.apk"
OUT = Path("ble-results")
EVENT = re.compile(r"feature|BLUETOOTH_(?:SCAN|CONNECT|ADVERTISE)|manager|adapter|enabled|"
                   r"advertising_support|advertiser|scanner|ready|advertise|published|scan|matched|"
                   r"socket_open|socket_bonded|request_ok|response_ok|wait_ack|wait_peer_close|"
                   r"dynamic_psm|bond_request|bonded|connect|pair_dialog|pair_notification|startup|room_ready|"
                   r"open_player|open_retry|warning_visible|chat_paused|chat_interrupted|chat_playing|player_return|media_pause|aborted|revoke_ready|peer_lost|"
                   r"sending_drop|sent_drop|waiting_radio|returning|foreground|radio_disabled|radio_enabled|radio_drop_ok|observed_(?:Hosting|Failed|Reconnecting|Searching|Idle|RoomClosed)|"
                   r"terminal_denied|terminal_off|listener_closed|cancel_ok|history_ready|rejected|"
                   r"history_loaded|history_connected|screen_off|quick_reply|remote_reply|history_ok|"
                   r"timing_(?:peer_queue|encode|seal|socket_queue|socket_write|frame_header|socket_read|open|decode|bulk_receipt|sign|history_commit)_\d+_\d+|"
                   r"partial_photo|photo_rejoined|media_mismatch|load_play|load_seek|load_pause|load_final_ok|"
                   r"text_(?:sent|received)_\d+|drop|lost|restored|mutations_ok|prepare|media_match|clock_samples_\d+|"
                   r"(?:begin|video_ok)_(?:eco|normal)|photo_(?:start|ok)_\d+|photo_(?:rtt|bytes)_\d+_\d+|"
                   r"photo_case_(?:rtt|bytes)_(?:eco|normal)(?:load|multi[ab]|bidi[ab])_\d+_\d+|"
                   r"(?:sent|applied|roundtrip|clock_bound|active)_(?:eco|normal|ecoload|normalload|ecomulti|normalmulti|ecobidi|normalbidi)_(?:play|pause|forward|back|resume|guestpause|text)_-?\d+|"
                   r"seek_observed_\d+_\d+_\d+|"
                   r"position_(?:eco|normal)_\d+_\d+_\d+_[01]|"
                   r"cycle_(?:(?:host|guest)_(?:pause|play)_(?:eco|normal)_\d+_-?\d+|ok_(?:eco|normal)_\d+)|"
                   r"unstable_(?:eco|normal)|(?:stable|seeks|speeds|drift)_(?:eco|normal)_\d+|"
                   r"approval|join|connected|batch_received|reply_received|chat_ok|closed|"
                   r"media_prepare_begin|media_local_ready|media_peer_ready|screens_prepare_mismatch|screens_mismatch_barrier|"
                   r"(?:advertise|scan)_error_\d+|listen|accept|paired_click|discover_connect|socket|verified|done")


def run(*cmd, timeout=60, check=True, data=None):
    return sp.run(cmd, input=data, capture_output=True, timeout=timeout, check=check,
                  text=True, errors="replace").stdout.strip()


def adb(role, *cmd, **kwargs):
    return run("adb", "-s", f"emulator-{PORTS[role]}", *cmd, **kwargs)


def calibrate_clocks():
    """Independent ADB /proc/uptime (CLOCK_BOOTTIME) midpoint samples."""
    result = {}
    for role in PORTS:
        samples = []
        try:
            for _ in range(8):
                begin = time.monotonic_ns() / 1e6
                uptime_ms = float(adb(role, "shell", "cat", "/proc/uptime").split()[0]) * 1000
                end = time.monotonic_ns() / 1e6
                # Linux prints uptime to centisecond resolution, truncated.
                samples.append({"offset_ms": (begin + end) / 2 - uptime_ms - 5,
                                "bound_ms": (end - begin) / 2 + 5,
                                "rtt_ms": end - begin})
            result[role] = {"samples": samples, "best": min(samples, key=lambda sample: sample["rtt_ms"])}
        except (sp.SubprocessError, ValueError, IndexError) as failure:
            result[role] = {"samples": samples, "error": type(failure).__name__}
    return result


def revision(folder):
    props = (folder / "source.properties").read_text()
    match = re.search(r"Pkg.Revision\s*=\s*([\d.]+)", props)
    return match[1] if match else "unknown"


def boot(role, processes, emulator):
    name = "ble_" + role
    port = str(PORTS[role])
    if adb(role, "get-state", check=False) == "device":
        raise RuntimeError("occupied")
    run("avdmanager", "create", "avd", "-n", name, "-k", IMAGES[role], data="no\n")
    proc = sp.Popen([emulator, "-avd", name, "-port", port, "-memory", "2048",
                     "-cores", "2", "-accel", "on", "-no-window", "-no-snapshot",
                     "-gpu", "swiftshader", "-no-boot-anim"], stdout=sp.DEVNULL, stderr=sp.DEVNULL)
    processes[role] = proc
    deadline = time.monotonic() + 300
    while proc.poll() is None and time.monotonic() < deadline:
        if adb(role, "shell", "getprop", "sys.boot_completed", check=False, timeout=15) == "1":
            break
        time.sleep(3)
    else:
        raise RuntimeError("boot")
    if adb(role, "shell", "getprop", "ro.build.version.sdk") != str(API[role]):
        raise RuntimeError("image")
    for setting in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        adb(role, "shell", "settings", "put", "global", setting, "0")
    for apk in (DEBUG, TEST):
        if "Success" not in adb(role, "install", "-r", str(apk), timeout=90):
            raise RuntimeError("install")
    for service in ("wifi disable", "data disable", "bluetooth enable"):
        adb(role, "shell", "svc", *service.split())
    for permission in ("SCAN", "CONNECT", "ADVERTISE"):
        adb(role, "shell", "pm", "grant", PACKAGE, "android.permission.BLUETOOTH_" + permission)
    adb(role, "shell", "wm", "dismiss-keyguard")
    adb(role, "shell", "svc", "power", "stayon", "true")


def events(role):
    log = adb(role, "logcat", "-d", "-v", "raw", "-s", "TrainChatPair:I", timeout=10)
    return [s for s in log.splitlines() if EVENT.fullmatch(s)]


def passed(output, steps, required):
    return (len(re.findall(r"^OK \(1 test\)\s*$", output, re.M)) == 1
            and not re.search(r"FAILURES|INSTRUMENTATION_FAILED|Process crashed|^I$", output, re.M)
            and "ready" in steps and required in steps and steps[-1:] == ["done"])


def instrument(role, phase, marker):
    result = adb(role, "shell", "am", "instrument", "-w", "-e", "bleRole", role,
                 "-e", "extended", "yes" if EXTENDED else "no", "-e", "blePhase", phase, "-e", "marker", marker,
                 "-e", "class", "dev.trainchat.net.BlePairTest",
                 PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner", timeout=625 if phase in ("room", "cold") else 105)
    if "read failed" in result and "BluetoothSocket.connect(" in result:
        return result, "BluetoothSocket.connect: read failed"
    for reason in ("ForegroundServiceDidNotStartInTimeException", "CannotPostForegroundServiceNotificationException",
                   "BLE discovery timeout", "BLE connection timeout", "BLE scan failed",
                   "socket closed", "Connection refused", "read failed", "Permission Denial"):
        if reason in result:
            return result, reason
    location = re.search(r"(BlePair(?:Room|Media|Test|Socket|Lifecycle|Playback)\.kt:\d+)", result)
    if location:
        error = re.search(r"\b([A-Za-z]{1,48}(?:Exception|Error))\b", result)
        return result, (error[1] if error else "instrumentation") + " " + location[1]
    error = re.search(r"\b(\w{1,50}(?:Exception|Error))\b", result)
    return result, error.group(1) if error else None


def transfer_code():
    # Keep the encoded manual entry in memory and private debug app storage only.
    code = adb("host", "exec-out", "run-as", PACKAGE, "cat", "files/pair-code")
    if not code or len(code) > 4096 or "\n" in code:
        raise RuntimeError("invalid code file")
    adb("guest", "shell", "-T", "run-as", PACKAGE, "sh", "-c",
        "'cat > files/pair-code'", data=code)
    adb("host", "shell", "run-as", PACKAGE, "rm", "files/pair-code")


LIFECYCLE = {"screens": "media_pause", "revoke": "peer_lost", "history": "history_ok",
             "denied": "terminal_denied", "off": "terminal_off", "cancel": "cancel_ok",
             "pending": "aborted", "reject": "rejected", "guestOff": "radio_drop_ok", "hostOff": "radio_drop_ok"}


def configure(role, phase):
    if phase in LIFECYCLE:
        adb(role, "shell", "am", "force-stop", PACKAGE)
    if phase == "denied":
        adb(role, "shell", "pm", "revoke", PACKAGE, "android.permission.BLUETOOTH_SCAN")
    if phase == "off":
        for permission in ("SCAN", "CONNECT", "ADVERTISE"):
            adb(role, "shell", "pm", "grant", PACKAGE, "android.permission.BLUETOOTH_" + permission)
        adb(role, "shell", "svc", "bluetooth", "disable")
        time.sleep(3)
    if phase in LIFECYCLE and phase not in ("denied", "off"):
        adb(role, "shell", "svc", "bluetooth", "enable")
        if phase in ("cancel", "hostOff"):
            time.sleep(5)
    if phase in ("screens", "history"):
        adb(role, "shell", "input", "keyevent", "KEYCODE_WAKEUP")
        adb(role, "shell", "wm", "dismiss-keyguard")
        adb(role, "shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")


def revoke_active(guest, marker, record):
    deadline = time.monotonic() + 50
    while not all("revoke_ready" in events(role) for role in PORTS):
        if guest.done():
            _, error = guest.result()
            record["errors"] = {"guest": error or "ended before revoke"}
            return False
        if time.monotonic() > deadline:
            record["errors"] = {"guest": "revoke readiness timeout"}
            return False
        time.sleep(0.5)
    pid = adb("guest", "shell", "pidof", PACKAGE)
    if not pid:
        return False
    record["before_revoke"] = events("guest")
    adb("guest", "shell", "pm", "revoke", PACKAGE, "android.permission.BLUETOOTH_SCAN")
    try:
        try:
            guest.result(timeout=20)
        except sp.CalledProcessError:
            # Android can kill the runner as part of revocation, so require independent evidence.
            pass
        if pid in adb("guest", "shell", "pidof", PACKAGE, check=False).split():
            return False
        record["process_ended"] = True
        adb("guest", "logcat", "-c")
        output, error = instrument("guest", "denied", marker)
        if not passed(output, events("guest"), "terminal_denied"):
            record["errors"] = {"guest": error or "denial not observed"}
            return False
        return True
    finally:
        for permission in ("SCAN", "CONNECT", "ADVERTISE"):
            adb("guest", "shell", "pm", "grant", PACKAGE, "android.permission.BLUETOOTH_" + permission)


def stack_snapshot(role):
    # Keep counters only. The source buffers may include radio addresses.
    state = adb(role, "shell", "dumpsys", "bluetooth_manager", check=False)
    logs = adb(role, "logcat", "-d", "-v", "raw", "-s", "BluetoothLeScanner", "BluetoothManagerService",
               "BluetoothAdapter", check=False)
    return {"enabled": bool(re.search(r"enabled:\s*true", state, re.I)),
            "scanner_registration_failures": len(re.findall(r"onScannerRegistered.*status=[1-9]", logs)),
            "service_disconnects": len(re.findall(r"service disconnected|service died", logs, re.I)),
            "stack_crashes": len(re.findall(r"Bluetooth crashed|crash detected", logs, re.I))}


def pair(phase, record, marker):
    for role in PORTS:
        configure(role, phase)
        if phase in ("first", "second", "room"):
            # API 31 can restart its adapter after pairing. Record a disabled snapshot.
            if adb(role, "shell", "settings", "get", "global", "bluetooth_on") == "0":
                record[role + "_radio_before"] = "off"
                adb(role, "shell", "svc", "bluetooth", "enable")
        if phase == "first":
            adb(role, "shell", "input", "keyevent", "KEYCODE_HOME")
        if phase == "raw" and API["host"] == 31:
            adb(role, "shell", "am", "start", "-W", "-a", "android.settings.BLUETOOTH_SETTINGS")
        adb(role, "logcat", "-c")
    discovery = phase == "discovery"
    ready = {"discovery": "published", "room": "room_ready", "cold": "room_ready"}.get(phase, "accept")
    if phase in LIFECYCLE:
        ready = "ready" if phase in ("denied", "off", "cancel") else "history_ready"
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        host = pool.submit(instrument, "host", phase, marker)
        deadline = time.monotonic() + 30
        while ready not in events("host"):
            if host.done() or time.monotonic() > deadline:
                _, record["error"] = host.result()
                return False
            time.sleep(0.5)
        try:
            if phase in ("room", "cold"):
                transfer_code()
            guest = pool.submit(instrument, "guest", phase, marker)
            if phase == "revoke":
                verified = revoke_active(guest, marker, record)
                output, error = host.result()
                if not passed(output, events("host"), "peer_lost"):
                    record.setdefault("errors", {})["host"] = error or "guest loss not observed"
                    return False
                return verified
            guest.result()
        finally:
            if discovery:
                adb("host", "shell", "run-as", PACKAGE, "touch", "files/probe-release")
        errors = {}
        for role, task in (("host", host), ("guest", guest)):
            output, error = task.result()
            required = ("published" if role == "host" else "matched") if discovery else "verified"
            if phase in ("room", "cold"):
                required = "closed"
            required = LIFECYCLE.get(phase, required)
            if not passed(output, events(role), required):
                errors[role] = error or "missing evidence"
        if errors:
            record["errors"] = errors
            return False
    return True


def movie(record):
    record["fixture"] = "ffmpeg"
    path = OUT.parent / "pair.mp4"
    run("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=480x270:rate=24",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100", "-t", "90",
        "-c:v", "libx264", "-preset", "ultrafast", "-crf", "31", "-pix_fmt", "yuv420p",
        "-c:a", "aac", "-b:a", "64k", "-movflags", "+faststart", "-y", str(path), timeout=120)
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    for role in PORTS:
        remote = "/data/local/tmp/pair.mp4"
        record["fixture"] = role + " push"
        adb(role, "push", str(path), remote)
        record["fixture"] = role + " private directory"
        adb(role, "shell", "run-as", PACKAGE, "mkdir", "-p", "files")
        record["fixture"] = role + " private copy"
        adb(role, "shell", f"cat {remote} | run-as {PACKAGE} sh -c 'cat > files/pair.mp4'")
        record["fixture"] = role + " checksum"
        if adb(role, "shell", "run-as", PACKAGE, "sha256sum", "files/pair.mp4").split()[0] != digest:
            raise RuntimeError("movie checksum")
    record["fixture"] = "PASS"
    return digest


def distribution(values):
    return {"n": len(values), "median": statistics.median(values),
            "p90": sorted(values)[math.ceil(len(values) * .90) - 1],
            "p95": sorted(values)[math.ceil(len(values) * .95) - 1], "max": max(values)}


def simultaneous_positions(record, mode):
    calibration = record.get("clock_calibration", {})
    try:
        before = {role: calibration["before"][role]["best"] for role in PORTS}
    except KeyError:
        return None
    samples = {}
    for role in PORTS:
        points = []
        for event in record[role]:
            prefix = f"position_{mode}_"
            if event.startswith(prefix):
                uptime, position, speed, playing = map(int, event[len(prefix):].split("_"))
                if playing:
                    points.append((uptime + before[role]["offset_ms"], position, speed / 1000))
        samples[role] = points
    differences = []
    time_gaps = []
    for guest_time, guest_pos, _ in samples["guest"]:
        if not samples["host"]:
            break
        host_time, host_pos, host_speed = min(samples["host"], key=lambda point: abs(point[0] - guest_time))
        gap = guest_time - host_time
        if abs(gap) <= 75:
            differences.append(guest_pos - (host_pos + gap * host_speed))
            time_gaps.append(abs(gap))
    validity = "no_post_calibration"
    try:
        after = {role: calibration["after"][role]["best"] for role in PORTS}
        validity = "consistent" if all(
            abs(after[role]["offset_ms"] - before[role]["offset_ms"])
                <= after[role]["bound_ms"] + before[role]["bound_ms"] for role in PORTS
        ) else "clock_alignment_changed"
    except KeyError:
        pass
    return {"clock_validity": validity,
            "alignment_bound_ms": sum(before[role]["bound_ms"] for role in PORTS) + 2,
            "eligible_samples": {role: len(samples[role]) for role in PORTS},
            "matched": len(differences),
            "signed_error_ms": distribution(differences) if differences else None,
            "absolute_error_ms": distribution([abs(value) for value in differences]) if differences else None,
            "sample_gap_ms": distribution(time_gaps) if time_gaps else None}


def metrics(record):
    result = {}
    for role in PORTS:
        timings = {}
        for event in record[role]:
            if event.startswith("timing_"):
                phase, size, duration = event.removeprefix("timing_").rsplit("_", 2)
                category = "large_frame" if int(size) >= 4000 else "small_or_unsized"
                timings.setdefault(f"{phase}_{category}", []).append(int(duration))
        if timings:
            result[f"{role}_frame_timing_us"] = {key: distribution(values) for key, values in timings.items()}
    sent = [int(x.split("_")[-1]) for x in record["host"] if x.startswith("text_sent_")]
    received = [int(x.split("_")[-1]) for x in record["guest"] if x.startswith("text_received_")]
    if len(sent) == len(received) == 1:
        result["text_under_load_ms"] = received[0] - sent[0]
    for mode in ("eco", "normal", "ecoload", "normalload", "ecomulti", "normalmulti", "ecobidi", "normalbidi"):
        drift = [int(x.split("_")[-1]) for x in record["guest"] if x.startswith(f"drift_{mode}_")]
        if drift:
            result[mode + "_anchor_error_ms"] = distribution(drift)
            stable = [int(x.split("_")[-1]) for x in record["guest"] if x.startswith(f"stable_{mode}_")]
            result[mode + "_three_below_90_ms"] = stable[0] if stable else None
        stamps = {}
        for role in PORTS:
            for event in record[role]:
                for kind in ("sent", "applied", "clock_bound", "roundtrip", "active"):
                    prefix = f"{kind}_{mode}_"
                    if event.startswith(prefix):
                        command, stamp = event[len(prefix):].rsplit("_", 1)
                        stamps.setdefault(command, {})[kind] = int(stamp)
        delays = {key: pair["applied"] - pair["sent"] for key, pair in stamps.items()
                  if "applied" in pair and "sent" in pair}
        if stamps:
            result[mode + "_unconfirmed_commands"] = sorted(
                key for key, pair in stamps.items() if "sent" in pair and "applied" not in pair
            )
        if delays:
            controls = [delay for key, delay in delays.items() if key != "text"]
            if controls:
                result[mode + "_control_latency_ms"] = distribution(controls)
            if "text" in delays:
                result[mode + "_text_latency_ms"] = delays["text"]
            result[mode + "_command_ms"] = delays
            result[mode + "_latency_ms"] = distribution(list(delays.values()))
            evidence = {}
            for command, delay in delays.items():
                pair = stamps[command]
                bound = pair.get("clock_bound", -1)
                # Retain negative values. A clock bound is not a confidence
                # interval; it assumes stable monotonic clocks between probes.
                validity = ("unknown" if bound < 0 else
                            "incompatible" if delay < -bound else
                            "within_clock_bound" if delay <= bound else "resolved")
                evidence[command] = {"estimate_ms": delay, "clock_bound_ms": bound if bound >= 0 else None,
                                     "validity": validity, "ack_roundtrip_ms": pair.get("roundtrip"),
                                     "photo_active_at_send": pair.get("active")}
            result[mode + "_command_evidence"] = evidence
    photos = {}
    for role in PORTS:
        for event in record[role]:
            if event.startswith("photo_case_"):
                kind, label, side, value = event.removeprefix("photo_case_").split("_")
                item = photos.setdefault(label, {"side": int(side)})
                item[kind] = int(value)
                if kind == "rtt":
                    item["sender"] = role
    if photos:
        result["photo_cases"] = photos
    for mode in ("eco", "normal"):
        direct = simultaneous_positions(record, mode)
        if direct:
            result[mode + "_simultaneous_positions"] = direct
        cycles = []
        for index, gap in enumerate((50, 100, 300, 1000, 5000)):
            label = f"{mode}_{index}"
            stamps = {}
            for role in PORTS:
                for action in ("pause", "play"):
                    prefix = f"cycle_{role}_{action}_{label}_"
                    value = next((int(event[len(prefix):]) for event in record[role]
                                  if event.startswith(prefix)), None)
                    if value is not None:
                        stamps[role + "_" + action] = value
            if stamps:
                cycles.append({
                    "requested_host_gap_ms": gap,
                    "host_gap_ms": stamps["host_play"] - stamps["host_pause"]
                    if "host_play" in stamps and "host_pause" in stamps else None,
                    "guest_pause_to_play_ms": stamps["guest_play"] - stamps["guest_pause"]
                    if "guest_play" in stamps and "guest_pause" in stamps else None,
                    "confirmed": all(f"cycle_ok_{label}" in record[role] for role in PORTS),
                })
        if cycles:
            result[mode + "_pause_cycles"] = cycles
    return result


def junit(phases):
    statuses = [item["status"] for item in phases.values()]
    suite = ET.Element("testsuite", name="TrainChat.BLE", tests=str(len(phases)),
                       failures=str(statuses.count("FAIL")), errors=str(statuses.count("BLOCKED")),
                       skipped=str(statuses.count("NOT RUN")))
    for name, item in phases.items():
        case = ET.SubElement(suite, "testcase", name=name, time=str(item.get("seconds", 0)))
        kind = {"FAIL": "failure", "BLOCKED": "error", "NOT RUN": "skipped"}.get(item["status"])
        if kind:
            ET.SubElement(case, kind, message=str(item.get("errors", item["status"])))
    return ET.ElementTree(suite)


def report(info):
    OUT.mkdir(exist_ok=True)
    (OUT / "report.json").write_text(json.dumps(info, indent=2))
    junit(info["phases"]).write(OUT / "junit.xml", encoding="utf-8", xml_declaration=True)
    lines = ["## TrainChat BLE · API %s ↔ %s" % tuple(API.values()), "",
             "| Stage | Result | Seconds | Host last event | Guest last event |",
             "| --- | --- | ---: | --- | --- |"]
    for phase, item in info["phases"].items():
        last = [(item.get(role) or ["—"])[-1] for role in PORTS]
        lines.append(f"| {phase} | {item['status']} | {item.get('seconds', '—')} | {last[0]} | {last[1]} |")
    lines.append("")
    for key, value in info.items():
        if key != "phases":
            lines.append(f"- {key} {json.dumps(value)}")
    print("- phases " + json.dumps(info["phases"]), flush=True)
    summary = "\n".join(lines) + "\n"
    (OUT / "report.md").write_text(summary)
    print(summary, flush=True)
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as stream:
            stream.write(summary)


def main():
    processes = {}
    names = ["discovery", "raw", "first", "second", "room"]
    if API["host"] == 36:
        names.insert(1, "cold")
    if EXTENDED:
        names.extend(LIFECYCLE)
    phases = {name: {"status": "NOT RUN"} for name in names}
    info = {"sha": os.getenv("GITHUB_SHA"), "image": IMAGES, "phases": phases, "setup": "BLOCKED"}
    marker = secrets.token_hex(12)
    start = time.monotonic()
    try:
        sdk = Path(os.environ["ANDROID_HOME"])
        emulator = sdk / "emulator/emulator"
        info["apk"] = hashlib.sha256(DEBUG.read_bytes()).hexdigest()
        info["freeMiB"] = shutil.disk_usage(".").free // 2**20
        info["ramKiB"] = int(Path("/proc/meminfo").read_text().split()[1])
        info["emulator"] = revision(emulator.parent)
        info["revision"] = {r: revision(sdk / path.replace(";", "/")) for r, path in IMAGES.items()}
        version = run(sdk / "emulator/netsimd", "--version", check=False)
        found = re.search(r"Netsim version: ([0-9.+P]+)", version)
        info["netsim"] = found[1] if found else "unknown"
        for role in PORTS:
            info["setup"] = "boot " + role
            boot(role, processes, emulator)
        info["netsimProcesses"] = run("pgrep", "-xc", "netsimd", check=False)
        info["setup"] = "PASS"
        for phase, record in phases.items():
            if phase in ("screens", "guestOff", "hostOff", "revoke", "history") and phases["room"]["status"] != "PASS":
                record["prerequisite"] = "missing persisted round trip"
                continue
            if phase in ("raw", "first", "second", "room"):
                # Give the Bluetooth service time to finish the previous process teardown.
                time.sleep(10 if API["guest"] == 31 else 3)
            before = time.monotonic()
            record["status"] = "BLOCKED"
            if phase == "room" and EXTENDED:
                try:
                    info["movie"] = movie(record)
                    record["clock_calibration"] = {"before": calibrate_clocks()}
                except (sp.SubprocessError, RuntimeError, IndexError) as failure:
                    record["failure"] = type(failure).__name__
                    continue
            try:
                ok = pair(phase, record, secrets.token_hex(12) if phase == "cold" else marker)
            finally:
                for role in PORTS:
                    record[role] = events(role)
                if phase == "room" and EXTENDED:
                    if "clock_calibration" in record:
                        record["clock_calibration"]["after"] = calibrate_clocks()
                    info["metrics"] = metrics(record)
                record["seconds"] = round(time.monotonic() - before, 2)
            if not ok:
                record["status"] = "FAIL" if all("ready" in record[r] for r in PORTS) else "BLOCKED"
                record["stack"] = {role: stack_snapshot(role) for role in PORTS}
                if phase == "discovery":
                    break
                if phase == "raw":
                    if "scan_error_2" not in record["guest"] or phases.get("cold", {}).get("status") != "PASS":
                        break
                    # Independent diagnostic only. The raw failure still fails this job.
                    record["guest_reset_before_first"] = True
                    adb("guest", "shell", "svc", "bluetooth", "disable")
                    time.sleep(4)
                    adb("guest", "shell", "svc", "bluetooth", "enable")
            else:
                record["status"] = "PASS"
        return int(any(r["status"] != "PASS" for r in phases.values()))
    except (OSError, sp.SubprocessError, RuntimeError, KeyError, TypeError, IndexError) as exc:
        info["failure"] = type(exc).__name__
        if isinstance(exc, sp.SubprocessError) and hasattr(exc, "cmd"):
            info["tool"] = Path(exc.cmd[0]).name
            info["exit"] = getattr(exc, "returncode", None)
            if info["tool"] == "adb":
                info["operation"] = exc.cmd[3:4]
        if isinstance(exc, RuntimeError):
            info["reason"] = str(exc)
        if info["setup"] != "PASS":
            info["stage"] = info["setup"]
            info["setup"] = "BLOCKED"
        info["processExit"] = {role: proc.poll() for role, proc in processes.items()}
        return 1
    finally:
        for role, proc in processes.items():
            if proc.poll() is None:
                try:
                    adb(role, "emu", "kill", timeout=5, check=False)
                    proc.wait(timeout=12)
                except (sp.TimeoutExpired, OSError):
                    proc.kill()
                    proc.wait(timeout=5)
        info["seconds"] = round(time.monotonic() - start, 2)
        report(info)


if __name__ == "__main__":
    raise SystemExit(main())
