#!/usr/bin/env python3
"""Run signed release scenarios on two clean English-language Android emulators."""

import argparse
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re
import shlex
import subprocess
import sys
import time

from release_acceptance import (
    Device, PACKAGE, SEND_LABELS, chat, create_room, ensure_home, ensure_send_control, exchange, has_chat_composer,
    observe_photo, observe_recent_room, open_join, preference_switch, reopen_chat_after_data_check,
    request_join, restore, seed_media, seeded_room_identity, send_photo,
)
from release_manifest import artifact
from release_report import (
    COMMIT_RE, PUBLIC_NOTIFICATION_TEXT, PUBLISHED_BASELINES, REPORT_SCHEMA, ROLES, ROWS, TRAINCHAT_CRASH_RE,
    ReportError, load_policy, parse_l01_instrumentation, require_artifact, require_roles, validate_report,
    validate_row_checks, validate_soak_checks, validate_storage,
)

UI_ERRORS = (RuntimeError, subprocess.TimeoutExpired, OSError)
FIXTURE_ERRORS = UI_ERRORS + (ValueError, KeyError, TypeError, ReportError)
HISTORY_TEST = "dev.trainchat.data.LargeHistoryMeasurementTest"
QR_TEST = "dev.trainchat.PairingQrAcceptanceTest"
NOTIFICATION_STALE_TEST = "dev.trainchat.notify.NotificationStaleReplyTest"


class ScenarioIncomplete(RuntimeError):
    """The required property cannot be observed on this device configuration."""
HISTORY_RUNNER = "dev.trainchat.debug.test/androidx.test.runner.AndroidJUnitRunner"


class Evidence:
    def __init__(self, path, apk, devices, version_code, *, source_commit=None, policy_path=None,
                 scope="Signed and debug acceptance evidence for one candidate"):
        self.path = path
        self.policy = load_policy(policy_path)
        self.report = {
            "schema": REPORT_SCHEMA,
            "candidate": artifact(apk),
            "version_code": version_code,
            "scope": scope,
            "coverage_limits": [
                "Room-code UI over emulated Wi-Fi. Physical hotspot, QR camera and OEM behavior are outside this run.",
                "PSS is sampled. Reported peaks can miss allocations between samples.",
            ],
            "roles": ({role: {"serial": device.serial, "api": device.api}
                       for role, device in zip(ROLES, devices, strict=True)} if devices else {}),
            "started_at": datetime.now().astimezone().isoformat(),
            "rows": {row: {"result": "pending", "checks": {}} for row in ROWS},
            "result": "incomplete",
        }
        if source_commit is not None:
            self.report["source_commit"] = source_commit
        self.write()

    def write(self):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        temporary = self.path.with_suffix(self.path.suffix + ".tmp")
        temporary.write_text(json.dumps(self.report, indent=2) + "\n", encoding="utf-8")
        temporary.replace(self.path)

    def row(self, row, expected, check, *, source=None, defer=False):
        result = self.report["rows"][row]
        result.update(result="running", expected=expected, source=source or self.path.name)
        result.pop("error", None)
        result.pop("reason", None)
        self.write()
        print(f"{row}: {expected}", flush=True)
        try:
            check(result["checks"])
            if defer:
                result["result"] = "incomplete"
                result["reason"] = "Waiting for the remaining required evidence"
            else:
                validate_row_checks(row, result, self.report["roles"], self.policy)
        except ScenarioIncomplete as error:
            result.update(result="incomplete", reason=str(error))
        except UI_ERRORS + (ReportError, ValueError, KeyError, TypeError) as error:
            result.update(result="failed", error=str(error))
            print(f"{row}: {error}", file=sys.stderr, flush=True)
        else:
            if not defer:
                result["result"] = "passed"
        finally:
            self.write()
        return result["result"] in ("passed", "incomplete") if defer else result["result"] == "passed"

    def complete(self, row, *, extra_checks=None, source=None):
        result = self.report["rows"][row]
        if result.get("result") == "failed":
            return False
        if extra_checks:
            result.setdefault("checks", {}).update(extra_checks)
        if source:
            result["source"] = source
        result.setdefault("source", self.path.name)
        try:
            validate_row_checks(row, result, self.report["roles"], self.policy)
        except UI_ERRORS + (ReportError, ValueError, KeyError, TypeError) as error:
            result.update(result="failed", error=str(error))
            print(f"{row}: {error}", file=sys.stderr, flush=True)
        else:
            result["result"] = "passed"
            result.pop("reason", None)
            result.pop("error", None)
        self.write()
        return result["result"] == "passed"

    def finish(self, error=None):
        for row_id, row in self.report["rows"].items():
            if row["result"] == "passed":
                try:
                    validate_row_checks(row_id, row, self.report["roles"], self.policy)
                except (ReportError, ValueError, KeyError, TypeError) as failure:
                    row.update(result="failed", error=f"passed checks rejected: {failure}")
            elif row["result"] in ("pending", "running"):
                row.update(result="incomplete", reason=error or "Scenario not run")
        failed = any(row["result"] == "failed" for row in self.report["rows"].values())
        commit = self.report.get("source_commit")
        missing_commit = not isinstance(commit, str) or not COMMIT_RE.fullmatch(commit)
        if not error and not failed and missing_commit and all(
                row["result"] == "passed" for row in self.report["rows"].values()):
            error = "source_commit must be a full 40-character hexadecimal commit SHA"
        self.report["result"] = ("passed" if not error and not failed and all(
            row["result"] == "passed" for row in self.report["rows"].values()
        ) else "failed" if error or failed else "incomplete")
        if self.report["result"] == "passed":
            try:
                validate_report(self.report, policy=self.policy, require_complete=True)
            except ReportError as failure:
                error = str(failure)
                self.report["result"] = "failed"
        if error:
            self.report["error"] = error
        self.write()


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def verify_source_head(source_commit):
    try:
        head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True,
                                       encoding="utf-8").strip()
    except (OSError, subprocess.CalledProcessError) as error:
        raise ValueError(f"could not resolve git HEAD for --source-commit verification: {error}") from error
    if source_commit != head:
        raise ValueError("--source-commit must match the checked-out git HEAD")


def require_public_baseline(artifact_record, version_code, legacy):
    expected = PUBLISHED_BASELINES["233" if legacy else "241"]
    require_artifact(artifact_record, "upgrade baseline")
    require(type(version_code) is int and version_code == expected["version_code"],
            f"unexpected baseline version code {version_code}")
    require(artifact_record == {"bytes": expected["bytes"], "sha256": expected["sha256"]},
            "upgrade baseline APK does not match the published release")


def attach_upgrades(evidence, paths):
    if not paths:
        return
    statuses = {}
    for path in paths:
        report = json.loads(path.read_text(encoding="utf-8"))
        require(isinstance(report, dict), f"{path.name}: upgrade report must be an object")
        source_commit = report.get("source_commit")
        require(isinstance(source_commit, str) and COMMIT_RE.fullmatch(source_commit),
                f"{path.name}: upgrade report source_commit is missing or invalid")
        matrix_commit = evidence.report.get("source_commit")
        if matrix_commit is not None:
            require(source_commit == matrix_commit,
                    f"{path.name}: upgrade report source_commit differs from the matrix source")
        started_raw = report.get("started_at")
        require(isinstance(started_raw, str) and bool(started_raw.strip()),
                f"{path.name}: upgrade report started_at is missing")
        try:
            started_at = datetime.fromisoformat(started_raw)
        except ValueError:
            raise RuntimeError(f"{path.name}: upgrade report started_at is not a valid ISO-8601 timestamp")
        require(started_at.tzinfo is not None,
                f"{path.name}: upgrade report started_at must include a timezone offset")
        require(started_at.timestamp() <= datetime.now().astimezone().timestamp() + 2.0,
                f"{path.name}: upgrade report started_at is in the future")
        try:
            modified = path.stat().st_mtime
        except OSError as error:
            raise RuntimeError(f"{path.name}: cannot inspect upgrade report freshness: {error}")
        require(modified >= started_at.timestamp() - 2.0,
                f"{path.name}: upgrade report predates its started_at timestamp")
        require_artifact(report.get("candidate"), f"{path.name}: candidate")
        require(report["candidate"] == evidence.report["candidate"],
                f"{path.name}: upgrade report uses a different candidate")
        require(type(report.get("candidate_code")) is int
                and report["candidate_code"] == evidence.report["version_code"],
                f"{path.name}: upgrade report uses a different candidate version code")
        require(type(report.get("legacy_233")) is bool, f"{path.name}: legacy_233 flag is missing")
        legacy = report["legacy_233"]
        key = "legacy" if legacy else report.get("first_upgrade")
        require(key in ("host", "guest", "legacy") and key not in statuses,
                f"{path.name}: unexpected or duplicate upgrade evidence")
        if legacy:
            require(report.get("first_upgrade") is None,
                    f"{path.name}: legacy upgrade must not declare a first role")
            require("mixed" not in (report.get("phases") or {}),
                    f"{path.name}: legacy upgrade must not contain a mixed phase")
        else:
            require(report.get("first_upgrade") == key, f"{path.name}: invalid first_upgrade")
            phases = report.get("phases")
            mixed = phases.get("mixed") if isinstance(phases, dict) else None
            mixed_roles = mixed.get("roles") if isinstance(mixed, dict) else None
            if isinstance(mixed_roles, dict):
                candidate_roles = [
                    role for role in ROLES
                    if isinstance(mixed_roles.get(role), dict)
                    and mixed_roles[role].get("installed_sha256") == report["candidate"]["sha256"]
                    and mixed_roles[role].get("installed_code") == report["candidate_code"]
                ]
                require(candidate_roles == [key],
                        f"{path.name}: mixed phase candidate role does not match declared first_upgrade")
        require_public_baseline(report.get("baseline"), report.get("baseline_code"), legacy)
        devices = report.get("devices")
        require_roles(devices)
        if evidence.report.get("roles"):
            require_roles(evidence.report["roles"])
            for role in ROLES:
                require(devices[role]["api"] == evidence.report["roles"][role]["api"],
                        f"{path.name}: upgrade role {role} API does not match matrix roles")
        require(report.get("result") == "passed", f"{path.name}: upgrade run did not pass")
        preserved = report.get("preserved_data")
        require(isinstance(preserved, list) and all(isinstance(item, str) for item in preserved),
                f"{path.name}: preserved_data is missing")
        statuses[key] = {"file": path.name, "baseline": report["baseline"],
                         "baseline_code": report["baseline_code"],
                         "roles": devices, "result": report["result"],
                         "preserved_data": preserved, "schema": report.get("schema"),
                         "candidate": report.get("candidate"),
                         "candidate_code": report.get("candidate_code"),
                         "seeded_room_sha256": report.get("seeded_room_sha256"),
                         "phases": report.get("phases"),
                         "legacy_233": report.get("legacy_233"),
                         "first_upgrade": report.get("first_upgrade")}
    for row, expected, keys in (
        ("U-01", "Preserve texts, photos, reactions, settings and recent rooms in all upgrades",
         ("host", "guest", "legacy")),
        ("U-02", "Exchange text with 2.4.1 whichever role upgrades first", ("host", "guest")),
    ):
        coverage = {key: statuses[key] for key in keys if key in statuses}
        missing = [key for key in keys if key not in coverage]
        result = evidence.report["rows"][row]
        result.update(
            expected=expected,
            source=",".join(run["file"] for run in coverage.values()) or evidence.path.name,
            checks={"upgrade_runs": coverage},
        )
        result.pop("error", None)
        result.pop("reason", None)
        if missing:
            result.update(result="incomplete",
                          reason=f"Missing upgrade evidence for: {', '.join(missing)}")
        else:
            try:
                validate_row_checks(row, result, evidence.report["roles"], evidence.policy)
            except FIXTURE_ERRORS as error:
                result.update(result="failed", error=str(error))
                print(f"{row}: {error}", file=sys.stderr, flush=True)
            else:
                result.update(result="passed")
        evidence.write()


def combine_runs(evidence, paths, source_commit=None):
    if not isinstance(source_commit, str) or not COMMIT_RE.fullmatch(source_commit):
        raise ReportError("combining matrix reports requires a full 40-character source_commit")
    existing_commit = evidence.report.get("source_commit")
    if existing_commit is not None and existing_commit != source_commit:
        raise ReportError("combined evidence source_commit differs from the requested source_commit")
    evidence.report["source_commit"] = source_commit
    summary_roles = evidence.report["roles"]
    report_policy = evidence.policy
    attempts = {"soak": [], "storage": []}
    component_errors = {}
    combined_rows = {}
    row_archives = {}
    for path in paths:
        run = json.loads(path.read_text(encoding="utf-8"))
        validate_report(
            run,
            candidate=evidence.report["candidate"],
            version_code=evidence.report["version_code"],
            expected_source_commit=source_commit,
            policy=report_policy,
            skip_rows=("L-01",),
        )
        require_roles(run["roles"], expected_apis=[31, 36])
        if not summary_roles:
            evidence.report["roles"].update(json.loads(json.dumps(run["roles"])))
            summary_roles = evidence.report["roles"]
        else:
            for role in ROLES:
                if run["roles"][role]["api"] != summary_roles[role]["api"]:
                    raise ReportError(f"{path.name}: role {role} API does not match the combined report roles")
        for row_id in ROWS:
            if row_id not in run["rows"] or row_id in ("U-01", "U-02", "L-01"):
                continue
            result = run["rows"][row_id]
            copied = {**result, "source": path.name, "roles": run["roles"],
                      "candidate": run["candidate"], "started_at": run.get("started_at")}
            previous = combined_rows.get(row_id)
            if previous is None:
                combined_rows[row_id] = copied
            elif copied["result"] == "passed":
                if previous["result"] != "passed" or previous["source"] != path.name:
                    superseded = list(row_archives.get(row_id, []))
                    superseded.append({key: previous.get(key) for key in
                                       ("result", "source", "error", "reason", "started_at")})
                    copied["superseded"] = superseded
                    row_archives[row_id] = superseded
                combined_rows[row_id] = copied
            elif copied["result"] == "failed":
                superseded = list(row_archives.get(row_id, []))
                superseded.append({key: previous.get(key) for key in
                                   ("result", "source", "error", "reason", "started_at")})
                copied["superseded"] = superseded
                row_archives[row_id] = superseded
                combined_rows[row_id] = copied
            else:
                # A later partial record must not erase a completed pass or failure.
                previous.setdefault("later_partial", []).append({
                    "source": path.name, "result": copied["result"],
                    "reason": copied.get("reason"), "started_at": copied.get("started_at"),
                })
        l01_row = run["rows"].get("L-01")
        if not isinstance(l01_row, dict):
            continue
        checks = l01_row.get("checks")
        if not isinstance(checks, dict):
            continue
        row_result = l01_row.get("result")
        row_passed = row_result == "passed"
        if row_passed:
            row_error = None
        elif row_result == "failed":
            row_error = l01_row.get("error") or "L-01 row failed"
        else:
            reason = l01_row.get("reason")
            # A partial L-01 row only says that another component has not been
            # combined yet; it is not an error of the component present here.
            diagnostic_only = isinstance(reason, str) and (
                reason.startswith("Missing validated L-01 components")
                or reason in ("Scenario not run", "Waiting for the remaining required evidence")
            )
            row_error = None if diagnostic_only else (reason or f"L-01 row result is {row_result!r}")
        for source_record in (checks, l01_row):
            for key, value in source_record.items():
                if (isinstance(key, str) and key.startswith("superseded_")
                        and key.endswith("_failures") and value):
                    component_errors.setdefault(
                        "history",
                        f"{path.name}: archived prior failures in {key} cannot be cleared without an explicit retry policy",
                    )

        def record_attempt(kind, data, error=None):
            stored_data = data if isinstance(data, dict) else {"invalid_evidence": data}
            if attempts[kind] and attempts[kind][-1].get("error"):
                attempts[kind][-1] = {**attempts[kind][-1], "superseded": True}
            attempts[kind].append({
                "data": stored_data,
                "source": path.name,
                "roles": run["roles"],
                "started_at": run.get("started_at"),
                "result": "failed" if error else "passed",
                "error": error,
            })
            # Failures are sticky: a later partial run must not clear them.
            if error is not None:
                component_errors[kind] = f"{path.name}: {error}"

        row_failed = row_result == "failed"
        storage_present = "large_history" in checks
        soak_keys = ("duration_s", "samples", "exchanges", "peak_pss_kib", "crash_or_anr",
                     "crash_anr_checked_roles", "photo_reopened_on_both_devices",
                     "restored_pids", "restore_to_photo_ms", "photo_phase",
                     "crash_anr_checked_after_restart", "photo_content_signal",
                     "restart_samples", "crash_anr_evidence")
        soak_present = any(key in checks for key in ("duration_s", "samples", "exchanges",
                                                      "photo_reopened_on_both_devices"))
        if storage_present:
            storage = checks["large_history"]
            try:
                validate_storage(storage, run["roles"], report_policy)
            except FIXTURE_ERRORS as error:
                suffix = f"; {row_error}" if row_error else ""
                record_attempt("storage", storage, f"{error}{suffix}")
            else:
                record_attempt("storage", storage, row_error)
        elif row_failed and not soak_present:
            data = {"debug_error": checks["debug_error"]} if "debug_error" in checks else {}
            record_attempt("storage", data, row_error or "L-01 row failed")
        if soak_present:
            soak_checks = {key: checks[key] for key in soak_keys if key in checks}
            try:
                validate_soak_checks(soak_checks, run["roles"], report_policy)
            except FIXTURE_ERRORS as error:
                suffix = f"; {row_error}" if row_error else ""
                record_attempt("soak", soak_checks, f"{error}{suffix}")
            else:
                record_attempt("soak", soak_checks, row_error)
    for row_id, row in combined_rows.items():
        evidence.report["rows"][row_id] = row
    l01 = evidence.report["rows"]["L-01"]
    l01["expected"] = ("30-minute signed session with bidirectional delivery, PSS and photo recovery; "
                       "debug storage workloads within the acceptance policy")
    l01_checks = l01["checks"]
    latest = {}
    for kind in ("storage", "soak"):
        if not attempts[kind]:
            continue
        latest[kind] = attempts[kind][-1]
        record = latest[kind]
        if kind == "storage":
            l01_checks["large_history"] = {**record["data"], "roles": record["roles"]}
            l01_checks["storage_source"] = record["source"]
        else:
            l01_checks.update(record["data"])
            l01_checks["soak_source"] = record["source"]
            l01_checks["soak_roles"] = record["roles"]
        failures = [item for item in attempts[kind] if item.get("error")]
        if failures:
            l01_checks[f"superseded_{kind}_failures"] = [
                {key: item.get(key) for key in ("source", "error", "started_at")}
                for item in failures
            ]
        if len(attempts[kind]) > 1:
            l01_checks[f"superseded_{kind}_attempts"] = [
                {key: item.get(key) for key in ("source", "result", "error", "started_at")}
                for item in attempts[kind][:-1]
            ]
    archived_failures = sorted(
        key for key, value in l01_checks.items()
        if isinstance(key, str) and key.startswith("superseded_")
        and key.endswith("_failures") and value
    )
    if archived_failures:
        component_errors.setdefault(
            "history",
            f"archived prior failures cannot be cleared without an explicit retry policy: {', '.join(archived_failures)}",
        )
    if component_errors:
        l01.update(result="failed", error="; ".join(sorted(component_errors.values())))
    elif latest.get("storage", {}).get("result") == "passed" and latest.get("soak", {}).get("result") == "passed":
        try:
            validate_row_checks("L-01", l01, summary_roles, report_policy)
        except FIXTURE_ERRORS as error:
            l01.update(result="failed", error=str(error))
        else:
            l01.update(result="passed", source=f"{latest['soak']['source']}+{latest['storage']['source']}")
            l01.pop("error", None)
            l01.pop("reason", None)
    else:
        missing = [name for name in ("soak", "storage") if name not in latest]
        l01.update(result="incomplete",
                   reason=f"Missing validated L-01 components: {', '.join(missing)}")

def assert_message_once(device, message):
    matches = [node for node in device.window() if node.get("text") == message]
    require(len(matches) == 1, f"{device.serial}: expected exactly one visible {message}")


def wait_until(description, condition, timeout=30):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if result := condition():
            return result
        time.sleep(0.5)
    raise RuntimeError(description)


def approved_socket_peers(host, port):
    peers = set()
    for line in host.shell("ss", "-tn").splitlines():
        fields = line.split()
        if len(fields) == 5 and fields[0] == "ESTAB" and fields[3].endswith(f":{port}"):
            peers.add(fields[4])
    return peers


def check_reconnect(host, guest, checks, video=None):
    offline = ("Communication lost. Messages will be sent after recovery.",
               "No connection to the room.",
               "No connection - sending is not available",
               "No connection. Sending will be available after connection.")
    devices = dict(zip(ROLES, (host, guest), strict=True))

    def observe_room_each_role():
        expected = host.room_identity_sha256
        identities = {}
        for role, device in devices.items():
            ensure_home(device)
            device.click("Rooms")
            identities[role] = observe_recent_room(device, role, expected)
            device.key(4)
            reopen_chat_after_data_check(device, role)
        return identities

    for device in (host, guest):
        ensure_chat_composer(device)
    checks["room_identity_before"] = observe_room_each_role()
    exchange(host, guest, "before-network-loss")
    playback_active = False
    if video is not None:
        for device in (host, guest):
            return_to_player(device)
        start_media_playback(host)
        for device in (host, guest):
            wait_until(f"{device.serial}: media session did not start before disconnect",
                       lambda: (state := media_state(device)) and state[0] == 3, timeout=30)
        playback_active = True
    guest.shell("svc", "wifi", "disable")
    marker = "offline-queued-marker"
    try:
        guest.label(*offline, attempts=30)
        checks["disconnection_observed"] = True
        ensure_send_control(guest)
        guest.tap(guest.composer())
        guest.enter(marker)
        ensure_send_control(guest)
        guest.click("Send message", "Send", "→")
        guest.hide_keyboard()
        guest.label(marker, scroll=True)
        checks["offline_message_enqueued"] = True
        if playback_active:
            wait_until("host: TrainChat media session is not active", lambda: active_media_session(host))
            dispatch_media(host, "pause")
            wait_until("Host MediaSession did not pause while guest was offline",
                       lambda: (state := media_state(host)) and state[0] == 2, timeout=20)
    finally:
        guest.shell("svc", "wifi", "enable")
    for device in (guest, host):
        wait_until(f"{device.serial}: chat did not reconnect",
                   lambda: not device.has_label(*offline), timeout=70)
    checks["automatic_reconnect_observed"] = True
    wait_until("Host did not receive the queued offline message",
               lambda: host.has_label(marker), timeout=30)
    assert_message_once(host, marker)
    checks["queued_offline_delivered_once"] = True
    if playback_active:
        wait_until("Guest did not adopt the host pause after reconnect",
                   lambda: (state := media_state(guest)) and state[0] == 2, timeout=30)
        start_media_playback(host)
        for device in (host, guest):
            wait_until(f"{device.serial}: MediaSession did not resume after reconnect",
                       lambda: (state := media_state(device)) and state[0] == 3, timeout=30)
        first_positions = {role: media_state_or_fail(device, "after reconnect")[1]
                           for role, device in zip(ROLES, (host, guest), strict=True)}

        def positions_converged():
            host_state = media_state(host)
            guest_state = media_state(guest)
            return (host_state is not None and guest_state is not None
                    and abs(host_state[1] - guest_state[1]) <= 8_000
                    and host_state[1] > first_positions["host"] + 500)

        wait_until("Player positions did not converge after reconnect", positions_converged, timeout=40)
        checks["playback_resynchronized"] = True
    guest.label("before-network-loss", scroll="older")
    assert_message_once(guest, "before-network-loss")
    if not guest.has_label(marker):
        guest.label(marker, scroll=True)
    assert_message_once(guest, marker)
    exchange(guest, host, "after-network-loss")
    exchange(host, guest, "after-network-loss-return")
    assert_message_once(host, "after-network-loss")
    assert_message_once(guest, "after-network-loss-return")
    checks["room_identity_after"] = observe_room_each_role()
    checks["same_room_after_reconnect"] = True
    checks["bidirectional_recovery_without_visible_duplicates"] = True


def ensure_chat_composer(device):
    for _ in range(8):
        nodes = device.window(compressed=False)
        player_visible = any(node.get("resource-id", "").startswith("trainchat_video_frame_") for node in nodes)
        if not player_visible and has_chat_composer(nodes):
            return
        if any(node.get("text") in ("Library Search", "Add a movie") for node in nodes):
            # The Library search field is not a chat composer; leave the screen.
            device.key(4)
            time.sleep(0.5)
            continue
        if not any((node.get("package") or "").startswith("dev.trainchat") for node in nodes):
            device.launch()
            time.sleep(0.5)
            continue
        actions = {value: node for node in nodes for value in (node.get("text"), node.get("content-desc")) if value}
        target = next((actions[label] for label in ("Open full chat", "Open chat", "Chat", "Чат",
                                                    "Watch", "Open room", "Return to room", "Rooms")
                       if label in actions), None)
        if target is not None:
            device.tap(target)
        elif player_visible:
            show_player_controls(device)
        else:
            time.sleep(0.5)
    raise RuntimeError(f"{device.serial}: could not reach the full Chat composer")


def clear_composer(device):
    # Select-all alone is not reliable on every emulator keyboard/IME, so
    # also delete backwards from the end and verify the field is empty.
    for _ in range(4):
        device.tap(device.composer())
        device.shell("input", "keycombination", "113", "29")
        time.sleep(0.3)
        device.key(67)
        device.key(93)
        device.shell("input", "keyevent", *(("67",) * 120))
        time.sleep(0.3)
        text = (device.composer().get("text") or "").strip()
        if text in ("", "Message", "Сообщение"):
            return
    raise RuntimeError(f"{device.serial}: composer was not cleared")


STATUS_RANK = {"…": 0, "✓": 1, "✓✓": 2, "✓✓ read": 3}


def message_status(device, marker):
    """Status label of the bubble that contains the marker, by geometry.

    Several messages can be on screen, so the label is taken from the smallest
    container that holds both the marker text and a status label. When the
    same marker text appears in several bubbles (a repeated probe run in the
    same history), only the geometrically last bubble (greatest top, then
    left) may be reported: it is the one just sent. If that bubble carries no
    status yet, the answer is None — an earlier copy's status is never used.
    """
    nodes = device.window(compressed=False)
    marker_bounds_list = []
    for node in nodes:
        if marker in (node.get("text") or "") or marker in (node.get("content-desc") or ""):
            bounds = device.bounds(node)
            if bounds is not None and len(bounds) == 4:
                marker_bounds_list.append(bounds)
    if not marker_bounds_list:
        return None
    statuses = []
    for node in nodes:
        label = (node.get("text") or "").strip()
        if label not in STATUS_RANK:
            label = (node.get("content-desc") or "").strip()
        if label in STATUS_RANK:
            bounds = device.bounds(node)
            if bounds is not None and len(bounds) == 4:
                statuses.append((label, bounds))
    marker_bounds = max(marker_bounds_list, key=lambda bounds: (bounds[1], bounds[0]))
    containers = []
    for node in nodes:
        bounds = device.bounds(node)
        if bounds is None or len(bounds) != 4 or not _contains(bounds, marker_bounds):
            continue
        inside = [label for label, status_bounds in statuses if _contains(bounds, status_bounds)]
        if inside:
            containers.append((_area(bounds), max(inside, key=STATUS_RANK.get)))
    if not containers:
        return None
    containers.sort()
    return containers[0][1]


def bubble_has_reaction(device, marker):
    """Whether the geometrically last bubble carrying ``marker`` shows a reaction.

    A qualifying container must hold the last marker occurrence and a
    reaction label, and must not hold any earlier occurrence of the marker,
    so a reaction on an older copy can never satisfy this check.
    """
    nodes = device.window(compressed=False)
    marker_bounds_list = []
    for node in nodes:
        if marker in (node.get("text") or "") or marker in (node.get("content-desc") or ""):
            bounds = device.bounds(node)
            if bounds is not None and len(bounds) == 4:
                marker_bounds_list.append(bounds)
    if not marker_bounds_list:
        return False
    chosen = max(marker_bounds_list, key=lambda bounds: (bounds[1], bounds[0]))
    others = [bounds for bounds in marker_bounds_list if bounds != chosen]
    for node in nodes:
        bounds = device.bounds(node)
        if bounds is None or len(bounds) != 4 or not _contains(bounds, chosen):
            continue
        if any(_contains(bounds, other) for other in others):
            continue
        if any("👍" in (inner.get("text") or "")
               and _contains(bounds, bounds_of) for inner in nodes
               if (bounds_of := device.bounds(inner)) is not None and len(bounds_of) == 4):
            return True
    return False


def wait_message_status(device, marker, expected, description, timeout=45):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        status = message_status(device, marker)
        if status is not None:
            last = status
        if status is not None and STATUS_RANK[status] >= STATUS_RANK[expected]:
            return status
        time.sleep(0.5)
    raise RuntimeError(f"{description} (last observed status: {last})")


def delivery_and_read(sender, receiver, sender_role, checks, *, marker=None):
    """Observe Delivered before the peer opens Chat, then Read after it does."""
    receiver_role = next(role for role in ROLES if role != sender_role)
    marker = marker or f"matrix-receipt-{sender_role}-to-{receiver_role}"
    ensure_home(receiver)
    started = time.monotonic()
    ensure_send_control(sender)
    sender.tap(sender.composer())
    sender.enter(marker)
    ensure_send_control(sender)
    sender.click(*SEND_LABELS)
    sender.hide_keyboard()
    delivered = wait_message_status(
        sender, marker, "✓✓",
        f"{sender_role}: no delivery confirmation for {marker} while {receiver_role} was away")
    require(delivered == "✓✓", f"{sender_role}: {marker} was already read before Chat opened")
    delivered_at = time.monotonic() - started
    reopen_chat_after_data_check(receiver, receiver_role)
    # The read receipt is only sent from the RESUMED full Chat screen, not
    # from the player dock; require the full composer (no video frame) here.
    ensure_chat_composer(receiver)
    opened_at = time.monotonic() - started
    read = wait_message_status(
        sender, marker, "✓✓ read",
        f"{sender_role}: no read confirmation for {marker} after {receiver_role} opened Chat")
    checks.setdefault("delivery_read", {})[f"{sender_role}_to_{receiver_role}"] = {
        "sender": sender_role,
        "receiver": receiver_role,
        "marker": marker,
        "delivered_label": delivered,
        "read_label": read,
        "delivered_s": round(delivered_at, 2),
        "chat_opened_s": round(opened_at, 2),
        "read_s": round(time.monotonic() - started, 2),
        "receiver_was_background": True,
    }


def check_chat(host, guest, photo, checks):
    for sender_role, receiver in (("host", guest), ("guest", host)):
        delivery_and_read(host if sender_role == "host" else guest, receiver, sender_role, checks)
    checks["delivery_read_confirmed"] = True
    exchange(host, guest, "matrix-original")
    host.click("matrix-original")
    host.click("Edit")
    clear_composer(host)
    host.enter("matrix-edited")
    host.click("Save change", "✓")
    guest.label("matrix-edited")
    checks["edit"] = True
    guest.click("matrix-edited")
    guest.click("👍")
    host.label("matrix-edited", scroll=True)
    wait_until("reaction on host",
               lambda: bubble_has_reaction(host, "matrix-edited"),
               timeout=45)
    checks["reaction"] = True
    guest.click("matrix-edited")
    guest.click("Reply")
    guest.label("Answer")
    exchange(guest, host, "matrix-reply")
    checks["reply"] = True
    exchange(host, guest, "matrix-delete")
    host.click("matrix-delete")
    host.click("Delete")
    host.label("Delete message?")
    host.click("Delete")
    wait_until("Deleted message still visible on guest", lambda: not guest.has_label("matrix-delete"))
    guest.label("matrix-reply")
    checks["delete"] = True
    send_photo(host, guest, "matrix-photo", photo)
    checks["photo"] = True


def check_chat_from_player(host, guest, photo, checks):
    for device in (host, guest):
        ensure_chat_composer(device)
    check_chat(host, guest, photo, checks)
    for device in (host, guest):
        device.click("Back")
        device.label("Play", "Pause")
    checks["returned_to_video"] = True
    # Reopen active Chat and force-stop both processes; restore the original session.
    for device in (host, guest):
        ensure_chat_composer(device)
    before = {role: pss(device)["pid"] for role, device in zip(ROLES, (host, guest), strict=True)}
    for device in (host, guest):
        device.stop()
    restore(host, guest, restart_host=True)
    after = {role: pss(device)["pid"] for role, device in zip(ROLES, (host, guest), strict=True)}
    require(all(before[role] != after[role] for role in ROLES),
            "M-01 process restart did not change both PIDs")
    checks["chat_process_death_pids"] = {
        role: {"before": before[role], "after": after[role]} for role in ROLES
    }
    for device in (host, guest):
        ensure_chat_composer(device)
        device.label("matrix-reply", scroll=True)
    checks["chat_process_death_recovered"] = True
    checks["chat_restart_screen"] = "chat"


def return_to_player(device):
    """Return to Player using one dump per action; controls may auto-hide."""
    for _ in range(12):
        nodes = device.window(compressed=False)
        values = {(node.get("text") or "") for node in nodes} | {
            (node.get("content-desc") or "") for node in nodes}
        if values & {"Play", "Pause", "Select a movie"}:
            return
        if values & {"Full screen", "Open library", "Diagnostics", "Sound and calibration"}:
            device.key(4)
            time.sleep(0.3)
            continue
        node = _node_by_label(nodes, "Watch", "Open player")
        if node is not None:
            device.tap(node)
            time.sleep(0.4)
            continue
        frame = next((node for node in nodes
                      if (node.get("resource-id") or "").startswith("trainchat_video_frame_")), None)
        if frame is not None:
            device.tap(frame)
            time.sleep(0.4)
            continue
        node = _node_by_label(nodes, "Back")
        if node is not None:
            device.tap(node)
            time.sleep(0.5)
            continue
        break
    raise RuntimeError(f"{device.serial}: could not return to Player")


def media_state(device):
    sessions = device.shell("dumpsys", "media_session")
    for session in re.split(r"\n(?=\s+(?:[^:\n]+) (?:[^:\n]+) \(userId=)", sessions):
        if f"package={PACKAGE}" not in session:
            continue
        match = re.search(r"PlaybackState \{state=(?:[A-Z_]+\()?(\d+)\)?, position=(-?\d+)", session)
        if match:
            return tuple(map(int, match.groups()))
    return None


def media_state_or_fail(device, description):
    """One snapshot per decision: never index a second, possibly different dump."""
    state = media_state(device)
    require(state is not None, f"{device.serial}: no media session {description}")
    return state


def active_media_session(device):
    return bool(re.search(r"Media button session is dev\.trainchat/", device.shell("dumpsys", "media_session")))


def dispatch_media(device, command):
    """Only deliver a media key to the verified TrainChat media button session."""
    require(active_media_session(device),
            f"{device.serial}: TrainChat is not the active media button session for {command}")
    device.key(f"KEYCODE_MEDIA_{command.upper()}")


def _node_by_label(nodes, *labels):
    return next((node for node in nodes
                 if node.get("text") in labels or node.get("content-desc") in labels), None)


def open_library(device):
    """Reach the Library from Chat or Player using one dump per action.

    Player controls auto-hide, so finding a node and dumping again before the
    tap loses it. Every tap here uses bounds from the same dump that saw it.
    """
    for _ in range(15):
        nodes = device.window(compressed=False)
        values = {(node.get("text") or "") for node in nodes} | {
            (node.get("content-desc") or "") for node in nodes}
        if "Scan" in values or "Movies" in values:
            return
        # A late camera-permission dialog (re-requested after the Join flow)
        # covers the whole UI; deny it like the C-02 flow does and continue.
        camera_dialog = (
            "Allow TrainChat to take pictures and record video?" in values
            or {"При использовании приложения", "Только сейчас"} <= values)
        if camera_dialog:
            node = _node_by_label(nodes, "Don’t allow", "Don't allow", "Не разрешать", "Запретить")
            if node is not None:
                device.tap(node)
                time.sleep(0.5)
                continue
        node = _node_by_label(nodes, "Open library")
        if node is not None:
            device.tap(node)
            return
        node = _node_by_label(nodes, "More")
        if node is not None:
            device.tap(node)
            time.sleep(0.4)
            continue
        frame = next((node for node in nodes
                      if (node.get("resource-id") or "").startswith("trainchat_video_frame_")), None)
        if frame is not None:
            device.tap(frame)
            time.sleep(0.4)
            continue
        node = _node_by_label(nodes, "Back")
        if node is not None:
            device.tap(node)
            time.sleep(0.5)
            continue
        node = _node_by_label(nodes, "Watch", "Open player")
        if node is not None:
            device.tap(node)
            time.sleep(0.5)
            continue
    raise RuntimeError(f"{device.serial}: missing Open library")


def select_movie(device, video):
    device.grant("READ_EXTERNAL_STORAGE" if device.api == 31 else "READ_MEDIA_VIDEO")
    open_library(device)
    if not device.has_label(video.name, video.stem):
        device.click("Scan")
    device.click(video.name, video.stem, attempts=15)
    device.label("Play", "Pause")


def check_player(host, guest, video, checks, policy):
    for device in (host, guest):
        return_to_player(device)
        select_movie(device, video)
    for device in (host, guest):
        device.find(lambda node: node.get("text", "").startswith("In sync"),
                    "shared video ready to synchronize", attempts=18)
    verify_player_controls(host, guest, checks, policy)
    verify_player_replacement(host, guest, checks)
    check_guest_command_outside_player(host, guest, checks)


def media_snapshot(host, guest):
    snapshot = {}
    for role, device in zip(ROLES, (host, guest), strict=True):
        state = media_state(device)
        require(state is not None, f"{role}: no media session while recording playback controls")
        snapshot[role] = state
    return snapshot


def media_state_map(snapshot):
    return {role: state[0] for role, state in snapshot.items()}


def start_media_playback(device):
    """Start playback through the visible control, falling back to the verified media session."""
    state = media_state(device)
    if state is not None and state[0] == 3:
        return
    show_player_controls(device)
    if device.has_label("Play"):
        ensure_media_playing(device)
    else:
        wait_until(f"{device.serial}: TrainChat media session is not active",
                   lambda: active_media_session(device))
        dispatch_media(device, "play")
        wait_until(f"{device.serial}: playback did not start",
                   lambda: (state := media_state(device)) is not None and state[0] == 3, timeout=30)


def ensure_media_playing(device, timeout=45):
    """Press whatever the current player shows until its MediaSession is playing."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        state = media_state(device)
        if state is not None and state[0] == 3:
            return 3
        nodes = device.window(compressed=False)
        play = _node_by_label(nodes, "Play", "Возобновить")
        if play is not None:
            device.tap(play)
            time.sleep(0.7)
            continue
        frame = next((node for node in nodes
                      if (node.get("resource-id") or "").startswith("trainchat_video_frame_")), None)
        if frame is not None:
            device.tap(frame)
            time.sleep(0.5)
            continue
        target = _node_by_label(nodes, "Open chat", "Chat", "Return to room", "Open room", "Watch")
        if target is not None:
            device.tap(target)
            time.sleep(0.7)
            continue
        time.sleep(0.5)
    raise RuntimeError(f"{device.serial}: playback did not start from the visible UI")


def pause_media_playback(device):
    """Pause before locking; a rendering video keeps uiautomator from ever going idle."""
    state = media_state(device)
    if state is None or state[0] != 3:
        return state[0] if state is not None else None
    device.key("KEYCODE_MEDIA_PAUSE")
    wait_until(f"{device.serial}: playback did not pause before the keyguard check",
               lambda: (current := media_state(device)) is not None and current[0] != 3, timeout=15)
    return media_state_or_fail(device, "after keyguard pause")[0]


def media_position_map(snapshot):
    return {role: state[1] for role, state in snapshot.items()}


def stable_media_snapshot(host, guest, tolerance, description, timeout=20):
    """Sample until both roles are stable; a single reading can catch sync catch-up."""
    deadline = time.monotonic() + timeout
    previous = media_snapshot(host, guest)
    while time.monotonic() < deadline:
        time.sleep(1.0)
        current = media_snapshot(host, guest)
        if all(abs(current[role][1] - previous[role][1]) <= tolerance for role in ROLES):
            return current
        previous = current
    raise RuntimeError(description)


def paused_seek_observation(host, guest, initiator, policy, *, action):
    """Measure a seek from observed paused states, never from a constant.

    The position is sampled twice while paused before the command, so natural
    playback cannot be mistaken for the seek, and the result is sampled until
    both roles settle after the command.
    """
    devices = dict(zip(ROLES, (host, guest), strict=True))
    minimum_seek = policy["playback"]["minimum_seek_ms"]
    tolerance = policy["playback"]["role_tolerance_ms"]
    before = media_snapshot(host, guest)
    before_states = media_state_map(before)
    require(all(state == 2 for state in before_states.values()),
            f"{initiator}: seek must be measured while paused: {before_states}")
    idle_start = media_position_map(before)
    time.sleep(1.0)
    idle_end = media_position_map(media_snapshot(host, guest))
    require(all(abs(idle_end[role] - idle_start[role]) <= tolerance for role in ROLES),
            f"{initiator}: position advanced while paused; natural playback cannot be excluded")
    show_player_controls(devices[initiator])
    action(devices[initiator])
    for role, device in devices.items():
        wait_until(f"{role}: MediaSession position did not advance after {initiator} seek",
                   lambda role=role, device=device: (state := media_state(device)) is not None
                   and state[1] >= idle_end[role] + minimum_seek, timeout=20)
    after = stable_media_snapshot(host, guest, tolerance,
                                 f"{initiator}: seek positions did not settle on both roles")
    after_states = media_state_map(after)
    require(all(state == 2 for state in after_states.values()),
            f"{initiator}: seek changed playback state: {after_states}")
    after_positions = media_position_map(after)
    require(abs(after_positions["host"] - after_positions["guest"]) <= tolerance,
            f"{initiator}: seek positions differ between roles: {after_positions}")
    return {
        "state_before": before_states,
        "position_before": idle_end,
        "idle_before": {"start": idle_start, "end": idle_end},
        "state_after": after_states,
        "position_after": after_positions,
    }


def verify_player_controls(host, guest, checks, policy):
    devices = dict(zip(ROLES, (host, guest), strict=True))

    def states():
        return {role: state[0] for role, state in media_snapshot(host, guest).items()}

    def positions():
        return {role: state[1] for role, state in media_snapshot(host, guest).items()}

    # Play is only evidence of a transition when playback starts paused.
    if any(state[0] != 2 for state in media_snapshot(host, guest).values()):
        wait_until("host: TrainChat media session is not active", lambda: active_media_session(host))
        dispatch_media(host, "pause")
    for role, device in devices.items():
        wait_until(f"{role}: MediaSession did not reach paused before the play check",
                   lambda device=device: (state := media_state(device)) is not None and state[0] == 2)
    before_play = states()
    show_player_controls(host)
    host.click("Play", attempts=2)
    for role, device in devices.items():
        wait_until(f"{role}: MediaSession did not start playback",
                   lambda device=device: (state := media_state(device)) is not None and state[0] == 3)
    after_play = states()
    for role, device in devices.items():
        wait_until(f"{role}: TrainChat is not the active media button session", lambda: active_media_session(device))
    checks["active_media_session_roles"] = list(ROLES)
    first_positions = positions()
    wait_until("MediaSession position did not advance during playback",
               lambda: all((state := media_state(device)) is not None and state[1] > first_positions[role] + 500
                           for role, device in devices.items()), timeout=20)
    checks["video_position_advances"] = True
    checks["play_on_both_media_sessions"] = True

    before_pause = states()
    dispatch_media(host, "pause")
    for role, device in devices.items():
        wait_until(f"{role}: MediaSession did not pause",
                   lambda device=device: (state := media_state(device)) is not None and state[0] == 2)
    after_pause = states()
    checks["play_pause_both_media_sessions"] = True

    # Seek is measured while paused so natural playback cannot satisfy it.
    seek_observations = {}
    for initiator in ROLES:
        seek_observations[initiator] = paused_seek_observation(
            host, guest, initiator, policy, action=lambda device: device.click("+10 s"))

    checks["control_observations"] = {
        "play": {"before": before_play, "after": after_play},
        "pause": {"before": before_pause, "after": after_pause},
        "seek": seek_observations,
    }
    checks["seek_position_ms"] = seek_observations["guest"]["position_after"]
    show_player_controls(host)
    host.click("More")
    host.click("Full screen")
    host.shell("wm", "user-rotation", "lock", "1")
    try:
        wait_until("Player did not rotate to landscape",
                   lambda: "mRotation=ROTATION_90" in host.shell("dumpsys", "window", "displays"))

        def fullscreen_rendered():
            # The first immersive fullscreen on a fresh AVD shows a system
            # confirmation cling that covers the player hierarchy.
            if host.has_label("Got it"):
                host.click("Got it")
                return False
            return video_frame_marker(host)

        wait_until("Fullscreen Player did not render after rotation", fullscreen_rendered)
        host.key(4)
        show_player_controls(host)
        host.click("More")
        host.label("Full screen")
        host.key(4)
        checks["fullscreen_survived_rotation"] = True
    finally:
        host.shell("wm", "user-rotation", "free")


def check_guest_command_outside_player(host, guest, checks):
    ensure_chat_composer(guest)
    require(active_media_session(guest), "Guest TrainChat media session was not active from Chat")
    peers = dict(zip(ROLES, (host, guest), strict=True))

    def observed(command, expected, description):
        for _ in range(3):
            wait_until(f"{guest.serial}: TrainChat media session is not active",
                       lambda: active_media_session(guest))
            dispatch_media(guest, command)
            try:
                for role, device in peers.items():
                    wait_until(f"{role}: {description}",
                               lambda device=device: (state := media_state(device)) is not None
                               and state[0] == expected, timeout=12)
            except RuntimeError:
                continue
            return {role: media_state_or_fail(device, description)[0] for role, device in peers.items()}
        raise RuntimeError(f"{guest.serial}: {description} was not applied after 3 attempts")

    checks["guest_command_media_states"] = {
        "pause": observed("pause", 2, "guest SystemUI pause was not applied"),
        "play": observed("play", 3, "guest SystemUI play was not applied"),
    }
    checks["guest_command_outside_player"] = True
    return_to_player(guest)


def video_frame_marker(device):
    return next((node.get("resource-id") for node in device.window(compressed=False)
                 if node.get("resource-id", "").startswith("trainchat_video_frame_")), None)


def verify_player_replacement(host, guest, checks):
    markers = {}
    rendered = {role: [] for role in ROLES}
    for device in (host, guest):
        wait_until("Player has not rendered video", lambda: video_frame_marker(device))
        markers[device.serial] = video_frame_marker(device)
    for attempt in range(2):
        for role, device in zip(ROLES, (host, guest), strict=True):
            show_player_controls(device)
            if media_state_or_fail(device, "before Stop")[0] != 3:
                ensure_media_playing(device)
            wait_until(f"{role}: no active media session for Stop", lambda: active_media_session(device))
            dispatch_media(device, "stop")
            # The stopped app keeps its media button session; the replacement
            # is observable as a new first-frame marker from the rebound player.
            wait_until(f"{role}: Stop did not stop playback",
                       lambda: (state := media_state(device)) is None or state[0] != 3, timeout=20)
            ensure_media_playing(device)
            wait_until(f"{device.serial}: replacement player did not render a frame",
                       lambda: (marker := video_frame_marker(device)) and marker != markers[device.serial])
            markers[device.serial] = video_frame_marker(device)
            rendered[role].append(markers[device.serial])
        start_positions = {role: media_state_or_fail(device, "after replacement")[1]
                           for role, device in zip(ROLES, (host, guest), strict=True)}
        wait_until(f"Replacement player did not advance on attempt {attempt + 1}",
                   lambda: all((state := media_state(device)) is not None
                               and state[1] > start_positions[role] + 500
                               for role, device in zip(ROLES, (host, guest), strict=True)), timeout=20)
    checks["player_replacement_verified"] = True
    checks["replacement_frame_markers"] = rendered


def wait_player_status(device, prefix, description):
    # Status is in the auto-hiding player bar. Reveal it again between observations.
    for _ in range(18):
        nodes = device.window(compressed=False)
        if any(node.get("text", "").startswith(prefix) for node in nodes):
            return
        if _node_by_label(nodes, "More") is None:
            frame = next((node for node in nodes
                          if node.get("resource-id", "").startswith("trainchat_video_frame_")), None)
            if frame is not None:
                device.tap(frame)
        time.sleep(0.4)
    raise RuntimeError(f"{device.serial}: missing {description}")


def check_mismatch(host, guest, matched, different, checks, policy):
    mismatch_policy = policy["playback"]["mismatch"]
    minimum_local_seek_ms = mismatch_policy["minimum_local_seek_ms"]
    peer_tolerance_ms = mismatch_policy["peer_position_tolerance_ms"]
    minimum_interval_seconds = mismatch_policy["minimum_interval_seconds"]
    devices = dict(zip(ROLES, (host, guest), strict=True))

    def snapshot():
        readings = {}
        for role, device in devices.items():
            state = media_state(device)
            require(state is not None, f"{role}: no playback state during mismatch")
            readings[role] = {"state": state[0], "position_ms": state[1]}
        return readings

    def play(device):
        if (state := media_state(device)) is None or state[0] != 3:
            show_player_controls(device)
            device.click("Play")
        wait_until("Local play did not start", lambda: (state := media_state(device)) and state[0] == 3)

    show_player_controls(guest)
    guest.click("More")
    guest.click("Open library")
    if not guest.has_label(different.name, different.stem):
        guest.click("Scan")
    guest.click(different.name, different.stem)
    for device in devices.values():
        wait_player_status(device, "Different files", "file mismatch")
    checks["different_files_visible"] = True
    checks["command_observations"] = {}
    for role, peer_role in (("guest", "host"), ("host", "guest")):
        actor, peer = devices[role], devices[peer_role]
        play(actor)
        play(peer)
        wait_until(f"{peer_role}: TrainChat media session is not active",
                   lambda peer=peer: active_media_session(peer))
        dispatch_media(peer, "pause")
        wait_until(f"{peer_role}: independent local pause was not observed",
                   lambda: (state := media_state(peer)) and state[0] == 2)
        before = snapshot()
        require(before[role]["state"] == 3 and before[peer_role]["state"] == 2,
                "Mismatch seek requires one playing and one paused peer")
        seek = "−10" if before[role]["position_ms"] > 24_000 else "+10"
        show_player_controls(actor)
        # While playing, controls auto-hide 3.5s after becoming visible, and
        # the snapshot above takes longer than that. Toggle them off/on so
        # the seek button is freshly visible for the tap that follows.
        nodes = actor.window(compressed=False)
        frame = next((node for node in nodes
                      if node.get("resource-id", "").startswith("trainchat_video_frame_")), None)
        if frame is not None and any(node.get("content-desc") == "More" for node in nodes):
            actor.tap(frame)
            actor.tap(frame)
        actor.click(seek + " s")
        direction = -1 if seek == "−10" else 1
        def actor_seek_applied():
            state = media_state(actor)
            return state is not None and (state[1] - before[role]["position_ms"]) * direction > minimum_local_seek_ms

        wait_until(f"{role}: mismatch seek was not applied locally", actor_seek_applied, timeout=8)
        after_command = snapshot()
        started = time.monotonic()
        while time.monotonic() - started < minimum_interval_seconds:
            current = snapshot()[peer_role]
            require(current["state"] == 2 and
                    abs(current["position_ms"] - before[peer_role]["position_ms"]) <= peer_tolerance_ms,
                    f"{peer_role}: playback changed while files did not match")
            time.sleep(1)
        checks["command_observations"][f"{role}_command"] = {
            "before": before, "after_command": after_command, "after_interval": snapshot(),
            "observed_s": round(time.monotonic() - started, 2),
        }
    checks["local_controls_isolated"] = True
    checks["remote_commands_ignored"] = True
    show_player_controls(guest)
    guest.click("More")
    guest.click("Open library")
    guest.click(matched.name, matched.stem)
    # The 65-second fixture can end during the two 30-second intervals.
    play(host)
    for device in devices.values():
        wait_player_status(device, "In sync", "shared file in sync")
    wait_until("Matched guest did not adopt host playback",
               lambda: (state := media_state(guest)) and state[0] == 3, timeout=30)
    def matched_positions_converged():
        host_state = media_state(host)
        guest_state = media_state(guest)
        return host_state is not None and guest_state is not None and abs(host_state[1] - guest_state[1]) <= 8_000

    wait_until("Matched pair positions did not reconverge", matched_positions_converged, timeout=40)
    checks["matched_file_in_sync"] = True
    checks["fresh_anchor_after_match"] = True


def show_player_controls(device):
    for _ in range(4):
        nodes = device.window(compressed=False)
        if any(node.get("content-desc") == "More" for node in nodes):
            return
        frame = next((node for node in nodes
                      if node.get("resource-id", "").startswith("trainchat_video_frame_")), nodes[0])
        device.tap(frame)
    device.label("More", attempts=2)


def check_player_relaunch(host, guest, devices, checks, video=None):
    before = {role: pss(device)["pid"] for role, device in zip(ROLES, devices, strict=True)}
    for device in devices:
        device.label("Play", "Pause")
        device.stop()
    restore(host, guest, restart_host=True)
    after = {role: pss(device)["pid"] for role, device in zip(ROLES, devices, strict=True)}
    require(all(before[role] != after[role] for role in ROLES),
            "P-01 process restart did not change both PIDs")
    checks["player_process_death_pids"] = {
        role: {"before": before[role], "after": after[role]} for role in ROLES
    }
    for device in devices:
        return_to_player(device)
    if video is not None:
        # A failed earlier mismatch scenario can leave a device on a
        # different file, which blocks anchor sync after process death.
        # Re-establish the shared file before judging the resume.
        for device in devices:
            if device.has_label("Different files"):
                select_movie(device, video)
        for device in devices:
            wait_player_status(device, "In sync", "shared file in sync after restart")
    if (state := media_state(host)) is None or state[0] != 3:
        ensure_media_playing(host)
    for device in devices:
        wait_until(f"{device.serial}: player did not resume after process death",
                   lambda: (state := media_state(device)) and state[0] == 3, timeout=40)
    positions = {role: media_state_or_fail(device, "after restart")[1]
                 for role, device in zip(ROLES, devices, strict=True)}
    wait_until("restored player position did not advance",
               lambda: all((state := media_state(device)) is not None and state[1] > positions[role] + 500
                           for role, device in zip(ROLES, devices, strict=True)), timeout=25)
    checks["restored_player_media_verified"] = True
    checks["player_process_death_recovered"] = True
    for device in devices:
        return_to_player(device)
    checks["player_restart_screen"] = "player"


def keyguard_showing(device):
    return bool(re.search(r"(?:mKeyguardShowing|isStatusBarKeyguard|mShowingLockscreen|mIsShowing)=true"
                          r"|^\s+showing=true\b", device.shell("dumpsys", "window", "policy"), re.M))


def keyguard(device):
    device.key("KEYCODE_SLEEP")
    time.sleep(1)
    device.key("KEYCODE_WAKEUP")
    wait_until("Keyguard did not appear", lambda: keyguard_showing(device))


def notification_record(device):
    return device.shell("dumpsys", "notification", "--noredact")


def _subtree_nodes(node):
    return node.iter() if hasattr(node, "iter") else (node,)


def _subtree_text(node):
    return " ".join(part for child in _subtree_nodes(node)
                    for part in ((child.get("text") or "").strip(),
                                 (child.get("content-desc") or "").strip()) if part)


def _bounds_of(node):
    values = tuple(map(int, re.findall(r"-?\d+", node.get("bounds") or "")))
    return values if len(values) == 4 else None


def _contains(outer, inner):
    return (outer is not None and inner is not None and
            outer[0] <= inner[0] and outer[1] <= inner[1] and
            outer[2] >= inner[2] and outer[3] >= inner[3])


def _area(bounds):
    return max(0, bounds[2] - bounds[0]) * max(0, bounds[3] - bounds[1])


def keyguard_privacy_verdict(nodes, notification_dump, marker, *, keyguard_showing_now,
                             bounds_of=_bounds_of):
    """Prove the TrainChat card is observable, then that its text is hidden.

    A missing card or an unusable tree is incomplete evidence, not a pass:
    an absent notification cannot demonstrate that its private text is hidden.
    The card must be the only message-notification row in the shade, and its
    title must hash-match the title recorded for the TrainChat notification.
    """
    if not keyguard_showing_now:
        raise ScenarioIncomplete("secure keyguard is not showing")
    lines = notification_dump.splitlines()
    records = {}
    for line in lines:
        if "NotificationRecord" not in line:
            continue
        package = re.search(r"\bpkg=([^\s:]+)", line)
        identifier = re.search(r"\bid=(\d+)", line)
        key = re.search(r"\bkey=([^:\s]+)", line)
        if package is None or identifier is None or key is None:
            continue
        records[key[1]] = {
            "package": package[1],
            "id": int(identifier[1]),
            "category": (re.search(r"\bcategory=(\w+)", line) or [None, None])[1],
            "visibility": (re.search(r"\bvis=(\w+)", line) or [None, None])[1],
        }
    trainchat = {key: value for key, value in records.items()
                 if value["package"] == "dev.trainchat" and value["id"] == 1001}
    if len(trainchat) != 1:
        raise ScenarioIncomplete("exactly one TrainChat notification must be published under keyguard")
    key, record = next(iter(trainchat.items()))
    if record["visibility"] != "PRIVATE":
        raise ScenarioIncomplete("TrainChat notification must be VISIBILITY_PRIVATE")
    messages = [value for value in records.values() if value["category"] == "msg"]
    if len(messages) != 1 or messages[0] != record:
        raise ScenarioIncomplete("the TrainChat notification must be the only message notification")
    if not nodes:
        raise ScenarioIncomplete("keyguard UI tree is empty; privacy cannot be proven")
    start = next(index for index, line in enumerate(lines)
                 if "NotificationRecord" in line and f"key={key}" in line)
    end = next((index for index in range(start + 1, len(lines))
                if "NotificationRecord" in lines[index]), len(lines))
    block = "\n".join(lines[start:end])
    title = re.search(r"android\.title=String \((.*)\)", block)
    if title is None or not title[1].strip():
        raise ScenarioIncomplete("TrainChat notification title is missing from the dump")
    title = title[1].strip()

    rows = []
    for node in nodes:
        if not (node.get("resource-id") or "").endswith("/expandableNotificationRow"):
            continue
        bounds = bounds_of(node)
        if bounds is None or _area(bounds) <= 0:
            continue
        inside = [child for child in nodes
                  if _contains(bounds, bounds_of(child)) and child is not node]
        title_node = next((child for child in inside
                           if (child.get("resource-id") or "") == "android:id/title"), None)
        text_node = next((child for child in inside
                          if (child.get("resource-id") or "") == "android:id/text"), None)
        if title_node is not None and text_node is not None:
            rows.append(("title", node, bounds,
                         title_node.get("text") or "", text_node.get("text") or ""))
            continue
        # Fully redacted platform card (observed on API 36): SystemUI
        # composes no title/text nodes at all for a private notification
        # under "hide sensitive content", only the app name. The row is
        # then the TrainChat card by that app name plus the uniqueness
        # gates above (it is the only message notification published).
        app_node = next((child for child in inside
                         if (child.get("resource-id") or "") == "android:id/app_name_text"), None)
        if (title_node is None and text_node is None and app_node is not None
                and (app_node.get("text") or "").strip() == "TrainChat"):
            rows.append(("app_name_redacted", node, bounds, "", ""))
    if len(rows) != 1:
        raise ScenarioIncomplete("exactly one message notification row must be observable")
    binding, card, bounds, card_title, card_text = rows[0]
    if binding == "title":
        if not card_title or not card_text:
            raise ScenarioIncomplete("message notification row has no title or text")
        if card_title != title:
            raise ScenarioIncomplete("message notification row title does not match the TrainChat record")
    for node in nodes:
        if marker in (node.get("text") or "") or marker in (node.get("content-desc") or ""):
            raise RuntimeError("Message text was visible under keyguard")
    digest = lambda value: hashlib.sha256(value.encode("utf-8")).hexdigest()
    verdict = {
        "keyguard": True,
        "notification_published": True,
        "notification_key": key,
        "notification_visibility": record["visibility"],
        "message_notification_unique": True,
        "ui_nodes": len(nodes),
        "card_observed": True,
        "card_package": card.get("package"),
        "card_resource_id": card.get("resource-id"),
        "card_binding": binding,
        "card_bounds": list(bounds),
        "private_text_observed": False,
    }
    if binding == "title":
        verdict.update({
            "card_title_sha256": digest(card_title),
            "record_title_sha256": digest(title),
            "card_text_sha256": digest(card_text),
            "public_text_observed": card_text == PUBLIC_NOTIFICATION_TEXT,
        })
    else:
        verdict.update({
            "card_title_sha256": digest(""),
            "record_title_sha256": digest(title),
            "card_app_name_sha256": digest("TrainChat"),
            "card_text_sha256": digest(""),
            "card_text_nodes": 0,
            "public_text_observed": False,
        })
    return verdict


def verify_keyguard_privacy(device, marker):
    verdict = keyguard_privacy_verdict(
        device.window(compressed=False),
        notification_record(device),
        marker,
        keyguard_showing_now=keyguard_showing(device),
        bounds_of=device.bounds,
    )
    return {"keyguard_with_notification": True,
            "keyguard_text_hidden_when_enabled": True,
            "keyguard_privacy_evidence": verdict}


def keyguard_states(pair):
    return {role: device.shell("locksettings", "get-disabled", optional=True)
            for role, device in pair.items()}


def prepare_keyguard(pair, saved):
    """Enable the keyguard where it was disabled, one device at a time."""
    for role, device in pair.items():
        if saved.get(role) == "true":
            device.shell("locksettings", "set-disabled", "false", optional=True)


def restore_keyguard(pair, saved):
    """Restore each device independently; a failure on one must not skip the other."""
    for role, device in pair.items():
        try:
            device.shell("wm", "dismiss-keyguard", optional=True)
            # An absent secure setting must never be written back as the string "null".
            if saved.get(role) == "true":
                device.shell("locksettings", "set-disabled", "true", optional=True)
        except Exception:  # noqa: BLE001 - the other role still needs its restore
            continue


def ensure_unlocked(device):
    """Wake and unlock a device left asleep or under keyguard by a prior scenario.

    Best-effort recovery between scenarios only: uiautomator returns a null
    root on a sleeping/locked device, which otherwise cascades into every
    later row. Scenarios that need a keyguard set it up themselves, and the
    PIN cleared here is the runner's own test PIN from the keyguard scenario.
    """
    try:
        device.key("KEYCODE_WAKEUP")
        time.sleep(0.5)
        if keyguard_showing(device):
            device.shell("locksettings", "clear", "--old", "1234", optional=True)
            device.shell("wm", "dismiss-keyguard", optional=True)
            device.key(82)
            wait_until(f"{device.serial}: did not unlock between scenarios",
                       lambda: not keyguard_showing(device), timeout=15)
    except Exception:  # noqa: BLE001 - recovery must not mask the next scenario
        pass


def check_background_playback(host, guest, checks, policy):
    pair = dict(zip(ROLES, (host, guest), strict=True))

    def await_pair_state(expected, description):
        for role, device in pair.items():
            wait_until(f"{role}: {description}",
                       lambda device=device: (state := media_state(device)) is not None
                       and state[0] == expected, timeout=30)
        return {role: state[0] for role, state in media_snapshot(host, guest).items()}

    def synchronized_media(device, command, expected, description, attempts=3):
        """Dispatch a real media key and observe both roles; retry a lost key."""
        history = []
        for attempt in range(attempts):
            if attempt and command == "play":
                state = media_state(device)
                if state is not None and state[0] == 3 and active_media_session(device):
                    dispatch_media(device, "pause")
                    try:
                        await_pair_state(2, "did not pause before retrying play")
                    except RuntimeError as failure:
                        history.append({"attempt": attempt + 1,
                                        "states": {role: (media_state(item) or (None, None))[0]
                                                   for role, item in pair.items()},
                                        "error": f"pause before retrying play: {failure}"})
                        continue
            wait_until(f"{device.serial}: TrainChat media session is not active",
                       lambda: active_media_session(device))
            dispatch_media(device, command)
            try:
                states = await_pair_state(expected, description)
            except RuntimeError as failure:
                history.append({"attempt": attempt + 1,
                                "states": {role: (media_state(item) or (None, None))[0]
                                           for role, item in pair.items()},
                                "error": str(failure)})
                continue
            history.append({"attempt": attempt + 1, "states": states, "error": None})
            return states, history
        raise RuntimeError(f"{device.serial}: {description}; attempts={history}")

    def ensure_playing(device):
        state = media_state(device)
        if state is not None and state[0] == 3:
            return
        if device.has_label("Play"):
            device.click("Play")
        else:
            wait_until(f"{device.serial}: TrainChat media session is not active",
                       lambda device=device: active_media_session(device))
            dispatch_media(device, "play")
        wait_until("Player did not start before media controls check",
                   lambda: (state := media_state(device)) is not None and state[0] == 3, timeout=20)

    def ensure_paused():
        if any((state := media_state(device)) is None or state[0] != 2 for device in pair.values()):
            wait_until("host: TrainChat media session is not active", lambda: active_media_session(host))
            dispatch_media(host, "pause")
        for role, device in pair.items():
            wait_until(f"{role}: media did not pause for the seek check",
                       lambda device=device: (state := media_state(device)) is not None
                       and state[0] == 2, timeout=20)

    def seek_observation(initiator):
        return paused_seek_observation(
            host, guest, initiator, policy, action=lambda device: device.click("+10 s"))

    ensure_playing(host)
    ensure_playing(guest)
    # На паузе позиция меняется только командой, поэтому естественное
    # воспроизведение не может выдать себя за успешную перемотку.
    ensure_paused()
    checks["media_seek_positions"] = {initiator: seek_observation(initiator) for initiator in ROLES}
    # Keyguard может быть отключён независимо на каждом устройстве: сохраняем
    # и восстанавливаем исходное состояние каждой роли отдельно.
    saved_disabled = keyguard_states(pair)
    try:
        prepare_keyguard(pair, saved_disabled)
        checks["keyguard_media_states"] = {}
        for role, device in pair.items():
            ensure_playing(device)
            keyguard(device)
            before = await_pair_state(3, "playback was not active under keyguard")
            require(active_media_session(device), f"{role}: TrainChat is not the active session under keyguard")
            paused, pause_history = synchronized_media(
                device, "pause", 2, "system media pause was not synchronized under keyguard")
            playing, play_history = synchronized_media(
                device, "play", 3, "system media play was not synchronized under keyguard")
            checks["keyguard_media_states"][role] = {
                "before": before, "paused": paused, "playing": playing,
                "attempts": {"pause": pause_history, "play": play_history},
            }
            synchronized_media(device, "pause", 2, "did not leave playback paused before dismissing keyguard")
            device.shell("wm", "dismiss-keyguard")
            wait_until("Keyguard did not dismiss", lambda: not keyguard_showing(device))
        checks["system_media_dispatch_under_keyguard"] = True
        checks["media_controls_both_roles"] = True
    finally:
        restore_keyguard(pair, saved_disabled)


def check_notification_on_device(device, policy):
    timeout = int(policy["history_storage"]["adb_watchdog_seconds"])
    captured = device.shell("am", "instrument", "-w", "-r", "-e", "replyPhase", "capture", "-e", "class",
                            NOTIFICATION_STALE_TEST + "#capturePreviousProcess", HISTORY_RUNNER, timeout=timeout)
    require("OK (1 test)" in captured, f"{device.serial}: failed to capture process context\n{captured}")
    device.shell("am", "force-stop", "dev.trainchat.debug")
    output = device.shell("am", "instrument", "-w", "-r", "-e", "replyPhase", "verify", "-e", "class",
                          NOTIFICATION_STALE_TEST + "#staleRoomAndProcessActionsAreRejectedAndNewReplyStillWorks",
                          HISTORY_RUNNER, timeout=timeout)
    encoded = re.search(r"^INSTRUMENTATION_STATUS: trainchat_notification_stale=(.+)$", output, re.M)
    require("OK (1 test)" in output and encoded is not None,
            f"{device.serial}: notification stale-action fixture failed\n{output}")
    result = json.loads(encoded[1])
    require(all(result.get(key) is True for key in (
        "notification_rendered", "stale_room_rejected", "stale_process_rejected",
        "missing_context_rejected", "valid_context_dispatched",
    )), f"{device.serial}: stale-action fixture did not pass every check")
    require(all(type(result.get(key)) is int and result[key] > 0 for key in ("previous_pid", "current_pid"))
            and result["previous_pid"] != result["current_pid"],
            f"{device.serial}: stale-action fixture did not verify a process restart")
    return {"api": device.api, "test": NOTIFICATION_STALE_TEST, **result}


def check_notification_debug(devices, app, tests, policy):
    payload = {"type": "debug instrumentation", "test": NOTIFICATION_STALE_TEST,
               "app": artifact(app), "tests": artifact(tests), "results": {}}
    for role, device in zip(ROLES, devices, strict=True):
        device.install(app, upgrade=True)
        device.install(tests, upgrade=True)
        payload["results"][role] = check_notification_on_device(device, policy)
    return payload


def check_notifications(host, guest, checks, stale_fixture=None):
    ensure_home(guest)
    guest.click("Settings")
    switch = preference_switch(guest, "Text in notifications")
    if switch.get("checked") != "true":
        guest.tap(switch)
    require(preference_switch(guest, "Text in notifications").get("checked") == "true",
            "Notification text setting did not enable")
    guest.click("Rooms")
    reopen_chat_after_data_check(guest, "guest")
    guest.key(3)
    try:
        wait_until("Guest activity did not leave the foreground", lambda: not re.search(
            r"(?:topResumedActivity|mResumedActivity).*dev\.trainchat",
            guest.shell("dumpsys", "activity", "activities")))
        time.sleep(1)
        check_notification_actions(host, guest, checks, stale_fixture)
    finally:
        guest.shell("cmd", "statusbar", "collapse")
        guest.launch()


def remote_reply_editor(guest):
    """Live SystemUI remote-input editor; coordinates go stale after recreation."""
    editors = [node for node in guest.window(compressed=False)
               if node.get("class") == "android.widget.EditText"]
    require(editors, "notification reply editor is not visible")
    remote = [node for node in editors
              if (node.get("resource-id") or "").endswith("/remote_input_edit_text")]
    require(len(remote) <= 1, "ambiguous SystemUI remote input editors")
    if remote:
        return remote[0]
    focused = [node for node in editors if node.get("focused") == "true"]
    return focused[0] if focused else editors[-1]


def enter_remote_reply(guest, value):
    """Type into the SystemUI remote input; the first character can be lost
    while the input connection is still being set up, so verify and retry."""
    for _ in range(4):
        editor = remote_reply_editor(guest)
        guest.tap(editor)
        guest.enter(value)
        nodes = guest.window(compressed=False)
        current = next((node.get("text") or "" for node in nodes
                        if (node.get("resource-id") or "").endswith("/remote_input_edit_text")), "")
        if not current:
            current = next((node.get("text") or "" for node in nodes
                            if node.get("class") == "android.widget.EditText"), "")
        if current == value:
            return
        guest.shell("input", "keyevent", "KEYCODE_MOVE_END")
        for _ in range(len(current)):
            guest.key(67)
    raise RuntimeError(f"{guest.serial}: notification reply text was not entered")


def send_remote_reply(guest):
    """Re-resolve the send button immediately before the tap."""
    button = guest.find(
        lambda node: (node.get("resource-id") or "").endswith("/remote_input_send"),
        "SystemUI send button")
    require(button.get("enabled") != "false", "SystemUI send button is disabled")
    guest.tap(button)


def open_notification_reply(guest, marker):
    def notification_text(node):
        return marker in node.get("text", "")

    for attempt in range(3):
        guest.shell("cmd", "statusbar", "expand-notifications")
        try:
            guest.find(notification_text, "unlocked message notification", scroll=True, attempts=6)
            break
        except RuntimeError:
            if attempt == 2:
                raise
            # The shade can still be settling after unlock or a reply; retry
            # with a fresh expansion before declaring the notification missing.
            guest.shell("cmd", "statusbar", "collapse")
            time.sleep(1)
    if not guest.has_label("Reply"):
        for node in reversed(guest.window(compressed=False)):
            if not any(notification_text(child) for child in node.iter()):
                continue
            expand = [child for child in node.iter()
                      if child.get("resource-id", "").endswith(("/expand_button", "/expand_button_container"))]
            if expand:
                guest.tap(expand[-1])
                break
    guest.click("Reply", attempts=8)


def check_notification_actions(host, guest, checks, stale_fixture=None):
    send_marker = "matrix-notification"
    ensure_send_control(host)
    host.tap(host.composer())
    host.enter(send_marker)
    host.click("Send message", "Send")
    wait_until("No message notification posted",
               lambda: re.search(r"NotificationRecord.*pkg=dev\.trainchat.*id=1001",
                                 guest.shell("dumpsys", "notification")))
    disabled = guest.shell("locksettings", "get-disabled")
    private_notifications = guest.shell("settings", "get", "secure", "lock_screen_allow_private_notifications")
    checks["keyguard_playback_states"] = {
        role: pause_media_playback(device)
        for role, device in zip(ROLES, (host, guest), strict=True)
    }
    saved_settings = {
        "locksettings_disabled": disabled,
        "lock_screen_allow_private_notifications": private_notifications,
    }
    try:
        if disabled:
            guest.shell("locksettings", "set-disabled", "false")
        # VISIBILITY_PRIVATE is a request; stock SystemUI only redacts on a
        # secure keyguard when the user chose "Hide sensitive content".
        guest.shell("settings", "put", "secure", "lock_screen_allow_private_notifications", "0")
        guest.shell("locksettings", "set-pin", "1234")
        # The verdict gates are timing-sensitive (shade still settling,
        # keyguard re-check racing the wake), so re-lock and re-verify a few
        # times; every attempt must still pass all gates to write evidence.
        reasons = []
        for _attempt in range(3):
            keyguard(guest)
            try:
                checks.update(verify_keyguard_privacy(guest, send_marker))
                break
            except ScenarioIncomplete as failure:
                reasons.append(str(failure))
            except RuntimeError as failure:
                if "could not inspect UI" not in str(failure):
                    raise
                reasons.append(str(failure))
            time.sleep(1)
        else:
            checks["keyguard_privacy_attempts"] = reasons
            raise ScenarioIncomplete(reasons[-1])
    finally:
        guest.shell("locksettings", "clear", "--old", "1234", optional=True)
        guest.shell("wm", "dismiss-keyguard", optional=True)
        if private_notifications in ("0", "1"):
            guest.shell("settings", "put", "secure", "lock_screen_allow_private_notifications",
                        private_notifications, optional=True)
        else:
            guest.shell("settings", "delete", "secure", "lock_screen_allow_private_notifications",
                        optional=True)
        if disabled == "true":
            guest.shell("locksettings", "set-disabled", "true", optional=True)
    restored_settings = {
        "locksettings_disabled": guest.shell("locksettings", "get-disabled"),
        "lock_screen_allow_private_notifications":
            guest.shell("settings", "get", "secure", "lock_screen_allow_private_notifications"),
    }

    def normalized(settings):
        return {
            "locksettings_disabled": "true" if settings["locksettings_disabled"] == "true" else "false",
            "lock_screen_allow_private_notifications":
                settings["lock_screen_allow_private_notifications"]
                if settings["lock_screen_allow_private_notifications"] in ("0", "1") else "null",
        }

    require(normalized(restored_settings) == normalized(saved_settings),
            f"Keyguard or notification privacy setting was not restored: {saved_settings} -> {restored_settings}")
    checks["keyguard_settings_restored"] = {"before": normalized(saved_settings),
                                            "after": normalized(restored_settings)}
    wait_until("Guest keyguard did not dismiss", lambda: not keyguard_showing(guest))
    open_notification_reply(guest, send_marker)
    enter_remote_reply(guest, "matrix-quick-reply")
    send_remote_reply(guest)
    host.label("matrix-quick-reply")
    assert_message_once(host, "matrix-quick-reply")
    checks["quick_reply_reached_room"] = True
    # A new notification is needed after SystemUI handles the previous reply.
    ensure_send_control(host)
    host.tap(host.composer())
    host.enter("matrix-notification-open")
    host.click("Send message", "Send")
    guest.shell("cmd", "statusbar", "expand-notifications")
    guest.tap(guest.find(lambda node: "matrix-notification-open" in node.get("text", ""),
                        "fresh message notification", scroll=True))
    guest.label("matrix-notification-open")
    checks["notification_opened_chat"] = True
    checks["signed_stale_action_limit"] = (
        "SystemUI may remove stale actions; receiver/gateway rejection is verified by debug instrumentation"
    )
    if stale_fixture is None:
        raise RuntimeError("notification stale-action debug evidence is missing")
    results = stale_fixture.get("results", {})
    require(all(results.get(role, {}).get("stale_room_rejected") is True for role in ROLES),
            "stale room quick reply was not rejected on both devices")
    require(all(results.get(role, {}).get("stale_process_rejected") is True for role in ROLES),
            "stale process quick reply was not rejected on both devices")
    checks["stale_room_reply_rejected"] = True
    checks["stale_process_reply_rejected"] = True
    # A fresh valid notification and reply must continue to work after the stale checks.
    guest.key(3)
    wait_until("Guest activity did not leave the foreground again", lambda: not re.search(
        r"(?:topResumedActivity|mResumedActivity).*dev\.trainchat",
        guest.shell("dumpsys", "activity", "activities")))
    ensure_send_control(host)
    host.tap(host.composer())
    host.enter("matrix-notification-after-stale")
    host.click("Send message", "Send")
    wait_until("No second message notification posted",
               lambda: re.search(r"NotificationRecord.*pkg=dev\.trainchat.*id=1001",
                                 guest.shell("dumpsys", "notification")))
    open_notification_reply(guest, "matrix-notification-after-stale")
    enter_remote_reply(guest, "matrix-quick-reply-after-stale")
    send_remote_reply(guest)
    host.label("matrix-quick-reply-after-stale")
    assert_message_once(host, "matrix-quick-reply-after-stale")
    checks["new_reply_after_stale_actions"] = True


def pss(device):
    pid = device.shell("pidof", PACKAGE)
    require(pid.isdecimal(), f"{device.serial}: missing app process")
    result = device.shell("dumpsys", "meminfo", pid)
    total = re.search(r"TOTAL PSS:\s+(\d+)", result) or re.search(r"^\s*TOTAL\s+(\d+)", result, re.M)
    require(total is not None, f"{device.serial}: missing TOTAL PSS")
    return {"pid": int(pid), "pss_kib": int(total[1])}


def check_no_crash(device, start):
    log = device.shell(f"logcat -b events -d -T {shlex.quote(start)} -s am_anr am_crash")
    lines = log.splitlines()
    require(not any(TRAINCHAT_CRASH_RE.search(line) for line in lines),
            f"{device.serial}: app crash or ANR during L-01")
    end = device.shell("date", "+%m-%d\\ %H:%M:%S.000")
    return {
        "window_start": start,
        "window_end": end,
        "events": lines,
        "log_sha256": hashlib.sha256(log.encode("utf-8")).hexdigest(),
    }


def measure_storage(devices, app, tests, policy):
    history_policy = policy["history_storage"]
    watchdog = int(history_policy["adb_watchdog_seconds"])
    report = {"type": "debug instrumentation", "test": HISTORY_TEST,
              "app": artifact(app), "tests": artifact(tests),
              "comparison_budget_mib": int(history_policy["file_mib"]),
              "policy": history_policy, "results": {}}
    for role, device in zip(ROLES, devices, strict=True):
        device.install(app, upgrade=True)
        device.install(tests, upgrade=True)
        output = device.shell("am", "instrument", "-w", "-r", "-e", "class", HISTORY_TEST,
                              HISTORY_RUNNER, timeout=watchdog)
        report["results"][role] = parse_l01_instrumentation(output, device.api, policy, expected_tests=2)
    report["storage_decision"] = (
        "Retain current format for the measured workloads"
        if all(sample["within_storage_budget"] and sample.get("read", {}).get("outcome") == "completed"
               and sample.get("write", {}).get("outcome") == "completed"
               and sample.get("open", {}).get("outcome") == "completed"
               and sample.get("messages_verified") is True and sample.get("photos_verified") is True
               for role in report["results"].values() for sample in role["workloads"])
        and all(item.get("migration", {}).get("outcome") == "completed"
                and item.get("source_removed") is True and item.get("messages_verified") is True
                and item.get("photos_verified") is True and item.get("verify_error") in (None, "")
                for role in report["results"].values() for item in role["migration"])
        else "A new format needs a migration that preserves user history"
    )
    return report


def check_qr_fixture(devices, app, tests, policy):
    payload = {"type": "debug instrumentation", "test": QR_TEST,
               "app": artifact(app), "tests": artifact(tests), "results": {}}
    for role, device in zip(ROLES, devices, strict=True):
        device.install(app, upgrade=True)
        device.install(tests, upgrade=True)
        output = device.shell("am", "instrument", "-w", "-r", "-e", "class", QR_TEST, HISTORY_RUNNER,
                              timeout=int(policy["history_storage"]["adb_watchdog_seconds"]))
        encoded = re.search(r"^INSTRUMENTATION_STATUS: trainchat_qr_payload=(.*)$", output, re.M)
        decoded = re.search(r"^INSTRUMENTATION_STATUS: trainchat_qr_decoded=(.*)$", output, re.M)
        require("OK (1 test)" in output and encoded is not None and decoded is not None,
                f"{device.serial}: QR UI round trip failed")
        require(encoded[1].strip() and encoded[1] == decoded[1],
                f"{device.serial}: decoded QR payload differs from the rendered payload")
        payload_sha = hashlib.sha256(encoded[1].encode("utf-8")).hexdigest()
        payload["results"][role] = {"api": device.api, "test": QR_TEST,
                                    "render_and_decode": "passed", "round_trip": True,
                                    "payload_sha256": payload_sha}
    return payload


def soak(devices, photo, seconds, every, output, checks, policy):
    host, guest = devices
    checks.update(samples=[], exchanges=[])
    starts = [device.shell("date", "+%m-%d\\ %H:%M:%S.000") for device in devices]
    start = time.monotonic()
    pids = {}
    round_number = 0
    while True:
        for role, device in zip(ROLES, devices, strict=True):
            sample = pss(device)
            require(pids.setdefault(role, sample["pid"]) == sample["pid"],
                    f"{role}: app process changed during L-01")
            checks["samples"].append({"elapsed_s": round(time.monotonic() - start, 2),
                                      "role": role, **sample})
        for role, sender, recipient_role, recipient in (
            ("host", host, "guest", guest),
            ("guest", guest, "host", host),
        ):
            marker = f"soak-{role}-{round_number:03}"
            exchange(sender, recipient, marker)
            assert_message_once(recipient, marker)
            checks["exchanges"].append({
                "from": role, "to": recipient_role, "marker": marker, "delivered": True,
                "elapsed_s": round(time.monotonic() - start, 2),
            })
        output.write()
        if time.monotonic() >= start + seconds:
            break
        round_number += 1
        time.sleep(max(0, min(start + round_number * every, start + seconds) - time.monotonic()))
    checks["duration_s"] = round(time.monotonic() - start, 2)
    checks["peak_pss_kib"] = {
        role: max(sample["pss_kib"] for sample in checks["samples"] if sample["role"] == role)
        for role in ROLES
    }
    output.write()
    finish_soak_history(devices, photo, checks)
    for role, device, timestamp in zip(ROLES, devices, starts, strict=True):
        checks.setdefault("crash_anr_evidence", {}).setdefault(role, {})["soak"] = check_no_crash(
            device, timestamp)
    checks["crash_or_anr"] = False
    checks["crash_anr_checked_roles"] = list(ROLES)
    minimum_seconds = float(policy["soak"]["minimum_seconds"])
    require(seconds >= minimum_seconds and checks["duration_s"] >= minimum_seconds,
            f"L-01 requires at least {minimum_seconds:g} seconds")


def finish_soak_history(devices, photo, checks, *, already_sent=False):
    host, guest = devices
    caption = "soak-history-photo"
    original_pids = {}
    for role in ROLES:
        role_samples = [sample for sample in checks.get("samples", [])
                        if isinstance(sample, dict) and sample.get("role") == role
                        and type(sample.get("pid")) is int]
        if role_samples:
            original_pids[role] = role_samples[-1]["pid"]
    if not already_sent:
        send_photo(host, guest, caption, photo)
    checks["photo_phase"] = "post_soak"
    # Black-box persistence check. Exact encrypted I/O is measured separately under instrumentation.
    time.sleep(5)
    for device in devices:
        device.stop()
    restart_started = [device.shell("date", "+%m-%d\\ %H:%M:%S.000") for device in devices]
    opened = time.monotonic()
    restore(host, guest, restart_host=True)
    restored_pids = {
        role: pss(device)["pid"] for role, device in zip(ROLES, devices, strict=True)
    }
    require(original_pids and all(restored_pids[role] != original_pids[role] for role in ROLES),
            "L-01 restart did not change both process PIDs")
    checks["restored_pids"] = restored_pids
    checks["restart_samples"] = {}
    checks["photo_content_signal"] = {}
    for role, device in zip(ROLES, devices, strict=True):
        device.label(caption, scroll=True)
        assert_message_once(device, caption)
        checks["photo_content_signal"][role] = observe_photo(device, caption)
        checks.setdefault("restore_to_photo_ms", {})[role] = round((time.monotonic() - opened) * 1000)
        sample = pss(device)
        checks["restart_samples"][role] = {"pid": sample["pid"], "pss_kib": sample["pss_kib"]}
    for role, device, timestamp in zip(ROLES, devices, restart_started, strict=True):
        checks.setdefault("crash_anr_evidence", {}).setdefault(role, {})["restart"] = check_no_crash(
            device, timestamp)
    checks["crash_anr_checked_after_restart"] = True
    checks["photo_reopened_on_both_devices"] = True


def start_candidate(args, devices, evidence, policy):
    host, guest = devices
    for device in devices:
        device.install(args.candidate)
        device.version_code(args.candidate_code)
        device.installed_sha256(evidence.report["candidate"]["sha256"])
        if device is host:
            device.seed_permissions()
        elif device.api >= 33:
            device.grant("POST_NOTIFICATIONS")
        device.shell("input", "keyevent", "KEYCODE_WAKEUP")
        device.shell("wm", "dismiss-keyguard")
        if args.photo:
            seed_media(device, args.photo, "DCIM")
        if args.video:
            seed_media(device, args.video, "Movies")
        if args.different_video and device is guest:
            seed_media(device, args.different_video, "Movies")
        device.launch()
        device.label("Watch together")

    code = create_room(host)
    host.room_identity_sha256 = seeded_room_identity(code)

    def permissions(checks):
        guest.click("Rooms")
        guest.click("Join")
        guest.click("Don’t allow", "Don't allow")
        guest.label("Requires Wi-Fi access")
        checks["wifi_denial_ui"] = True
        guest.click("Allow")
        guest.click("Allow", "While using the app", "While using the app only")
        guest.click("Don’t allow", "Don't allow")
        guest.label("Need access to camera", scroll=True)
        checks["camera_denied"] = True

    if not evidence.row("C-02", "Deny Wi-Fi, grant on retry, deny camera and join by code",
                        permissions, defer=True):
        guest.seed_permissions()
        guest.stop()
        guest.launch()
        open_join(guest)

    def invalid_code(checks):
        request_join(guest, "not-a-room")
        guest.label("Room code not recognized", scroll=True)
        checks["invalid_code_rejected"] = True

    evidence.row("C-01", "Reject an invalid room code and join the same room on retry",
                 invalid_code, defer=True)

    def approval(checks):
        request_join(guest, code)
        host.label("Approve")
        host.key(4)
        guest.label("The host rejected the connection", attempts=20)
        checks["approval_dismissed"] = True
        checks["approval_attempts"] = [{"attempt": 1, "outcome": "dismissed"}]
        before_pid = pss(guest)["pid"]
        guest.stop()
        guest.launch()
        guest.label("Watch together")
        checks["safe_landing"] = "home"
        after_pid = pss(guest)["pid"]
        require(before_pid != after_pid, "Join process restart did not change guest PID")
        checks["join_relaunch_pids"] = {"before": before_pid, "after": after_pid}
        open_join(guest)
        checks["join_process_death_reopened_home"] = True
        port = int(code.split("|", 2)[1])
        guest.enter_room_code(code)
        connect_action = guest.label("Connect using code", scroll=True)
        started = time.monotonic()
        guest.tap(connect_action)
        host.label("Approve")
        pending = approved_socket_peers(host, port)
        require(len(pending) == 1, "Expected one guest socket waiting for approval")
        minimum_timeout = float(policy["approval"]["minimum_timeout_seconds"])
        wait_until("Guest did not retry after approval timeout",
                   lambda: approved_socket_peers(host, port) - pending, timeout=minimum_timeout + 25)
        elapsed = round(time.monotonic() - started, 2)
        require(elapsed >= minimum_timeout,
                f"Approval attempt replaced before its {minimum_timeout:g} s timeout ({elapsed} s from tap)")
        checks["approval_timeout_observed_s"] = elapsed
        checks["approval_attempts"].append({"attempt": 2, "outcome": "timeout"})
        host.label("Approve", attempts=12)
        checks["automatic_retry_observed"] = True

    evidence.row("C-03", "Dismiss and time out approval before a successful retry", approval, defer=True)

    def enter_room(checks):
        if not host.has_label("Approve"):
            request_join(guest, code, retry=True)
        host.click("Approve")
        chat(host, guest)
        c03 = evidence.report["rows"]["C-03"]["checks"]
        c03.setdefault("approval_attempts", []).append({"attempt": 3, "outcome": "approved"})
        for role, sender, recipient in (("host", host, guest), ("guest", guest, host)):
            exchange(sender, recipient, f"clean-{role}")
        checks["text_bidirectional"] = True

    connected = evidence.row("U-03", "Clean install, create/join and bidirectional text", enter_room)
    if connected:
        for row in ("C-01", "C-02", "C-03"):
            evidence.complete(row, extra_checks={"retry_joined": True})
    else:
        for row in ("C-01", "C-02", "C-03"):
            if evidence.report["rows"][row]["result"] != "failed":
                evidence.report["rows"][row].update(
                    result="failed", error="Successful retry was not observed")
        evidence.write()
    return connected


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--host")
    parser.add_argument("--guest")
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--candidate-code", type=int, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--photo", type=Path)
    parser.add_argument("--video", type=Path)
    parser.add_argument("--different-video", type=Path)
    parser.add_argument("--skip-soak", action="store_true", help="diagnostic run; L-01 remains incomplete")
    parser.add_argument("--history-app", type=Path)
    parser.add_argument("--history-tests", type=Path)
    parser.add_argument("--history-storage-budget-mib", type=int)
    parser.add_argument("--policy", type=Path)
    parser.add_argument("--source-commit")
    parser.add_argument("--upgrade-evidence", type=Path, nargs="+", default=[])
    parser.add_argument("--combine", type=Path, nargs="+", help="combine matrix reports for the same candidate")
    parser.add_argument("--soak-seconds", type=int)
    parser.add_argument("--exchange-every", type=int)
    args = parser.parse_args()
    policy = load_policy(args.policy)
    if args.soak_seconds is None:
        args.soak_seconds = int(policy["soak"]["minimum_seconds"])
    if args.exchange_every is None:
        args.exchange_every = int(policy["soak"]["exchange_interval_seconds"])
    if (args.history_storage_budget_mib is not None and
            args.history_storage_budget_mib != int(policy["history_storage"]["file_mib"])):
        parser.error("history storage budget must be recorded in acceptance_policy.json")
    if args.combine:
        if not isinstance(args.source_commit, str) or not COMMIT_RE.fullmatch(args.source_commit):
            message = "--combine requires --source-commit with a full 40-character hexadecimal commit SHA"
            print(message, file=sys.stderr)
            try:
                stale = Evidence(args.output, args.candidate, (), args.candidate_code,
                                 policy_path=args.policy)
            except (OSError, ValueError, ReportError):
                try:
                    args.output.unlink()
                except FileNotFoundError:
                    pass
            else:
                stale.finish(message)
            return 1
        report = Evidence(args.output, args.candidate, (), args.candidate_code,
                          source_commit=args.source_commit, policy_path=args.policy)
        try:
            verify_source_head(args.source_commit)
            combine_runs(report, args.combine, source_commit=args.source_commit)
            attach_upgrades(report, args.upgrade_evidence)
            report.finish()
            validate_report(
                report.report,
                candidate=report.report["candidate"],
                version_code=args.candidate_code,
                expected_source_commit=args.source_commit,
                policy=policy,
            )
        except FIXTURE_ERRORS as error:
            print(str(error), file=sys.stderr)
            report.finish(str(error))
            return 1
        return 0 if report.report["result"] == "passed" else 1
    if args.source_commit is not None and not COMMIT_RE.fullmatch(args.source_commit):
        parser.error("--source-commit must be a full 40-character hexadecimal commit SHA")
    if args.source_commit is not None:
        try:
            verify_source_head(args.source_commit)
        except ValueError as error:
            parser.error(str(error))
    if not args.host or not args.guest:
        parser.error("supply --host and --guest for AVD runs")
    if args.host == args.guest or min(args.soak_seconds, args.exchange_every) <= 0:
        parser.error("expected distinct emulators and positive soak intervals")
    if bool(args.history_app) != bool(args.history_tests):
        parser.error("supply both debug history APKs")
    if args.different_video and (not args.video or args.different_video.name == args.video.name
                                 or artifact(args.video)["sha256"] == artifact(args.different_video)["sha256"]):
        parser.error("different-video must differ in name and content from video")
    devices = tuple(Device(args.adb, serial) for serial in (args.host, args.guest))
    if {device.api for device in devices} != {31, 36}:
        parser.error("expected one API 31 emulator and one API 36 emulator")
    for device in devices:
        if device.shell("pm", "path", PACKAGE, optional=True):
            parser.error(f"{device.serial} already contains {PACKAGE}; use a fresh emulator")
    report = Evidence(args.output, args.candidate, devices, args.candidate_code,
                      source_commit=args.source_commit, policy_path=args.policy)
    error = None
    try:
        attach_upgrades(report, args.upgrade_evidence)
        storage = None
        if args.history_app:
            try:
                storage = measure_storage(devices, args.history_app, args.history_tests, policy)
                report.report["rows"]["L-01"]["checks"]["large_history"] = storage
            except FIXTURE_ERRORS as failure:
                report.report["rows"]["L-01"]["checks"]["debug_error"] = str(failure)
                print(str(failure), file=sys.stderr)
            report.write()
            try:
                qr = check_qr_fixture(devices, args.history_app, args.history_tests, policy)
                report.report["rows"]["C-01"]["checks"]["qr_fixture"] = qr
            except FIXTURE_ERRORS as failure:
                report.report["rows"]["C-01"]["checks"]["qr_fixture_error"] = str(failure)
                print(str(failure), file=sys.stderr)
            try:
                notification_fixture = check_notification_debug(devices, args.history_app, args.history_tests, policy)
                report.report["rows"]["N-01"]["checks"]["stale_action_fixture"] = notification_fixture
            except FIXTURE_ERRORS as failure:
                report.report["rows"]["N-01"]["checks"]["stale_action_fixture_error"] = str(failure)
                print(str(failure), file=sys.stderr)
            report.write()
        if start_candidate(args, devices, report, policy):
            host, guest = devices
            if args.photo and not args.skip_soak:
                def long_session(checks):
                    require(storage is not None, "L-01 is missing the large-history measurements")
                    validate_storage(storage, report.report["roles"], report.policy)
                    soak(devices, args.photo, args.soak_seconds, args.exchange_every, report, checks,
                         report.policy)
                    validate_soak_checks(checks, report.report["roles"], report.policy)
                    checks["storage_source"] = report.path.name
                    checks["soak_source"] = report.path.name

                report.row("L-01", "30-minute session, periodic delivery, peak PSS and photo after relaunch",
                           long_session)
            n01_started = report.row("N-01", "Receive under keyguard, quick reply and open Chat via notification",
                                     lambda checks: check_notifications(
                                         host, guest, checks,
                                         report.report["rows"]["N-01"]["checks"].get("stale_action_fixture"),
                                     ), defer=True)
            started = False
            if args.video:
                started = report.row("P-01", "Two-client play, pause, seek, fullscreen and rotation",
                                     lambda checks: check_player(host, guest, args.video, checks, policy), defer=True)
                if started and n01_started:
                    result = report.report["rows"]["N-01"]
                    report.row("N-01", result["expected"] + " and system media controls under keyguard",
                               lambda checks: check_background_playback(host, guest, checks, policy))
                elif n01_started:
                    result = report.report["rows"]["N-01"]
                    result.update(result="incomplete",
                                  reason="System media controls under keyguard require a successful P-01 player scenario")
                    report.write()
                if started and args.different_video:
                    for device in devices:
                        ensure_unlocked(device)
                    report.row("P-02", "Observe file mismatch and recover with a shared video",
                               lambda checks: check_mismatch(host, guest, args.video, args.different_video, checks,
                                                             policy))
            elif n01_started:
                result = report.report["rows"]["N-01"]
                result.update(result="incomplete",
                              reason="System media controls under keyguard require --video")
                report.write()
            if args.video:
                for device in devices:
                    ensure_unlocked(device)
                reconnected = report.row(
                    "C-04", "Guest Wi-Fi loss, queued chat and playback recovery without duplicates",
                    lambda checks: check_reconnect(host, guest, checks, args.video),
                )
            else:
                result = report.report["rows"]["C-04"]
                result.update(expected="Guest Wi-Fi loss, queued chat and playback recovery without duplicates",
                              source=report.path.name, result="running", checks={})
                report.write()
                for device in devices:
                    ensure_unlocked(device)
                try:
                    check_reconnect(host, guest, result["checks"], None)
                except FIXTURE_ERRORS as failure:
                    result.update(result="failed", error=str(failure))
                    print(f"C-04: {failure}", file=sys.stderr, flush=True)
                else:
                    result.update(result="incomplete", reason="Playback recovery check requires --video")
                report.write()
                reconnected = result.get("result") == "passed"
            if reconnected:
                for device in (host, guest):
                    if device.has_label("Back"):
                        device.click("Back")
            else:
                for device in devices:
                    ensure_unlocked(device)
                    device.stop()
                restore(host, guest, restart_host=True)
            if started and args.photo:
                for device in (host, guest):
                    ensure_unlocked(device)
                    return_to_player(device)
                report.row("M-01", "Reply, react, edit, delete, send a photo and return to video",
                           lambda checks: check_chat_from_player(host, guest, args.photo, checks))
            if started:
                for device in (host, guest):
                    ensure_unlocked(device)
                    return_to_player(device)
                result = report.report["rows"]["P-01"]
                report.row("P-01", result["expected"] + " and relaunch after player process death",
                           lambda checks: check_player_relaunch(host, guest, devices, checks, args.video))
    except (*FIXTURE_ERRORS, KeyboardInterrupt) as failure:
        error = str(failure) or "Interrupted"
        print(error, file=sys.stderr)
    finally:
        report.finish(error)
    return 0 if report.report["result"] == "passed" else 1


if __name__ == "__main__":
    sys.exit(main())
