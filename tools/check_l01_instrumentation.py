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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--log", type=Path, required=True)
    parser.add_argument("--api", type=int, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--policy", type=Path)
    args = parser.parse_args()
    # Never leave a stale passing output behind if this run fails.
    try:
        args.output.unlink()
    except FileNotFoundError:
        pass
    data = args.log.read_bytes()
    if data.startswith((b"\xff\xfe", b"\xfe\xff")):
        output = data.decode("utf-16")
    else:
        output = data.decode("utf-8", errors="replace")
    # The dedicated run filters exactly LargeHistoryMeasurementTest with its
    # two tests; the shared parser enforces that count and the terminal code.
    result = parse_l01_instrumentation(output, args.api, load_policy(args.policy), expected_tests=2)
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
