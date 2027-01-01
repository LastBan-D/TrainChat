"""Disposable Linux CI runner for two real Android Bluetooth stacks."""
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess as sp
import time

PORTS = {"host": 5554, "guest": 5556}
PACKAGE = "dev.trainchat.debug"
IMAGE = "system-images;android-36;google_apis;x86_64"
APK = Path("app/build/outputs/apk")
DEBUG = APK / "debug/app-debug.apk"
TEST = APK / "androidTest/debug/app-debug-androidTest.apk"
OUT = Path("ble-results")
EVENT = re.compile(r"feature|BLUETOOTH_(?:SCAN|CONNECT|ADVERTISE)|manager|adapter|enabled|"
                   r"advertising_support|advertiser|scanner|ready|advertise|published|scan|matched|"
                   r"dynamic_psm|bond_request|bonded|connect|pair_dialog|pair_notification|startup|room_ready|"
                   r"approval|join|connected|batch_received|reply_received|chat_ok|closed|"
                   r"(?:advertise|scan)_error_\d+|listen|accept|paired_click|discover_connect|socket|verified|done")


def run(*cmd, timeout=60, check=True, data=None):
    return sp.run(cmd, input=data, capture_output=True, timeout=timeout, check=check,
                  text=True, errors="replace").stdout.strip()


def adb(role, *cmd, **kwargs):
    return run("adb", "-s", f"emulator-{PORTS[role]}", *cmd, **kwargs)


def revision(folder):
    props = (folder / "source.properties").read_text()
    match = re.search(r"Pkg.Revision\s*=\s*([\d.]+)", props)
    return match[1] if match else "unknown"


def boot(role, processes, emulator):
    name = "ble_" + role
    port = str(PORTS[role])
    if adb(role, "get-state", check=False) == "device":
        raise RuntimeError("occupied")
    run("avdmanager", "create", "avd", "-n", name, "-k", IMAGE, data="no\n")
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
    if adb(role, "shell", "getprop", "ro.build.version.sdk") != "36":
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
                 "-e", "blePhase", phase, "-e", "marker", marker,
                 "-e", "class", "dev.trainchat.net.BlePairTest",
                 PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner", timeout=170 if phase == "room" else 105)
    for reason in ("BLE discovery timeout", "BLE connection timeout", "BLE scan failed",
                   "socket closed", "Connection refused", "read failed", "Permission Denial"):
        if reason in result:
            return result, reason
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


def pair(phase, record, marker):
    for role in PORTS:
        if phase == "raw":
            adb(role, "shell", "am", "start", "-W", "-a", "android.settings.BLUETOOTH_SETTINGS")
        adb(role, "logcat", "-c")
    discovery = phase == "discovery"
    ready = {"discovery": "published", "room": "room_ready"}.get(phase, "accept")
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        host = pool.submit(instrument, "host", phase, marker)
        deadline = time.monotonic() + 30
        while ready not in events("host"):
            if host.done() or time.monotonic() > deadline:
                _, record["error"] = host.result()
                return False
            time.sleep(0.5)
        try:
            if phase == "room":
                transfer_code()
            guest = pool.submit(instrument, "guest", phase, marker)
            guest.result()
        finally:
            if discovery:
                adb("host", "shell", "run-as", PACKAGE, "touch", "files/probe-release")
        errors = {}
        for role, task in (("host", host), ("guest", guest)):
            output, error = task.result()
            required = ("published" if role == "host" else "matched") if discovery else "verified"
            if phase == "room":
                required = "closed"
            if not passed(output, events(role), required):
                errors[role] = error or "missing evidence"
        if errors:
            record["errors"] = errors
            return False
    return True


def report(info):
    OUT.mkdir(exist_ok=True)
    (OUT / "report.json").write_text(json.dumps(info, indent=2))
    lines = ["## TrainChat BLE · API 36 ↔ 36", ""]
    for key, value in info.items():
        lines.append(f"- {key} {json.dumps(value)}")
    summary = "\n".join(lines) + "\n"
    (OUT / "report.md").write_text(summary)
    print(summary, flush=True)
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as stream:
            stream.write(summary)


def main():
    processes = {}
    phases = {name: {"status": "NOT RUN"} for name in ("discovery", "raw", "first", "second", "room")}
    info = {"sha": os.getenv("GITHUB_SHA"), "image": IMAGE, "phases": phases, "setup": "BLOCKED"}
    marker = secrets.token_hex(12)
    start = time.monotonic()
    try:
        sdk = Path(os.environ["ANDROID_HOME"])
        emulator = sdk / "emulator/emulator"
        info["apk"] = hashlib.sha256(DEBUG.read_bytes()).hexdigest()
        info["freeMiB"] = shutil.disk_usage(".").free // 2**20
        info["ramKiB"] = int(Path("/proc/meminfo").read_text().split()[1])
        info["emulator"] = revision(emulator.parent)
        info["revision"] = revision(sdk / IMAGE.replace(";", "/"))
        version = run(sdk / "emulator/netsimd", "--version", check=False)
        found = re.search(r"Netsim version: ([0-9.+P]+)", version)
        info["netsim"] = found[1] if found else "unknown"
        for role in PORTS:
            info["setup"] = "boot " + role
            boot(role, processes, emulator)
        info["netsimProcesses"] = run("pgrep", "-xc", "netsimd", check=False)
        info["setup"] = "PASS"
        for phase, record in phases.items():
            before = time.monotonic()
            record["status"] = "BLOCKED"
            try:
                ok = pair(phase, record, marker)
            finally:
                for role in PORTS:
                    record[role] = events(role)
                record["seconds"] = round(time.monotonic() - before, 2)
            if not ok:
                record["status"] = "FAIL" if all("ready" in record[r] for r in PORTS) else "BLOCKED"
                return 1
            record["status"] = "PASS"
        return 0
    except (OSError, sp.SubprocessError, RuntimeError, KeyError, TypeError, IndexError) as exc:
        info["failure"] = type(exc).__name__
        if isinstance(exc, sp.SubprocessError) and hasattr(exc, "cmd"):
            info["tool"] = Path(exc.cmd[0]).name
            info["exit"] = getattr(exc, "returncode", None)
            if info["tool"] == "adb":
                info["operation"] = exc.cmd[3:5]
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
