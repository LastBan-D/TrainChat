#!/usr/bin/env python3
"""Record the verified source commit before a release build and hash its artifacts after."""

import argparse
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import sys
import time
from types import SimpleNamespace
from urllib.parse import urlparse

SHA256_RE = re.compile(r"[0-9a-f]{64}")
VERSION_RE = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+")
COMMIT_RE = re.compile(r"[0-9a-f]{40}")
# Filesystems and archive tools can round timestamps down by a tick. A file
# written immediately after the record start must not be rejected as stale;
# genuinely old build outputs are far outside this tolerance.
FRESHNESS_TOLERANCE_SECONDS = 2.0


def git(*args):
    return subprocess.check_output(["git", *args], text=True, encoding="utf-8").strip()


def artifact(path):
    with path.open("rb") as stream:
        return {"bytes": path.stat().st_size, "sha256": hashlib.file_digest(stream, "sha256").hexdigest()}


def gradle_version(root=Path(".")):
    source = (root / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    code = re.search(r"versionCode\s*=\s*(\d+)", source)
    name = re.search(r'versionName\s*=\s*"([^"]+)"', source)
    if not code or not name:
        raise ValueError("app/build.gradle.kts does not define versionCode/versionName")
    return name.group(1), int(code.group(1))


def require_clean_checkout():
    if git("status", "--porcelain"):
        raise ValueError("release build requires a clean worktree before and after the build")
    commit = git("rev-parse", "HEAD")
    if not COMMIT_RE.fullmatch(commit):
        raise ValueError("could not resolve the release source commit")
    return commit


def fresh_artifact(path, started_at, finished_at=None):
    if finished_at is None:
        finished_at = time.time()
    mtime = path.stat().st_mtime
    if mtime < started_at - FRESHNESS_TOLERANCE_SECONDS:
        raise ValueError(f"artifact predates the build record: {path}")
    if mtime > finished_at + FRESHNESS_TOLERANCE_SECONDS:
        raise ValueError(f"artifact was modified after the build finished: {path}")
    return artifact(path)


def is_remote_log_reference(reference):
    # Windows drive-letter and UNC paths are local even though urlparse sees a scheme.
    if re.match(r"^[A-Za-z]:[\\/]", reference) or reference.startswith("\\\\"):
        return False
    return bool(urlparse(reference).scheme)


def build_log_artifact(reference, started_at, finished_at=None):
    if is_remote_log_reference(reference):
        parsed = urlparse(reference)
        if parsed.scheme != "https" or not parsed.netloc:
            raise ValueError("build log URL must use HTTPS")
        return None
    path = Path(reference)
    if not path.is_file():
        raise ValueError("local build log does not exist")
    fresh_artifact(path, started_at, finished_at)
    contents = path.read_bytes()
    if not contents:
        raise ValueError("local build log is empty")
    text = contents.decode("utf-8", errors="replace")
    if "BUILD SUCCESSFUL" not in text or "BUILD FAILED" in text:
        raise ValueError("local build log does not show a successful Gradle build")
    return {"bytes": len(contents), "sha256": hashlib.sha256(contents).hexdigest()}


def require_timestamp(record, key):
    value = record.get(key)
    if not isinstance(value, str) or not value:
        raise ValueError(f"build record is missing {key}")
    try:
        parsed = datetime.fromisoformat(value)
    except ValueError:
        raise ValueError(f"build record {key} is not a valid timestamp")
    if parsed.tzinfo is None:
        raise ValueError(f"build record {key} must include a timezone offset")
    return parsed


def validate_header(record):
    if not isinstance(record, dict) or type(record.get("schema")) is not int or record.get("schema") != 1:
        raise ValueError("unsupported build-record schema")
    for key in ("source_commit", "version", "version_code", "certificate_sha256", "build_log"):
        if record.get(key) in (None, ""):
            raise ValueError(f"build record is missing {key}")
    if not isinstance(record["source_commit"], str) or not COMMIT_RE.fullmatch(record["source_commit"]):
        raise ValueError("build record source_commit is invalid")
    if not isinstance(record["version"], str) or not VERSION_RE.fullmatch(record["version"]):
        raise ValueError("build record version is invalid")
    if type(record["version_code"]) is not int or record["version_code"] <= 0:
        raise ValueError("build record version_code is invalid")
    if not isinstance(record["certificate_sha256"], str) or not SHA256_RE.fullmatch(record["certificate_sha256"]):
        raise ValueError("build record certificate_sha256 is invalid")
    if not isinstance(record["build_log"], str) or not record["build_log"].strip():
        raise ValueError("build record build_log is invalid")
    require_timestamp(record, "started_at")
    if record.get("clean") is not True:
        raise ValueError("build record was not created from a clean worktree")


def validate_completed_record(record):
    validate_header(record)
    started = require_timestamp(record, "started_at")
    finished = require_timestamp(record, "finished_at")
    if finished < started:
        raise ValueError("build record finished_at predates started_at")
    if not isinstance(record.get("toolchain"), dict):
        raise ValueError("build record toolchain is invalid")
    log_artifact = record.get("build_log_artifact")
    if is_remote_log_reference(record["build_log"]):
        parsed_log = urlparse(record["build_log"])
        if parsed_log.scheme != "https" or not parsed_log.netloc:
            raise ValueError("build record log URL must use HTTPS")
        if log_artifact is not None and (not isinstance(log_artifact, dict) or
                                         set(log_artifact) != {"bytes", "sha256"}):
            raise ValueError("build record remote build_log_artifact is invalid")
    elif not isinstance(log_artifact, dict) or set(log_artifact) != {"bytes", "sha256"}:
        raise ValueError("build record local build_log_artifact is missing")
    if log_artifact is not None:
        validate_artifacts({"debug_app": log_artifact}, require_release=False)
    validate_artifacts(record.get("artifacts"))


def validate_artifacts(artifacts, *, require_release=True):
    if not isinstance(artifacts, dict):
        raise ValueError("build record artifacts are missing")
    kinds = ("apk", "aab", "mapping") if require_release else ("apk", "tests")
    for kind in ("apk", "aab", "mapping", "debug_app", "debug_tests"):
        if kind not in artifacts:
            continue
        record = artifacts[kind]
        if not isinstance(record, dict) or set(record) != {"bytes", "sha256"}:
            raise ValueError(f"build record artifact {kind} is invalid")
        if type(record["bytes"]) is not int or record["bytes"] <= 0:
            raise ValueError(f"build record artifact {kind} bytes must be positive")
        if not isinstance(record["sha256"], str) or not SHA256_RE.fullmatch(record["sha256"]):
            raise ValueError(f"build record artifact {kind} sha256 is invalid")
    if require_release:
        missing = [kind for kind in kinds if kind not in artifacts]
        if missing:
            raise ValueError(f"build record is missing artifacts: {', '.join(missing)}")


def before(args):
    commit = require_clean_checkout()
    version, version_code = gradle_version()
    if args.version != version or args.version_code != version_code:
        raise ValueError("requested version does not match app/build.gradle.kts")
    if not SHA256_RE.fullmatch(args.certificate):
        raise ValueError("expected a lowercase SHA-256 certificate digest")
    if not args.build_log.strip():
        raise ValueError("a build log reference is required")
    record = {
        "schema": 1,
        "source_commit": commit,
        "version": version,
        "version_code": version_code,
        "certificate_sha256": args.certificate,
        "started_at": datetime.now().astimezone().isoformat(),
        "build_log": args.build_log,
        "toolchain": {
            "java_home": os.environ.get("JAVA_HOME", ""),
            "python": platform.python_version(),
        },
        "clean": True,
    }
    write_record(args.output, record)
    return record


def finish(args):
    record = json.loads(args.record.read_text(encoding="utf-8"))
    validate_header(record)
    commit = require_clean_checkout()
    if commit != record["source_commit"]:
        raise ValueError("source commit changed during the release build")
    version, version_code = gradle_version()
    if version != record["version"] or version_code != record["version_code"]:
        raise ValueError("version changed during the release build")
    started_at = datetime.fromisoformat(record["started_at"]).timestamp()
    finished_dt = datetime.now().astimezone()
    finished_at = finished_dt.timestamp()
    record["build_log_artifact"] = build_log_artifact(record["build_log"], started_at, finished_at)
    artifacts = {
        "apk": fresh_artifact(args.apk, started_at, finished_at),
        "aab": fresh_artifact(args.aab, started_at, finished_at),
        "mapping": fresh_artifact(args.mapping, started_at, finished_at),
    }
    if bool(args.debug_app) != bool(args.debug_tests):
        raise ValueError("supply both debug artifacts or neither")
    if args.debug_app:
        artifacts["debug_app"] = fresh_artifact(args.debug_app, started_at, finished_at)
        artifacts["debug_tests"] = fresh_artifact(args.debug_tests, started_at, finished_at)
    record["artifacts"] = artifacts
    record["finished_at"] = finished_dt.isoformat()
    validate_completed_record(record)
    write_record(args.record, record)
    return record


def build(args):
    # A new output directory prevents reuse of artifacts already present in the checkout.
    require_clean_checkout()
    output = args.output.resolve()
    run_dir = output.parent / (output.stem + "-outputs")
    run_dir.mkdir(parents=True, exist_ok=False)
    log = run_dir / "gradle.log"
    pending = run_dir / "build-start.json"
    before(SimpleNamespace(output=pending, version=args.version, version_code=args.version_code,
                           certificate=args.certificate, build_log=os.path.relpath(log)))
    init = run_dir / "build-dir.gradle"
    init.write_text(
        "gradle.beforeProject { p -> p.layout.buildDirectory.set("
        "new File(System.getenv('TRAINCHAT_BUILD_OUTPUT'), p == p.rootProject ? 'root' : p.name)) }\n",
        encoding="utf-8",
    )
    env = dict(os.environ, TRAINCHAT_BUILD_OUTPUT=str(run_dir))
    wrapper = str(Path("gradlew.bat" if os.name == "nt" else "gradlew").resolve())
    tasks = [":app:assembleRelease", ":app:bundleRelease", ":app:assembleDebug", ":app:assembleDebugAndroidTest"]
    with log.open("wb") as stream:
        subprocess.run([wrapper, "--init-script", str(init), "--no-configuration-cache",
                        "--no-build-cache", "--console=plain", *tasks],
                       env=env, stdout=stream, stderr=subprocess.STDOUT, check=True)
    outputs = run_dir / "app" / "outputs"
    record = finish(SimpleNamespace(
        record=pending, apk=outputs / "apk/release/app-release.apk",
        aab=outputs / "bundle/release/app-release.aab", mapping=outputs / "mapping/release/mapping.txt",
        debug_app=outputs / "apk/debug/app-debug.apk",
        debug_tests=outputs / "apk/androidTest/debug/app-debug-androidTest.apk",
    ))
    record["build_mode"] = "isolated-gradle"
    write_record(output, record)
    return record


def write_record(path, record):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(record, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    temporary.replace(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    start = modes.add_parser("before")
    start.add_argument("--output", type=Path, required=True)
    start.add_argument("--version", required=True)
    start.add_argument("--version-code", type=int, required=True)
    start.add_argument("--certificate", required=True)
    start.add_argument("--build-log", required=True)
    end = modes.add_parser("finish")
    end.add_argument("--record", type=Path, required=True)
    end.add_argument("--apk", type=Path, required=True)
    end.add_argument("--aab", type=Path, required=True)
    end.add_argument("--mapping", type=Path, required=True)
    end.add_argument("--debug-app", type=Path)
    end.add_argument("--debug-tests", type=Path)
    isolated = modes.add_parser("build")
    isolated.add_argument("--output", type=Path, required=True)
    isolated.add_argument("--version", required=True)
    isolated.add_argument("--version-code", type=int, required=True)
    isolated.add_argument("--certificate", required=True)
    args = parser.parse_args()
    if args.mode == "before":
        record = before(args)
    elif args.mode == "finish":
        record = finish(args)
    else:
        record = build(args)
    print(json.dumps(record, separators=(",", ":"), sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, TypeError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
