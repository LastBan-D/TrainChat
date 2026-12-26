#!/usr/bin/env python3
"""Shared validation for TrainChat acceptance reports."""

from __future__ import annotations

from datetime import datetime
import hashlib
import json
import math
from pathlib import Path
import re

REPORT_SCHEMA = 6
UPGRADE_SCHEMA = 2
ROLES = ("host", "guest")
PUBLIC_NOTIFICATION_TEXT = "New message"
UPGRADE_SEEDED_TEXTS = ("acceptance-before-upgrade-host", "acceptance-before-upgrade-guest")
UPGRADE_EXPECTED_SETTING = ("pause_in_background", "true")
KEYGUARD_SETTING_DOMAINS = {
    "locksettings_disabled": {"true", "false"},
    "lock_screen_allow_private_notifications": {"0", "1", "null"},
}
ROWS = ("U-01", "U-02", "U-03", "C-01", "C-02", "C-03", "C-04",
        "P-01", "P-02", "M-01", "N-01", "L-01")
PUBLISHED_BASELINES = {
    "241": {
        "bytes": 6855851,
        "sha256": "4fb6ca9c5260cf90efef0e60be66915568533babaae506ad2e6c74b9c2477008",
        "version_code": 37,
    },
    "233": {
        "bytes": 8299511,
        "sha256": "d577a6ba28aedbe1ee4ae98a9eccc3e516aaf2e647d1130bf84f4369711bab84",
        "version_code": 35,
    },
}
DEFAULT_POLICY = Path(__file__).with_name("acceptance_policy.json")
SHA256_RE = re.compile(r"[0-9a-f]{64}")
COMMIT_RE = re.compile(r"[0-9a-f]{40}")
TRAINCHAT_CRASH_RE = re.compile(r"\bdev\.trainchat(?:\.debug)?(?=[,./:\]\s]|$)")
KEYGUARD_REDACTED_TEXTS = ("Contents hidden", "Содержимое скрыто")
CRASH_WINDOW_RE = re.compile(r"\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}")
MESSAGES_VERIFIED = "messages_verified"
PHOTOS_VERIFIED = "photos_verified"


class ReportError(ValueError):
    """A report or its evidence does not satisfy the acceptance contract."""


def fail(message: str):
    raise ReportError(message)


def load_policy(path: Path | str | None = None) -> dict:
    policy_path = Path(path) if path is not None else DEFAULT_POLICY
    try:
        policy = json.loads(policy_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        fail(f"invalid acceptance policy: {error}")
    if not isinstance(policy, dict) or type(policy.get("schema")) is not int or policy["schema"] != 1:
        fail("unsupported acceptance policy schema")
    history = policy.get("history_storage")
    soak = policy.get("soak")
    if not isinstance(history, dict) or not isinstance(soak, dict):
        fail("acceptance policy is missing history_storage or soak")
    if history.get("message_counts") != [1000, 2500, 5000] or any(
            type(item) is not int for item in history["message_counts"]):
        fail("acceptance policy must define workloads 1000, 2500 and 5000")
    photos_per_message = history.get("photos_per_message")
    if type(photos_per_message) is not int or photos_per_message <= 0:
        fail("acceptance policy has invalid photos_per_message")
    for key in ("write_seconds", "read_seconds"):
        limits = history.get(key)
        if not isinstance(limits, dict) or set(limits) != {"1000", "2500", "5000"}:
            fail(f"acceptance policy is missing {key} limits")
        if any(not positive_number(limits[size]) for size in ("1000", "2500", "5000")):
            fail(f"acceptance policy has invalid {key} values")
    for key in ("open_seconds", "pss_delta_mib", "file_mib"):
        if not positive_number(history.get(key)):
            fail(f"acceptance policy has invalid {key}")
    migration = history.get("migration")
    if not isinstance(migration, dict):
        fail("acceptance policy is missing history_storage.migration")
    counts = migration.get("message_counts")
    if (not isinstance(counts, list) or not counts
            or any(type(item) is not int or item <= 0 for item in counts)
            or len(set(counts)) != len(counts)):
        fail("acceptance policy has invalid migration message_counts")
    formats = migration.get("formats")
    if (not isinstance(formats, list) or not formats
            or any(not isinstance(item, str) or not item for item in formats)
            or len(set(formats)) != len(formats)):
        fail("acceptance policy has invalid migration formats")
    for key in ("seconds", "pss_delta_mib"):
        if not positive_number(migration.get(key)):
            fail(f"acceptance policy has invalid migration {key}")
    if type(history.get("adb_watchdog_seconds")) is not int or history["adb_watchdog_seconds"] <= 0:
        fail("acceptance policy has invalid adb_watchdog_seconds")
    if not positive_number(soak.get("minimum_seconds")):
        fail("acceptance policy has invalid soak minimum_seconds")
    if type(soak.get("minimum_exchanges")) is not int or soak["minimum_exchanges"] <= 0:
        fail("acceptance policy has invalid soak minimum_exchanges")
    if type(soak.get("minimum_samples_per_role")) is not int or soak["minimum_samples_per_role"] < 2:
        fail("acceptance policy has invalid soak minimum_samples_per_role")
    for key in ("sample_interval_seconds", "sample_tolerance_seconds",
                "exchange_interval_seconds", "exchange_tolerance_seconds"):
        if not positive_number(soak.get(key)):
            fail(f"acceptance policy has invalid soak {key}")
    if type(history.get("minimum_phase_samples")) is not int or history["minimum_phase_samples"] < 2:
        fail("acceptance policy has invalid history_storage minimum_phase_samples")
    playback = policy.get("playback")
    if not isinstance(playback, dict):
        fail("acceptance policy is missing playback")
    if not positive_number(playback.get("minimum_seek_ms")):
        fail("acceptance policy has invalid playback minimum_seek_ms")
    if not non_negative_number(playback.get("role_tolerance_ms")):
        fail("acceptance policy has invalid playback role_tolerance_ms")
    mismatch = playback.get("mismatch")
    if not isinstance(mismatch, dict):
        fail("acceptance policy is missing playback.mismatch")
    for key in ("minimum_local_seek_ms", "peer_position_tolerance_ms",
                "minimum_interval_seconds", "minimum_actor_progress_ms"):
        if not positive_number(mismatch.get(key)):
            fail(f"acceptance policy has invalid playback.mismatch {key}")
    approval = policy.get("approval")
    if not isinstance(approval, dict) or not positive_number(approval.get("minimum_timeout_seconds")):
        fail("acceptance policy is missing a valid approval timeout")
    return policy


def positive_number(value) -> bool:
    return type(value) in (int, float) and math.isfinite(value) and value > 0


def non_negative_number(value) -> bool:
    return type(value) in (int, float) and math.isfinite(value) and value >= 0


def require_artifact(record, label: str):
    if not isinstance(record, dict):
        fail(f"{label}: missing artifact record")
    if set(record) != {"bytes", "sha256"}:
        fail(f"{label}: artifact must contain only bytes and sha256")
    if type(record.get("bytes")) is not int or record["bytes"] <= 0:
        fail(f"{label}: artifact bytes must be a positive integer")
    if not isinstance(record.get("sha256"), str) or not SHA256_RE.fullmatch(record["sha256"]):
        fail(f"{label}: artifact sha256 must be lowercase SHA-256")


def require_roles(roles, expected_apis=None):
    if not isinstance(roles, dict) or set(roles) != set(ROLES):
        fail("report roles must contain exactly host and guest")
    apis = []
    serials = []
    for role in ROLES:
        device = roles[role]
        if not isinstance(device, dict):
            fail(f"role {role}: missing device record")
        if type(device.get("api")) is not int or device["api"] not in (31, 36):
            fail(f"role {role}: API must be 31 or 36")
        if not isinstance(device.get("serial"), str) or not device["serial"].strip():
            fail(f"role {role}: serial must be a non-empty string")
        apis.append(device["api"])
        serials.append(device["serial"])
    if sorted(apis) != [31, 36]:
        fail("roles must cover one API 31 and one API 36 device")
    if len(set(serials)) != 2:
        fail("roles must use distinct device serials")
    if expected_apis is not None and sorted(expected_apis) != sorted(apis):
        fail("roles do not match the expected API coverage")


def require_artifacts_match(actual, expected, label: str):
    require_artifact(actual, label)
    require_artifact(expected, f"expected {label}")
    if actual != expected:
        fail(f"{label}: artifact identity does not match the expected bytes/SHA-256")


def _require_role_apis(roles, expected_roles, label):
    for role in ROLES:
        if roles[role]["api"] != expected_roles[role]["api"]:
            fail(f"{label}: role {role} API does not match the report roles")


def validate_storage(storage: dict, roles: dict, policy: dict):
    if not isinstance(storage, dict):
        fail("large-history storage evidence is missing")
    if storage.get("type") != "debug instrumentation":
        fail("large-history storage must come from debug instrumentation")
    if storage.get("test") != "dev.trainchat.data.LargeHistoryMeasurementTest":
        fail("large-history storage names an unexpected instrumentation test")
    require_artifact(storage.get("app"), "large-history debug app")
    require_artifact(storage.get("tests"), "large-history debug test APK")
    results = storage.get("results")
    if not isinstance(results, dict) or set(results) != set(ROLES):
        fail("large-history results must contain exactly host and guest")
    history = policy["history_storage"]
    for role in ROLES:
        validate_storage_role(results[role], role, roles[role]["api"], history)


def validate_storage_role(entry: dict, role: str, expected_api: int, history: dict):
    """Validate one API's raw instrumentation payload against the shared L-01 policy."""
    if not isinstance(entry, dict):
        fail(f"large-history role {role}: missing result")
    if type(entry.get("api")) is not int or entry["api"] != expected_api:
        fail(f"large-history role {role}: API does not match report roles")
    expected_counts = history["message_counts"]
    limit_bytes = history["file_mib"] * 1024 ** 2
    pss_delta_kib = history["pss_delta_mib"] * 1024
    workloads = entry.get("workloads")
    if not isinstance(workloads, list) or len(workloads) != len(expected_counts):
        fail(f"large-history role {role}: expected {len(expected_counts)} workloads")
    if [w.get("message_count") if isinstance(w, dict) else None for w in workloads] != expected_counts or any(
            type(w.get("message_count")) is not int for w in workloads):
        fail(f"large-history role {role}: workload message counts must be {expected_counts}")
    for workload in workloads:
        count = workload["message_count"]
        label = f"large-history {role} {count}"
        photo_count = workload.get("photo_count")
        if type(photo_count) is not int or photo_count != count // history["photos_per_message"]:
            fail(f"{label}: photo_count must be {count // history['photos_per_message']}")
        encrypted_bytes = workload.get("encrypted_bytes")
        if type(encrypted_bytes) is not int or encrypted_bytes <= 0:
            fail(f"{label}: encrypted_bytes must be a positive integer")
        if encrypted_bytes > limit_bytes:
            fail(f"{label}: encrypted file exceeds {history['file_mib']} MiB")
        if workload.get("within_storage_budget") is not True:
            fail(f"{label}: within_storage_budget is not true")
        open_limit = float(history["open_seconds"])
        write_limit, read_limit = float(history["write_seconds"][str(count)]), float(history["read_seconds"][str(count)])
        for phase, seconds_limit in (("open", open_limit), ("write", write_limit), ("read", read_limit)):
            observation = workload.get(phase)
            if not isinstance(observation, dict):
                fail(f"{label}: missing {phase} observation")
            if observation.get("outcome") != "completed":
                fail(f"{label}: {phase}.outcome is {observation.get('outcome')!r}")
            elapsed_ms = observation.get("elapsed_ms")
            if not positive_number(elapsed_ms):
                fail(f"{label}: {phase}.elapsed_ms must be positive")
            if elapsed_ms > seconds_limit * 1000:
                fail(f"{label}: {phase} took {elapsed_ms:.1f} ms, over {seconds_limit:.0f} s")
            initial_pss = observation.get("initial_pss_kib")
            peak_pss = observation.get("sampled_peak_pss_kib")
            sample_count = observation.get("sample_count")
            if type(initial_pss) is not int or initial_pss <= 0:
                fail(f"{label}: {phase}.initial_pss_kib must be positive")
            if type(peak_pss) is not int or peak_pss <= 0:
                fail(f"{label}: {phase}.sampled_peak_pss_kib must be positive")
            if peak_pss < initial_pss:
                fail(f"{label}: {phase} sampled peak PSS is below initial PSS")
            if peak_pss - initial_pss > pss_delta_kib:
                fail(f"{label}: {phase} peak PSS exceeded initial by "
                     f"{(peak_pss - initial_pss) / 1024:.1f} MiB, over {history['pss_delta_mib']} MiB")
            minimum_samples = history["minimum_phase_samples"]
            if type(sample_count) is not int or sample_count < minimum_samples:
                fail(f"{label}: {phase}.sample_count must be at least {minimum_samples}")
        read_observation = workload.get("read", {})
        if workload.get(MESSAGES_VERIFIED) is not True and read_observation.get(MESSAGES_VERIFIED) is not True:
            fail(f"{label}: reopened messages were not verified")
        if workload.get(PHOTOS_VERIFIED) is not True and read_observation.get(PHOTOS_VERIFIED) is not True:
            fail(f"{label}: reopened photos were not verified")
    validate_migration(entry.get("migration"), role, history)


def validate_migration(migration, role: str, history: dict):
    if not isinstance(migration, list):
        fail(f"large-history role {role}: migration evidence is missing")
    policy = history["migration"]
    expected_formats = policy["formats"]
    expected_counts = policy["message_counts"]
    if len(migration) != len(expected_formats) * len(expected_counts):
        fail(f"large-history role {role}: expected {len(expected_formats) * len(expected_counts)} migration workloads")
    seen = set()
    limit_bytes = history["file_mib"] * 1024 ** 2
    pss_delta_kib = policy["pss_delta_mib"] * 1024
    for workload in migration:
        if not isinstance(workload, dict):
            fail(f"large-history role {role}: migration workload must be an object")
        fmt = workload.get("format")
        count = workload.get("message_count")
        if fmt not in expected_formats or type(count) is not int or count not in expected_counts:
            fail(f"large-history role {role}: unexpected migration workload {fmt!r}/{count!r}")
        if (fmt, count) in seen:
            fail(f"large-history role {role}: duplicate migration workload {fmt}/{count}")
        seen.add((fmt, count))
        label = f"large-history {role} migration {fmt} {count}"
        photo_count = workload.get("photo_count")
        if type(photo_count) is not int or photo_count != count // history["photos_per_message"]:
            fail(f"{label}: photo_count must be {count // history['photos_per_message']}")
        source_bytes = workload.get("source_bytes")
        encrypted_bytes = workload.get("encrypted_bytes")
        for name, value in (("source_bytes", source_bytes), ("encrypted_bytes", encrypted_bytes)):
            if type(value) is not int or value <= 0:
                fail(f"{label}: {name} must be a positive integer")
            if value > limit_bytes:
                fail(f"{label}: {name} exceeds {history['file_mib']} MiB")
        observation = workload.get("migration")
        if not isinstance(observation, dict):
            fail(f"{label}: missing migration observation")
        if observation.get("outcome") != "completed":
            fail(f"{label}: migration.outcome is {observation.get('outcome')!r}")
        elapsed_ms = observation.get("elapsed_ms")
        if not positive_number(elapsed_ms):
            fail(f"{label}: migration.elapsed_ms must be positive")
        if elapsed_ms > float(policy["seconds"]) * 1000:
            fail(f"{label}: migration took {elapsed_ms:.1f} ms, over {policy['seconds']:.0f} s")
        initial_pss = observation.get("initial_pss_kib")
        peak_pss = observation.get("sampled_peak_pss_kib")
        sample_count = observation.get("sample_count")
        if type(initial_pss) is not int or initial_pss <= 0:
            fail(f"{label}: migration.initial_pss_kib must be positive")
        if type(peak_pss) is not int or peak_pss <= 0:
            fail(f"{label}: migration.sampled_peak_pss_kib must be positive")
        if peak_pss < initial_pss:
            fail(f"{label}: migration sampled peak PSS is below initial PSS")
        if peak_pss - initial_pss > pss_delta_kib:
            fail(f"{label}: migration peak PSS exceeded initial by "
                 f"{(peak_pss - initial_pss) / 1024:.1f} MiB, over {policy['pss_delta_mib']} MiB")
        minimum_samples = history["minimum_phase_samples"]
        if type(sample_count) is not int or sample_count < minimum_samples:
            fail(f"{label}: migration.sample_count must be at least {minimum_samples}")
        if workload.get("source_removed") is not True:
            fail(f"{label}: legacy source was not removed after migration")
        if workload.get(MESSAGES_VERIFIED) is not True:
            fail(f"{label}: migrated messages were not verified")
        if workload.get(PHOTOS_VERIFIED) is not True:
            fail(f"{label}: migrated photos were not verified")
        if workload.get("verify_error") not in (None, ""):
            fail(f"{label}: migrated verification reported an error")
    expected = {(fmt, count) for fmt in expected_formats for count in expected_counts}
    if seen != expected:
        fail(f"large-history role {role}: missing migration workloads {sorted(expected - seen)}")


def _parse_crash_window(value, label: str):
    if not isinstance(value, str) or not CRASH_WINDOW_RE.fullmatch(value):
        fail(f"{label} has an invalid timestamp format")
    try:
        return datetime.strptime("2024-" + value, "%Y-%m-%d %H:%M:%S.%f")
    except ValueError:
        fail(f"{label} is not a valid timestamp")


def validate_crash_anr_evidence(checks: dict):
    evidence = checks.get("crash_anr_evidence")
    duration = checks.get("duration_s")
    if not positive_number(duration):
        fail("L-01 soak duration is required to validate crash/ANR windows")
    if not isinstance(evidence, dict) or set(evidence) != set(ROLES):
        fail("L-01 soak crash/ANR log evidence must cover host and guest")
    tolerance = 1.0
    for role in ROLES:
        role_evidence = evidence[role]
        if not isinstance(role_evidence, dict) or set(role_evidence) != {"soak", "restart"}:
            fail(f"L-01 soak crash/ANR evidence for {role} must contain soak and restart windows")
        windows = {}
        for phase in ("soak", "restart"):
            record = role_evidence[phase]
            if not isinstance(record, dict) or set(record) != {"window_start", "window_end", "events", "log_sha256"}:
                fail(f"L-01 soak crash/ANR {role} {phase} evidence is incomplete")
            start = _parse_crash_window(
                record.get("window_start"), f"L-01 soak crash/ANR {role} {phase} window_start")
            end = _parse_crash_window(
                record.get("window_end"), f"L-01 soak crash/ANR {role} {phase} window_end")
            if end <= start:
                fail(f"L-01 soak crash/ANR {role} {phase} window_end must follow window_start")
            windows[phase] = (start, end)
            events = record.get("events")
            if not isinstance(events, list) or any(not isinstance(line, str) for line in events):
                fail(f"L-01 soak crash/ANR {role} {phase} events are invalid")
            for line in events:
                if TRAINCHAT_CRASH_RE.search(line):
                    fail(f"L-01 soak crash/ANR {role} {phase} evidence contains a TrainChat crash or ANR")
            digest = record.get("log_sha256")
            if not isinstance(digest, str) or not SHA256_RE.fullmatch(digest):
                fail(f"L-01 soak crash/ANR {role} {phase} log digest is missing")
            expected_digest = hashlib.sha256("\n".join(events).encode("utf-8")).hexdigest()
            if digest != expected_digest:
                fail(f"L-01 soak crash/ANR {role} {phase} log digest does not match the captured events")
        soak_start, soak_end = windows["soak"]
        restart_start, restart_end = windows["restart"]
        if (soak_end - soak_start).total_seconds() < duration - tolerance:
            fail(f"L-01 soak crash/ANR {role} soak window does not cover the {duration:g} s soak duration")
        if restart_start < soak_start or restart_end > soak_end:
            fail(f"L-01 soak crash/ANR {role} restart window is outside the soak observation window")
        if (restart_start - soak_start).total_seconds() < duration - tolerance:
            fail(f"L-01 soak crash/ANR {role} restart window starts before the soak duration elapsed")


def validate_soak_checks(checks: dict, roles: dict, policy: dict):
    if not isinstance(checks, dict):
        fail("L-01 soak evidence is missing")
    soak = policy["soak"]
    duration = checks.get("duration_s")
    if not positive_number(duration) or duration < soak["minimum_seconds"]:
        fail(f"L-01 soak duration must be at least {soak['minimum_seconds']} seconds")
    exchange_tolerance = float(soak["exchange_tolerance_seconds"])
    exchange_interval = float(soak["exchange_interval_seconds"])
    sample_tolerance = float(soak["sample_tolerance_seconds"])
    exchanges = checks.get("exchanges")
    if not isinstance(exchanges, list) or len(exchanges) < soak["minimum_exchanges"]:
        fail(f"L-01 soak requires at least {soak['minimum_exchanges']} timed exchanges")
    markers = []
    by_direction = {("host", "guest"): [], ("guest", "host"): []}
    previous_exchange_time = -1.0
    for exchange in exchanges:
        if not isinstance(exchange, dict):
            fail("L-01 soak exchanges must be objects with role, marker and elapsed_s")
        marker = exchange.get("marker")
        if not isinstance(marker, str) or not marker:
            fail("L-01 soak exchanges must contain non-empty markers")
        if marker in markers:
            fail("L-01 soak exchanges contain duplicate markers")
        markers.append(marker)
        sender, receiver = exchange.get("from"), exchange.get("to")
        if sender not in ROLES or receiver not in ROLES or sender == receiver:
            fail("L-01 soak exchange has invalid sender/receiver roles")
        if exchange.get("delivered") is not True:
            fail(f"L-01 soak exchange {marker} was not confirmed delivered")
        moment = exchange.get("elapsed_s")
        if not non_negative_number(moment) or moment > duration + exchange_tolerance:
            fail("L-01 soak exchange elapsed_s must be within the session")
        if moment < previous_exchange_time:
            fail("L-01 soak exchange elapsed_s values must be monotonic")
        previous_exchange_time = moment
        by_direction[(sender, receiver)].append(moment)
    if not by_direction[("host", "guest")]:
        fail("L-01 soak has no host-to-guest exchange")
    if not by_direction[("guest", "host")]:
        fail("L-01 soak has no guest-to-host exchange")
    max_exchange_gap = exchange_interval + exchange_tolerance
    for direction, moments in by_direction.items():
        label = f"{direction[0]}->{direction[1]}"
        if moments[0] > max_exchange_gap:
            fail(f"L-01 soak {label} exchanges start too late ({moments[0]:.1f}s)")
        if moments[-1] < duration - max_exchange_gap:
            fail(f"L-01 soak {label} exchanges stop before the end of the session ({moments[-1]:.1f}s of {duration:.1f}s)")
        for earlier, later in zip(moments, moments[1:]):
            if later - earlier > max_exchange_gap:
                fail(f"L-01 soak {label} exchanges are not distributed: gap {later - earlier:.1f}s exceeds {max_exchange_gap:.0f}s")
    samples = checks.get("samples")
    if not isinstance(samples, list) or not samples:
        fail("L-01 soak has no PSS samples")
    pids = {}
    pss_by_role = {role: [] for role in ROLES}
    sample_times = {role: [] for role in ROLES}
    for sample in samples:
        if not isinstance(sample, dict):
            fail("L-01 soak sample must be an object")
        role = sample.get("role")
        if role not in ROLES:
            fail("L-01 soak sample has an unknown role")
        for key in ("pid", "pss_kib"):
            if type(sample.get(key)) is not int or sample[key] <= 0:
                fail(f"L-01 soak sample {role}.{key} must be positive")
        moment = sample.get("elapsed_s")
        if not non_negative_number(moment):
            fail("L-01 soak sample elapsed_s must be non-negative")
        if moment > duration + sample_tolerance:
            fail("L-01 soak sample elapsed_s must be within the session")
        pids.setdefault(role, sample["pid"])
        if pids[role] != sample["pid"]:
            fail(f"L-01 soak PID changed for {role}")
        pss_by_role[role].append(sample["pss_kib"])
        sample_times[role].append(float(moment))
    if set(pids) != set(ROLES):
        fail("L-01 soak samples must cover host and guest")
    sample_gap_limit = float(soak["sample_interval_seconds"]) + sample_tolerance
    minimum_samples = soak["minimum_samples_per_role"]
    for role in ROLES:
        moments = sample_times[role]
        if len(moments) < minimum_samples:
            fail(f"L-01 soak {role} PSS samples must number at least {minimum_samples}")
        if moments[0] > sample_tolerance:
            fail(f"L-01 soak {role} PSS samples start too late ({moments[0]:.1f}s)")
        if moments[-1] < duration - sample_tolerance:
            fail(f"L-01 soak {role} PSS samples stop before the end of the session ({moments[-1]:.1f}s of {duration:.1f}s)")
        if any(later <= earlier for earlier, later in zip(moments, moments[1:])):
            fail(f"L-01 soak {role} PSS sample times must be strictly increasing")
        for earlier, later in zip(moments, moments[1:]):
            if later - earlier > sample_gap_limit:
                fail(f"L-01 soak {role} PSS sample gap {later - earlier:.1f}s exceeds {sample_gap_limit:.0f}s")
    checked_roles = checks.get("crash_anr_checked_roles")
    if (not isinstance(checked_roles, list) or len(checked_roles) != len(ROLES)
            or any(role not in ROLES for role in checked_roles)
            or len(set(checked_roles)) != len(ROLES) or set(checked_roles) != set(ROLES)):
        fail("L-01 soak crash/ANR checks must cover host and guest without duplicates")
    validate_crash_anr_evidence(checks)
    peaks = checks.get("peak_pss_kib")
    if not isinstance(peaks, dict) or set(peaks) != set(ROLES):
        fail("L-01 soak peak_pss_kib must cover host and guest")
    for role in ROLES:
        if type(peaks[role]) is not int or peaks[role] <= 0:
            fail(f"L-01 soak peak PSS for {role} must be positive")
        if peaks[role] != max(pss_by_role[role]):
            fail(f"L-01 soak peak PSS for {role} does not match samples")
    if checks.get("crash_or_anr") is not False:
        fail("L-01 soak crash_or_anr must be false")
    if checks.get("photo_reopened_on_both_devices") is not True:
        fail("L-01 soak did not verify photo recovery on both devices")
    restored = checks.get("restored_pids")
    if not isinstance(restored, dict) or set(restored) != set(ROLES):
        fail("L-01 soak is missing restored PIDs after process restart")
    for role in ROLES:
        if type(restored[role]) is not int or restored[role] <= 0:
            fail(f"L-01 soak restored PID for {role} must be positive")
        if restored[role] == pids[role]:
            fail(f"L-01 soak process for {role} was not restarted")
    timings = checks.get("restore_to_photo_ms")
    if not isinstance(timings, dict) or set(timings) != set(ROLES):
        fail("L-01 restore_to_photo_ms must cover host and guest")
    if any(not positive_number(timings[role]) for role in ROLES):
        fail("L-01 restore_to_photo_ms values must be positive")
    if checks.get("photo_phase") not in ("pre_soak", "post_soak"):
        fail("L-01 photo phase must be recorded as pre_soak or post_soak")
    if checks.get("crash_anr_checked_after_restart") is not True:
        fail("L-01 crash/ANR coverage after the restart observation window is missing")
    signals = checks.get("photo_content_signal")
    if not isinstance(signals, dict) or set(signals) != set(ROLES):
        fail("L-01 photo_content_signal must cover host and guest")
    for role in ROLES:
        validate_photo_content(signals[role], "soak-history-photo", f"L-01 {role}")
    restart_samples = checks.get("restart_samples")
    if not isinstance(restart_samples, dict) or set(restart_samples) != set(ROLES):
        fail("L-01 restart_samples must cover host and guest")
    for role in ROLES:
        sample = restart_samples[role]
        if (not isinstance(sample, dict) or type(sample.get("pid")) is not int or
                type(sample.get("pss_kib")) is not int or sample["pid"] <= 0 or sample["pss_kib"] <= 0):
            fail(f"L-01 restart sample for {role} is invalid")
        if sample["pid"] != restored[role]:
            fail(f"L-01 restart sample PID for {role} differs from the restored process")


def validate_qr_fixture(qr: dict, roles: dict):
    if not isinstance(qr, dict):
        fail("C-01 is missing QR fixture evidence")
    if qr.get("type") != "debug instrumentation":
        fail("C-01 QR fixture must come from debug instrumentation")
    if qr.get("test") != "dev.trainchat.PairingQrAcceptanceTest":
        fail("C-01 QR fixture names an unexpected instrumentation test")
    require_artifact(qr.get("app"), "QR debug app")
    require_artifact(qr.get("tests"), "QR debug test APK")
    results = qr.get("results")
    if not isinstance(results, dict) or set(results) != set(ROLES):
        fail("C-01 QR fixture must contain exactly host and guest")
    hashes = []
    for role in ROLES:
        entry = results[role]
        if not isinstance(entry, dict):
            fail(f"C-01 QR fixture role {role}: missing result")
        if type(entry.get("api")) is not int or entry["api"] != roles[role]["api"]:
            fail(f"C-01 QR fixture role {role}: API does not match report roles")
        if entry.get("test") != "dev.trainchat.PairingQrAcceptanceTest":
            fail(f"C-01 QR fixture role {role}: unexpected instrumentation test")
        if entry.get("render_and_decode") != "passed":
            fail(f"C-01 QR fixture role {role}: render and decode did not pass")
        if entry.get("round_trip") is not True:
            fail(f"C-01 QR fixture role {role}: round trip was not verified")
        payload_hash = entry.get("payload_sha256")
        if not isinstance(payload_hash, str) or not SHA256_RE.fullmatch(payload_hash):
            fail(f"C-01 QR fixture role {role}: payload identity is missing")
        hashes.append(payload_hash)
    if len(set(hashes)) != 1:
        fail("C-01 QR fixture payload differs between roles")


def validate_notification_fixture(fixture: dict, roles: dict):
    if not isinstance(fixture, dict):
        fail("N-01 is missing stale-action debug fixture evidence")
    if fixture.get("type") != "debug instrumentation":
        fail("N-01 stale-action fixture must come from debug instrumentation")
    if fixture.get("test") != "dev.trainchat.notify.NotificationStaleReplyTest":
        fail("N-01 stale-action fixture names an unexpected instrumentation test")
    require_artifact(fixture.get("app"), "N-01 debug app")
    require_artifact(fixture.get("tests"), "N-01 debug test APK")
    results = fixture.get("results")
    if not isinstance(results, dict) or set(results) != set(ROLES):
        fail("N-01 stale-action fixture must contain exactly host and guest")
    for role in ROLES:
        entry = results[role]
        if not isinstance(entry, dict):
            fail(f"N-01 stale-action fixture role {role}: missing result")
        if type(entry.get("api")) is not int or entry["api"] != roles[role]["api"]:
            fail(f"N-01 stale-action fixture role {role}: API does not match report roles")
        if entry.get("test") != "dev.trainchat.notify.NotificationStaleReplyTest":
            fail(f"N-01 stale-action fixture role {role}: unexpected instrumentation test")
        previous_pid, current_pid = entry.get("previous_pid"), entry.get("current_pid")
        if (type(previous_pid) is not int or type(current_pid) is not int
                or min(previous_pid, current_pid) <= 0 or previous_pid == current_pid):
            fail(f"N-01 stale-action fixture role {role}: process restart was not verified")
        for key in ("notification_rendered", "stale_room_rejected", "stale_process_rejected",
                    "missing_context_rejected", "valid_context_dispatched"):
            if entry.get(key) is not True:
                fail(f"N-01 stale-action fixture role {role}: {key} is not true")


def validate_upgrade_identity(record, label, allowed):
    if not isinstance(record, dict):
        fail(f"{label}: missing installed identity")
    code = record.get("installed_code")
    sha = record.get("installed_sha256")
    if type(code) is not int or code <= 0:
        fail(f"{label}: installed_code must be a positive integer")
    if not isinstance(sha, str) or not SHA256_RE.fullmatch(sha):
        fail(f"{label}: installed_sha256 must be a lowercase SHA-256")
    if allowed.get(code) != sha:
        fail(f"{label}: installed identity {code}/{sha} does not match an expected artifact")


def validate_photo_content(signal, expected_caption, label):
    if not isinstance(signal, dict) or signal.get("caption") != expected_caption:
        fail(f"{label}: expected attachment caption is missing")
    pixels = signal.get("rgb_samples")
    if (not isinstance(pixels, list) or len(pixels) != 9 or any(
        not isinstance(pixel, list) or len(pixel) != 3 or
        any(type(channel) is not int or not 0 <= channel <= 255 for channel in pixel)
        for pixel in pixels
    )):
        fail(f"{label}: rendered attachment RGB samples are missing or invalid")
    if sum(red >= 225 and 125 <= green <= 194 and blue <= 45 for red, green, blue in pixels) < 8:
        fail(f"{label}: rendered attachment does not match the orange fixture")


def validate_upgrade_phase_roles(phase, label, allowed, candidate, required_data, check_data,
                                 seeded_room=None, phase_name=None):
    roles = phase.get("roles")
    if not isinstance(roles, dict) or set(roles) != set(ROLES):
        fail(f"{label}: phase roles must contain exactly host and guest")
    for role in ROLES:
        record = roles[role]
        validate_upgrade_identity(record, f"{label} {role}", allowed)
        if candidate is not None:
            code, sha = record.get("installed_code"), record.get("installed_sha256")
            if code != candidate[0] or sha != candidate[1]:
                fail(f"{label} {role}: role is not on the candidate build at this phase")
        if check_data:
            items = record.get("data_items")
            if not isinstance(items, list) or any(not isinstance(item, str) for item in items):
                fail(f"{label} {role}: data_items must be a list of verified objects")
            missing = sorted(set(required_data) - set(items))
            if missing:
                fail(f"{label} {role}: missing preserved data evidence for {', '.join(missing)}")
        if seeded_room is not None:
            pid = record.get("pid")
            if type(pid) is not int or pid <= 0:
                fail(f"{label} {role}: pid must be a positive integer")
            observations = record.get("observations")
            if not isinstance(observations, dict):
                fail(f"{label} {role}: independent phase observations are missing")
            if observations.get("phase") != phase_name:
                fail(f"{label} {role}: observations are not bound to phase {phase_name!r}")
            seeded = observations.get("seeded_texts")
            if (not isinstance(seeded, list) or len(seeded) != len(UPGRADE_SEEDED_TEXTS) or
                    any(not isinstance(text, str) or not text.strip() for text in seeded) or
                    len(set(seeded)) != len(UPGRADE_SEEDED_TEXTS) or
                    set(seeded) != set(UPGRADE_SEEDED_TEXTS)):
                fail(f"{label} {role}: expected upgrade seeded texts were not observed")
            validate_photo_content(observations.get("attachment"), "acceptance-upgrade-photo", f"{label} {role}")
            if observations.get("reaction") is not True:
                fail(f"{label} {role}: expected reaction was not observed")
            setting = observations.get("setting")
            if not isinstance(setting, str) or setting.count("=") != 1:
                fail(f"{label} {role}: non-default setting was not observed")
            setting_key, setting_value = setting.split("=", 1)
            expected_key, expected_value = UPGRADE_EXPECTED_SETTING
            if setting_key != expected_key or setting_value != expected_value:
                fail(f"{label} {role}: expected setting {expected_key}={expected_value} was not observed")
            if observations.get("recent_room_sha256") != seeded_room:
                fail(f"{label} {role}: original recent room was not observed")
            if observations.get("settings_reopened") is not True:
                fail(f"{label} {role}: Settings was not reopened in this phase")
            if observations.get("rooms_reopened") is not True:
                fail(f"{label} {role}: Rooms was not reopened in this phase")


def validate_upgrade_phases(run, label, required_keys, required_data, *, expected_first=None):
    if type(run.get("schema")) is not int or run.get("schema") != UPGRADE_SCHEMA:
        fail(f"{label}: unsupported upgrade report schema {run.get('schema')!r}")
    baseline = run["baseline"]
    candidate_artifact = run.get("candidate")
    require_artifact(candidate_artifact, f"{label} candidate")
    candidate_code = run.get("candidate_code")
    baseline_code = run["baseline_code"]
    if type(candidate_code) is not int or candidate_code <= baseline_code:
        fail(f"{label}: candidate_code must be newer than baseline_code")
    candidate_sha = candidate_artifact["sha256"]
    baseline_sha = baseline["sha256"]
    allowed = {baseline_code: baseline_sha, candidate_code: candidate_sha}
    candidate = (candidate_code, candidate_sha)
    phases = run.get("phases")
    if not isinstance(phases, dict) or not phases:
        fail(f"{label}: phases with per-role observations are missing")
    if any(not isinstance(name, str) or not name for name in phases):
        fail(f"{label}: phase names must be non-empty strings")
    legacy = run.get("legacy_233")
    if type(legacy) is not bool:
        fail(f"{label}: legacy_233 flag must be a boolean")
    declared_first = run.get("first_upgrade")
    if legacy:
        if declared_first is not None:
            fail(f"{label}: legacy upgrade must not declare a first_upgrade role")
        if "mixed" in phases:
            fail(f"{label}: legacy upgrade must not contain a mixed-version phase")
    else:
        if declared_first not in ROLES:
            fail(f"{label}: first_upgrade must declare host or guest")
        if expected_first is not None and declared_first != expected_first:
            fail(f"{label}: declared first_upgrade {declared_first!r} does not match evidence key {expected_first!r}")
    required_phases = {"reopen", "restart"}
    if not legacy:
        required_phases.add("mixed")
    missing_phases = sorted(required_phases - set(phases))
    if missing_phases:
        fail(f"{label}: missing required phases: {', '.join(missing_phases)}")
    full_evidence = "photos" in required_data
    seeded_room = run.get("seeded_room_sha256")
    if full_evidence and (not isinstance(seeded_room, str) or not SHA256_RE.fullmatch(seeded_room)):
        fail(f"{label}: seeded room identity is missing")
    for phase_name in ("reopen", "restart"):
        if phase_name not in phases:
            continue
        phase = phases[phase_name]
        if not isinstance(phase, dict):
            fail(f"{label} {phase_name}: phase record must be an object")
        validate_upgrade_phase_roles(phase, f"{label} {phase_name}", allowed, candidate,
                                     required_data, check_data=True,
                                     seeded_room=seeded_room if full_evidence else None,
                                     phase_name=phase_name)
    if full_evidence and "reopen" in phases and "restart" in phases:
        reopen_roles = phases["reopen"].get("roles") if isinstance(phases["reopen"], dict) else None
        restart_roles = phases["restart"].get("roles") if isinstance(phases["restart"], dict) else None
        if isinstance(reopen_roles, dict) and isinstance(restart_roles, dict):
            for role in ROLES:
                reopen_pid = reopen_roles.get(role, {}).get("pid") if isinstance(reopen_roles.get(role), dict) else None
                restart_pid = restart_roles.get(role, {}).get("pid") if isinstance(restart_roles.get(role), dict) else None
                if type(reopen_pid) is int and type(restart_pid) is int and reopen_pid == restart_pid:
                    fail(f"{label} restart {role}: process PID did not change after restart")
    if "mixed" in phases:
        mixed = phases["mixed"]
        if not isinstance(mixed, dict):
            fail(f"{label} mixed: phase record must be an object")
        validate_upgrade_phase_roles(mixed, f"{label} mixed", allowed, None,
                                     required_data, check_data=False)
        mixed_roles = mixed["roles"]
        codes = {mixed_roles[role]["installed_code"] for role in ROLES}
        if codes != {baseline_code, candidate_code}:
            fail(f"{label} mixed: phases must record one baseline and one candidate peer")
        candidate_roles = [
            role for role in ROLES
            if mixed_roles[role]["installed_code"] == candidate_code
            and mixed_roles[role]["installed_sha256"] == candidate_sha
        ]
        if len(candidate_roles) != 1:
            fail(f"{label} mixed: expected exactly one candidate-installed role")
        if declared_first is not None and candidate_roles[0] != declared_first:
            fail(
                f"{label} mixed: candidate is installed on {candidate_roles[0]}, "
                f"not declared first_upgrade {declared_first}",
            )
        exchanges = mixed.get("exchanges")
        if not isinstance(exchanges, list) or len(exchanges) < 2:
            fail(f"{label} mixed: missing mixed-version exchange observations")
        directions = set()
        markers = set()
        for exchange in exchanges:
            if not isinstance(exchange, dict):
                fail(f"{label} mixed: exchange observations must be objects")
            sender, receiver = exchange.get("from"), exchange.get("to")
            if sender not in ROLES or receiver not in ROLES or sender == receiver:
                fail(f"{label} mixed: exchange has invalid roles")
            marker = exchange.get("marker")
            if not isinstance(marker, str) or not marker.strip():
                fail(f"{label} mixed: exchange marker is missing")
            if marker in markers:
                fail(f"{label} mixed: duplicate exchange marker {marker}")
            markers.add(marker)
            if exchange.get("delivered") is not True:
                fail(f"{label} mixed: marker {marker} was not confirmed delivered")
            marker_count = exchange.get("recipient_marker_count")
            if type(marker_count) is not int or marker_count != 1:
                fail(f"{label} mixed: marker {marker} must be counted exactly once on the recipient")
            sender_identity = {
                "installed_code": exchange.get("sender_code"),
                "installed_sha256": exchange.get("sender_sha256"),
            }
            receiver_identity = {
                "installed_code": exchange.get("receiver_code"),
                "installed_sha256": exchange.get("receiver_sha256"),
            }
            validate_upgrade_identity(sender_identity, f"{label} mixed {marker} sender", allowed)
            validate_upgrade_identity(receiver_identity, f"{label} mixed {marker} receiver", allowed)
            for role, identity in ((sender, sender_identity), (receiver, receiver_identity)):
                observed = mixed_roles[role]
                if (identity["installed_code"] != observed.get("installed_code") or
                        identity["installed_sha256"] != observed.get("installed_sha256")):
                    fail(f"{label} mixed {marker}: {role} identity differs from its phase observation")
            directions.add((sender, receiver))
        if directions != {("host", "guest"), ("guest", "host")}:
            fail(f"{label} mixed: exchanges must cover both directions")


def validate_upgrade_runs(upgrade_runs: dict, roles: dict, *, required_keys, full_data: bool, policy: dict | None = None):
    if not isinstance(upgrade_runs, dict) or set(upgrade_runs) != set(required_keys):
        fail(f"upgrade evidence must contain exactly {', '.join(required_keys)}")
    required = {"text", "photos", "reactions", "settings", "recent rooms"} if full_data else {"text"}
    for key in required_keys:
        run = upgrade_runs[key]
        if not isinstance(run, dict):
            fail(f"upgrade run {key}: missing record")
        if run.get("result") != "passed":
            fail(f"upgrade run {key}: result is not passed")
        baseline = run.get("baseline")
        baseline_code = run.get("baseline_code")
        if key == "legacy":
            expected = PUBLISHED_BASELINES["233"]
        else:
            expected = PUBLISHED_BASELINES["241"]
        require_artifact(baseline, f"upgrade run {key} baseline")
        if type(baseline_code) is not int or baseline_code != expected["version_code"]:
            fail(f"upgrade run {key}: unexpected baseline version code")
        if baseline != {"bytes": expected["bytes"], "sha256": expected["sha256"]}:
            fail(f"upgrade run {key}: baseline APK does not match the published release")
        preserved = run.get("preserved_data")
        if not isinstance(preserved, list) or any(not isinstance(item, str) for item in preserved):
            fail(f"upgrade run {key}: preserved_data must be a list of strings")
        if not required.issubset(set(preserved)):
            fail(f"upgrade run {key}: missing preserved data {sorted(required - set(preserved))}")
        run_devices = run.get("roles") if run.get("roles") is not None else run.get("devices")
        if run_devices is None:
            fail(f"upgrade run {key}: roles are missing")
        require_roles(run_devices)
        _require_role_apis(run_devices, roles, f"upgrade run {key}")
        validate_upgrade_phases(run, f"upgrade run {key}", required_keys, required, expected_first=key)


def required_boolean_checks(checks: dict, row: str, names):
    for name in names:
        if checks.get(name) is not True:
            fail(f"{row}: required check {name} is not true")


def media_state_map(value, label: str) -> dict:
    if not isinstance(value, dict) or set(value) != set(ROLES):
        fail(f"{label} must cover exactly host and guest")
    for role in ROLES:
        state = value[role]
        if type(state) is not int or state not in (2, 3):
            fail(f"{label}.{role} must be playback state 2 or 3")
    return value


def position_map(value, label: str) -> dict:
    if not isinstance(value, dict) or set(value) != set(ROLES):
        fail(f"{label} must cover exactly host and guest")
    for role in ROLES:
        position = value[role]
        if type(position) not in (int, float) or not math.isfinite(position) or position < 0:
            fail(f"{label}.{role} must be a finite non-negative position")
    return value


def validate_paused_seek(observation, label: str, policy: dict, *, previous: dict | None = None) -> dict:
    expected = {"state_before", "position_before", "idle_before", "state_after", "position_after"}
    if not isinstance(observation, dict) or set(observation) != expected:
        fail(f"{label}: paused seek observation is missing")
    tolerance = policy["playback"]["role_tolerance_ms"]
    minimum = policy["playback"]["minimum_seek_ms"]
    for moment in ("state_before", "state_after"):
        states = media_state_map(observation.get(moment), f"{label} {moment}")
        if any(states[role] != 2 for role in ROLES):
            fail(f"{label}: seek must be measured while paused ({moment})")
    idle = observation.get("idle_before")
    if not isinstance(idle, dict) or set(idle) != {"start", "end"}:
        fail(f"{label}: idle before/after samples are missing")
    idle_start = position_map(idle.get("start"), f"{label} idle start")
    idle_end = position_map(idle.get("end"), f"{label} idle end")
    if any(abs(idle_end[role] - idle_start[role]) > tolerance for role in ROLES):
        fail(f"{label}: position advanced while paused; natural playback cannot be excluded")
    before = position_map(observation.get("position_before"), f"{label} before")
    if any(abs(before[role] - idle_end[role]) > tolerance for role in ROLES):
        fail(f"{label}: before position disagrees with the idle sample")
    after = position_map(observation.get("position_after"), f"{label} after")
    for role in ROLES:
        if after[role] < before[role] + minimum:
            fail(f"{label}: seek advanced {role} by less than {minimum} ms")
    if abs(after["host"] - after["guest"]) > tolerance:
        fail(f"{label}: seek positions disagree between roles")
    if previous is not None and any(abs(before[role] - previous[role]) > tolerance for role in ROLES):
        fail(f"{label}: the next seek must start from the previous result")
    return after


def validate_process_death_pids(checks: dict, row: str, name: str):
    pids = checks.get(name)
    if not isinstance(pids, dict) or set(pids) != set(ROLES):
        fail(f"{row}: {name} must record host and guest process restarts")
    for role in ROLES:
        record = pids[role]
        if not isinstance(record, dict) or set(record) != {"before", "after"}:
            fail(f"{row}: {name}.{role} must contain before and after PIDs")
        before, after = record.get("before"), record.get("after")
        if type(before) is not int or before <= 0 or type(after) is not int or after <= 0:
            fail(f"{row}: {name}.{role} PIDs must be positive integers")
        if before == after:
            fail(f"{row}: {name}.{role} process PID did not change")


def validate_row_checks(row: str, record: dict, roles: dict, policy: dict):
    if not isinstance(record, dict):
        fail(f"{row}: row entry must be an object")
    checks = record.get("checks")
    if not isinstance(checks, dict):
        fail(f"{row}: checks must be an object")
    for source in (checks, record):
        for key, value in source.items():
            if (isinstance(key, str) and key.startswith("superseded_")
                    and key.endswith("_failures") and value):
                fail(f"{row}: archived prior failures in {key} cannot be cleared without an explicit retry policy")
    if row == "U-01":
        validate_upgrade_runs(checks.get("upgrade_runs"), roles,
                              required_keys=("host", "guest", "legacy"), full_data=True)
    elif row == "U-02":
        validate_upgrade_runs(checks.get("upgrade_runs"), roles,
                              required_keys=("host", "guest"), full_data=False)
    elif row == "U-03":
        required_boolean_checks(checks, row, ("text_bidirectional",))
    elif row == "C-01":
        required_boolean_checks(checks, row, ("invalid_code_rejected", "retry_joined"))
        validate_qr_fixture(checks.get("qr_fixture"), roles)
    elif row == "C-02":
        required_boolean_checks(checks, row, ("wifi_denial_ui", "camera_denied", "retry_joined"))
    elif row == "C-03":
        required_boolean_checks(checks, row, (
            "approval_dismissed",
            "automatic_retry_observed",
            "retry_joined",
            "join_process_death_reopened_home",
        ))
        timeout = checks.get("approval_timeout_observed_s")
        minimum_timeout = policy["approval"]["minimum_timeout_seconds"]
        if not positive_number(timeout) or timeout < minimum_timeout:
            fail(f"C-03: approval timeout was not observed; expected at least {minimum_timeout:g} s")
        attempts = checks.get("approval_attempts")
        if not isinstance(attempts, list) or len(attempts) < 3:
            fail("C-03: distinct approval attempts are missing")
        attempt_ids, outcomes = set(), set()
        for attempt in attempts:
            if not isinstance(attempt, dict) or type(attempt.get("attempt")) is not int:
                fail("C-03: approval attempt must record an integer attempt id")
            if attempt["attempt"] <= 0 or attempt["attempt"] in attempt_ids:
                fail("C-03: approval attempt ids must be distinct positive integers")
            attempt_ids.add(attempt["attempt"])
            outcome = attempt.get("outcome")
            if outcome not in ("dismissed", "timeout", "approved"):
                fail("C-03: approval attempt outcome is invalid")
            outcomes.add(outcome)
        if outcomes != {"dismissed", "timeout", "approved"}:
            fail("C-03: approval attempts must cover dismissal, timeout and approval")
        pids = checks.get("join_relaunch_pids")
        if not isinstance(pids, dict) or set(pids) != {"before", "after"}:
            fail("C-03: Join relaunch before/after PIDs are missing")
        if (type(pids["before"]) is not int or type(pids["after"]) is not int or
                pids["before"] <= 0 or pids["after"] <= 0 or pids["before"] == pids["after"]):
            fail("C-03: Join process PID did not change")
        landing = checks.get("safe_landing")
        if not isinstance(landing, str) or not landing.strip():
            fail("C-03: safe landing observation is missing")
    elif row == "C-04":
        required_boolean_checks(checks, row, (
            "disconnection_observed",
            "offline_message_enqueued",
            "queued_offline_delivered_once",
            "bidirectional_recovery_without_visible_duplicates",
            "playback_resynchronized",
            "same_room_after_reconnect",
            "automatic_reconnect_observed",
        ))
        before = checks.get("room_identity_before")
        after = checks.get("room_identity_after")
        if (not isinstance(before, dict) or set(before) != set(ROLES) or before != after or
                not isinstance(before["host"], str) or not SHA256_RE.fullmatch(before["host"]) or
                before["host"] != before["guest"]):
            fail("C-04: matching room identities on both roles before and after reconnect are required")
    elif row == "P-01":
        if checks.get("active_media_session_roles") != list(ROLES):
            fail("P-01: an active TrainChat media session is required on both roles")
        frames = checks.get("replacement_frame_markers")
        if not isinstance(frames, dict) or set(frames) != set(ROLES):
            fail("P-01: missing replacement frame observations")
        for role in ROLES:
            markers = frames[role]
            if (not isinstance(markers, list) or len(markers) != 2 or
                    any(not isinstance(marker, str) or
                        not re.fullmatch(r"trainchat_video_frame_(\d+)_(\d+)", marker)
                        for marker in markers) or markers[0] == markers[1]):
                fail(f"P-01: {role} did not render frames on two replacement players")
            tokens = [int(re.fullmatch(r"trainchat_video_frame_(\d+)_(\d+)", marker)[1]) for marker in markers]
            if tokens[0] == tokens[1]:
                fail(f"P-01: {role} reported a new frame marker from the same player instance")
        required_boolean_checks(checks, row, (
            "play_on_both_media_sessions",
            "play_pause_both_media_sessions",
            "fullscreen_survived_rotation",
            "video_position_advances",
            "player_replacement_verified",
            "player_process_death_recovered",
            "restored_player_media_verified",
            "guest_command_outside_player",
        ))
        command_states = checks.get("guest_command_media_states")
        if not isinstance(command_states, dict) or set(command_states) != {"pause", "play"}:
            fail("P-01: guest SystemUI media command observations are missing")
        for command, expected in (("pause", 2), ("play", 3)):
            states = media_state_map(command_states.get(command), f"P-01: guest media {command}")
            if any(states[role] != expected for role in ROLES):
                fail(f"P-01: guest media {command} did not reach state {expected} on both roles")
        controls = checks.get("control_observations")
        if not isinstance(controls, dict) or set(controls) != {"play", "pause", "seek"}:
            fail("P-01: before/after control observations are missing")
        for action, (before_state, after_state) in (("play", (2, 3)), ("pause", (3, 2))):
            observation = controls.get(action)
            if not isinstance(observation, dict) or set(observation) != {"before", "after"}:
                fail(f"P-01: {action} observation is missing")
            before = media_state_map(observation.get("before"), f"P-01: {action} before")
            after = media_state_map(observation.get("after"), f"P-01: {action} after")
            if any(before[role] != before_state for role in ROLES):
                fail(f"P-01: {action} must start from state {before_state} on both roles")
            if any(after[role] != after_state for role in ROLES):
                fail(f"P-01: {action} did not reach state {after_state} on both roles")
        seek = controls.get("seek")
        if not isinstance(seek, dict) or set(seek) != set(ROLES):
            fail("P-01: seek must be initiated by both host and guest")
        host_after = validate_paused_seek(seek.get("host"), "P-01: host-initiated seek", policy)
        guest_after = validate_paused_seek(seek.get("guest"), "P-01: guest-initiated seek", policy,
                                           previous=host_after)
        final_seek = position_map(checks.get("seek_position_ms"), "P-01: seek_position_ms")
        if any(abs(final_seek[role] - guest_after[role]) > policy["playback"]["role_tolerance_ms"]
               for role in ROLES):
            fail("P-01: seek_position_ms disagrees with the last seek observation")
        if checks.get("player_restart_screen") != "player":
            fail("P-01: player process restart active-screen evidence is missing")
        validate_process_death_pids(checks, row, "player_process_death_pids")
    elif row == "P-02":
        required_boolean_checks(checks, row, (
            "different_files_visible",
            "local_controls_isolated",
            "remote_commands_ignored",
            "matched_file_in_sync",
            "fresh_anchor_after_match",
        ))
        commands = checks.get("command_observations")
        if not isinstance(commands, dict):
            fail("P-02: command observations are missing")
        mismatch_policy = policy["playback"]["mismatch"]
        minimum_seek = mismatch_policy["minimum_local_seek_ms"]
        peer_tolerance = mismatch_policy["peer_position_tolerance_ms"]
        minimum_interval = mismatch_policy["minimum_interval_seconds"]
        minimum_progress = mismatch_policy["minimum_actor_progress_ms"]
        for actor, peer in (("host", "guest"), ("guest", "host")):
            name = f"{actor}_command"
            observation = commands.get(name)
            if not isinstance(observation, dict):
                fail(f"P-02: {name} observations are missing")
            for moment in ("before", "after_command", "after_interval"):
                values = observation.get(moment)
                if not isinstance(values, dict) or set(values) != set(ROLES) or any(
                        not isinstance(values[role], dict) or type(values[role].get("state")) is not int or
                        values[role].get("state") not in (2, 3) or
                        not non_negative_number(values[role].get("position_ms")) for role in ROLES):
                    fail(f"P-02: {name} {moment} must record both peers")
            before = observation["before"]
            after_command = observation["after_command"]
            after_interval = observation["after_interval"]
            if before[actor]["state"] != 3 or before[peer]["state"] != 2:
                fail(f"P-02: {name} must start with one playing and one paused peer")
            if after_command[actor]["state"] != 3 or after_interval[actor]["state"] != 3:
                fail(f"P-02: {name} actor must remain playing in after_command and after_interval snapshots")
            if abs(after_command[actor]["position_ms"] - before[actor]["position_ms"]) <= minimum_seek:
                fail(f"P-02: {name} did not cause an observable local seek")
            if after_interval[actor]["position_ms"] < after_command[actor]["position_ms"] + minimum_progress:
                fail(f"P-02: {name} actor position did not advance between after_command and after_interval")
            for moment in ("after_command", "after_interval"):
                observed = observation[moment][peer]
                if observed["state"] != 2 or abs(observed["position_ms"] - before[peer]["position_ms"]) > peer_tolerance:
                    fail(f"P-02: {name} changed the other peer's playback")
            seconds = observation.get("observed_s")
            if not positive_number(seconds) or seconds < minimum_interval:
                fail(f"P-02: {name} did not observe a full {minimum_interval:g}-second paused sync interval")
    elif row == "M-01":
        required_boolean_checks(checks, row, (
            "edit", "reaction", "reply", "delete", "photo",
            "returned_to_video", "chat_process_death_recovered",
            "delivery_read_confirmed",
        ))
        receipts = checks.get("delivery_read")
        if not isinstance(receipts, dict) or set(receipts) != {"host_to_guest", "guest_to_host"}:
            fail("M-01: delivery and read confirmations from both directions are missing")
        markers = set()
        for direction, entry in receipts.items():
            sender, receiver = direction.split("_to_")
            if not isinstance(entry, dict):
                fail(f"M-01: {direction} confirmation is not an object")
            if entry.get("sender") != sender or entry.get("receiver") != receiver:
                fail(f"M-01: {direction} confirmation names the wrong roles")
            marker = entry.get("marker")
            if not isinstance(marker, str) or not marker or marker in markers:
                fail(f"M-01: {direction} marker is missing or duplicated")
            markers.add(marker)
            if entry.get("delivered_label") != "✓✓":
                fail(f"M-01: {direction} delivery was not observed")
            if entry.get("read_label") != "✓✓ read":
                fail(f"M-01: {direction} read confirmation was not observed")
            if entry.get("receiver_was_background") is not True:
                fail(f"M-01: {direction} delivery was not observed before the peer opened Chat")
            delivered, read = entry.get("delivered_s"), entry.get("read_s")
            if not non_negative_number(delivered) or not non_negative_number(read) or read < delivered:
                fail(f"M-01: {direction} read confirmation does not follow delivery")
            if "chat_opened_s" in entry:
                opened = entry["chat_opened_s"]
                if not non_negative_number(opened) or not delivered <= opened <= read:
                    fail(f"M-01: {direction} Chat opening must follow delivery and precede the read confirmation")
        validate_process_death_pids(checks, row, "chat_process_death_pids")
        if checks.get("chat_restart_screen") != "chat":
            fail("M-01: chat process restart active-screen evidence is missing")
    elif row == "N-01":
        required_boolean_checks(checks, row, (
            "keyguard_with_notification",
            "keyguard_text_hidden_when_enabled",
            "quick_reply_reached_room",
            "notification_opened_chat",
            "stale_room_reply_rejected",
            "stale_process_reply_rejected",
            "new_reply_after_stale_actions",
            "system_media_dispatch_under_keyguard",
            "media_controls_both_roles",
        ))
        evidence = checks.get("keyguard_privacy_evidence")
        if not isinstance(evidence, dict):
            fail("N-01: keyguard privacy evidence is missing")
        playback = checks.get("keyguard_playback_states")
        if not isinstance(playback, dict) or set(playback) != set(ROLES):
            fail("N-01: keyguard playback states are missing")
        if any(state is not None and (type(state) is not int or state != 2)
               for state in playback.values()):
            fail("N-01: playback was still running when the keyguard privacy check ran")
        for name, expected in (("keyguard", True), ("notification_published", True),
                               ("card_observed", True), ("private_text_observed", False)):
            if evidence.get(name) is not expected:
                fail(f"N-01: keyguard privacy evidence {name} must be {expected}")
        if type(evidence.get("ui_nodes")) is not int or evidence["ui_nodes"] <= 0:
            fail("N-01: keyguard privacy evidence has no usable UI tree")
        key = evidence.get("notification_key")
        if not isinstance(key, str) or not re.fullmatch(r"0\|dev\.trainchat\|1001\|[^|]*\|\d+", key):
            fail("N-01: keyguard privacy evidence does not identify the TrainChat notification")
        if evidence.get("notification_visibility") != "PRIVATE":
            fail("N-01: keyguard privacy evidence is not for a private notification")
        if evidence.get("message_notification_unique") is not True:
            fail("N-01: keyguard privacy card is not the only message notification")
        if evidence.get("card_package") != "com.android.systemui":
            fail("N-01: keyguard privacy card does not come from SystemUI")
        resource = evidence.get("card_resource_id")
        if not isinstance(resource, str) or not resource.endswith("/expandableNotificationRow"):
            fail("N-01: keyguard privacy card is not a notification row")
        empty_sha = hashlib.sha256(b"").hexdigest()
        binding = evidence.get("card_binding")
        title = evidence.get("card_title_sha256")
        recorded = evidence.get("record_title_sha256")
        digest = evidence.get("card_text_sha256")
        public_text = evidence.get("public_text_observed")
        if type(public_text) is not bool:
            fail("N-01: keyguard privacy card public-text observation is missing or invalid")
        if binding == "title":
            if (not isinstance(title, str) or not SHA256_RE.fullmatch(title)
                    or title != recorded):
                fail("N-01: keyguard privacy card title is not bound to the TrainChat record")
            if not isinstance(digest, str) or not SHA256_RE.fullmatch(digest):
                fail("N-01: keyguard privacy card text identity is missing")
            expected_text_sha = hashlib.sha256(PUBLIC_NOTIFICATION_TEXT.encode("utf-8")).hexdigest()
            if public_text:
                if digest != expected_text_sha:
                    fail("N-01: keyguard privacy card text does not match the public notification text")
            else:
                redacted = {hashlib.sha256(text.encode("utf-8")).hexdigest()
                            for text in KEYGUARD_REDACTED_TEXTS}
                if digest not in redacted:
                    fail("N-01: keyguard privacy card public-text observation is false "
                         "but the card text is not a redacted placeholder")
        elif binding == "app_name_redacted":
            # API 36 composes no title/text nodes for a redacted card; it is
            # bound by the TrainChat app name inside the only message row.
            if evidence.get("card_app_name_sha256") != hashlib.sha256(b"TrainChat").hexdigest():
                fail("N-01: redacted keyguard card is not bound to TrainChat by app name")
            if evidence.get("card_text_nodes") != 0 or digest != empty_sha or title != empty_sha:
                fail("N-01: redacted keyguard card still exposes title or text nodes")
            if not isinstance(recorded, str) or not SHA256_RE.fullmatch(recorded):
                fail("N-01: keyguard privacy record title identity is missing")
            if public_text is not False:
                fail("N-01: redacted keyguard card public-text observation must be false")
        else:
            fail("N-01: keyguard privacy card binding is missing or unknown")
        bounds = evidence.get("card_bounds")
        if (not isinstance(bounds, list) or len(bounds) != 4
                or any(type(value) is not int for value in bounds)
                or bounds[2] <= bounds[0] or bounds[3] <= bounds[1]):
            fail("N-01: keyguard privacy card has no visible bounds")
        restored = checks.get("keyguard_settings_restored")
        if not isinstance(restored, dict) or set(restored) != {"before", "after"}:
            fail("N-01: keyguard settings restoration evidence is missing")
        for moment in ("before", "after"):
            value = restored.get(moment)
            if (not isinstance(value, dict)
                    or set(value) != set(KEYGUARD_SETTING_DOMAINS)):
                fail(f"N-01: keyguard settings {moment} state is incomplete")
            for key, domain in KEYGUARD_SETTING_DOMAINS.items():
                setting_value = value.get(key)
                if not isinstance(setting_value, str) or setting_value not in domain:
                    fail(f"N-01: keyguard settings {moment}.{key} has invalid value {setting_value!r}")
        if restored["before"] != restored["after"]:
            fail("N-01: keyguard and notification privacy settings were not restored")
        seek = checks.get("media_seek_positions")
        if not isinstance(seek, dict) or set(seek) != set(ROLES):
            fail("N-01: media seek observations from both roles are missing")
        host_after = validate_paused_seek(seek.get("host"), "N-01: host-initiated media seek", policy)
        validate_paused_seek(seek.get("guest"), "N-01: guest-initiated media seek", policy,
                             previous=host_after)
        keyguard_states = checks.get("keyguard_media_states")
        if not isinstance(keyguard_states, dict) or set(keyguard_states) != set(ROLES):
            fail("N-01: keyguard media states must cover host and guest")
        for role in ROLES:
            entry = keyguard_states[role]
            if not isinstance(entry, dict):
                fail(f"N-01: keyguard media states for {role} are missing")
            for phase, expected in (("before", 3), ("paused", 2), ("playing", 3)):
                states = media_state_map(entry.get(phase), f"N-01: {role} keyguard {phase}")
                if any(states[peer] != expected for peer in ROLES):
                    fail(f"N-01: {role} keyguard media {phase} did not reach {expected} on both roles")
            attempts = entry.get("attempts")
            if not isinstance(attempts, dict) or set(attempts) != {"pause", "play"}:
                fail(f"N-01: {role} keyguard media attempts are missing")
            for command, expected in (("pause", 2), ("play", 3)):
                history = attempts[command]
                if not isinstance(history, list) or not history:
                    fail(f"N-01: {role} keyguard media {command} has no observed attempt")
                last = history[-1]
                if not isinstance(last, dict):
                    fail(f"N-01: {role} keyguard media {command} attempt is malformed")
                if last.get("error") is not None:
                    fail(f"N-01: {role} keyguard media {command} did not succeed")
                observed = media_state_map(last.get("states"),
                                           f"N-01: {role} keyguard media {command} attempt")
                if any(observed[peer] != expected for peer in ROLES):
                    fail(f"N-01: {role} keyguard media {command} attempt disagrees with the phase")
        limit = checks.get("signed_stale_action_limit")
        if not isinstance(limit, str) or not limit.strip():
            fail("N-01: signed UI stale-action limitation is not recorded")
        validate_notification_fixture(checks.get("stale_action_fixture"), roles)
    elif row == "L-01":
        for key, value in checks.items():
            if (isinstance(key, str) and key.startswith("superseded_")
                    and key.endswith("_failures") and value):
                fail(f"L-01: archived prior failures in {key} cannot be cleared without an explicit retry policy")
        validate_storage(checks.get("large_history"), roles, policy)
        validate_soak_checks(checks, roles, policy)
    else:
        fail(f"unknown acceptance row {row}")


INSTRUMENTATION_HISTORY_KEY = "trainchat_l01_history"
INSTRUMENTATION_MIGRATION_KEY = "trainchat_l01_migration"
INSTRUMENTATION_OK_CODE = -1


def status_payload(output: str, key: str):
    values = re.findall(rf"^INSTRUMENTATION_STATUS: {re.escape(key)}=(.*)$", output, re.M)
    if len(values) != 1:
        fail(f"instrumentation must emit exactly one {key} payload")
    try:
        return json.loads(values[0])
    except ValueError as error:
        fail(f"instrumentation {key} payload is invalid JSON: {error}")


def parse_l01_instrumentation(output: str, api: int, policy: dict, *, expected_tests: int = 2) -> dict:
    """Single strict parser for raw LargeHistoryMeasurementTest output.

    Both the standalone checker and the signed matrix use it, so a malformed
    run cannot pass one path and fail the other.
    """
    text = output.replace("\r\n", "\n").replace("\r", "\n")
    codes = re.findall(r"^INSTRUMENTATION_CODE: (-?\d+)\s*$", text, re.M)
    if len(codes) != 1:
        fail("large-history instrumentation must report exactly one terminal INSTRUMENTATION_CODE")
    if int(codes[0]) != INSTRUMENTATION_OK_CODE:
        fail(f"large-history instrumentation ended with INSTRUMENTATION_CODE {codes[0]}")
    summaries = re.findall(r"^OK \((\d+) tests?\)\s*$", text, re.M)
    if len(summaries) != 1:
        fail("large-history instrumentation must report exactly one OK summary")
    if int(summaries[0]) != expected_tests:
        fail(f"large-history instrumentation ran {summaries[0]} tests, expected {expected_tests}")
    failed = [code for code in re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)\s*$", text, re.M)
              if int(code) < 0]
    if failed:
        fail("large-history instrumentation reported a failed test")
    if re.search(r"^(?:INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|FAILURES!!!)", text, re.M) or \
            "Process crashed" in text:
        fail("large-history instrumentation reported a crash, abort or failure")
    workloads = status_payload(text, INSTRUMENTATION_HISTORY_KEY)
    migration = status_payload(text, INSTRUMENTATION_MIGRATION_KEY)
    if not isinstance(workloads, list) or not isinstance(migration, list):
        fail("large-history instrumentation payloads must be arrays")
    file_limit = policy["history_storage"]["file_mib"] * 1024 ** 2
    for workload in workloads:
        if not isinstance(workload, dict):
            fail("large-history workload must be an object")
        encrypted = workload.get("encrypted_bytes")
        workload["within_storage_budget"] = type(encrypted) is int and 0 < encrypted <= file_limit
    result = {"api": api, "workloads": workloads, "migration": migration}
    validate_storage_role(result, f"API {api}", api, policy["history_storage"])
    return result


def validate_report_header(report: dict, *, candidate=None, version_code=None,
                           expected_source_commit=None):
    if not isinstance(report, dict):
        fail("acceptance report must be a JSON object")
    if type(report.get("schema")) is not int or report.get("schema") != REPORT_SCHEMA:
        fail(f"unsupported acceptance report schema {report.get('schema')!r}; "
             f"schema {REPORT_SCHEMA} is required")
    require_artifact(report.get("candidate"), "report candidate")
    if candidate is not None:
        require_artifacts_match(report["candidate"], candidate, "report candidate")
    if type(report.get("version_code")) is not int or report["version_code"] <= 0:
        fail("report version_code must be a positive integer")
    if version_code is not None and report["version_code"] != version_code:
        fail("report version_code does not match the candidate")
    commit = report.get("source_commit")
    if not isinstance(commit, str) or not COMMIT_RE.fullmatch(commit):
        fail("report source_commit must be a full 40-character hexadecimal commit SHA")
    if expected_source_commit is not None:
        if (not isinstance(expected_source_commit, str)
                or not COMMIT_RE.fullmatch(expected_source_commit)):
            fail("expected source_commit must be a full 40-character hexadecimal commit SHA")
        if commit != expected_source_commit:
            fail("report source_commit differs from the verified build source")
    started = report.get("started_at")
    if not isinstance(started, str) or not started:
        fail("report started_at timestamp is missing")
    try:
        parsed_started = datetime.fromisoformat(started)
    except ValueError:
        fail("report started_at is not a valid ISO-8601 timestamp")
    if parsed_started.tzinfo is None:
        fail("report started_at must include a timezone offset")
    scope = report.get("scope")
    if not isinstance(scope, str) or not scope.strip():
        fail("report scope is missing")
    require_roles(report.get("roles"))
    rows = report.get("rows")
    if not isinstance(rows, dict):
        fail("report rows must be an object")
    unknown = set(rows) - set(ROWS)
    if unknown:
        fail(f"report contains unknown rows: {sorted(unknown)}")


def validate_report(report: dict, *, candidate=None, version_code=None,
                    expected_source_commit=None, policy: dict | None = None,
                    require_complete: bool = False, skip_rows=()):
    policy = policy or load_policy()
    validate_report_header(report, candidate=candidate, version_code=version_code,
                           expected_source_commit=expected_source_commit)
    rows = report["rows"]
    overall = report.get("result")
    if overall not in ("passed", "failed", "incomplete"):
        fail("report result must be passed, failed or incomplete")
    for row_id in ROWS:
        if row_id not in rows:
            continue
        row = rows[row_id]
        if not isinstance(row, dict):
            fail(f"{row_id}: row entry must be an object")
        result = row.get("result")
        if result not in ("passed", "failed", "incomplete", "pending", "running"):
            fail(f"{row_id}: invalid row result {result!r}")
        if not isinstance(row.get("checks", {}), dict):
            fail(f"{row_id}: checks must be an object")
        if result == "passed":
            if not isinstance(row.get("expected"), str) or not row["expected"].strip():
                fail(f"{row_id}: passed row must record its expected behavior")
            if not isinstance(row.get("source"), str) or not row["source"].strip():
                fail(f"{row_id}: passed row must record its evidence source")
            if row_id in skip_rows:
                continue
            try:
                validate_row_checks(row_id, row, report["roles"], policy)
            except ReportError as error:
                fail(f"{row_id}: marked passed but {error}")
        elif result == "failed":
            if not isinstance(row.get("error"), str) or not row["error"].strip():
                fail(f"{row_id}: failed row must record its failure reason")
        elif result in ("pending", "running"):
            if require_complete:
                fail(f"{row_id}: row is still {result}")
    if overall == "passed":
        if report.get("error"):
            fail("report with an error cannot have overall result passed")
        if set(rows) != set(ROWS):
            fail("report with missing rows cannot have overall result passed")
        not_passed = [row_id for row_id in ROWS if rows[row_id].get("result") != "passed"]
        if not_passed:
            fail(f"report result is passed while rows are not passed: {', '.join(not_passed)}")
    debug_identities = []
    if rows.get("C-01", {}).get("result") == "passed" and "C-01" not in skip_rows:
        qr = rows["C-01"]["checks"].get("qr_fixture", {})
        debug_identities.extend((("C-01 debug app", qr.get("app")), ("C-01 debug tests", qr.get("tests"))))
    if rows.get("N-01", {}).get("result") == "passed" and "N-01" not in skip_rows:
        fixture = rows["N-01"]["checks"].get("stale_action_fixture", {})
        debug_identities.extend((("N-01 debug app", fixture.get("app")),
                                 ("N-01 debug tests", fixture.get("tests"))))
    if rows.get("L-01", {}).get("result") == "passed" and "L-01" not in skip_rows:
        storage = rows["L-01"]["checks"].get("large_history", {})
        debug_identities.extend((("L-01 debug app", storage.get("app")),
                                 ("L-01 debug tests", storage.get("tests"))))
    top_debug = report.get("debug_artifacts")
    if top_debug is not None:
        if not isinstance(top_debug, dict) or set(top_debug) != {"app", "tests"}:
            fail("debug_artifacts must contain app and tests artifacts")
        require_artifact(top_debug["app"], "debug_artifacts.app")
        require_artifact(top_debug["tests"], "debug_artifacts.tests")
        debug_identities.extend((("debug_artifacts.app", top_debug["app"]),
                                 ("debug_artifacts.tests", top_debug["tests"])))
    for kind in ("app", "tests"):
        matching = [record for label, record in debug_identities if label.endswith(kind)]
        if matching and any(record != matching[0] for record in matching[1:]):
            fail(f"debug artifact identity mismatch for {kind}")
    if require_complete and overall != "passed":
        fail(f"acceptance report is {overall}, not passed")
    return report
