#!/usr/bin/env python3
"""Fail CI when raw large-history instrumentation is missing or over policy."""

import argparse
import json
from pathlib import Path
import sys

from release_report import load_policy, parse_l01_instrumentation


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
    # The dedicated run filters exactly LargeHistoryMeasurementTest with its
    # two tests; the shared parser enforces that count and the terminal code.
    result = parse_l01_instrumentation(output, args.api, load_policy(args.policy), expected_tests=2)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(f"API {args.api}: L-01 storage and migration passed policy")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, TypeError) as error:
        sys.exit(str(error))
