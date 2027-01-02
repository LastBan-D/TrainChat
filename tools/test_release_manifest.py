import copy
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile

from release_manifest import (
    R8_MAPPING, acceptance_debug_artifacts, aab_certificate_sha256, apk_certificate_sha256,
    verify_aab_manifest, verify_release_artifacts,
)
from release_report import PUBLIC_NOTIFICATION_TEXT, PUBLISHED_BASELINES


TOOLS = Path(__file__).resolve().parent
MANIFEST = TOOLS / "release_manifest.py"
BUILD_RECORD = TOOLS / "release_build_record.py"


def artifact_bytes(data: bytes):
    return {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}


def der_tlv(tag, content):
    if len(content) < 0x80:
        length = bytes([len(content)])
    else:
        raw = len(content).to_bytes((len(content).bit_length() + 7) // 8, "big")
        length = bytes([0x80 | len(raw)]) + raw
    return bytes([tag]) + length + content


def jar_signature_fixture(cert_der):
    cert = der_tlv(0x30, cert_der)
    signed_data = der_tlv(0x30, der_tlv(0x02, b"\x01") + der_tlv(0x31, b"")
                          + der_tlv(0x30, b"") + der_tlv(0xA0, cert) + der_tlv(0x31, b""))
    content_info = der_tlv(0x30, der_tlv(0x06, b"\x2a\x86\x48\x86\xf7\x0d\x01\x07\x02")
                           + der_tlv(0xA0, signed_data))
    return content_info, hashlib.sha256(cert).hexdigest()


def fake_x509(serial, issuer, subject=b"Leaf"):
    name = der_tlv(0x30, issuer)
    own_name = der_tlv(0x30, subject)
    algorithm = der_tlv(0x30, der_tlv(0x06, b"\x2a\x86\x48\x86\xf7\x0d\x01\x01\x0b")
                        + der_tlv(0x05, b""))
    tbs = der_tlv(0x30, der_tlv(0xA0, der_tlv(0x02, b"\x02"))
                  + der_tlv(0x02, serial) + algorithm + name + der_tlv(0x30, b"")
                  + own_name + der_tlv(0x30, b""))
    return der_tlv(0x30, tbs + algorithm + der_tlv(0x03, b"\x00")), name, serial


def jar_signature_chain_fixture():
    issuer = b"issuer"
    leaf, issuer_name, leaf_serial = fake_x509(b"\x02", issuer, b"leaf")
    intermediate, _, _ = fake_x509(b"\x03", issuer, b"intermediate")
    sid = der_tlv(0x30, issuer_name + der_tlv(0x02, leaf_serial))
    signer_info = der_tlv(0x30, der_tlv(0x02, b"\x01") + sid)
    signer_infos = der_tlv(0x31, signer_info)
    signed_data = der_tlv(0x30, der_tlv(0x02, b"\x01") + der_tlv(0x31, b"")
                          + der_tlv(0x30, b"") + der_tlv(0xA0, leaf + intermediate) + signer_infos)
    content_info = der_tlv(0x30, der_tlv(0x06, b"\x2a\x86\x48\x86\xf7\x0d\x01\x07\x02")
                           + der_tlv(0xA0, signed_data))
    return content_info, hashlib.sha256(leaf).hexdigest()


def write_fake_tools(directory, certificate, *, package="dev.trainchat",
                     version_name="2.4.2", version_code="38", apk_certificate=None):
    directory = Path(directory)
    bundletool = directory / "fake_bundletool.py"
    manifest = ('<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                f'package="{package}" android:versionCode="{version_code}" '
                f'android:versionName="{version_name}"/>')
    bundletool.write_text("print(%r)\n" % manifest, encoding="utf-8")
    jarsigner = directory / "fake_jarsigner.py"
    jarsigner.write_text("print('jar verified.')\n", encoding="utf-8")
    apksigner = directory / "fake_apksigner.py"
    apksigner.write_text(
        "print('Verifies\\nSigner #1 certificate SHA-256 digest: "
        f"{apk_certificate or certificate}')\n",
        encoding="utf-8")
    return {
        "TRAINCHAT_BUNDLETOOL": str(bundletool),
        "TRAINCHAT_JARSIGNER": str(jarsigner),
        "TRAINCHAT_APKSIGNER": str(apksigner),
    }


class PublicationManifestTest(unittest.TestCase):
    def make_repo(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        repo = Path(directory.name)
        self.git_repo = repo

        def git(*args):
            return subprocess.check_output(["git", *args], cwd=repo, text=True).strip()

        git("init", "-q")
        git("config", "user.email", "release-test@example.invalid")
        git("config", "user.name", "Release test")
        (repo / ".gitignore").write_text("/dist/\n*.apk\n*.aab\n*.log\nmapping.txt\n", encoding="utf-8")
        (repo / "app").mkdir()
        (repo / "app" / "build.gradle.kts").write_text(
            'android { defaultConfig { versionCode = 38\n versionName = "2.4.2" } }\n',
            encoding="utf-8",
        )
        apk = repo / "app-release.apk"
        apk.write_bytes(b"apk")
        signature_block, self.certificate = jar_signature_fixture(b"release-certificate")
        tools_dir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, tools_dir, True)
        self.tool_env = write_fake_tools(tools_dir, self.certificate)
        aab = repo / "app-release.aab"
        with zipfile.ZipFile(aab, "w") as bundle:
            bundle.writestr(R8_MAPPING, b"mapping")
            bundle.writestr("META-INF/CERT.RSA", signature_block)
        mapping = repo / "mapping.txt"
        mapping.write_bytes(b"mapping")
        debug_app = repo / "app-debug.apk"
        debug_app.write_bytes(b"debug-app")
        debug_tests = repo / "app-debug-androidTest.apk"
        debug_tests.write_bytes(b"debug-tests")
        git("add", ".")
        git("commit", "-qm", "Candidate")
        commit = git("rev-parse", "HEAD")
        dist = repo / "dist"
        dist.mkdir()
        record = dist / "build.json"
        log = dist / "gradle.log"
        before = subprocess.run(
            [sys.executable, str(BUILD_RECORD), "before", "--output", str(record),
             "--version", "2.4.2", "--version-code", "38", "--certificate", self.certificate,
              "--build-log", "dist/gradle.log"], cwd=repo, capture_output=True, text=True)
        self.assertEqual(before.returncode, 0, before.stderr)
        log.write_text("BUILD SUCCESSFUL\n", encoding="utf-8")
        started = datetime.fromisoformat(json.loads(record.read_text(encoding="utf-8"))["started_at"])
        generated_at = started.timestamp() + 1
        for path in (apk, aab, mapping, debug_app, debug_tests, log):
            os.utime(path, (generated_at, generated_at))
        finish = subprocess.run(
            [sys.executable, str(BUILD_RECORD), "finish", "--record", str(record),
             "--apk", str(apk), "--aab", str(aab), "--mapping", str(mapping),
             "--debug-app", str(debug_app), "--debug-tests", str(debug_tests)],
            cwd=repo, capture_output=True, text=True)
        self.assertEqual(finish.returncode, 0, finish.stderr)
        completed = json.loads(record.read_text(encoding="utf-8"))
        completed["build_mode"] = "isolated-gradle"
        record.write_text(json.dumps(completed), encoding="utf-8")
        report = self.valid_report(artifact_bytes(b"apk"), artifact_bytes(b"debug-app"),
                                   artifact_bytes(b"debug-tests"), commit)
        acceptance = dist / "acceptance.json"
        acceptance.write_text(json.dumps(report), encoding="utf-8")
        return repo, commit, apk, aab, mapping, record, acceptance

    def valid_report(self, candidate, debug_app, debug_tests, commit):
        roles = {"host": {"serial": "emulator-31", "api": 31},
                 "guest": {"serial": "emulator-36", "api": 36}}
        api_by_role = {"host": 31, "guest": 36}
        phase = {"outcome": "completed", "elapsed_ms": 1000.0,
                 "initial_pss_kib": 100000, "sampled_peak_pss_kib": 110000, "sample_count": 10}
        migration = [
            {"format": fmt, "message_count": 5000, "photo_count": 500,
             "source_bytes": 1024 * 1024, "encrypted_bytes": 1024 * 1024,
             "migration": dict(phase, elapsed_ms=1000.0), "source_removed": True,
             "messages_verified": True, "photos_verified": True, "verify_error": None}
            for fmt in ("2.3.3-single-file", "2.4.1-per-room")
        ]
        storage = {
            "type": "debug instrumentation", "test": "dev.trainchat.data.LargeHistoryMeasurementTest",
            "app": debug_app, "tests": debug_tests,
            "results": {role: {"api": api_by_role[role], "workloads": [
                {"message_count": count, "photo_count": count // 10,
                 "encrypted_bytes": 1024 * 1024, "open": dict(phase), "write": dict(phase),
                 "read": dict(phase), "messages_verified": True, "photos_verified": True,
                 "within_storage_budget": True}
                for count in (1000, 2500, 5000)], "migration": copy.deepcopy(migration)}
                for role in ("host", "guest")},
        }
        samples = []
        exchanges = []
        for index, role in enumerate(("host", "guest")):
            for moment in range(0, 1801, 300):
                samples.append({"elapsed_s": float(moment), "role": role, "pid": 100 + index,
                                "pss_kib": 1000 + moment})
        for round_number in range(6):
            for role, other, offset in (("host", "guest", 10), ("guest", "host", 11)):
                exchanges.append({
                    "from": role, "to": other, "marker": f"soak-{role}-{round_number:03}",
                    "elapsed_s": float(offset + 300 * round_number), "delivered": True,
                })
        soak = {
            "duration_s": 1801.0, "samples": samples, "exchanges": exchanges,
            "peak_pss_kib": {"host": 2800, "guest": 2800}, "crash_or_anr": False,
            "crash_anr_checked_roles": ["host", "guest"],
            "photo_reopened_on_both_devices": True,
            "restored_pids": {"host": 501, "guest": 502},
            "restore_to_photo_ms": {"host": 1000, "guest": 1100},
            "photo_phase": "post_soak", "crash_anr_checked_after_restart": True,
            "photo_content_signal": {role: {"caption": "soak-history-photo", "rgb_samples": [[255, 165, 0]] * 9}
                                     for role in ("host", "guest")},
            "restart_samples": {role: {"pid": 501 + index, "pss_kib": 1200}
                                for index, role in enumerate(("host", "guest"))},
            "crash_anr_evidence": {
                role: {
                    "soak": {"window_start": "12-24 10:00:00.000",
                             "window_end": "12-24 10:30:05.000",
                             "events": [], "log_sha256": hashlib.sha256(b"").hexdigest()},
                    "restart": {"window_start": "12-24 10:30:01.000",
                                "window_end": "12-24 10:30:05.000",
                                "events": [], "log_sha256": hashlib.sha256(b"").hexdigest()},
                }
                for role in ("host", "guest")
            },
        }
        all_items = ["text", "photos", "reactions", "settings", "recent rooms"]
        candidate_identity = {"installed_code": 38, "installed_sha256": candidate["sha256"]}

        def upgrade_run(role):
            legacy = role == "legacy"
            baseline = PUBLISHED_BASELINES["233" if legacy else "241"]
            baseline_identity = {"installed_code": baseline["version_code"],
                                 "installed_sha256": baseline["sha256"]}
            identities = {name: dict(candidate_identity) for name in ("host", "guest")}
            observations = {
                "seeded_texts": ["acceptance-before-upgrade-host", "acceptance-before-upgrade-guest"],
                "attachment": {"caption": "acceptance-upgrade-photo",
                               "rgb_samples": [[255, 165, 0]] * 9},
                "reaction": True, "setting": "pause_in_background=true",
                "recent_room_sha256": "e" * 64,
                "settings_reopened": True, "rooms_reopened": True,
            }
            phases = {
                "reopen": {"roles": {
                    name: {**identities[name], "data_items": list(all_items),
                           "pid": 301 + index,
                           "observations": {**copy.deepcopy(observations), "phase": "reopen"}}
                    for index, name in enumerate(("host", "guest"))}},
                "restart": {"roles": {
                    name: {**identities[name], "data_items": list(all_items),
                           "pid": 401 + index,
                           "observations": {**copy.deepcopy(observations), "phase": "restart"}}
                    for index, name in enumerate(("host", "guest"))}},
            }
            if not legacy:
                mixed_roles = {name: dict(candidate_identity if name == role else baseline_identity)
                               for name in ("host", "guest")}
                mixed_exchanges = []
                for sender, receiver in (("host", "guest"), ("guest", "host")):
                    mixed_exchanges.append({
                        "from": sender, "to": receiver, "marker": f"acceptance-mixed-{sender}",
                        "delivered": True, "recipient_marker_count": 1,
                        "sender_code": mixed_roles[sender]["installed_code"],
                        "sender_sha256": mixed_roles[sender]["installed_sha256"],
                        "receiver_code": mixed_roles[receiver]["installed_code"],
                        "receiver_sha256": mixed_roles[receiver]["installed_sha256"],
                    })
                phases["mixed"] = {"roles": mixed_roles, "exchanges": mixed_exchanges}
            return {
                "schema": 2, "result": "passed", "preserved_data": list(all_items),
                "seeded_room_sha256": "e" * 64,
                "roles": copy.deepcopy(roles), "candidate": copy.deepcopy(candidate),
                "candidate_code": 38,
                "baseline": {k: baseline[k] for k in ("bytes", "sha256")},
                "baseline_code": baseline["version_code"],
                "first_upgrade": None if legacy else role,
                "legacy_233": legacy, "phases": phases,
            }
        upgrades = {role: upgrade_run(role) for role in ("host", "guest", "legacy")}
        qr = {"type": "debug instrumentation", "test": "dev.trainchat.PairingQrAcceptanceTest",
              "app": debug_app, "tests": debug_tests,
              "results": {role: {"api": api_by_role[role], "test": "dev.trainchat.PairingQrAcceptanceTest",
                                 "render_and_decode": "passed",
                                 "round_trip": True, "payload_sha256": "c" * 64}
                          for role in ("host", "guest")}}
        notification = {"type": "debug instrumentation",
                        "test": "dev.trainchat.notify.NotificationStaleReplyTest",
                        "app": debug_app, "tests": debug_tests,
                        "results": {role: {"api": api_by_role[role],
                                           "test": "dev.trainchat.notify.NotificationStaleReplyTest",
                                           "previous_pid": 101, "current_pid": 202, "notification_rendered": True, "stale_room_rejected": True,
                                           "stale_process_rejected": True, "missing_context_rejected": True,
                                           "valid_context_dispatched": True}
                                    for role in ("host", "guest")}}
        pids = {"host": {"before": 101, "after": 201}, "guest": {"before": 102, "after": 202}}
        checks = {
            "U-01": {"upgrade_runs": upgrades},
            "U-02": {"upgrade_runs": {key: upgrades[key] for key in ("host", "guest")}},
            "U-03": {"text_bidirectional": True},
            "C-01": {"invalid_code_rejected": True, "retry_joined": True, "qr_fixture": qr},
            "C-02": {"wifi_denial_ui": True, "camera_denied": True, "retry_joined": True},
            "C-03": {"approval_dismissed": True, "approval_timeout_observed_s": 60.0,
                     "automatic_retry_observed": True, "retry_joined": True,
                     "join_process_death_reopened_home": True,
                     "approval_attempts": [{"attempt": 1, "outcome": "dismissed"},
                                           {"attempt": 2, "outcome": "timeout"},
                                           {"attempt": 3, "outcome": "approved"}],
                     "join_relaunch_pids": {"before": 701, "after": 702},
                     "safe_landing": "home"},
            "C-04": {"disconnection_observed": True, "offline_message_enqueued": True,
                     "queued_offline_delivered_once": True,
                     "bidirectional_recovery_without_visible_duplicates": True,
                     "playback_resynchronized": True,
                     "same_room_after_reconnect": True,
                     "automatic_reconnect_observed": True,
                     "room_identity_before": dict.fromkeys(("host", "guest"), "e" * 64),
                    "room_identity_after": dict.fromkeys(("host", "guest"), "e" * 64)},
            "P-01": {"play_on_both_media_sessions": True, "play_pause_both_media_sessions": True,
                     "video_position_advances": True, "player_replacement_verified": True,
                     "replacement_frame_markers": {role: ["trainchat_video_frame_11_1", "trainchat_video_frame_12_2"] for role in ("host", "guest")},
                     "player_process_death_recovered": True, "restored_player_media_verified": True,
                    "fullscreen_survived_rotation": True,
                     "seek_position_ms": {"host": 14000, "guest": 13900},
                     "control_observations": {
                         "play": {"before": {"host": 2, "guest": 2}, "after": {"host": 3, "guest": 3}},
                         "pause": {"before": {"host": 3, "guest": 3}, "after": {"host": 2, "guest": 2}},
                         "seek": {
                             "host": {"state_before": {"host": 2, "guest": 2},
                                      "position_before": {"host": 2000, "guest": 2000},
                                      "idle_before": {"start": {"host": 1900, "guest": 1900},
                                                      "end": {"host": 2000, "guest": 2000}},
                                      "state_after": {"host": 2, "guest": 2},
                                      "position_after": {"host": 8000, "guest": 7900}},
                             "guest": {"state_before": {"host": 2, "guest": 2},
                                       "position_before": {"host": 8000, "guest": 7900},
                                       "idle_before": {"start": {"host": 7900, "guest": 7800},
                                                       "end": {"host": 8000, "guest": 7900}},
                                       "state_after": {"host": 2, "guest": 2},
                                       "position_after": {"host": 14000, "guest": 13900}},
                         },
                     },
                     "guest_command_outside_player": True,
                     "guest_command_media_states": {"pause": {"host": 2, "guest": 2},
                                                    "play": {"host": 3, "guest": 3}},
                     "player_restart_screen": "player", "active_media_session_roles": ["host", "guest"],
                     "player_process_death_pids": pids},
            "P-02": {"different_files_visible": True, "local_controls_isolated": True,
                     "remote_commands_ignored": True, "matched_file_in_sync": True,
                     "fresh_anchor_after_match": True,
                     "command_observations": {
                         f"{actor}_command": {
                             "before": {actor: {"state": 3, "position_ms": 1_000},
                                        peer: {"state": 2, "position_ms": 2_000}},
                             "after_command": {actor: {"state": 3, "position_ms": 11_000},
                                               peer: {"state": 2, "position_ms": 2_000}},
                             "after_interval": {actor: {"state": 3, "position_ms": 41_000},
                                                peer: {"state": 2, "position_ms": 2_000}},
                             "observed_s": 31.0,
                         }
                         for actor, peer in (("host", "guest"), ("guest", "host"))
                     }},
            "M-01": {"edit": True, "reaction": True, "reply": True, "delete": True, "photo": True,
                     "returned_to_video": True, "chat_process_death_recovered": True,
                     "delivery_read_confirmed": True,
                     "delivery_read": {
                         f"{sender}_to_{receiver}": {
                             "sender": sender, "receiver": receiver,
                             "marker": f"matrix-receipt-{sender}-to-{receiver}",
                             "delivered_label": "✓✓", "read_label": "✓✓ read",
                             "delivered_s": 3.0, "read_s": 8.0,
                             "receiver_was_background": True,
                         }
                         for sender, receiver in (("host", "guest"), ("guest", "host"))
                     },
                     "chat_restart_screen": "chat",
                     "chat_process_death_pids": pids},
            "N-01": {"keyguard_with_notification": True, "keyguard_text_hidden_when_enabled": True,
                     "quick_reply_reached_room": True,
                     "notification_opened_chat": True, "stale_room_reply_rejected": True,
                     "stale_process_reply_rejected": True, "new_reply_after_stale_actions": True,
                     "system_media_dispatch_under_keyguard": True,
                     "media_controls_both_roles": True,
                     "keyguard_media_states": {
                         role: {"before": {"host": 3, "guest": 3}, "paused": {"host": 2, "guest": 2},
                                "playing": {"host": 3, "guest": 3},
                                "attempts": {
                                    "pause": [{"attempt": 1, "states": {"host": 2, "guest": 2},
                                               "error": None}],
                                    "play": [{"attempt": 1, "states": {"host": 3, "guest": 3},
                                              "error": None}],
                                }} for role in ("host", "guest")
                     },
                     "keyguard_playback_states": {"host": 2, "guest": 2},
                     "keyguard_privacy_evidence": {
                         "keyguard": True, "notification_published": True,
                         "notification_key": "0|dev.trainchat|1001|null|10123",
                         "notification_visibility": "PRIVATE", "message_notification_unique": True,
                         "ui_nodes": 12,
                         "card_observed": True, "card_package": "com.android.systemui",
                         "card_resource_id": "com.android.systemui:id/expandableNotificationRow",
                         "card_binding": "title",
                          "card_title_sha256": "d" * 64, "record_title_sha256": "d" * 64,
                         "card_text_sha256": hashlib.sha256(PUBLIC_NOTIFICATION_TEXT.encode("utf-8")).hexdigest(),
                         "public_text_observed": True,
                         "card_bounds": [0, 0, 1080, 200],
                         "private_text_observed": False,
                     },
                     "keyguard_settings_restored": {
                         "before": {"locksettings_disabled": "false",
                                    "lock_screen_allow_private_notifications": "null"},
                         "after": {"locksettings_disabled": "false",
                                   "lock_screen_allow_private_notifications": "null"},
                     },
                     "media_seek_positions": {
                         "host": {"state_before": {"host": 2, "guest": 2},
                                  "position_before": {"host": 1000, "guest": 1000},
                                  "idle_before": {"start": {"host": 900, "guest": 900},
                                                  "end": {"host": 1000, "guest": 1000}},
                                  "state_after": {"host": 2, "guest": 2},
                                  "position_after": {"host": 7000, "guest": 6900}},
                         "guest": {"state_before": {"host": 2, "guest": 2},
                                   "position_before": {"host": 7000, "guest": 6900},
                                   "idle_before": {"start": {"host": 6900, "guest": 6800},
                                                   "end": {"host": 7000, "guest": 6900}},
                                   "state_after": {"host": 2, "guest": 2},
                                   "position_after": {"host": 13000, "guest": 12900}},
                     },
                     "signed_stale_action_limit": "SystemUI may remove stale actions; debug fixture verifies rejection",
                     "stale_action_fixture": notification},
            "L-01": {**soak, "large_history": storage},
        }
        return {
            "schema": 6, "candidate": candidate, "version_code": 38, "source_commit": commit,
            "scope": "manifest test", "started_at": "2026-12-21T10:00:00+00:00", "roles": roles,
            "rows": {row: {"result": "passed", "expected": f"expected {row}",
                           "source": "acceptance.json", "checks": checks[row]} for row in checks},
            "result": "passed",
        }

    def command(self, repo, *args):
        env = {**os.environ, **getattr(self, "tool_env", {})}
        return subprocess.run([sys.executable, str(MANIFEST), *args], cwd=repo,
                              capture_output=True, text=True, env=env)

    def create_args(self, apk, aab, mapping, record, acceptance):
        return ["create", "--apk", str(apk), "--aab", str(aab), "--mapping", str(mapping),
                "--build-record", str(record), "--acceptance", str(acceptance),
                "--version", "2.4.2", "--version-code", "38", "--certificate", self.certificate]

    def test_annotated_tag_binds_candidate_build_record_and_acceptance(self):
        repo, commit, apk, aab, mapping, record, acceptance = self.make_repo()
        first = self.command(repo, *self.create_args(apk, aab, mapping, record, acceptance))
        self.assertEqual(first.returncode, 0, first.stderr)
        manifest = json.loads(first.stdout)
        self.assertEqual(manifest["source_commit"], commit)
        self.assertEqual(manifest["artifacts"]["apk"], artifact_bytes(b"apk"))
        self.assertEqual(manifest["build_record"], artifact_bytes(record.read_bytes()))
        self.assertEqual(manifest["acceptance"], artifact_bytes(acceptance.read_bytes()))
        second = self.command(repo, *self.create_args(apk, aab, mapping, record, acceptance))
        self.assertEqual(first.stdout, second.stdout)
        git = lambda *args: subprocess.check_output(["git", *args], cwd=repo, text=True).strip()
        git("tag", "v2.4.2")
        verify_args = ["verify-tag", "--apk", str(apk), "--version", "2.4.2",
                       "--version-code", "38", "--certificate", self.certificate]
        self.assertNotEqual(self.command(repo, *verify_args).returncode, 0)
        git("tag", "-d", "v2.4.2")
        git("tag", "-a", "v2.4.2", "-m", first.stdout.strip())
        verified = self.command(repo, *verify_args)
        self.assertEqual(verified.returncode, 0, verified.stderr)
        self.assertEqual(verified.stdout.strip(), manifest["artifacts"]["apk"]["sha256"])
        git("tag", "-d", "v2.4.2")
        incomplete = dict(manifest)
        incomplete.pop("acceptance")
        git("tag", "-a", "v2.4.2", "-m", json.dumps(incomplete, separators=(",", ":")))
        missing_evidence = self.command(repo, *verify_args)
        self.assertNotEqual(missing_evidence.returncode, 0)
        self.assertIn("evidence record: acceptance", missing_evidence.stderr)
        git("tag", "-d", "v2.4.2")
        git("tag", "-a", "v2.4.2", "-m", first.stdout.strip())
        apk.write_bytes(b"APK")  # same length, different bytes
        self.assertIn("SHA-256 differs", self.command(repo, *verify_args).stderr)
        self.assertNotEqual(self.command(repo, *self.create_args(apk, aab, mapping, record, acceptance)).returncode, 0)
        git("commit", "-q", "--allow-empty", "-m", "Different candidate")
        self.assertIn("annotated tag for this checkout", self.command(repo, *verify_args).stderr)

    def test_isolated_build_records_fixture_artifacts_and_rejects_reused_output(self):
        repo = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, repo, True)

        def git(*args):
            return subprocess.check_output(["git", *args], cwd=repo, text=True).strip()

        git("init", "-q")
        git("config", "user.email", "release-test@example.invalid")
        git("config", "user.name", "Release test")
        (repo / ".gitignore").write_text("/dist/\n", encoding="utf-8")
        (repo / "app").mkdir()
        (repo / "app" / "build.gradle.kts").write_text(
            'android { defaultConfig { versionCode = 38\n versionName = "2.4.2" } }\n',
            encoding="utf-8",
        )
        fixtures = repo / "fixtures"
        fixtures.mkdir()
        (fixtures / "app-release.apk").write_bytes(b"apk-fixture")
        signature_block, certificate = jar_signature_fixture(b"isolated-release-certificate")
        tools_dir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, tools_dir, True)
        tool_env = write_fake_tools(tools_dir, certificate)
        with zipfile.ZipFile(fixtures / "app-release.aab", "w") as bundle:
            bundle.writestr(R8_MAPPING, b"mapping-fixture")
            bundle.writestr("META-INF/CERT.RSA", signature_block)
        (fixtures / "mapping.txt").write_bytes(b"mapping-fixture")
        (fixtures / "app-debug.apk").write_bytes(b"debug-app-fixture")
        (fixtures / "app-debug-androidTest.apk").write_bytes(b"debug-tests-fixture")
        fake_gradle = repo / "fake_gradle.py"
        fake_gradle.write_text(
            "import os, pathlib, shutil, sys\n"
            "out = pathlib.Path(os.environ['TRAINCHAT_BUILD_OUTPUT']) / 'app' / 'outputs'\n"
            "items = {\n"
            "  'apk/release/app-release.apk': 'app-release.apk',\n"
            "  'bundle/release/app-release.aab': 'app-release.aab',\n"
            "  'mapping/release/mapping.txt': 'mapping.txt',\n"
            "  'apk/debug/app-debug.apk': 'app-debug.apk',\n"
            "  'apk/androidTest/debug/app-debug-androidTest.apk': 'app-debug-androidTest.apk',\n"
            "}\n"
            "for target, source in items.items():\n"
            "    destination = out / target\n"
            "    destination.parent.mkdir(parents=True, exist_ok=True)\n"
            "    shutil.copyfile(pathlib.Path('fixtures') / source, destination)\n"
            "print('BUILD SUCCESSFUL')\n",
            encoding="utf-8",
        )
        unix = repo / "gradlew"
        unix.write_text(f'#!/bin/sh\nexec "{sys.executable}" fake_gradle.py "$@"\n', encoding="utf-8")
        unix.chmod(0o755)
        windows = repo / "gradlew.bat"
        windows.write_text(f'@echo off\r\n"{sys.executable}" fake_gradle.py %*\r\n', encoding="utf-8")
        git("add", ".")
        git("commit", "-qm", "Candidate with isolated build fixture")
        commit = git("rev-parse", "HEAD")
        record = repo / "dist" / "build.json"
        build_args = [sys.executable, str(BUILD_RECORD), "build", "--output", str(record),
                      "--version", "2.4.2", "--version-code", "38", "--certificate", certificate]
        built = subprocess.run(build_args, cwd=repo, capture_output=True, text=True)
        self.assertEqual(built.returncode, 0, built.stderr)
        completed = json.loads(record.read_text(encoding="utf-8"))
        self.assertEqual("isolated-gradle", completed["build_mode"])
        self.assertEqual(commit, completed["source_commit"])
        self.assertEqual(artifact_bytes(b"apk-fixture"), completed["artifacts"]["apk"])
        self.assertEqual(artifact_bytes(b"mapping-fixture"), completed["artifacts"]["mapping"])
        self.assertEqual(artifact_bytes(b"debug-app-fixture"), completed["artifacts"]["debug_app"])
        self.assertEqual(artifact_bytes(b"debug-tests-fixture"), completed["artifacts"]["debug_tests"])
        outputs = repo / "dist" / "build-outputs" / "app" / "outputs"
        for relative, data in (
            ("apk/release/app-release.apk", b"apk-fixture"),
            ("bundle/release/app-release.aab", (fixtures / "app-release.aab").read_bytes()),
            ("mapping/release/mapping.txt", b"mapping-fixture"),
            ("apk/debug/app-debug.apk", b"debug-app-fixture"),
            ("apk/androidTest/debug/app-debug-androidTest.apk", b"debug-tests-fixture"),
        ):
            self.assertEqual(data, (outputs / relative).read_bytes())
        self.tool_env = tool_env
        receipt = self.valid_report(artifact_bytes(b"apk-fixture"), artifact_bytes(b"debug-app-fixture"),
                                    artifact_bytes(b"debug-tests-fixture"), commit)
        acceptance = repo / "dist" / "acceptance.json"
        acceptance.write_text(json.dumps(receipt), encoding="utf-8")
        created = self.command(
            repo, "create", "--apk", str(outputs / "apk/release/app-release.apk"),
            "--aab", str(outputs / "bundle/release/app-release.aab"),
            "--mapping", str(outputs / "mapping/release/mapping.txt"),
            "--build-record", str(record), "--acceptance", str(acceptance),
            "--version", "2.4.2", "--version-code", "38", "--certificate", certificate,
        )
        self.assertEqual(created.returncode, 0, created.stderr)
        manifest = json.loads(created.stdout)
        self.assertEqual(commit, manifest["source_commit"])
        original_record = record.read_bytes()
        reused = subprocess.run(build_args, cwd=repo, capture_output=True, text=True)
        self.assertNotEqual(reused.returncode, 0)
        self.assertEqual(original_record, record.read_bytes())

    def test_rejects_manually_finished_build_record(self):
        repo, _, apk, aab, mapping, record, acceptance = self.make_repo()
        completed = json.loads(record.read_text(encoding="utf-8"))
        completed.pop("build_mode")
        record.write_text(json.dumps(completed), encoding="utf-8")
        result = self.command(repo, *self.create_args(apk, aab, mapping, record, acceptance))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("requires an isolated Gradle build record", result.stderr)

    def test_rejects_incomplete_wrong_and_tampered_evidence(self):
        repo, commit, apk, aab, mapping, record, acceptance = self.make_repo()
        base_args = self.create_args(apk, aab, mapping, record, acceptance)

        def expect_rejected(args, pattern):
            result = self.command(repo, *args)
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertRegex(result.stderr, pattern)

        expect_rejected(["create", "--apk", str(apk), "--version", "2.4.2",
                         "--version-code", "38", "--certificate", "a" * 64], "requires")
        bad_record = repo / "dist" / "bad-build.json"
        bad_record.write_text("{not json", encoding="utf-8")
        expect_rejected(self.create_args(apk, aab, mapping, bad_record, acceptance),
                        "Could not read build record")
        bad_record.write_text(json.dumps({"schema": 99}), encoding="utf-8")
        expect_rejected(self.create_args(apk, aab, mapping, bad_record, acceptance),
                        "schema|missing")
        original_record = json.loads(record.read_text(encoding="utf-8"))
        for patch, pattern in (
            ({"source_commit": "0" * 40}, "source_commit"),
            ({"version": "2.4.3"}, "version"),
            ({"certificate_sha256": "b" * 64}, "certificate"),
        ):
            broken = copy.deepcopy(original_record)
            broken.update(patch)
            bad_record.write_text(json.dumps(broken), encoding="utf-8")
            expect_rejected(self.create_args(apk, aab, mapping, bad_record, acceptance), pattern)
        mixed = copy.deepcopy(original_record)
        mixed["artifacts"]["aab"]["sha256"] = "d" * 64
        bad_record.write_text(json.dumps(mixed), encoding="utf-8")
        expect_rejected(self.create_args(apk, aab, mapping, bad_record, acceptance),
                        "Build record artifact mismatch: aab")
        bad_acceptance = repo / "dist" / "bad-acceptance.json"
        bad_acceptance.write_text("{bad", encoding="utf-8")
        expect_rejected(self.create_args(apk, aab, mapping, record, bad_acceptance),
                        "Could not read acceptance")
        report = json.loads(acceptance.read_text(encoding="utf-8"))
        for mutate, pattern in (
            (lambda r: r["rows"]["P-02"].update(result="failed", error="failed"), "not passed"),
            (lambda r: r["rows"]["P-02"]["checks"].pop("matched_file_in_sync"), "P-02"),
            (lambda r: r.update(result="passed", rows={**{k: v for k, v in r["rows"].items() if k != "P-02"},
                                                       "P-02": {"result": "failed", "error": "x"}}), "not passed|failed"),
            (lambda r: r["rows"]["C-01"]["checks"]["qr_fixture"]["results"]["guest"].update(
                render_and_decode="failed"), "QR"),
            (lambda r: r["rows"]["C-01"]["checks"]["qr_fixture"].update(
                app={"bytes": 1, "sha256": "e" * 64}), "debug artifact identity"),
            (lambda r: r["rows"]["N-01"]["checks"]["media_seek_positions"]["host"].update(
                state_before={"host": 3, "guest": 3}), "while paused"),
            (lambda r: r["rows"]["N-01"]["checks"]["keyguard_privacy_evidence"].update(
                card_observed=False), "card_observed"),
            (lambda r: r["rows"]["N-01"]["checks"]["keyguard_settings_restored"]["after"].update(
                locksettings_disabled="true"), "not restored"),
            (lambda r: r["rows"]["M-01"]["checks"]["delivery_read"]["host_to_guest"].update(
                read_label="✓✓"), "read confirmation"),
            (lambda r: r["rows"]["P-01"]["checks"]["control_observations"]["play"].update(
                before={"host": 3, "guest": 3}), "must start from state 2"),
            (lambda r: r.update(version_code=37), "version_code"),
            (lambda r: r.update(schema=1), "schema"),
            (lambda r: r.update(schema=2), "schema"),
            (lambda r: r["rows"]["L-01"]["checks"]["exchanges"][0].update(delivered=False), "delivered"),
            (lambda r: r["rows"]["L-01"]["checks"]["exchanges"].clear(), "timed exchanges"),
            (lambda r: r["rows"]["L-01"]["checks"]["large_history"]["results"]["host"]["workloads"][0]
             ["read"].update(sampled_peak_pss_kib=10 ** 9), "peak PSS"),
            (lambda r: r["rows"]["U-01"]["checks"]["upgrade_runs"]["host"]["phases"].pop("restart"),
                         "missing required phases"),
            (lambda r: r["rows"]["U-01"]["checks"]["upgrade_runs"]["guest"]["phases"]["reopen"]
             ["roles"]["guest"]["data_items"].remove("photos"), "missing preserved data evidence"),
        ):
            broken_report = copy.deepcopy(report)
            mutate(broken_report)
            bad_acceptance.write_text(json.dumps(broken_report), encoding="utf-8")
            expect_rejected(self.create_args(apk, aab, mapping, record, bad_acceptance), pattern)
        # Changed bytes with equal size are rejected through the recorded artifact.
        apk.write_bytes(b"apx")
        expect_rejected(base_args, "artifact mismatch: apk")
        apk.write_bytes(b"apk")
        # Mismatched external mapping versus embedded R8 mapping.
        mapping.write_bytes(b"mappinG")
        expect_rejected(base_args, "artifact mismatch: mapping")
        mapping.write_bytes(b"mapping")
        # A dirty worktree blocks manifest creation.
        (repo / "dirty.txt").write_text("x", encoding="utf-8")
        expect_rejected(base_args, "clean checkout")
        (repo / "dirty.txt").unlink()
        # Missing debug artifact identity in the build record is rejected for matrix evidence.
        no_debug = copy.deepcopy(original_record)
        no_debug["artifacts"].pop("debug_app")
        no_debug["artifacts"].pop("debug_tests")
        bad_record.write_text(json.dumps(no_debug), encoding="utf-8")
        expect_rejected(self.create_args(apk, aab, mapping, bad_record, acceptance),
                        "Build record mismatch|missing|debug artifact")
        incomplete = copy.deepcopy(original_record)
        incomplete.pop("finished_at")
        bad_record.write_text(json.dumps(incomplete), encoding="utf-8")
        expect_rejected(self.create_args(apk, aab, mapping, bad_record, acceptance), "finished_at")
        broken_storage = copy.deepcopy(report)
        broken_storage["rows"]["L-01"]["checks"]["large_history"]["results"]["host"].pop("migration")
        bad_acceptance.write_text(json.dumps(broken_storage), encoding="utf-8")
        expect_rejected(self.create_args(apk, aab, mapping, record, bad_acceptance), "migration evidence")
        # Copied debug fixtures with a different identity fail the same commit binding.
        wrong_debug = copy.deepcopy(report)
        for fixture in (
            wrong_debug["rows"]["C-01"]["checks"]["qr_fixture"],
            wrong_debug["rows"]["N-01"]["checks"]["stale_action_fixture"],
            wrong_debug["rows"]["L-01"]["checks"]["large_history"],
        ):
            fixture["app"] = {"bytes": 999, "sha256": "f" * 64}
        bad_acceptance.write_text(json.dumps(wrong_debug), encoding="utf-8")
        expect_rejected(self.create_args(apk, aab, mapping, record, bad_acceptance),
                        "Debug artifact identity differs")

    def test_build_record_requires_clean_checkout_and_unchanged_source(self):
        repo = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, repo, True)
        git = lambda *args: subprocess.check_output(["git", *args], cwd=repo, text=True).strip()
        git("init", "-q")
        git("config", "user.email", "release-test@example.invalid")
        git("config", "user.name", "Release test")
        (repo / ".gitignore").write_text("/dist/\n", encoding="utf-8")
        (repo / "app").mkdir()
        (repo / "app" / "build.gradle.kts").write_text(
            'versionCode = 38\nversionName = "2.4.2"\n', encoding="utf-8")
        git("add", ".")
        git("commit", "-qm", "Initial")
        record = repo / "dist" / "build.json"
        record.parent.mkdir()
        before_args = [sys.executable, str(BUILD_RECORD), "before", "--output", str(record),
                       "--version", "2.4.2", "--version-code", "38", "--certificate", "a" * 64,
                        "--build-log", "dist/gradle.log"]
        (repo / "dirty.txt").write_text("x", encoding="utf-8")
        dirty = subprocess.run(before_args, cwd=repo, capture_output=True, text=True)
        self.assertNotEqual(dirty.returncode, 0)
        self.assertIn("clean worktree", dirty.stderr)
        (repo / "dirty.txt").unlink()
        started = subprocess.run(before_args, cwd=repo, capture_output=True, text=True)
        self.assertEqual(started.returncode, 0, started.stderr)
        apk = repo / "dist" / "apk"
        aab = repo / "dist" / "aab"
        mapping = repo / "dist" / "mapping"
        apk.write_bytes(b"apk")
        aab.write_bytes(b"aab")
        mapping.write_bytes(b"mapping")
        (repo / "dist" / "gradle.log").write_text("BUILD SUCCESSFUL in 1s\n", encoding="utf-8")
        finish_args = [sys.executable, str(BUILD_RECORD), "finish", "--record", str(record),
                       "--apk", str(apk), "--aab", str(aab), "--mapping", str(mapping)]
        (repo / "after-build.txt").write_text("changed", encoding="utf-8")
        dirty_after = subprocess.run(finish_args, cwd=repo, capture_output=True, text=True)
        self.assertNotEqual(dirty_after.returncode, 0)
        self.assertIn("clean worktree", dirty_after.stderr)
        (repo / "after-build.txt").unlink()
        os.utime(apk, (1, 1))
        stale = subprocess.run(finish_args, cwd=repo, capture_output=True, text=True)
        self.assertNotEqual(stale.returncode, 0)
        self.assertIn("predates the build record", stale.stderr)
        apk.write_bytes(b"apk")
        finished = subprocess.run(finish_args, cwd=repo, capture_output=True, text=True)
        self.assertEqual(finished.returncode, 0, finished.stderr)
        completed_record = json.loads(record.read_text(encoding="utf-8"))
        self.assertEqual(completed_record["build_log_artifact"], artifact_bytes((repo / "dist" / "gradle.log").read_bytes()))
        (repo / "source.txt").write_text("new commit", encoding="utf-8")
        git("add", "source.txt")
        git("commit", "-qm", "Source changed")
        moved = subprocess.run(finish_args, cwd=repo, capture_output=True, text=True)
        self.assertNotEqual(moved.returncode, 0)
        self.assertIn("source commit changed", moved.stderr)

    def test_build_record_freshness_tolerates_timestamp_rounding(self):
        from release_build_record import FRESHNESS_TOLERANCE_SECONDS, fresh_artifact
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "gradle.log"
            payload = b"BUILD SUCCESSFUL\n"
            path.write_bytes(payload)
            started = 1_700_000_000.0
            os.utime(path, (started - FRESHNESS_TOLERANCE_SECONDS / 2,) * 2)
            self.assertEqual(len(payload), fresh_artifact(path, started)["bytes"])
            os.utime(path, (started - 10,) * 2)
            with self.assertRaisesRegex(ValueError, "predates the build record"):
                fresh_artifact(path, started)


    def test_release_artifact_verification_checks_aab_package_version_and_certificates(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            apk = directory / "app.apk"
            aab = directory / "app.aab"
            apk.write_bytes(b"apk")
            block, certificate = jar_signature_fixture(b"manifest-certificate")
            with zipfile.ZipFile(aab, "w") as bundle:
                bundle.writestr(R8_MAPPING, b"mapping")
                bundle.writestr("META-INF/CERT.RSA", block)
            manifest_xml = ('<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                            'package="dev.trainchat" android:versionCode="38" '
                            'android:versionName="2.4.2"/>')

            def runner(package="dev.trainchat", code="38", name="2.4.2",
                       apk_cert=certificate, aab_verified=True, apk_output=None,
                       jarsigner_output=None):
                def execute(tool, args):
                    if tool == "bundletool":
                        return manifest_xml.replace('package="dev.trainchat"', f'package="{package}"') \
                            .replace('versionCode="38"', f'versionCode="{code}"') \
                            .replace('versionName="2.4.2"', f'versionName="{name}"')
                    if tool == "apksigner":
                        return apk_output or f"Signer #1 certificate SHA-256 digest: {apk_cert}"
                    if tool == "jarsigner":
                        if jarsigner_output is not None:
                            return jarsigner_output
                        return "jar verified." if aab_verified else "jar is unsigned."
                    raise AssertionError(tool)
                return execute

            self.assertEqual(
                aab_certificate_sha256(aab, runner=runner()),
                certificate,
            )
            verify_release_artifacts(apk, aab, "2.4.2", 38, certificate, runner=runner())
            for bad_runner, pattern in (
                (runner(package="com.other"), "package"),
                (runner(code="37"), "versionCode"),
                (runner(name="2.4.3"), "versionName"),
                (runner(aab_verified=False), "verification"),
                (runner(jarsigner_output="jar verified, with signer errors."), "verification"),
                (runner(apk_cert="f" * 64), "APK signing certificate"),
                (runner(apk_output="no signer"), "exactly one certificate"),
            ):
                with self.subTest(pattern=pattern):
                    with self.assertRaisesRegex(ValueError, pattern):
                        verify_release_artifacts(apk, aab, "2.4.2", 38, certificate,
                                                 runner=bad_runner)
            chain_block, leaf_digest = jar_signature_chain_fixture()
            with zipfile.ZipFile(aab, "w") as bundle:
                bundle.writestr(R8_MAPPING, b"mapping")
                bundle.writestr("META-INF/CERT.RSA", chain_block)
            self.assertEqual(
                aab_certificate_sha256(aab, runner=runner()),
                leaf_digest,
            )
            with self.assertRaisesRegex(ValueError, "exactly one certificate"):
                apk_certificate_sha256(apk, runner=runner(
                    apk_output=f"Signer #1 certificate SHA-256 digest: {certificate}\n"
                               "Signer #2 certificate SHA-256 digest: " + "f" * 64))

    def test_acceptance_debug_artifacts_scans_n01_fixture(self):
        app = {"bytes": 10, "sha256": "a" * 64}
        tests = {"bytes": 20, "sha256": "b" * 64}
        report = {"rows": {
            "N-01": {"result": "passed", "checks": {"stale_action_fixture": {
                "app": app, "tests": tests}}},
            "C-01": {"result": "incomplete", "checks": {}},
            "L-01": {"result": "incomplete", "checks": {}},
        }}
        self.assertEqual(acceptance_debug_artifacts(report), (app, tests))

    def test_acceptance_rejects_mutated_aab_manifest_and_certificate(self):
        repo, commit, apk, aab, mapping, record, acceptance = self.make_repo()
        original = aab.read_bytes()
        # Replace the bundled fake manifest with a wrong version via tool env.
        write_fake_tools(Path(self.tool_env["TRAINCHAT_BUNDLETOOL"]).parent,
                         self.certificate, version_name="2.4.3")
        result = self.command(repo, *self.create_args(apk, aab, mapping, record, acceptance))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("versionName", result.stderr)
        self.assertTrue(aab.read_bytes() == original)

    def test_plain_242_annotation_is_verified_and_mutations_are_rejected(self):
        from release_manifest import verify_plain_annotation
        repo, commit, apk, aab, mapping, record, acceptance = self.make_repo()
        git = lambda *args: subprocess.check_output(["git", *args], cwd=repo, text=True).strip()
        apk_record = artifact_bytes(apk.read_bytes())
        aab_record = artifact_bytes(aab.read_bytes())
        mapping_record = artifact_bytes(mapping.read_bytes())
        exclusion = ("R-03 excluded by owner decision 2026-12-23: no signed acceptance matrix, "
                     "build record or release manifest is in this annotation.")
        lines = [
            f"2.4.2 (38) from {commit}",
            f"Certificate SHA-256: {self.certificate}",
            f"APK SHA-256: {apk_record['sha256']} bytes: {apk_record['bytes']}",
            f"AAB SHA-256: {aab_record['sha256']} bytes: {aab_record['bytes']}",
            f"Mapping SHA-256: {mapping_record['sha256']} bytes: {mapping_record['bytes']}",
            exclusion,
        ]
        verify_args = ["verify-tag", "--apk", str(apk), "--version", "2.4.2",
                       "--version-code", "38", "--certificate", self.certificate]

        def tag(annotation_lines):
            if git("tag", "-l", "v2.4.2"):
                git("tag", "-d", "v2.4.2")
            git("tag", "-a", "v2.4.2", "-m", "\n".join(annotation_lines))

        tag(lines)
        verified = self.command(repo, *verify_args)
        self.assertEqual(verified.returncode, 0, verified.stderr)
        self.assertEqual(apk_record["sha256"], verified.stdout.strip())

        for index, replacement, pattern in (
            (1, "Certificate SHA-256: " + "f" * 64, "certificate"),
            (2, f"APK SHA-256: {'f' * 64} bytes: {apk_record['bytes']}", "SHA-256 differs"),
            (0, f"2.4.2 (38) from {'b' * 40}", "source commit"),
            (0, f"2.4.3 (38) from {commit}", "version differs"),
            (0, f"2.4.2 (39) from {commit}", "version code"),
            (5, "R-03 not excluded", "R-03 exclusion"),
        ):
            changed = list(lines)
            changed[index] = replacement
            tag(changed)
            with self.subTest(index=index, pattern=pattern):
                failed = self.command(repo, *verify_args)
                self.assertNotEqual(0, failed.returncode)
                self.assertRegex(failed.stderr, pattern)
        with self.assertRaisesRegex(ValueError, "only accepted for the 2.4.2"):
            verify_plain_annotation("\n".join(lines), commit, "2.4.3", 38,
                                    self.certificate, apk)

    def test_create_rehashes_local_build_log_and_rejects_remote_artifact(self):
        repo, commit, apk, aab, mapping, record, acceptance = self.make_repo()
        log = repo / "dist" / "gradle.log"
        log.write_text("BUILD SUCCESSFUL\nTAMPERED\n", encoding="utf-8")
        tampered = self.command(repo, *self.create_args(apk, aab, mapping, record, acceptance))
        self.assertNotEqual(tampered.returncode, 0)
        self.assertIn("Build log differs", tampered.stderr)

        repo, commit, apk, aab, mapping, record, acceptance = self.make_repo()
        completed = json.loads(record.read_text(encoding="utf-8"))
        completed["build_log"] = "https://ci.example.invalid/gradle.log"
        completed["build_log_artifact"] = {"bytes": 18, "sha256": "c" * 64}
        record.write_text(json.dumps(completed), encoding="utf-8")
        remote = self.command(repo, *self.create_args(apk, aab, mapping, record, acceptance))
        self.assertNotEqual(remote.returncode, 0)
        self.assertIn("remote build_log_artifact must be absent", remote.stderr)

        completed["build_log_artifact"] = None
        record.write_text(json.dumps(completed), encoding="utf-8")
        missing_log = self.command(repo, *self.create_args(apk, aab, mapping, record, acceptance))
        self.assertNotEqual(missing_log.returncode, 0)
        self.assertIn("requires an isolated Gradle build record", missing_log.stderr)

    def test_build_record_validates_timestamp_order_and_windows_log_paths(self):
        from release_build_record import validate_completed_record
        record = {
            "schema": 1, "source_commit": "a" * 40, "version": "2.4.2", "version_code": 38,
            "certificate_sha256": "b" * 64, "clean": True, "toolchain": {},
            "started_at": "2026-12-24T10:00:00+00:00",
            "finished_at": "2026-12-24T10:05:00+00:00",
            "build_log": r"C:\builds\gradle.log",
            "build_log_artifact": {"bytes": 18, "sha256": "c" * 64},
            "artifacts": {
                kind: {"bytes": 1, "sha256": "d" * 64}
                for kind in ("apk", "aab", "mapping")
            },
        }
        validate_completed_record(record)
        broken = copy.deepcopy(record)
        broken["finished_at"] = "2026-12-24T09:59:59+00:00"
        with self.assertRaisesRegex(ValueError, "predates started_at"):
            validate_completed_record(broken)
        remote = copy.deepcopy(record)
        remote["build_log"] = "https://ci.example.invalid/gradle.log"
        remote["build_log_artifact"] = None
        validate_completed_record(remote)
        remote["build_log"] = "http://ci.example.invalid/gradle.log"
        with self.assertRaisesRegex(ValueError, "HTTPS"):
            validate_completed_record(remote)
        from release_build_record import build_log_artifact
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "gradle.log"
            payload = b"BUILD SUCCESSFUL\r\n"
            log.write_bytes(payload)
            resolved = str(log.resolve())
            if os.name == "nt":
                self.assertRegex(resolved, r"^[A-Za-z]:\\")
            started = datetime.now().timestamp() - 10
            finished = datetime.now().timestamp() + 10
            self.assertEqual(len(payload), build_log_artifact(resolved, started, finished)["bytes"])

    def test_fresh_artifact_rejects_future_modification_time(self):
        from release_build_record import FRESHNESS_TOLERANCE_SECONDS, fresh_artifact
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "artifact.apk"
            path.write_bytes(b"artifact")
            started = 1_700_000_000.0
            finished = started + 60
            os.utime(path, (finished + FRESHNESS_TOLERANCE_SECONDS / 2,) * 2)
            fresh_artifact(path, started, finished)
            os.utime(path, (finished + FRESHNESS_TOLERANCE_SECONDS + 10,) * 2)
            with self.assertRaisesRegex(ValueError, "after the build finished"):
                fresh_artifact(path, started, finished)


class ApkVerifierTest(unittest.TestCase):
    def test_rejects_changed_package_sdk_permissions_and_cert(self):
        bash = shutil.which("bash")
        if os.name == "nt":
            git = shutil.which("git")
            if git:
                git_bash = Path(git).resolve().parent.parent / "bin" / "bash.exe"
                if git_bash.is_file():
                    bash = str(git_bash)
        if not bash:
            self.skipTest("bash unavailable")
        verify = MANIFEST.parent.parent / ".github/scripts/verify-release-apk.sh"
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            tools = repo / "build-tools" / "37.0.0"
            tools.mkdir(parents=True)
            (repo / "app.apk").write_bytes(b"apk fixture")
            certificate = "a" * 64
            signer = tools / "apksigner"
            signer.write_text(
                "#!/usr/bin/env bash\nprintf '%s\\n' 'Verifies' "
                "'Verified using v3 scheme (APK Signature Scheme v3): true' "
                "'Signer #1 certificate DN: CN=TrainChat' "
                f"'Signer #1 certificate SHA-256 digest: {certificate}'\n", encoding="utf-8")
            aapt = tools / "aapt2"
            aapt.write_text(
                '#!/usr/bin/env bash\ncase "$2" in\n'
                "badging) printf '%s\\n' \"package: name='${APP_ID:-dev.trainchat}' versionCode='${CODE:-38}' versionName='2.4.2'\" "
                "\"minSdkVersion:'31'\" \"targetSdkVersion:'${SDK:-36}'\" ;;\n"
                "xmltree) echo 'android:allowBackup(0x01010280)=false' ;;\n"
                "permissions) sed \"s/INTERNET/${PERMISSION:-INTERNET}/\" permissions.txt ;;\nesac\n",
                encoding="utf-8")
            signer.chmod(0o755)
            aapt.chmod(0o755)
            # Production and fixture lists are independent so changes to the contract are visible.
            names = ("ACCESS_COARSE_LOCATION ACCESS_FINE_LOCATION ACCESS_NETWORK_STATE ACCESS_WIFI_STATE "
                     "CAMERA CHANGE_NETWORK_STATE CHANGE_WIFI_STATE FOREGROUND_SERVICE "
                     "FOREGROUND_SERVICE_MEDIA_PLAYBACK FOREGROUND_SERVICE_SPECIAL_USE INTERNET "
                     "NEARBY_WIFI_DEVICES POST_NOTIFICATIONS READ_EXTERNAL_STORAGE READ_MEDIA_VIDEO "
                     "READ_MEDIA_VISUAL_USER_SELECTED")
            permissions = [f"android.permission.{name}" for name in names.split()]
            permissions.append("dev.trainchat.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
            (repo / "permissions.txt").write_bytes(
                "".join(f"uses-permission: name='{name}'\n" for name in permissions).encode("ascii"))

            def run(cert=certificate, **overrides):
                command = [bash, verify.as_posix(), "app.apk", "--version-code", overrides.get("CODE", "38"),
                           "--version-name", "2.4.2"]
                if cert is not None:
                    command += ["--cert-sha256", cert]
                return subprocess.run(command, cwd=repo,
                                      env=dict(os.environ, ANDROID_HOME=repo.as_posix(), **overrides),
                                      capture_output=True, text=True, encoding="utf-8")

            result = run()
            self.assertEqual(result.returncode, 0, result.stderr)
            legacy_permissions = (repo / "permissions.txt").read_bytes()
            ble = ("ACCESS_NETWORK_STATE BLUETOOTH_ADVERTISE BLUETOOTH_CONNECT BLUETOOTH_SCAN CAMERA FOREGROUND_SERVICE "
                   "FOREGROUND_SERVICE_MEDIA_PLAYBACK FOREGROUND_SERVICE_SPECIAL_USE INTERNET "
                   "POST_NOTIFICATIONS READ_EXTERNAL_STORAGE READ_MEDIA_VIDEO READ_MEDIA_VISUAL_USER_SELECTED WAKE_LOCK")
            expected = [f"android.permission.{name}" for name in ble.split()]
            expected.append("dev.trainchat.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
            (repo / "permissions.txt").write_text(
                "".join(f"uses-permission: name='{name}'\n" for name in expected), encoding="ascii")
            result = run(CODE="43")
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("permissions=14 Android", result.stdout)
            self.assertNotEqual(run(CODE="43", PERMISSION="CHANGE_WIFI_STATE").returncode, 0)
            (repo / "permissions.txt").write_bytes(legacy_permissions)
            missing_cert = run(cert=None)
            self.assertNotEqual(missing_cert.returncode, 0)
            self.assertIn("cert-sha256", missing_cert.stderr)
            for bad, reason in (({"APP_ID": "dev.other"}, "applicationId"),
                                ({"SDK": "35"}, "targetSdkVersion"),
                                ({"PERMISSION": "WAKE_LOCK"}, "Разрешения"),
                                ({"cert": "b" * 64}, "SHA-256 сертификата")):
                with self.subTest(bad=bad):
                    result = run(**bad)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(reason, result.stderr)
