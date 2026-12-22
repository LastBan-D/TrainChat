#!/usr/bin/env python3
"""Record accepted artifacts before tagging and verify a published APK against that record."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import zipfile

from release_build_record import artifact, validate_completed_record
from release_report import load_policy, validate_report

R8_MAPPING = "BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map"


def git(*args):
    return subprocess.check_output(["git", *args], text=True, encoding="utf-8").strip()


def valid_artifact(record):
    return (isinstance(record, dict) and set(record) == {"bytes", "sha256"}
            and type(record.get("bytes")) is int and record["bytes"] > 0
            and isinstance(record.get("sha256"), str) and re.fullmatch(r"[0-9a-f]{64}", record["sha256"]))


def verify_candidate(manifest, commit, version, code, certificate, apk):
    if not isinstance(manifest, dict):
        raise ValueError("Candidate manifest must be a JSON object")
    if type(manifest.get("schema")) is not int or manifest.get("schema") != 1:
        raise ValueError("Unsupported candidate manifest schema")
    for key, expected in (("source_commit", commit), ("version", version),
                          ("version_code", code), ("certificate_sha256", certificate)):
        if manifest.get(key) != expected:
            raise ValueError(f"Candidate manifest mismatch: {key}")
    expected_artifacts = manifest.get("artifacts", {})
    if not isinstance(expected_artifacts, dict):
        raise ValueError("Missing artifact records")
    for kind in ("apk", "aab", "mapping"):
        record = expected_artifacts.get(kind, {})
        if not valid_artifact(record):
            raise ValueError(f"Missing or invalid artifact record: {kind}")
    for kind in ("build_record", "acceptance"):
        if kind not in manifest or not valid_artifact(manifest[kind]):
            raise ValueError(f"Missing or invalid evidence record: {kind}")
    if expected_artifacts["apk"] != artifact(apk):
        raise ValueError("APK size or SHA-256 differs from the accepted candidate")
    return expected_artifacts["apk"]["sha256"]


def load_json(path, label):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        raise ValueError(f"Could not read {label}: {error}")


def acceptance_debug_artifacts(report):
    app = tests = None
    for row, key in (("C-01", "qr_fixture"), ("L-01", "large_history")):
        record = report.get("rows", {}).get(row, {})
        if record.get("result") != "passed":
            continue
        block = record.get("checks", {}).get(key)
        if not isinstance(block, dict):
            continue
        app = block.get("app")
        tests = block.get("tests")
    return app, tests


def create_manifest(args):
    if not args.aab or not args.mapping or not args.build_record or not args.acceptance:
        raise ValueError("create requires --aab, --mapping, --build-record and --acceptance")
    if git("status", "--porcelain"):
        raise ValueError("Create the publication manifest from a clean checkout of the accepted commit")
    commit = git("rev-parse", "HEAD")
    build_record = load_json(args.build_record, "build record")
    validate_completed_record(build_record)
    if build_record.get("build_mode") != "isolated-gradle" or build_record.get("build_log_artifact") is None:
        raise ValueError("release acceptance requires an isolated Gradle build record")
    artifacts_from_files = {name: artifact(path) for name, path in
                            (("apk", args.apk), ("aab", args.aab), ("mapping", args.mapping))}
    for key, expected in (("source_commit", commit), ("version", args.version),
                          ("version_code", args.version_code), ("certificate_sha256", args.certificate)):
        if build_record.get(key) != expected:
            raise ValueError(f"Build record mismatch: {key}")
    for kind in ("apk", "aab", "mapping"):
        if build_record["artifacts"][kind] != artifacts_from_files[kind]:
            raise ValueError(f"Build record artifact mismatch: {kind}")
    with zipfile.ZipFile(args.aab) as bundle:
        with bundle.open(R8_MAPPING) as mapping:
            mapping_sha256 = hashlib.file_digest(mapping, "sha256").hexdigest()
    if artifacts_from_files["mapping"]["sha256"] != mapping_sha256:
        raise ValueError("Mapping differs from the R8 mapping embedded in the AAB")
    policy = load_policy()
    if args.policy is not None and load_policy(args.policy) != policy:
        raise ValueError("Publication requires the default acceptance policy")
    acceptance = load_json(args.acceptance, "acceptance report")
    validate_report(acceptance, candidate=artifacts_from_files["apk"],
                    version_code=args.version_code, expected_source_commit=commit,
                    policy=policy, require_complete=True)
    report_debug_app, report_debug_tests = acceptance_debug_artifacts(acceptance)
    build_debug_app = build_record["artifacts"].get("debug_app")
    build_debug_tests = build_record["artifacts"].get("debug_tests")
    if bool(build_debug_app) != bool(build_debug_tests):
        raise ValueError("Build record must contain both debug app and test artifacts")
    if report_debug_app is not None or report_debug_tests is not None:
        if build_debug_app is None or build_debug_tests is None:
            raise ValueError("Build record is missing same-commit debug artifacts used by acceptance")
        if report_debug_app != build_debug_app or report_debug_tests != build_debug_tests:
            raise ValueError("Debug artifact identity differs between build record and acceptance")
    manifest = {
        "schema": 1,
        "source_commit": commit,
        "version": args.version,
        "version_code": args.version_code,
        "certificate_sha256": args.certificate,
        "artifacts": artifacts_from_files,
        "build_record": artifact(args.build_record),
        "acceptance": artifact(args.acceptance),
    }
    verify_candidate(manifest, commit, args.version, args.version_code, args.certificate, args.apk)
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("create", "verify-tag"))
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--certificate", required=True)
    parser.add_argument("--aab", type=Path)
    parser.add_argument("--mapping", type=Path)
    parser.add_argument("--build-record", type=Path)
    parser.add_argument("--acceptance", type=Path)
    parser.add_argument("--policy", type=Path)
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", args.version) or args.version_code <= 0:
        parser.error("invalid version")
    if not re.fullmatch(r"[0-9a-f]{64}", args.certificate):
        parser.error("expected a lowercase SHA-256 certificate digest")
    commit = git("rev-parse", "HEAD")
    if args.mode == "create":
        manifest = create_manifest(args)
        print(json.dumps(manifest, separators=(",", ":"), sort_keys=True))
    else:
        tag = f"refs/tags/v{args.version}"
        if git("cat-file", "-t", tag) != "tag" or git("rev-parse", f"{tag}^{{commit}}") != commit:
            raise ValueError("The accepted manifest must be in an annotated tag for this checkout")
        manifest = json.loads(git("for-each-ref", "--format=%(contents:subject)", tag))
        print(verify_candidate(manifest, commit, args.version, args.version_code, args.certificate, args.apk))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, TypeError, AttributeError, KeyError, zipfile.BadZipFile,
            subprocess.CalledProcessError) as error:
        sys.exit(str(error))
