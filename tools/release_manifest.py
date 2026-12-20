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

R8_MAPPING = "BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map"


def git(*args):
    return subprocess.check_output(["git", *args], text=True, encoding="utf-8").strip()


def artifact(path):
    with path.open("rb") as stream:
        return {"bytes": path.stat().st_size, "sha256": hashlib.file_digest(stream, "sha256").hexdigest()}


def verify_candidate(manifest, commit, version, code, certificate, apk):
    for key, expected in (("schema", 1), ("source_commit", commit), ("version", version),
                          ("version_code", code), ("certificate_sha256", certificate)):
        if manifest.get(key) != expected:
            raise ValueError(f"Candidate manifest mismatch: {key}")
    expected_artifacts = manifest.get("artifacts", {})
    for kind in ("apk", "aab", "mapping"):
        record = expected_artifacts.get(kind, {})
        if (type(record.get("bytes")) is not int or record["bytes"] <= 0
                or not re.fullmatch(r"[0-9a-f]{64}", record.get("sha256", ""))):
            raise ValueError(f"Missing or invalid artifact record: {kind}")
    if expected_artifacts["apk"] != artifact(apk):
        raise ValueError("APK size or SHA-256 differs from the accepted candidate")
    return expected_artifacts["apk"]["sha256"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("create", "verify-tag"))
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--certificate", required=True)
    parser.add_argument("--aab", type=Path)
    parser.add_argument("--mapping", type=Path)
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", args.version) or args.version_code <= 0:
        parser.error("invalid version")
    if not re.fullmatch(r"[0-9a-f]{64}", args.certificate):
        parser.error("expected a lowercase SHA-256 certificate digest")
    commit = git("rev-parse", "HEAD")
    if args.mode == "create":
        if not args.aab or not args.mapping:
            parser.error("create requires --aab and --mapping")
        if git("status", "--porcelain"):
            raise ValueError("Create the publication manifest from a clean checkout of the accepted commit")
        artifacts = {name: artifact(path) for name, path in
                     (("apk", args.apk), ("aab", args.aab), ("mapping", args.mapping))}
        with zipfile.ZipFile(args.aab) as bundle:
            with bundle.open(R8_MAPPING) as mapping:
                mapping_sha256 = hashlib.file_digest(mapping, "sha256").hexdigest()
        if artifacts["mapping"]["sha256"] != mapping_sha256:
            raise ValueError("Mapping differs from the R8 mapping embedded in the AAB")
        manifest = {"schema": 1, "source_commit": commit, "version": args.version,
                    "version_code": args.version_code, "certificate_sha256": args.certificate,
                    "artifacts": artifacts}
        verify_candidate(manifest, commit, args.version, args.version_code, args.certificate, args.apk)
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
