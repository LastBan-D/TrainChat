#!/usr/bin/env python3
"""Verify stale notification replies on an emulator with the debug APKs installed."""

import argparse
from pathlib import Path

from release_acceptance import Device, write_report
from release_matrix import check_notification_on_device
from release_report import load_policy


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--api", required=True, type=int)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    device = Device(args.adb, args.serial)
    if device.api != args.api:
        parser.error(f"{device.serial} is on API {device.api}, expected API {args.api}")
    write_report(args.output, check_notification_on_device(device, load_policy()))


if __name__ == "__main__":
    main()
