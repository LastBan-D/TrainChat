"""Calibrate and measure TrainChat on two running Android emulators."""

import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import time
from contextlib import ExitStack


ROOT = Path(__file__).resolve().parents[2]
APP_ID = "dev.trainchat.debug"
TEST_RUNNER = f"{APP_ID}.test/androidx.test.runner.AndroidJUnitRunner"
ROLES = ("host", "guest")


def adb_path():
    executable = "adb.exe" if os.name == "nt" else "adb"
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(variable)
        if sdk:
            candidate = Path(sdk) / "platform-tools" / executable
            if candidate.is_file():
                return candidate
    return shutil.which(executable) or executable


ADB = adb_path()


def adb(serial, *args, check=True):
    return subprocess.run(
        [ADB, "-s", serial, *args], capture_output=True, check=check, timeout=60
    ).stdout


def read(serial, name):
    return adb(serial, "shell", "run-as", APP_ID, "cat", f"files/probe-{name}", check=False)


def write(serial, name, value):
    command = f"printf %s {shlex.quote(value)} > files/probe-{name}"
    adb(serial, "shell", f"run-as {APP_ID} sh -c {shlex.quote(command)}")


def wait_for(action, description):
    deadline = time.monotonic() + 55
    while time.monotonic() < deadline:
        if result := action():
            return result
        time.sleep(0.2)
    raise RuntimeError(description)


def align_clock(serial):
    attempts = []
    for _ in range(12):
        begin = time.monotonic_ns()
        uptime_ns = round(float(adb(serial, "shell", "cat", "/proc/uptime").split()[0]) * 1e9)
        end = time.monotonic_ns()
        attempts.append({"rtt_ns": end - begin, "offset_ns": (begin + end) // 2 - uptime_ns - 5_000_000})
    return sorted(attempts, key=lambda attempt: attempt["rtt_ns"])


def instrument(stack, serial, directory, role, mode, method, seek_threshold=None):
    path = directory / f"{role}-{method}.log"
    log = stack.enter_context(path.open("wb"))
    command = [ADB, "-s", serial, "shell", "am", "instrument", "-w", "-e", "class",
         f"dev.trainchat.PlaybackProbe#{method}", "-e", "role", role, "-e", "power_saving",
         str(mode == "power-saving").lower()]
    if seek_threshold is not None:
        command.extend(["-e", "seek_threshold_ms", str(seek_threshold)])
    command.append(TEST_RUNNER)
    process = stack.enter_context(subprocess.Popen(
        command,
        stdout=log, stderr=log,
    ))
    stack.callback(stop_pending, process)
    return process, path


def stop_pending(process):
    if process.poll() is None:
        process.kill()


def check_instrumentation(result):
    process, log = result
    if process.wait(timeout=55) or "OK (1 test)" not in log.read_text(errors="replace"):
        raise RuntimeError(f"Instrumentation failed. See {log}")


def export_trace(directory, clocks, api_levels):
    rows = []
    start = None
    for role in ROLES:
        offset = clocks[role][0]["offset_ns"]
        for line in (directory / f"{role}.tsv").read_text().splitlines():
            stamp, position, *fields = line.split("\t")
            timestamp = int(stamp) + offset
            device = f"{role}_api{api_levels[role]}"
            if position == "event":
                event = fields[0]
                rows.append((timestamp, device, event, "", "", "", "", ""))
                if role == "host" and event == "play":
                    start = timestamp
            else:
                state, playing, speed, connection = fields
                rows.append((timestamp, device, "sample", position, state, int(playing == "true"), speed, connection))
    if start is None:
        raise RuntimeError("Host play event is missing")
    with (directory / "playback.tsv").open("w", encoding="utf-8", newline="") as output:
        writer = csv.writer(output, delimiter="\t")
        writer.writerow(("time_from_host_play_ms", "device", "event", "position_ms",
                         "player_state", "is_playing", "speed", "connection"))
        for timestamp, *fields in sorted(rows):
            writer.writerow((round((timestamp - start) / 1e6), *fields))


def run(args):
    directory = args.output.resolve()
    directory.mkdir(parents=True, exist_ok=True)
    serials = dict(zip(ROLES, (args.host, args.guest)))
    apks = ROOT / "app/build/outputs/apk"
    app = apks / "debug/app-debug.apk"
    tests = apks / "androidTest/debug/app-debug-androidTest.apk"
    api_levels = {}
    for role, serial in serials.items():
        api_levels[role] = adb(serial, "shell", "getprop", "ro.build.version.sdk").decode().strip()
        for apk in (app, tests):
            adb(serial, "install", "-r", str(apk))
        adb(serial, "shell", "input keyevent KEYCODE_WAKEUP")
        adb(serial, "shell", "wm dismiss-keyguard")
        adb(serial, "shell", "pm", "grant", APP_ID, "android.permission.POST_NOTIFICATIONS", check=False)
        adb(serial, "shell", "run-as", APP_ID, "mkdir", "-p", "files")
        adb(serial, "shell", f"run-as {APP_ID} rm -f files/probe-ready files/probe-play "
            "files/probe-pair files/probe-pair-input files/probe-seek files/probe-pause files/probe-stop "
            "files/probe-alternate files/probe-rejoin files/probe-verify-mismatch files/probe-calibration.tsv files/probe-events.tsv")
        adb(serial, "push", str(args.video), "/data/local/tmp/trainchat-probe.mp4")
        adb(serial, "shell", f"run-as {APP_ID} sh -c "
            "'cat /data/local/tmp/trainchat-probe.mp4 > files/probe-clip.mp4'")
        adb(serial, "shell", "rm /data/local/tmp/trainchat-probe.mp4")

    print(f"{args.mode}: calibrating both players", flush=True)
    with ExitStack() as stack:
        results = {role: instrument(stack, serial, directory, role, args.mode, "calibrate")
                   for role, serial in serials.items()}
        for role, result in results.items():
            check_instrumentation(result)
            calibration = read(serials[role], "calibration.tsv")
            if not calibration:
                raise RuntimeError(f"Missing {role} calibration")
            (directory / f"{role}-calibration.tsv").write_bytes(calibration)

    clocks = {role: align_clock(serial) for role, serial in serials.items()}
    metadata = {
        "sha": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "mode": args.mode, "api_levels": api_levels, "clock_alignment": clocks,
        "app_sha256": hashlib.sha256(app.read_bytes()).hexdigest(),
        "seek_threshold_override_ms": args.seek_threshold,
        "video_sha256": hashlib.sha256(args.video.read_bytes()).hexdigest(),
    }
    (directory / "metadata.json").write_text(json.dumps(metadata, indent=2) + "\n")
    print(f"{args.mode}: starting synchronized playback", flush=True)
    with ExitStack() as stack:
        host = instrument(stack, args.host, directory, "host", args.mode, "collect")
        pairing = wait_for(lambda: read(args.host, "pair"), "Host pairing did not appear")
        write(args.guest, "pair-input", pairing.decode())
        guest = instrument(stack, args.guest, directory, "guest", args.mode, "collect", args.seek_threshold)
        wait_for(lambda: read(args.host, "ready") and read(args.guest, "ready"), "Players did not become ready")
        write(args.host, "play", "go")
        time.sleep(14)
        write(args.host, "seek", "go")
        time.sleep(8)
        write(args.host, "pause", "go")
        time.sleep(3)
        for role, serial in serials.items():
            write(serial, "stop", "go")
        for role, result in zip(ROLES, (host, guest)):
            check_instrumentation(result)
            (directory / f"{role}.tsv").write_bytes(read(serials[role], "trace.tsv"))
            (directory / f"{role}-sync.tsv").write_bytes(read(serials[role], "sync.tsv"))
            events = read(serials[role], "events.tsv")
            if not events.startswith(b"elapsed_realtime_ns") or len(events.splitlines()) < 2:
                raise RuntimeError(f"Missing {role} player events")
            (directory / f"{role}-events.tsv").write_bytes(events)
    export_trace(directory, clocks, api_levels)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", required=True)
    parser.add_argument("--guest", required=True)
    parser.add_argument("--video", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--mode", choices=("normal", "power-saving"), required=True)
    parser.add_argument("--seek-threshold", type=int, choices=(120, 300))
    run(parser.parse_args())
