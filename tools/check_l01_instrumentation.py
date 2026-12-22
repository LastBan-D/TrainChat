#!/usr/bin/env python3
"""Fail CI when raw large-history instrumentation is missing or over policy."""

import argparse
import json
from pathlib import Path
import re
import sys

from release_report import ReportError, load_policy, validate_storage_role

HISTORY_KEY = "trainchat_l01_history"
MIGRATION_KEY = "trainchat_l01_migration"


def status_payload(output: str, key: str):
    values = re.findall(rf"^INSTRUMENTATION_STATUS: {re.escape(key)}=(.*)$", output, re.M)
    if len(values) != 1:
        raise ReportError(f"instrumentation must emit exactly one {key} payload")
    try:
        return json.loads(values[0])
    except ValueError as error:
        raise ReportError(f"instrumentation {key} payload is invalid JSON: {error}") from error


def parse_instrumentation_output(output: str, api: int, policy: dict) -> dict:
    if not re.search(r"^OK \(2 tests?\)$", output, re.M):
        raise ReportError("large-history instrumentation did not report both tests passing")
    workloads = status_payload(output, HISTORY_KEY)
    migration = status_payload(output, MIGRATION_KEY)
    if not isinstance(workloads, list) or not isinstance(migration, list):
        raise ReportError("large-history instrumentation payloads must be arrays")
    file_limit = policy["history_storage"]["file_mib"] * 1024 ** 2
    for workload in workloads:
        if not isinstance(workload, dict):
            raise ReportError("large-history workload must be an object")
        workload["within_storage_budget"] = (
            type(workload.get("encrypted_bytes")) is int
            and 0 < workload["encrypted_bytes"] <= file_limit
        )
    result = {"api": api, "workloads": workloads, "migration": migration}
    validate_storage_role(result, f"API {api}", api, policy["history_storage"])
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--log", type=Path, required=True)
    parser.add_argument("--api", type=int, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--policy", type=Path)
    args = parser.parse_args()
    data = args.log.read_bytes()
    if data.startswith((b"\xff\xfe", b"\xfe\xff")):
        output = data.decode("utf-16")
    else:
        output = data.decode("utf-8", errors="replace")
    output = output.replace("\r\n", "\n")
    result = parse_instrumentation_output(output, args.api, load_policy(args.policy))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(f"API {args.api}: L-01 storage and migration passed policy")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, TypeError) as error:
        sys.exit(str(error))
