#!/usr/bin/env python3
"""Record accepted artifacts before tagging and verify a published APK against that record."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

from release_build_record import artifact, is_remote_log_reference, validate_completed_record
from release_report import load_policy, validate_report

R8_MAPPING = "BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map"
PACKAGE = "dev.trainchat"
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


def tool_command(env_name, tool_name):
    override = os.environ.get(env_name)
    if override:
        path = Path(override)
        if not path.is_file():
            raise ValueError(f"{tool_name} override is not a file: {override}")
        if path.suffix.lower() == ".py":
            return [sys.executable, str(path)]
        return [str(path)]
    found = shutil.which(tool_name)
    if not found:
        raise ValueError(f"{tool_name} is required to verify release artifacts")
    return [found]


def run_tool(env_name, tool_name, args, *, runner=None):
    if runner is not None:
        return runner(tool_name, list(args))
    command = tool_command(env_name, tool_name) + list(args)
    result = subprocess.run(command, capture_output=True, text=True, encoding="utf-8")
    if result.returncode:
        raise ValueError(f"{tool_name} failed: {result.stderr.strip() or result.stdout.strip()}")
    return result.stdout


def verify_aab_manifest(aab, version, version_code, *, runner=None):
    output = run_tool("TRAINCHAT_BUNDLETOOL", "bundletool",
                      ["dump", "manifest", "--bundle", str(aab)], runner=runner)
    try:
        root = ET.fromstring(output)
    except ET.ParseError as error:
        raise ValueError(f"Could not parse AAB manifest: {error}")
    if root.tag != "manifest" and not root.tag.endswith("}manifest"):
        raise ValueError("AAB manifest root element is invalid")
    package = root.get("package")
    if package != PACKAGE:
        raise ValueError(f"AAB manifest package mismatch: {package!r}")
    code = root.get(ANDROID_NS + "versionCode")
    name = root.get(ANDROID_NS + "versionName")
    if not isinstance(code, str) or not code.isdigit() or int(code) != version_code:
        raise ValueError(f"AAB manifest versionCode mismatch: {code!r}")
    if name != version:
        raise ValueError(f"AAB manifest versionName mismatch: {name!r}")


def _der_tlv(data, offset, limit):
    if offset >= limit:
        raise ValueError("truncated DER content")
    start = offset
    tag = data[offset]
    offset += 1
    if tag & 0x1F == 0x1F:
        while offset < limit and data[offset] & 0x80:
            offset += 1
        offset += 1
    if offset >= limit:
        raise ValueError("truncated DER length")
    first = data[offset]
    offset += 1
    if first < 0x80:
        length = first
    else:
        count = first & 0x7F
        if count == 0 or count > 4 or offset + count > limit:
            raise ValueError("invalid DER length")
        length = int.from_bytes(data[offset:offset + count], "big")
        offset += count
    end = offset + length
    if end > limit:
        raise ValueError("DER value exceeds container")
    return tag, offset, end, start


def _der_children(data, start, end):
    children = []
    offset = start
    while offset < end:
        tag, content_start, content_end, tlv_start = _der_tlv(data, offset, end)
        children.append((tag, content_start, content_end, tlv_start))
        offset = content_end
    return children


def _certificate_identity(cert_der):
    """Return the signer identity (issuer name + serial) of an X.509 certificate."""
    tag, content_start, content_end, _ = _der_tlv(cert_der, 0, len(cert_der))
    if tag != 0x30 or content_end != len(cert_der):
        raise ValueError("signature block contains a malformed X.509 certificate")
    children = _der_children(cert_der, content_start, content_end)
    if len(children) < 3 or children[0][0] != 0x30:
        raise ValueError("signature block contains a malformed X.509 certificate")
    _, tbs_start, tbs_end, _ = children[0]
    fields = _der_children(cert_der, tbs_start, tbs_end)
    if fields and fields[0][0] == 0xA0:
        fields = fields[1:]
    if len(fields) < 6 or fields[0][0] != 0x02 or fields[2][0] != 0x30:
        raise ValueError("signature block contains a malformed X.509 certificate")
    serial = cert_der[fields[0][1]:fields[0][2]]
    issuer = cert_der[fields[2][3]:fields[2][2]]
    return issuer, serial


def _signer_identifier(signer_info):
    tag, content_start, content_end, _ = _der_tlv(signer_info, 0, len(signer_info))
    if tag != 0x30 or content_end != len(signer_info):
        raise ValueError("signature block SignerInfo is malformed")
    children = _der_children(signer_info, content_start, content_end)
    if len(children) < 2:
        raise ValueError("signature block SignerInfo is incomplete")
    sid_tag, sid_start, sid_end, _ = children[1]
    if sid_tag == 0x30:
        parts = _der_children(signer_info, sid_start, sid_end)
        if len(parts) != 2 or parts[0][0] != 0x30 or parts[1][0] != 0x02:
            raise ValueError("signature block signer identifier is malformed")
        issuer = signer_info[parts[0][3]:parts[0][2]]
        serial = signer_info[parts[1][1]:parts[1][2]]
        return issuer, serial
    return None


def _pkcs7_certificates(data):
    """Extract signer X.509 certificate DER bytes from a PKCS#7 SignedData block.

    A block may carry a CA chain in addition to the signer certificate. The
    signer certificate is selected through SignerInfo issuer/serial; extra
    chain certificates do not change the signer identity.
    """
    tag, content_start, content_end, _ = _der_tlv(data, 0, len(data))
    if tag != 0x30 or content_end != len(data):
        raise ValueError("signature block is not a DER ContentInfo")
    info = _der_children(data, content_start, content_end)
    if len(info) != 2 or info[0][0] != 0x06 or info[1][0] != 0xA0:
        raise ValueError("signature block is not a SignedData ContentInfo")
    signed_tag, signed_start, signed_end, _ = _der_tlv(data, info[1][1], info[1][2])
    if signed_tag != 0x30 or signed_end != info[1][2]:
        raise ValueError("signature block SignedData is malformed")
    signed_children = _der_children(data, signed_start, signed_end)
    certificates = []
    for child_tag, child_start, child_end, _ in signed_children:
        if child_tag != 0xA0:
            continue
        for cert_tag, _, cert_end, cert_start in _der_children(data, child_start, child_end):
            if cert_tag == 0x30:
                certificates.append(data[cert_start:cert_end])
    if not certificates:
        raise ValueError("signature block contains no X.509 certificate")
    signer_infos = []
    if signed_children and signed_children[-1][0] == 0x31:
        _, si_start, si_end, _ = signed_children[-1]
        signer_infos = [data[si_tlv:si_content_end]
                        for si_tag, _, si_content_end, si_tlv in _der_children(data, si_start, si_end)
                        if si_tag == 0x30]
    if not signer_infos:
        return certificates
    identities = []
    for cert in certificates:
        try:
            identities.append(_certificate_identity(cert))
        except ValueError:
            identities.append(None)
    selected = []
    seen = set()
    for signer_info in signer_infos:
        sid = _signer_identifier(signer_info)
        match = None
        if sid is not None:
            for index, identity in enumerate(identities):
                if identity == sid:
                    match = index
                    break
        if match is None and len(certificates) == 1:
            match = 0
        if match is None:
            raise ValueError("signature block signer certificate is missing")
        if match not in seen:
            seen.add(match)
            selected.append(certificates[match])
    return selected


def jar_signature_certificates(path):
    certificates = []
    with zipfile.ZipFile(path) as archive:
        blocks = [name for name in archive.namelist()
                  if name.startswith("META-INF/") and "/" not in name.removeprefix("META-INF/")
                  and name.upper().endswith((".RSA", ".DSA", ".EC"))]
        if not blocks:
            raise ValueError("archive is not signed with a JAR signature block")
        for name in blocks:
            certificates.extend(_pkcs7_certificates(archive.read(name)))
    return certificates


def aab_certificate_sha256(aab, *, runner=None):
    output = run_tool("TRAINCHAT_JARSIGNER", "jarsigner",
                      ["-verify", str(aab)], runner=runner)
    if not re.search(r"(?mi)^\s*jar verified\.\s*$", output):
        raise ValueError("AAB signature verification did not succeed")
    digests = sorted({hashlib.sha256(cert).hexdigest() for cert in jar_signature_certificates(aab)})
    if len(digests) != 1:
        raise ValueError("AAB must be signed by exactly one certificate")
    return digests[0]


def apk_certificate_sha256(apk, *, runner=None):
    output = run_tool("TRAINCHAT_APKSIGNER", "apksigner",
                      ["verify", "--print-certs", str(apk)], runner=runner)
    digests = [match.group(1).replace(":", "").lower() for match in re.finditer(
        r"certificate SHA-256 digest:\s*([0-9a-fA-F:]+)", output)]
    if len(digests) != 1:
        raise ValueError("APK must be signed by exactly one certificate")
    return digests[0]


def verify_release_artifacts(apk, aab, version, version_code, certificate, *, runner=None):
    verify_aab_manifest(aab, version, version_code, runner=runner)
    apk_certificate = apk_certificate_sha256(apk, runner=runner)
    aab_certificate = aab_certificate_sha256(aab, runner=runner)
    if apk_certificate != certificate:
        raise ValueError("APK signing certificate differs from the accepted certificate")
    if aab_certificate != certificate:
        raise ValueError("AAB signing certificate differs from the accepted certificate")
    if aab_certificate != apk_certificate:
        raise ValueError("AAB and APK signing certificates differ")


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
    for row, key in (("C-01", "qr_fixture"), ("N-01", "stale_action_fixture"),
                     ("L-01", "large_history")):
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
    if is_remote_log_reference(build_record["build_log"]):
        raise ValueError("release acceptance requires a local hashed isolated Gradle build log")
    build_log = Path(build_record["build_log"])
    if not build_log.is_file():
        raise ValueError("Build log referenced by the build record is missing")
    if artifact(build_log) != build_record["build_log_artifact"]:
        raise ValueError("Build log differs from the recorded build_log_artifact")
    log_text = build_log.read_text(encoding="utf-8", errors="replace")
    if "BUILD SUCCESSFUL" not in log_text or "BUILD FAILED" in log_text:
        raise ValueError("Build log does not show a successful Gradle build")
    artifacts_from_files = {name: artifact(path) for name, path in
                            (("apk", args.apk), ("aab", args.aab), ("mapping", args.mapping))}
    for key, expected in (("source_commit", commit), ("version", args.version),
                          ("version_code", args.version_code), ("certificate_sha256", args.certificate)):
        if build_record.get(key) != expected:
            raise ValueError(f"Build record mismatch: {key}")
    for kind in ("apk", "aab", "mapping"):
        if build_record["artifacts"][kind] != artifacts_from_files[kind]:
            raise ValueError(f"Build record artifact mismatch: {kind}")
    verify_release_artifacts(args.apk, args.aab, args.version, args.version_code, args.certificate)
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


def _plain_artifact_record(line, kind):
    match = re.fullmatch(rf"{re.escape(kind)} SHA-256: ([0-9a-f]{{64}}) bytes: ([1-9][0-9]*)", line)
    if match is None:
        raise ValueError(f"plain 2.4.2 tag annotation {kind} line is invalid")
    return {"bytes": int(match[2]), "sha256": match[1]}


def verify_plain_annotation(message, commit, version, version_code, certificate, apk):
    """Verify the plain-text 2.4.2 tag annotation created by the R-03 exception."""
    if version != "2.4.2":
        raise ValueError("plain annotated tags are only accepted for the 2.4.2 R-03 exception")
    lines = [line.strip() for line in message.splitlines() if line.strip()]
    if len(lines) != 6:
        raise ValueError("plain 2.4.2 tag annotation must contain exactly six lines")
    header = re.fullmatch(r"(\d+\.\d+\.\d+) \((\d+)\) from ([0-9a-f]{40})", lines[0])
    if header is None:
        raise ValueError("plain 2.4.2 tag annotation header is invalid")
    if header[1] != version:
        raise ValueError("plain 2.4.2 tag annotation version differs from the expected version")
    if int(header[2]) != version_code:
        raise ValueError("plain 2.4.2 tag annotation version code differs from the expected code")
    if header[3] != commit:
        raise ValueError("plain 2.4.2 tag annotation source commit differs from this checkout")
    certificate_line = re.fullmatch(r"Certificate SHA-256: ([0-9a-f]{64})", lines[1])
    if certificate_line is None or certificate_line[1] != certificate:
        raise ValueError("plain 2.4.2 tag annotation certificate differs from the expected certificate")
    apk_record = _plain_artifact_record(lines[2], "APK")
    _plain_artifact_record(lines[3], "AAB")
    _plain_artifact_record(lines[4], "Mapping")
    if not lines[5].startswith("R-03 excluded by owner decision 2026-12-23"):
        raise ValueError("plain 2.4.2 tag annotation is missing the R-03 exclusion record")
    if apk_record != artifact(apk):
        raise ValueError("APK size or SHA-256 differs from the accepted candidate")
    return apk_record["sha256"]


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
        message = git("for-each-ref", "--format=%(contents)", tag)
        try:
            manifest = json.loads(message)
        except ValueError:
            print(verify_plain_annotation(message, commit, args.version, args.version_code,
                                          args.certificate, args.apk))
        else:
            print(verify_candidate(manifest, commit, args.version, args.version_code,
                                   args.certificate, args.apk))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, TypeError, AttributeError, KeyError, zipfile.BadZipFile,
            subprocess.CalledProcessError) as error:
        sys.exit(str(error))
