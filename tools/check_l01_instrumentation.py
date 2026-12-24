#!/usr/bin/env python3
"""Fail CI when raw large-history instrumentation is missing or over policy."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

from release_report import load_policy, parse_l01_instrumentation

COMMIT_RE = re.compile(r"[0-9a-f]{40}")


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
        raise ValueError("a full 40-character source commit is required for L-01 provenance")
    return value


def with_provenance(result, log_bytes, commit, generated_at=None):
    if not isinstance(commit, str) or not COMMIT_RE.fullmatch(commit):
        raise ValueError("a full 40-character source commit is required for L-01 provenance")
    timestamp = generated_at or datetime.now(timezone.utc)
    provenance = {
        "source_commit": commit,
        "log_sha256": hashlib.sha256(log_bytes).hexdigest(),
        "log_bytes": len(log_bytes),
        "generated_at": timestamp.isoformat(),
    }
    return {**result, **provenance, "provenance": provenance}


def decode_log(data):
    if data.startswith((b"\xff\xfe", b"\xfe\xff")):
        return data.decode("utf-16")
    return data.decode("utf-8", errors="replace")


def verify_output(data, log_bytes, api, commit, policy, *, expected_tests=2):
    """Verify a standalone provenance JSON against the raw log and source commit."""
    if not isinstance(data, dict):
        raise ValueError("L-01 provenance output must be a JSON object")
    if type(data.get("api")) is not int or data["api"] != api:
        raise ValueError(f"L-01 provenance output API does not match {api}")
    expected = parse_l01_instrumentation(
        decode_log(log_bytes), api, policy, expected_tests=expected_tests)
    if data.get("workloads") != expected["workloads"] or data.get("migration") != expected["migration"]:
        raise ValueError("L-01 provenance output measurements do not match the raw log")
    provenance = data.get("provenance")
    fields = {"source_commit", "log_sha256", "log_bytes", "generated_at"}
    if not isinstance(provenance, dict) or set(provenance) != fields:
        raise ValueError("L-01 provenance metadata is missing or malformed")
    if not isinstance(commit, str) or not COMMIT_RE.fullmatch(commit) or provenance["source_commit"] != commit:
        raise ValueError("L-01 provenance source_commit does not match the verified source commit")
    digest = hashlib.sha256(log_bytes).hexdigest()
    if provenance["log_sha256"] != digest or data.get("log_sha256") != digest:
        raise ValueError("L-01 provenance log_sha256 does not match the raw log")
    if (type(provenance["log_bytes"]) is not int or provenance["log_bytes"] != len(log_bytes)
            or data.get("log_bytes") != len(log_bytes)):
        raise ValueError("L-01 provenance log_bytes does not match the raw log")
    for key in ("source_commit", "log_sha256", "log_bytes"):
        if data.get(key) != provenance[key]:
            raise ValueError(f"L-01 provenance {key} differs from the nested provenance record")
    generated = provenance["generated_at"]
    if not isinstance(generated, str):
        raise ValueError("L-01 provenance generated_at is missing")
    try:
        stamp = datetime.fromisoformat(generated)
    except ValueError:
        raise ValueError("L-01 provenance generated_at is not a valid ISO-8601 timestamp")
    if stamp.tzinfo is None:
        raise ValueError("L-01 provenance generated_at must include a timezone offset")
    return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--log", type=Path, required=True)
    parser.add_argument("--api", type=int, choices=(31, 36), required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--policy", type=Path)
    parser.add_argument("--verify", action="store_true",
                        help="verify an existing provenance JSON against the raw log")
    args = parser.parse_args()
    if not args.verify:
        # Never leave a stale passing output behind if this run fails.
        try:
            args.output.unlink()
        except FileNotFoundError:
            pass
    data = args.log.read_bytes()
    policy = load_policy(args.policy)
    if args.verify:
        try:
            existing = json.loads(args.output.read_text(encoding="utf-8"))
        except (OSError, ValueError) as error:
            raise ValueError(f"could not read L-01 provenance output: {error}")
        verify_output(existing, data, args.api, resolve_source_commit(), policy)
        print(f"API {args.api}: L-01 provenance and storage measurements verified")
        return
    # The dedicated run filters exactly LargeHistoryMeasurementTest with its
    # two tests; the shared parser enforces that count and the terminal code.
    output = decode_log(data)
    result = parse_l01_instrumentation(output, args.api, policy, expected_tests=2)
    result = with_provenance(result, data, resolve_source_commit())
    args.output.parent.mkdir(parents=True, exist_ok=True)
    temporary = args.output.with_suffix(args.output.suffix + ".tmp")
    temporary.write_text(json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    temporary.replace(args.output)
    print(f"API {args.api}: L-01 storage and migration passed policy")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, TypeError) as error:
        sys.exit(str(error))
