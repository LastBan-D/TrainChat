import copy
from datetime import datetime, timedelta
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

from release_matrix import (
    Evidence, ROLES, ROWS, ScenarioIncomplete, attach_upgrades, check_no_crash, combine_runs,
    dispatch_media, keyguard_privacy_verdict, keyguard_states, measure_storage, message_status,
    open_library, prepare_keyguard, restore_keyguard, return_to_player, send_remote_reply, soak,
)
from release_report import validate_row_checks, validate_soak_checks, validate_storage
from release_report import (
    PUBLIC_NOTIFICATION_TEXT, PUBLISHED_BASELINES, load_policy, validate_report,
    validate_upgrade_runs,
)
from release_acceptance import has_chat_composer, ensure_send_control


class ReleaseMatrixTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)
        self.policy = load_policy()
        self.apk = self.directory / "candidate.apk"
        self.apk.write_bytes(b"candidate")
        self.devices = (SimpleNamespace(api=31, serial="emulator-5584"),
                        SimpleNamespace(api=36, serial="emulator-5586"))
        self.roles = {"host": {"serial": "emulator-5584", "api": 31},
                      "guest": {"serial": "emulator-5586", "api": 36}}
        self.commit = "a" * 40
        self.evidence = Evidence(self.directory / "matrix.json", self.apk, self.devices, 38,
                                 source_commit=self.commit)
        self.app = {"bytes": 100, "sha256": "a" * 64}
        self.tests = {"bytes": 200, "sha256": "b" * 64}

    def write_json(self, name, data):
        path = self.directory / name
        path.write_text(json.dumps(data), encoding="utf-8")
        return path

    def storage(self, *, api_by_role=None, mutate=None):
        api_by_role = api_by_role or {"host": 31, "guest": 36}
        history = self.policy["history_storage"]
        results = {}
        for role in ROLES:
            workloads = []
            for count in (1000, 2500, 5000):
                phase = {"outcome": "completed", "elapsed_ms": 1000.0,
                         "initial_pss_kib": 100_000, "sampled_peak_pss_kib": 110_000,
                         "sample_count": 10}
                workload = {
                    "message_count": count, "photo_count": count // 10,
                    "encrypted_bytes": 10 * 1024 * 1024,
                    "open": dict(phase), "write": dict(phase), "read": dict(phase),
                    "messages_verified": True, "photos_verified": True,
                    "within_storage_budget": True,
                }
                workloads.append(workload)
            results[role] = {"api": api_by_role[role], "workloads": workloads,
                             "migration": self.migration()}
        data = {"type": "debug instrumentation", "test": "dev.trainchat.data.LargeHistoryMeasurementTest",
                "app": dict(self.app), "tests": dict(self.tests),
                "results": results, "comparison_budget_mib": int(history["file_mib"])}
        if mutate:
            mutate(data)
        return data

    def migration(self):
        entries = []
        for fmt in ("2.3.3-single-file", "2.4.1-per-room"):
            entries.append({
                "format": fmt, "message_count": 5000, "photo_count": 500,
                "source_bytes": 10 * 1024 * 1024, "encrypted_bytes": 10 * 1024 * 1024,
                "migration": {"outcome": "completed", "elapsed_ms": 1000.0,
                              "initial_pss_kib": 100_000, "sampled_peak_pss_kib": 110_000,
                              "sample_count": 10},
                "source_removed": True, "messages_verified": True, "photos_verified": True,
                "verify_error": None,
            })
        return entries

    def qr(self):
        return {"type": "debug instrumentation", "test": "dev.trainchat.PairingQrAcceptanceTest",
                "app": dict(self.app), "tests": dict(self.tests),
                "results": {role: {"api": self.roles[role]["api"], "test": "dev.trainchat.PairingQrAcceptanceTest",
                                   "render_and_decode": "passed", "round_trip": True,
                                   "payload_sha256": "c" * 64}
                            for role in ROLES}}

    def notification_fixture(self):
        return {"type": "debug instrumentation",
                "test": "dev.trainchat.notify.NotificationStaleReplyTest",
                "app": dict(self.app), "tests": dict(self.tests),
                "results": {role: {"api": self.roles[role]["api"],
                                   "test": "dev.trainchat.notify.NotificationStaleReplyTest",
                                   "previous_pid": 101, "current_pid": 202, "notification_rendered": True,
                                   "stale_room_rejected": True,
                                   "stale_process_rejected": True,
                                   "missing_context_rejected": True,
                                   "valid_context_dispatched": True}
                            for role in ROLES}}

    def crash_evidence(self):
        empty_digest = hashlib.sha256(b"").hexdigest()
        windows = {
            "soak": ("12-24 10:00:00.000", "12-24 10:30:05.000"),
            "restart": ("12-24 10:30:01.000", "12-24 10:30:05.000"),
        }
        return {
            role: {
                phase: {
                    "window_start": start,
                    "window_end": end,
                    "events": [],
                    "log_sha256": empty_digest,
                }
                for phase, (start, end) in windows.items()
            }
            for role in ROLES
        }

    def soak(self):
        samples = []
        exchanges = []
        for index, role in enumerate(ROLES):
            pid = 100 + index
            for moment in range(0, 1801, 300):
                samples.append({"elapsed_s": float(moment), "role": role, "pid": pid,
                                "pss_kib": 1000 + moment})
        for round_number in range(6):
            for role, other, offset in (("host", "guest", 10), ("guest", "host", 11)):
                exchanges.append({
                    "from": role, "to": other,
                    "marker": f"soak-{role}-{round_number:03}",
                    "elapsed_s": float(offset + 300 * round_number), "delivered": True,
                })
        return {
            "duration_s": 1801.0, "samples": samples, "exchanges": exchanges,
            "peak_pss_kib": {"host": 2800, "guest": 2800},
            "crash_or_anr": False, "crash_anr_checked_roles": list(ROLES),
            "photo_reopened_on_both_devices": True,
            "restored_pids": {"host": 501, "guest": 502},
            "restore_to_photo_ms": {"host": 1000, "guest": 1100},
            "photo_phase": "post_soak", "crash_anr_checked_after_restart": True,
            "photo_content_signal": {role: {"caption": "soak-history-photo", "rgb_samples": [[255, 165, 0]] * 9}
                                     for role in ROLES},
            "restart_samples": {role: {"pid": 501 + index, "pss_kib": 1200}
                                for index, role in enumerate(ROLES)},
            "crash_anr_evidence": self.crash_evidence(),
        }

    def row_checks(self, row):
        if row == "U-03":
            return {"text_bidirectional": True}
        if row == "C-01":
            return {"invalid_code_rejected": True, "retry_joined": True, "qr_fixture": self.qr()}
        if row == "C-02":
            return {"wifi_denial_ui": True, "camera_denied": True, "retry_joined": True}
        if row == "C-03":
            return {"approval_dismissed": True, "approval_timeout_observed_s": 60.0,
                    "automatic_retry_observed": True, "retry_joined": True,
                    "join_process_death_reopened_home": True,
                    "approval_attempts": [{"attempt": 1, "outcome": "dismissed"},
                                          {"attempt": 2, "outcome": "timeout"},
                                          {"attempt": 3, "outcome": "approved"}],
                    "join_relaunch_pids": {"before": 701, "after": 702},
                    "safe_landing": "home"}
        if row == "C-04":
            return {"disconnection_observed": True, "offline_message_enqueued": True,
                    "queued_offline_delivered_once": True,
                    "bidirectional_recovery_without_visible_duplicates": True,
                    "playback_resynchronized": True,
                    "same_room_after_reconnect": True,
                    "automatic_reconnect_observed": True,
                    "room_identity_before": dict.fromkeys(("host", "guest"), "e" * 64),
                    "room_identity_after": dict.fromkeys(("host", "guest"), "e" * 64)}
        if row == "P-01":
            return {"play_on_both_media_sessions": True, "play_pause_both_media_sessions": True,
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
            "player_process_death_pids": {"host": {"before": 101, "after": 201},
                                          "guest": {"before": 102, "after": 202}}}
        if row == "P-02":
            return {"different_files_visible": True, "local_controls_isolated": True,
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
                     }}
        if row == "M-01":
            return {"edit": True, "reaction": True, "reply": True, "delete": True, "photo": True,
                    "returned_to_video": True, "chat_process_death_recovered": True,
                    "delivery_read_confirmed": True,
                    "delivery_read": {
                        f"{sender}_to_{receiver}": {
                            "sender": sender, "receiver": receiver,
                            "marker": f"matrix-receipt-{sender}-to-{receiver}",
                            "delivered_label": "✓✓", "read_label": "✓✓ read",
                            "delivered_s": 3.0, "chat_opened_s": 5.0, "read_s": 8.0,
                            "receiver_was_background": True,
                        }
                        for sender, receiver in (("host", "guest"), ("guest", "host"))
                    },
                     "chat_restart_screen": "chat",
                    "chat_process_death_pids": {"host": {"before": 101, "after": 201},
                                                "guest": {"before": 102, "after": 202}}}
        if row == "N-01":
            return {"keyguard_with_notification": True, "keyguard_text_hidden_when_enabled": True,
                     "quick_reply_reached_room": True,
                    "notification_opened_chat": True, "stale_room_reply_rejected": True,
                    "stale_process_reply_rejected": True,
                    "new_reply_after_stale_actions": True,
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
                    "stale_action_fixture": self.notification_fixture()}
        if row == "L-01":
            return {**self.soak(), "large_history": self.storage()}
        raise KeyError(row)

    def upgrade(self, role, **updates):
        legacy = role == "legacy"
        baseline = PUBLISHED_BASELINES["233" if legacy else "241"]
        candidate = self.evidence.report["candidate"]
        all_items = ["text", "photos", "reactions", "settings", "recent rooms"]
        candidate_identity = {"installed_code": 38, "installed_sha256": candidate["sha256"]}
        baseline_identity = {"installed_code": baseline["version_code"], "installed_sha256": baseline["sha256"]}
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
            exchanges = []
            for sender, receiver in (("host", "guest"), ("guest", "host")):
                exchanges.append({
                    "from": sender, "to": receiver, "marker": f"acceptance-mixed-{sender}",
                    "delivered": True, "recipient_marker_count": 1,
                    "sender_code": mixed_roles[sender]["installed_code"],
                    "sender_sha256": mixed_roles[sender]["installed_sha256"],
                    "receiver_code": mixed_roles[receiver]["installed_code"],
                    "receiver_sha256": mixed_roles[receiver]["installed_sha256"],
                })
            phases["mixed"] = {"roles": mixed_roles, "exchanges": exchanges}
        report = {
            "schema": 2,
            "source_commit": self.commit,
            "started_at": datetime.now().astimezone().isoformat(),
            "seeded_room_sha256": "e" * 64,
            "first_upgrade": None if legacy else role,
            "legacy_233": legacy,
            "candidate": copy.deepcopy(candidate),
            "candidate_code": 38,
            "baseline": {"bytes": baseline["bytes"], "sha256": baseline["sha256"]},
            "baseline_code": baseline["version_code"],
            "devices": copy.deepcopy(self.roles),
            "result": "passed",
            "preserved_data": list(all_items),
            "phases": phases,
        }
        report.update(updates)
        return self.write_json(f"{role}-{len(list(self.directory.glob(role + '*.json')))}.json", report)

    def fill_all_rows(self):
        attach_upgrades(self.evidence, [self.upgrade(role) for role in ("host", "guest", "legacy")])
        for row in ROWS:
            if row in ("U-01", "U-02"):
                continue
            self.evidence.row(row, f"expected {row}", lambda checks, row=row: checks.update(self.row_checks(row)))

    def input_report(self, name, *, rows=None, l01_checks=None, **top_updates):
        report = {
            "schema": 6,
            "candidate": copy.deepcopy(self.evidence.report["candidate"]),
            "version_code": 38,
            "source_commit": self.commit,
            "scope": "fixture",
            "started_at": "2026-12-21T10:00:00+00:00",
            "roles": copy.deepcopy(self.roles),
            "rows": {row: {"result": "incomplete", "reason": "Scenario not run", "checks": {}}
                     for row in ROWS},
            "result": "incomplete",
        }
        if rows:
            report["rows"].update(rows)
        if l01_checks is not None:
            report["rows"]["L-01"]["checks"] = l01_checks
        report.update(top_updates)
        return self.write_json(name, report)

    def passing_row(self, row, checks=None):
        return {"result": "passed", "expected": f"expected {row}", "source": "fixture.json",
                "checks": checks if checks is not None else self.row_checks(row)}

    def soak_report(self, name="soak.json", checks=None, **top_updates):
        row = {"result": "passed", "expected": "L-01", "source": name,
               "checks": self.soak() if checks is None else checks}
        return self.input_report(name, rows={"L-01": row}, **top_updates)

    def storage_report(self, name="storage.json", storage=None, **top_updates):
        row = {"result": "passed", "expected": "L-01", "source": name,
               "checks": {"large_history": self.storage() if storage is None else storage}}
        return self.input_report(name, rows={"L-01": row}, **top_updates)

    def test_valid_direct_report_passes_all_rows(self):
        self.fill_all_rows()
        self.evidence.finish()
        report = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        self.assertEqual("passed", report["result"])
        validate_report(report, candidate=report["candidate"], version_code=38,
                        policy=self.policy, require_complete=True)
        self.assertEqual(6, report["schema"])
        self.assertEqual(set(ROLES), set(report["roles"]))

    def test_valid_soak_and_storage_combine_only_completes_l01(self):
        soak_checks = self.soak()
        soak_report = self.soak_report("soak.json", checks=soak_checks)
        storage_report = self.storage_report("storage.json")
        summary = Evidence(self.directory / "summary.json", self.apk, (), 38)
        combine_runs(summary, [soak_report, storage_report], source_commit=self.commit)
        summary.finish()
        report = json.loads(summary.path.read_text(encoding="utf-8"))
        self.assertEqual("passed", report["rows"]["L-01"]["result"])
        self.assertEqual("incomplete", report["result"])
        self.assertEqual("storage.json", report["rows"]["L-01"]["checks"]["storage_source"])
        self.assertEqual("soak.json", report["rows"]["L-01"]["checks"]["soak_source"])
        validate_report(report, candidate=report["candidate"], version_code=38, policy=self.policy)

    def test_storage_with_oom_fails_l01_direct_and_combined(self):
        def oom(data):
            data["results"]["guest"]["workloads"][2]["read"]["outcome"] = "out_of_memory"
        checks = {**self.soak(), "large_history": self.storage(mutate=oom)}
        self.evidence.row("L-01", "soak and storage", lambda target: target.update(checks))
        self.assertEqual("failed", self.evidence.report["rows"]["L-01"]["result"])
        self.assertIn("out_of_memory", self.evidence.report["rows"]["L-01"]["error"])
        self.assertEqual("out_of_memory",
                         self.evidence.report["rows"]["L-01"]["checks"]["large_history"]
                         ["results"]["guest"]["workloads"][2]["read"]["outcome"])
        storage_report = self.storage_report("storage-oom.json", self.storage(mutate=oom))
        soak_report = self.soak_report("soak-ok.json")
        summary = Evidence(self.directory / "summary.json", self.apk, (), 38)
        combine_runs(summary, [soak_report, storage_report], source_commit=self.commit)
        summary.finish()
        report = json.loads(summary.path.read_text(encoding="utf-8"))
        self.assertEqual("failed", report["rows"]["L-01"]["result"])
        self.assertIn("out_of_memory", report["rows"]["L-01"]["error"])
        self.assertEqual("out_of_memory",
                         report["rows"]["L-01"]["checks"]["large_history"]["results"]["guest"]
                         ["workloads"][2]["read"]["outcome"])

    def test_short_or_missing_soak_keeps_l01_open(self):
        storage_report = self.storage_report("storage.json")
        summary = Evidence(self.directory / "summary.json", self.apk, (), 38)
        combine_runs(summary, [storage_report], source_commit=self.commit)
        self.assertEqual("incomplete", summary.report["rows"]["L-01"]["result"])
        self.assertIn("soak", summary.report["rows"]["L-01"]["reason"])
        short = self.soak()
        short["duration_s"] = 1799
        short_report = self.soak_report("soak-short.json", checks=short)
        summary2 = Evidence(self.directory / "summary2.json", self.apk, (), 38)
        combine_runs(summary2, [special := short_report, storage_report], source_commit=self.commit)
        self.assertEqual("failed", summary2.report["rows"]["L-01"]["result"])
        self.assertIn("1800", summary2.report["rows"]["L-01"]["error"])

    def test_missing_or_failed_qr_blocks_c01_and_preserves_room_code_checks(self):
        base = {"invalid_code_rejected": True, "retry_joined": True}
        self.evidence.row("C-01", "room code and QR", lambda target: target.update(base))
        self.assertEqual("failed", self.evidence.report["rows"]["C-01"]["result"])
        self.assertTrue(self.evidence.report["rows"]["C-01"]["checks"]["invalid_code_rejected"])
        failed_qr = self.qr()
        failed_qr["results"]["guest"]["render_and_decode"] = "failed"
        self.evidence.row("C-01", "room code and QR",
                          lambda target: target.update({**base, "qr_fixture": failed_qr}))
        self.assertEqual("failed", self.evidence.report["rows"]["C-01"]["result"])
        self.assertTrue(self.evidence.report["rows"]["C-01"]["checks"]["retry_joined"])

    def test_structural_errors_reject_passed_reports(self):
        checks = self.row_checks("P-02")
        checks.pop("matched_file_in_sync")
        report = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        report["rows"]["P-02"] = self.passing_row("P-02", checks)
        with self.assertRaisesRegex(ValueError, "P-02.*matched_file_in_sync"):
            validate_report(report, policy=self.policy)
        report["rows"]["P-02"] = self.passing_row("P-02")
        report["roles"]["guest"]["api"] = 31
        with self.assertRaisesRegex(ValueError, "API 31 and one API 36"):
            validate_report(report, policy=self.policy)
        report["roles"]["guest"]["api"] = 36
        report["candidate"] = {"bytes": 1, "sha256": "0" * 64}
        with self.assertRaisesRegex(ValueError, "candidate.*does not match"):
            validate_report(report, candidate=self.evidence.report["candidate"], policy=self.policy)

    def test_candidate_version_source_and_schema_failures(self):
        report = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        report["rows"]["P-02"] = self.passing_row("P-02")
        validate_report(report, policy=self.policy)
        for update, pattern in (
            ({"schema": 1}, "schema"),
            ({"schema": 2}, "schema"),
            ({"schema": 99}, "schema"),
            ({"source_commit": "not-a-commit"}, "source_commit"),
            ({"source_commit": None}, "source_commit"),
            ({"source_commit": "a" * 7}, "source_commit"),
            ({"started_at": "bad"}, "started_at"),
            ({"scope": ""}, "scope"),
        ):
            broken = copy.deepcopy(report)
            broken.update(update)
            with self.subTest(update=update):
                with self.assertRaisesRegex(ValueError, pattern):
                    validate_report(broken, policy=self.policy)
        broken = copy.deepcopy(report)
        broken["version_code"] = 37
        with self.assertRaisesRegex(ValueError, "version_code"):
            validate_report(broken, version_code=38, policy=self.policy)
        broken = copy.deepcopy(report)
        broken["source_commit"] = "a" * 40
        with self.assertRaisesRegex(ValueError, "source_commit"):
            validate_report(broken, expected_source_commit="b" * 40, policy=self.policy)

    def test_storage_validation_rejects_timeout_read_missing_and_budgets(self):
        cases = []
        def timeout(data):
            data["results"]["host"]["workloads"][0]["write"]["outcome"] = "timeout"
        cases.append((timeout, "outcome"))
        def not_run(data):
            data["results"]["host"]["workloads"][0]["read"]["outcome"] = "not_run"
        cases.append((not_run, "outcome"))
        def slow(data):
            data["results"]["host"]["workloads"][2]["read"]["elapsed_ms"] = 40001
        cases.append((slow, "over 40"))
        def pss(data):
            data["results"]["guest"]["workloads"][1]["write"]["sampled_peak_pss_kib"] = 400_000
        cases.append((pss, "PSS"))
        def big(data):
            data["results"]["guest"]["workloads"][2]["encrypted_bytes"] = 65 * 1024 * 1024
        cases.append((big, "64"))
        def no_verify(data):
            data["results"]["host"]["workloads"][0]["photos_verified"] = False
        cases.append((no_verify, "photos"))
        def wrong_count(data):
            data["results"]["host"]["workloads"][1]["photo_count"] = 249
        cases.append((wrong_count, "photo_count"))
        def single_sample(data):
            data["results"]["host"]["workloads"][0]["write"]["sample_count"] = 1
        cases.append((single_sample, "at least"))
        def single_migration_sample(data):
            data["results"]["guest"]["migration"][0]["migration"]["sample_count"] = 1
        cases.append((single_migration_sample, "at least"))
        for mutate, pattern in cases:
            row = {"result": "passed", "expected": "L-01", "source": "fixture.json",
                   "checks": {**self.soak(), "large_history": self.storage(mutate=mutate)}}
            with self.subTest(pattern=pattern):
                with self.assertRaisesRegex(ValueError, pattern):
                    validate_report({**json.loads(self.evidence.path.read_text(encoding="utf-8")),
                                     "rows": {**{r: {"result": "incomplete"} for r in ROWS},
                                              "L-01": row}}, policy=self.policy)

    def test_soak_validation_rejects_incomplete_or_inconsistent_evidence(self):
        def mutate(change):
            checks = self.soak()
            change(checks)
            row = {"result": "passed", "expected": "L-01", "source": "fixture.json",
                   "checks": {**checks, "large_history": self.storage()}}
            return row
        cases = []
        def burst(checks):
            for index, item in enumerate(checks["exchanges"]):
                item["elapsed_s"] = 10.0 + index * 0.1
        def early_samples(checks):
            checks["samples"] = [item for item in checks["samples"] if item["elapsed_s"] <= 300]
        def missing_crash_coverage(checks):
            checks["crash_anr_checked_roles"] = ["host"]
        def missing_restore_timing(checks):
            checks.pop("restore_to_photo_ms")
        def non_monotonic_samples(checks):
            checks["samples"][3]["elapsed_s"] = 0.0
        cases.append((mutate(lambda c: c["samples"][1].update(pid=999)), "PID changed"))
        cases.append((mutate(lambda c: c.pop("restored_pids")), "restored PIDs"))
        cases.append((mutate(lambda c: c["restored_pids"].update(host=100)), "not restarted"))
        def duplicate_exchanges(checks):
            first = copy.deepcopy(checks["exchanges"][0])
            checks["exchanges"] = [first, copy.deepcopy(first)] + copy.deepcopy(checks["exchanges"][2:])
        cases.append((mutate(duplicate_exchanges), "duplicate"))
        def host_only(checks):
            checks["exchanges"] = [item for item in checks["exchanges"] if item["from"] == "host"]
        cases.append((mutate(host_only), "guest-to-host"))
        cases.append((mutate(lambda c: c.update(peak_pss_kib={"host": 1, "guest": 1})), "peak PSS"))
        cases.append((mutate(lambda c: c.update(crash_or_anr=True)), "crash_or_anr"))
        cases.append((mutate(lambda c: c.update(samples=[])), "PSS samples"))
        cases.append((mutate(burst), "distributed|stop before"))
        cases.append((mutate(early_samples), "PSS samples stop|gap"))
        cases.append((mutate(missing_crash_coverage), "crash/ANR"))
        cases.append((mutate(missing_restore_timing), "restore_to_photo_ms"))
        cases.append((mutate(lambda c: c["photo_content_signal"]["guest"].pop("rgb_samples")),
                      "RGB samples"))
        cases.append((mutate(lambda c: c["photo_content_signal"]["host"].update(rgb_samples=[[0, 0, 0]] * 9)),
                      "orange fixture"))
        cases.append((mutate(non_monotonic_samples), "monotonic|strictly increasing"))
        def late_sample(checks):
            checks["samples"][-1]["elapsed_s"] = 2100.0
        cases.append((mutate(late_sample), "within the session"))
        def duplicate_crash_roles(checks):
            checks["crash_anr_checked_roles"] = ["host", "host"]
        cases.append((mutate(duplicate_crash_roles), "without duplicates"))
        def missing_crash_evidence(checks):
            checks.pop("crash_anr_evidence")
        cases.append((mutate(missing_crash_evidence), "crash/ANR log evidence"))
        def bad_crash_digest(checks):
            checks["crash_anr_evidence"]["host"]["soak"]["log_sha256"] = "f" * 64
        cases.append((mutate(bad_crash_digest), "digest does not match"))
        def crash_event(checks):
            checks["crash_anr_evidence"]["guest"]["restart"]["events"] = [
                "am_crash: [1,2,dev.trainchat,Process,1]"]
        cases.append((mutate(crash_event), "digest does not match|crash or ANR"))
        def too_few_samples(checks):
            checks["samples"] = [item for item in checks["samples"]
                                 if not (item["role"] == "host" and item["elapsed_s"] > 0)]
        cases.append((mutate(too_few_samples), "number at least|stop before|gap"))
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        for row, pattern in cases:
            with self.subTest(pattern=pattern):
                with self.assertRaisesRegex(ValueError, pattern):
                    validate_report({**base, "rows": {"L-01": row}}, policy=self.policy)

    def test_upgrade_report_baseline_identity_and_preservation(self):
        host = self.upgrade("host")
        guest = self.upgrade("guest")
        legacy = self.upgrade("legacy")
        attach_upgrades(self.evidence, [host, guest])
        self.assertEqual("incomplete", self.evidence.report["rows"]["U-01"]["result"])
        self.assertEqual("passed", self.evidence.report["rows"]["U-02"]["result"])
        for bad in (
            {"baseline": {"bytes": 6855851, "sha256": "d" * 64}},
            {"baseline_code": 38},
        ):
            with self.assertRaises(RuntimeError):
                attach_upgrades(Evidence(self.directory / "b.json", self.apk, self.devices, 38),
                                [self.upgrade("host", **bad)] if "baseline" in bad
                                else [self.write_json("bad-code.json", {**json.loads(host.read_text()),
                                                                       **bad})])
        text_only = self.upgrade("legacy", preserved_data=["text"])
        evidence2 = Evidence(self.directory / "c.json", self.apk, self.devices, 38)
        attach_upgrades(evidence2, [host, guest, text_only])
        self.assertEqual("failed", evidence2.report["rows"]["U-01"]["result"])
        self.assertEqual("passed", evidence2.report["rows"]["U-02"]["result"])

    def test_upgrade_phases_require_per_role_evidence_and_identities(self):
        host = json.loads(self.upgrade("host").read_text(encoding="utf-8"))

        def check(candidate):
            validate_upgrade_runs({"host": candidate}, self.roles, required_keys=("host",),
                                  full_data=True, policy=self.policy)

        check(host)

        def missing_phase(data):
            data["phases"].pop("restart")
        broken = copy.deepcopy(host)
        missing_phase(broken)
        with self.assertRaisesRegex(ValueError, "missing required phases.*restart"):
            check(broken)

        broken = copy.deepcopy(host)
        broken["phases"]["reopen"]["roles"]["guest"]["data_items"].remove("photos")
        with self.assertRaisesRegex(ValueError, "missing preserved data evidence for photos"):
            check(broken)

        broken = copy.deepcopy(host)
        broken["phases"]["mixed"]["roles"]["host"]["installed_sha256"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "does not match an expected artifact"):
            check(broken)

        broken = copy.deepcopy(host)
        broken["phases"]["mixed"]["exchanges"][0]["delivered"] = False
        with self.assertRaisesRegex(ValueError, "confirmed delivered"):
            check(broken)

        broken = copy.deepcopy(host)
        broken["phases"]["reopen"]["roles"].pop("guest")
        with self.assertRaisesRegex(ValueError, "phase roles must contain exactly host and guest"):
            check(broken)

        broken = copy.deepcopy(host)
        broken["phases"]["mixed"]["roles"]["guest"] = copy.deepcopy(broken["phases"]["mixed"]["roles"]["host"])
        with self.assertRaisesRegex(ValueError, "one baseline and one candidate"):
            check(broken)

        broken = copy.deepcopy(host)
        broken["phases"]["mixed"]["exchanges"][0].pop("recipient_marker_count")
        with self.assertRaisesRegex(ValueError, "counted exactly once"):
            check(broken)

        broken = copy.deepcopy(host)
        broken["phases"]["mixed"]["exchanges"][1]["recipient_marker_count"] = 2
        with self.assertRaisesRegex(ValueError, "counted exactly once"):
            check(broken)

        broken = copy.deepcopy(host)
        broken["first_upgrade"] = "guest"
        with self.assertRaisesRegex(ValueError, "does not match evidence key"):
            check(broken)

        broken = copy.deepcopy(host)
        broken["schema"] = 2.0
        with self.assertRaisesRegex(ValueError, "schema"):
            check(broken)

        # Restart observations copied from reopen must be rejected even with new PIDs.
        broken = copy.deepcopy(host)
        broken["phases"]["restart"]["roles"]["host"]["observations"] = copy.deepcopy(
            broken["phases"]["reopen"]["roles"]["host"]["observations"])
        with self.assertRaisesRegex(ValueError, "not bound to phase"):
            check(broken)

    def test_relabelled_guest_first_fixture_fails_host_first_check(self):
        guest = json.loads(self.upgrade("guest").read_text(encoding="utf-8"))
        relabelled = copy.deepcopy(guest)
        relabelled["first_upgrade"] = "host"
        path = self.write_json("relabelled.json", relabelled)
        with self.assertRaisesRegex(RuntimeError, "candidate role does not match declared first_upgrade"):
            attach_upgrades(Evidence(self.directory / "relabelled-matrix.json", self.apk, self.devices, 38),
                            [path])
        with self.assertRaisesRegex(ValueError, "candidate is installed on guest"):
            validate_upgrade_runs({"host": relabelled}, self.roles, required_keys=("host",),
                                  full_data=False, policy=self.policy)

    def test_combined_rerun_supersedes_failure_and_archives_it(self):
        failed = {"result": "failed", "expected": "expected P-02", "source": "first.json",
                  "error": "old failure", "checks": {}}
        first = self.input_report("first.json", rows={"P-02": failed})
        second = self.input_report("second.json", rows={"P-02": self.passing_row("P-02")})
        summary = Evidence(self.directory / "summary.json", self.apk, (), 38)
        combine_runs(summary, [first, second], source_commit=self.commit)
        row = summary.report["rows"]["P-02"]
        self.assertEqual("passed", row["result"])
        self.assertEqual("second.json", row["source"])
        self.assertEqual("old failure", row["superseded"][0]["error"])
        # A later partial record cannot supply missing passing assertions.
        partial = dict(self.passing_row("P-02"))
        partial["checks"] = {}
        third = self.input_report("third.json", rows={"P-02": {"result": "incomplete", "checks": {}}})
        summary2 = Evidence(self.directory / "summary2.json", self.apk, (), 38)
        combine_runs(summary2, [first, third], source_commit=self.commit)
        self.assertEqual("failed", summary2.report["rows"]["P-02"]["result"])
        self.assertEqual("first.json", summary2.report["rows"]["P-02"]["source"])

    def test_combine_rejects_wrong_candidate_roles_and_malformed_input(self):
        soak = self.input_report("soak.json", l01_checks=self.soak())
        storage = self.input_report(
            "storage.json",
            rows={"L-01": {"result": "passed", "expected": "L-01", "source": "storage.json",
                           "checks": {"large_history": self.storage()}}},
        )
        for patch, pattern in (
            ({"candidate": {"bytes": 1, "sha256": "0" * 64}}, "candidate"),
            ({"version_code": 37}, "version_code"),
            ({"roles": {"host": {"serial": "a", "api": 31}, "guest": {"serial": "b", "api": 31}}},
             "API 31 and one API 36"),
        ):
            bad = self.input_report("bad.json", l01_checks=self.soak(), **patch)
            summary = Evidence(self.directory / "s.json", self.apk, (), 38)
            with self.subTest(pattern=pattern):
                with self.assertRaisesRegex(ValueError, pattern):
                    combine_runs(summary, [bad], source_commit=self.commit)
        with self.assertRaises(ValueError):
            combine_runs(Evidence(self.directory / "s2.json", self.apk, (), 38),
                         [self.write_json("broken.json", "not json")], source_commit=self.commit)

    def test_storage_contract_requires_open_verification_and_fixture_test(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        for mutate, pattern in (
            (lambda data: data["results"]["host"]["workloads"][0].pop("open"), "open"),
            (lambda data: data["results"]["host"]["workloads"][0].pop("messages_verified"), "messages"),
            (lambda data: data["results"]["guest"]["workloads"][2].update(within_storage_budget=False),
             "within_storage_budget"),
            (lambda data: data.pop("test"), "unexpected instrumentation test"),
            (lambda data: data.update(test="OtherTest"), "unexpected instrumentation test"),
        ):
            storage = self.storage()
            mutate(storage)
            row = {"result": "passed", "expected": "L-01", "source": "fixture.json",
                   "checks": {**self.soak(), "large_history": storage}}
            with self.subTest(pattern=pattern):
                with self.assertRaisesRegex(ValueError, pattern):
                    validate_report({**base, "rows": {"L-01": row}}, policy=self.policy)

    def test_qr_and_notification_fixtures_require_matching_identity(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        qr = self.qr()
        qr["results"]["guest"]["payload_sha256"] = "d" * 64
        c01 = self.row_checks("C-01") | {"qr_fixture": qr}
        with self.assertRaisesRegex(ValueError, "differs between roles"):
            validate_report({**base, "rows": {"C-01": self.passing_row("C-01", c01)}}, policy=self.policy)
        qr = self.qr()
        qr["results"]["host"].pop("test")
        c01 = self.row_checks("C-01") | {"qr_fixture": qr}
        with self.assertRaisesRegex(ValueError, "unexpected instrumentation test"):
            validate_report({**base, "rows": {"C-01": self.passing_row("C-01", c01)}}, policy=self.policy)

        checks = self.row_checks("N-01")
        checks.pop("stale_action_fixture")
        with self.assertRaisesRegex(ValueError, "stale-action debug fixture"):
            validate_report({**base, "rows": {"N-01": self.passing_row("N-01", checks)}}, policy=self.policy)
        checks = self.row_checks("N-01")
        checks["stale_action_fixture"]["results"]["guest"]["stale_process_rejected"] = False
        with self.assertRaisesRegex(ValueError, "stale_process_rejected"):
            validate_report({**base, "rows": {"N-01": self.passing_row("N-01", checks)}}, policy=self.policy)

    def test_process_death_and_recovery_fields_are_required(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        for row, mutate, pattern in (
            ("C-04", lambda c: c.pop("offline_message_enqueued"), "offline_message_enqueued"),
            ("P-01", lambda c: c.pop("player_process_death_pids"), "player_process_death_pids"),
            ("P-01", lambda c: c["player_process_death_pids"]["host"].update(after=101), "did not change"),
            ("M-01", lambda c: c.pop("chat_process_death_pids"), "chat_process_death_pids"),
        ):
            checks = self.row_checks(row)
            mutate(checks)
            with self.subTest(row=row, pattern=pattern):
                with self.assertRaisesRegex(ValueError, pattern):
                    validate_report({**base, "rows": {row: self.passing_row(row, checks)}}, policy=self.policy)

    def test_p01_controls_reject_missing_transitions_and_weak_seeks(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))

        def rejected(mutate, pattern):
            checks = self.row_checks("P-01")
            mutate(checks)
            with self.assertRaisesRegex(ValueError, pattern):
                validate_report({**base, "rows": {"P-01": self.passing_row("P-01", checks)}},
                                policy=self.policy)

        def play(checks):
            return checks["control_observations"]["play"]

        def pause(checks):
            return checks["control_observations"]["pause"]

        def seek(checks):
            return checks["control_observations"]["seek"]

        # P01-01: Play 3 -> 3 is not a transition.
        rejected(lambda c: play(c).update(before={"host": 3, "guest": 3}), "must start from state 2")
        # P01-02: Pause 2 -> 2 is not a transition.
        rejected(lambda c: pause(c).update(before={"host": 2, "guest": 2}), "must start from state 3")
        # P01-03: a one-millisecond seek is not a seek.
        rejected(lambda c: seek(c)["host"]["position_after"].update(host=2001, guest=2001),
                 "advanced host by less")
        # P01-04: just below the policy threshold.
        rejected(lambda c: seek(c)["host"]["position_after"].update(host=6999, guest=6999),
                 "advanced host by less")
        # P01-05: the seek only reached the initiator.
        rejected(lambda c: seek(c)["host"]["position_after"].update(guest=2000), "advanced guest by less")
        # P01-06: the seek only reached the other role.
        rejected(lambda c: seek(c)["guest"]["position_after"].update(host=8000), "advanced host by less")
        # P01-07: no initial observation.
        rejected(lambda c: seek(c)["host"].pop("position_before"), "paused seek observation is missing")
        # P01-08: the final position contradicts the observations.
        rejected(lambda c: c.update(seek_position_ms={"host": 20000, "guest": 20000}), "disagrees")
        # P01-09: observations of the first seek reused for the second.
        def reused_seek(checks):
            second = checks["control_observations"]["seek"]["guest"]
            second["position_before"] = {"host": 3000, "guest": 3000}
            second["idle_before"] = {"start": {"host": 2900, "guest": 2900},
                                     "end": {"host": 3000, "guest": 3000}}
        rejected(reused_seek, "next seek must start")
        # P01-10: one role is missing.
        rejected(lambda c: play(c)["after"].pop("guest"), "must cover exactly host and guest")
        # P01-11: a boolean is not a position or a state.
        rejected(lambda c: play(c)["after"].update(host=True), "playback state")
        rejected(lambda c: seek(c)["host"]["position_after"].update(host=float("inf")), "non-negative position")
        rejected(lambda c: seek(c)["host"]["position_before"].update(guest=float("nan")), "non-negative position")
        # P01-12: natural playback during the idle sample explains the advance.
        rejected(lambda c: seek(c)["host"]["idle_before"]["end"].update(host=5000), "natural playback")
        # P01-13: playback was running after the seek.
        rejected(lambda c: seek(c)["host"]["state_after"].update(guest=3), "while paused")
        # P01-14: a media command was not observed on both roles.
        rejected(lambda c: c["guest_command_media_states"]["play"].update(guest=2), "did not reach state 3")

    def test_n01_seek_requires_paused_distributed_advance(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))

        def rejected(mutate, pattern):
            checks = self.row_checks("N-01")
            mutate(checks)
            with self.assertRaisesRegex(ValueError, pattern):
                validate_report({**base, "rows": {"N-01": self.passing_row("N-01", checks)}},
                                policy=self.policy)

        def seek(checks):
            return checks["media_seek_positions"]

        # N01-SEEK-01/07: playback was running, so the advance may be natural.
        rejected(lambda c: seek(c)["host"]["state_before"].update(host=3), "while paused")
        # N01-SEEK-02: the command changed nothing.
        rejected(lambda c: seek(c)["host"]["position_after"].update(host=1000, guest=1000), "advanced host")
        # N01-SEEK-03: only the initiator moved.
        rejected(lambda c: seek(c)["host"]["position_after"].update(guest=1000), "advanced guest")
        # N01-SEEK-04: only the other role moved.
        rejected(lambda c: seek(c)["host"]["position_after"].update(host=1000), "advanced host")
        # N01-SEEK-08: the seek wrapped near the end of the video.
        rejected(lambda c: seek(c)["host"]["position_after"].update(host=500, guest=500), "advanced host")
        # N01-SEEK-09: the second observation does not continue the first.
        def reused_seek(checks):
            second = checks["media_seek_positions"]["guest"]
            second["position_before"] = {"host": 3000, "guest": 3000}
            second["idle_before"] = {"start": {"host": 2900, "guest": 2900},
                                     "end": {"host": 3000, "guest": 3000}}
        rejected(reused_seek, "next seek must start")
        # N01-SEEK-10: natural playback during the idle sample.
        rejected(lambda c: seek(c)["host"]["idle_before"]["end"].update(host=4000), "natural playback")
        # N01-SEEK-11: still playing after the seek.
        rejected(lambda c: seek(c)["host"]["state_after"].update(guest=3), "while paused")
        # A boolean or a non-finite value is not a position.
        rejected(lambda c: seek(c)["host"]["position_after"].update(host=True), "non-negative position")
        rejected(lambda c: seek(c)["host"]["position_before"].update(guest=float("inf")), "non-negative position")

    def test_p01_replacement_requires_a_new_player_instance(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        for markers, pattern in (
            (["trainchat_video_frame_11_1", "trainchat_video_frame_11_2"], "same player instance"),
            (["trainchat_video_frame_11_1", "trainchat_video_frame_11_1"], "two replacement players"),
        ):
            checks = self.row_checks("P-01")
            checks["replacement_frame_markers"]["host"] = markers
            with self.subTest(pattern=pattern):
                with self.assertRaisesRegex(ValueError, pattern):
                    validate_report({**base, "rows": {"P-01": self.passing_row("P-01", checks)}},
                                    policy=self.policy)

    def test_combine_does_not_launder_invalid_p01(self):
        checks = self.row_checks("P-01")
        checks["control_observations"]["play"] = {"before": {"host": 3, "guest": 3},
                                                  "after": {"host": 3, "guest": 3}}
        bad = self.input_report("bad-p01.json", rows={"P-01": self.passing_row("P-01", checks)})
        summary = Evidence(self.directory / "summary-p01.json", self.apk, (), 38)

        with self.assertRaisesRegex(ValueError, "must start from state 2"):
            combine_runs(summary, [bad], source_commit=self.commit)

    def test_chat_composer_is_not_a_library_search_field(self):
        edit = {"class": "android.widget.EditText", "text": "Search"}
        self.assertTrue(has_chat_composer([edit, {"content-desc": "Send message"}]))
        self.assertTrue(has_chat_composer([edit, {"content-desc": "Send"}]))
        self.assertTrue(has_chat_composer([edit, {"text": "→"}]))
        self.assertFalse(has_chat_composer([edit, {"text": "Library Search"}]))
        self.assertFalse(has_chat_composer([{"content-desc": "Send message"}]))

    def test_send_control_expands_the_chat_panel(self):
        class Ui:
            serial = "emulator-31"

            def __init__(self, labels):
                self.labels = list(labels)
                self.clicks = []

            def has_label(self, *labels):
                return any(label in self.labels for label in labels)

            def click(self, *labels):
                self.clicks.append(next(label for label in labels if label in self.labels))
                if self.clicks[-1] == "Open chat":
                    self.labels = ["Send"]

            def tap(self, node):
                raise AssertionError("composer should not be needed")

        device = Ui(["Open chat"])
        with mock.patch("release_acceptance.time.sleep", lambda _: None):
            ensure_send_control(device)
        self.assertEqual(["Open chat"], device.clicks)

        stuck = Ui(["Chat"])
        with mock.patch("release_acceptance.time.sleep", lambda _: None):
            with self.assertRaisesRegex(RuntimeError, "send control is not visible"):
                ensure_send_control(stuck)

    def test_message_status_is_tied_to_the_marker_bubble(self):
        class Ui:
            def __init__(self, nodes):
                self.nodes = nodes

            def window(self, *, compressed=True):
                return self.nodes

            @staticmethod
            def bounds(node):
                return tuple(map(int, re.findall(r"-?\d+", node.get("bounds", ""))))

        marker = {"text": "m1", "bounds": "[0,0][100,20]"}
        own = {"text": "✓✓", "bounds": "[0,20][100,40]"}
        other = {"text": "✓✓ read", "bounds": "[200,0][300,20]"}
        card = {"bounds": "[0,0][100,50]"}
        self.assertEqual("✓✓", message_status(Ui([card, marker, own, other]), "m1"))
        # A status in a different bubble is not evidence for this marker.
        self.assertIsNone(message_status(Ui([marker, other]), "m1"))
        # Read is the strongest label when the same bubble carries both.
        read = {"text": "✓✓ read", "bounds": "[0,20][100,40]"}
        self.assertEqual("✓✓ read", message_status(Ui([card, marker, own, read]), "m1"))
        # A repeated marker binds to the LAST bubble, not an earlier copy.
        marker2 = {"text": "m1", "bounds": "[200,0][300,20]"}
        own_read = {"text": "✓✓ read", "bounds": "[200,20][300,40]"}
        card2 = {"bounds": "[200,0][300,50]"}
        nodes = [card, marker, own, card2, marker2, own_read]
        self.assertEqual("✓✓ read", message_status(Ui(nodes), "m1"))
        # The last bubble has no status yet: an earlier copy's status must
        # never be reported for it.
        marker3 = {"text": "m1", "bounds": "[0,200][100,220]"}
        self.assertIsNone(message_status(Ui([card, marker, read, marker3]), "m1"))

    def test_media_dispatch_requires_the_trainchat_button_session(self):
        class Media:
            serial = "emulator-31"

            def __init__(self, session):
                self.session = session
                self.keys = []

            def shell(self, *args, **kwargs):
                return self.session if args[:2] == ("dumpsys", "media_session") else ""

            def key(self, code):
                self.keys.append(code)

        active = Media("Media button session is dev.trainchat/.playback.MediaService")
        dispatch_media(active, "pause")
        self.assertEqual(["KEYCODE_MEDIA_PAUSE"], active.keys)
        inactive = Media("Media button session is null")
        with self.assertRaisesRegex(RuntimeError, "not the active media button session"):
            dispatch_media(inactive, "play")
        self.assertEqual([], inactive.keys)

    def test_player_navigation_survives_auto_hiding_controls(self):
        class Ui:
            serial = "emulator-31"

            def __init__(self, dumps):
                self.dumps = list(dumps)
                self.taps = []
                self.keys = []

            def window(self, *, compressed=True):
                return self.dumps.pop(0) if len(self.dumps) > 1 else self.dumps[0]

            def tap(self, node):
                self.taps.append(node.get("text") or node.get("content-desc")
                                 or node.get("resource-id"))

            def key(self, code):
                self.keys.append(code)

        # Controls are hidden, then appear, then More opens the menu.
        device = Ui([[{"resource-id": "trainchat_video_frame_1_1"}],
                     [{"text": "More"}],
                     [{"text": "Open library"}, {"text": "Full screen"}],
                     [{"text": "Scan"}]])
        with mock.patch("release_matrix.time.sleep", lambda _: None):
            open_library(device)
        self.assertEqual(["trainchat_video_frame_1_1", "More", "Open library"], device.taps)

        # An open menu is dismissed before looking for the player again.
        back = Ui([[{"text": "Full screen"}], [{"text": "Play"}]])
        with mock.patch("release_matrix.time.sleep", lambda _: None):
            return_to_player(back)
        self.assertEqual([4], back.keys)

        # A menu that never opens is an explicit failure, not an endless loop.
        stuck = Ui([[{"text": "More"}]])
        with mock.patch("release_matrix.time.sleep", lambda _: None):
            with self.assertRaisesRegex(RuntimeError, "missing Open library"):
                open_library(stuck)

    def test_remote_reply_send_resolves_the_live_button(self):
        class Reply:
            def __init__(self, enabled):
                self.enabled = enabled
                self.tapped = []

            def find(self, match, label, **options):
                node = {"resource-id": "com.android.systemui:id/remote_input_send",
                        "enabled": self.enabled}
                self.assertion = match(node)
                return node

            def tap(self, node):
                self.tapped.append(node)

        working = Reply("true")
        send_remote_reply(working)
        self.assertTrue(working.assertion)
        self.assertEqual(1, len(working.tapped))
        disabled = Reply("false")
        with self.assertRaisesRegex(RuntimeError, "send button is disabled"):
            send_remote_reply(disabled)
        self.assertEqual([], disabled.tapped)

    def test_p02_rejects_paused_actor_or_bad_snapshot_ordering(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))

        def rejected(mutate, pattern):
            checks = self.row_checks("P-02")
            mutate(checks["command_observations"]["host_command"])
            with self.assertRaisesRegex(ValueError, pattern):
                validate_report({**base, "rows": {"P-02": self.passing_row("P-02", checks)}},
                                policy=self.policy)

        rejected(lambda o: o["after_interval"]["host"].update(state=2), "remain playing")
        rejected(lambda o: o["after_interval"].update(
            host={"state": 3, "position_ms": 10_500}), "did not advance")
        rejected(lambda o: o["after_command"]["guest"].update(position_ms=3_000),
                 "changed the other peer")
        rejected(lambda o: o["after_interval"]["guest"].update(position_ms=2_600),
                 "changed the other peer")
        rejected(lambda o: o.update(observed_s=29.9), "paused sync interval")
        # Policy thresholds are honored rather than hardcoded.
        custom = copy.deepcopy(self.policy)
        custom["playback"]["mismatch"]["minimum_interval_seconds"] = 60.0
        checks = self.row_checks("P-02")
        with self.assertRaisesRegex(ValueError, "60-second"):
            validate_report({**base, "rows": {"P-02": self.passing_row("P-02", checks)}},
                            policy=custom)

    def test_m01_requires_observed_delivery_and_read(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))

        def rejected(mutate, pattern):
            checks = self.row_checks("M-01")
            mutate(checks)
            with self.assertRaisesRegex(ValueError, pattern):
                validate_report({**base, "rows": {"M-01": self.passing_row("M-01", checks)}},
                                policy=self.policy)

        def receipt(checks):
            return checks["delivery_read"]["host_to_guest"]

        rejected(lambda c: c.pop("delivery_read"), "both directions")
        rejected(lambda c: c["delivery_read"].pop("guest_to_host"), "both directions")
        rejected(lambda c: c.update(delivery_read_confirmed=False), "delivery_read_confirmed")
        rejected(lambda c: receipt(c).update(delivered_label="✓"), "delivery was not observed")
        rejected(lambda c: receipt(c).update(delivered_label="✓✓ read"), "delivery was not observed")
        rejected(lambda c: receipt(c).update(read_label="✓✓"), "read confirmation")
        rejected(lambda c: receipt(c).update(read_s=1.0), "does not follow delivery")
        rejected(lambda c: receipt(c).update(chat_opened_s=2.0), "Chat opening must follow delivery")
        rejected(lambda c: receipt(c).update(chat_opened_s=9.0), "precede the read confirmation")
        rejected(lambda c: receipt(c).update(receiver_was_background=False), "before the peer opened")
        rejected(lambda c: receipt(c).update(marker=c["delivery_read"]["guest_to_host"]["marker"]),
                 "duplicated")
        rejected(lambda c: receipt(c).update(sender="guest"), "wrong roles")

    def test_n01_privacy_evidence_and_settings_restoration_are_mandatory(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))

        def rejected(mutate, pattern):
            checks = self.row_checks("N-01")
            mutate(checks)
            with self.assertRaisesRegex(ValueError, pattern):
                validate_report({**base, "rows": {"N-01": self.passing_row("N-01", checks)}},
                                policy=self.policy)

        def evidence(checks):
            return checks["keyguard_privacy_evidence"]

        rejected(lambda c: c.pop("keyguard_privacy_evidence"), "privacy evidence is missing")
        rejected(lambda c: evidence(c).update(card_observed=False), "card_observed")
        rejected(lambda c: evidence(c).update(private_text_observed=True), "private_text_observed")
        rejected(lambda c: evidence(c).update(card_package="com.android.launcher"), "SystemUI")
        rejected(lambda c: evidence(c).update(card_resource_id="com.android.systemui:id/status_bar"),
                 "notification row")
        rejected(lambda c: evidence(c).update(message_notification_unique=False),
                 "only message notification")
        rejected(lambda c: evidence(c).update(card_resource_id="com.android.systemui:id/status_bar"),
                 "notification row")
        rejected(lambda c: evidence(c).update(card_title_sha256="f" * 64), "not bound")
        rejected(lambda c: evidence(c).pop("public_text_observed"), "public-text")
        rejected(lambda c: evidence(c).update(public_text_observed=False), "public-text")
        rejected(lambda c: evidence(c).update(card_text_sha256="f" * 64),
                 "public notification text")
        rejected(lambda c: evidence(c).update(notification_key="bogus"), "identify")
        rejected(lambda c: evidence(c).update(notification_visibility="PUBLIC"), "private notification")
        rejected(lambda c: evidence(c).update(ui_nodes=0), "usable UI tree")
        rejected(lambda c: evidence(c).update(card_bounds=[100, 100, 0, 0]), "visible bounds")
        rejected(lambda c: evidence(c).update(card_text_sha256="x"), "text identity")
        rejected(lambda c: evidence(c).update(card_binding="bogus"), "binding")
        rejected(lambda c: evidence(c).update(card_binding="app_name_redacted",
                                              card_app_name_sha256="f" * 64,
                                              card_text_nodes=0,
                                              card_title_sha256="e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                                              card_text_sha256="e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                 "app name")
        rejected(lambda c: c.pop("keyguard_settings_restored"), "restoration evidence")
        rejected(lambda c: c["keyguard_settings_restored"]["after"].update(locksettings_disabled="true"),
                 "not restored")
        rejected(lambda c: c["keyguard_settings_restored"]["after"].update(locksettings_disabled=""),
                 "invalid value")
        rejected(lambda c: c["keyguard_settings_restored"]["before"].update(
            lock_screen_allow_private_notifications="unknown"), "invalid value")
        rejected(lambda c: c["keyguard_playback_states"].update(host=3), "still running")
        rejected(lambda c: c["keyguard_media_states"]["host"]["attempts"]["play"][-1].update(
            error="lost key"), "did not succeed")

    def test_combine_does_not_launder_invalid_n01_or_m01(self):
        for row, mutate in (
            ("N-01", lambda c: c["keyguard_privacy_evidence"].update(card_observed=False)),
            ("M-01", lambda c: c["delivery_read"]["host_to_guest"].update(read_label="✓✓")),
        ):
            checks = self.row_checks(row)
            mutate(checks)
            bad = self.input_report(f"bad-{row}.json", rows={row: self.passing_row(row, checks)})
            summary = Evidence(self.directory / f"summary-{row}.json", self.apk, (), 38)
            with self.subTest(row=row):
                with self.assertRaises(ValueError):
                    combine_runs(summary, [bad], source_commit=self.commit)

    def test_float_schema_is_rejected(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        base["schema"] = 2.0
        with self.assertRaisesRegex(ValueError, "schema"):
            validate_report(base, policy=self.policy)

    def test_combine_component_reruns_keep_failures_and_latest_data(self):
        def oom(data):
            data["results"]["guest"]["workloads"][2]["read"]["outcome"] = "out_of_memory"
        valid_storage = self.input_report(
            "storage-valid.json",
            rows={"L-01": {"result": "passed", "expected": "L-01", "source": "storage-valid.json",
                           "checks": {"large_history": self.storage()}}},
        )
        failed_storage = self.input_report(
            "storage-failed.json",
            rows={"L-01": {"result": "passed", "expected": "L-01", "source": "storage-failed.json",
                           "checks": {"large_history": self.storage(mutate=oom)}}},
        )
        soak = self.soak_report("soak.json")
        summary = Evidence(self.directory / "summary-a.json", self.apk, (), 38)
        combine_runs(summary, [valid_storage, failed_storage, soak], source_commit=self.commit)
        summary.finish()
        l01 = summary.report["rows"]["L-01"]
        self.assertEqual("failed", l01["result"])
        self.assertEqual("out_of_memory",
                         l01["checks"]["large_history"]["results"]["guest"]["workloads"][2]["read"]["outcome"])
        self.assertIn("out_of_memory", l01["error"])

        # A later clean rerun does not clear an archived failure implicitly.
        summary2 = Evidence(self.directory / "summary-b.json", self.apk, (), 38)
        combine_runs(summary2, [failed_storage, valid_storage, soak], source_commit=self.commit)
        summary2.finish()
        l01 = summary2.report["rows"]["L-01"]
        self.assertEqual("failed", l01["result"])
        self.assertIn("out_of_memory", l01["checks"]["superseded_storage_failures"][0]["error"])
        self.assertEqual("storage-valid.json", l01["checks"]["storage_source"])
        self.assertIn("out_of_memory", l01["error"])

    def test_combine_rejects_role_swap_source_commit_and_missing_provenance(self):
        soak = self.soak_report("soak.json")
        swapped_roles = {"host": {"serial": "emulator-5586", "api": 36},
                         "guest": {"serial": "emulator-5584", "api": 31}}
        swapped_storage = self.input_report(
            "storage-swapped.json", roles=swapped_roles,
            rows={"L-01": {"result": "passed", "expected": "L-01", "source": "storage.json",
                           "checks": {"large_history": self.storage(api_by_role={"host": 36, "guest": 31})}}},
        )
        with self.assertRaisesRegex(ValueError, "role host API"):
            combine_runs(Evidence(self.directory / "s.json", self.apk, (), 38), [soak, swapped_storage], source_commit=self.commit)

        with_commit = self.soak_report("soak-commit.json")
        with self.assertRaisesRegex(ValueError, "source_commit"):
            combine_runs(Evidence(self.directory / "s2.json", self.apk, (), 38),
                         [with_commit], source_commit="b" * 40)

        passed = {"result": "passed", "source": "missing.json", "checks": self.row_checks("P-02")}
        missing_expected = self.input_report("missing-expected.json", rows={"P-02": passed})
        with self.assertRaisesRegex(ValueError, "expected behavior"):
            combine_runs(Evidence(self.directory / "s3.json", self.apk, (), 38), [missing_expected], source_commit=self.commit)

    def test_upgrade_roles_and_baseline_type_are_strict(self):
        swapped = {"host": {"serial": "emulator-5584", "api": 36},
                   "guest": {"serial": "emulator-5586", "api": 31}}
        with self.assertRaisesRegex(RuntimeError, "API does not match"):
            attach_upgrades(self.evidence, [self.upgrade("host", devices=swapped)])
        with self.assertRaisesRegex(RuntimeError, "baseline version code"):
            attach_upgrades(Evidence(self.directory / "d.json", self.apk, self.devices, 38),
                            [self.upgrade("host", baseline_code=37.0)])

    def test_measure_storage_requires_both_measurements_and_matches_validator(self):
        app = self.directory / "debug-app.apk"
        tests = self.directory / "debug-tests.apk"
        app.write_bytes(b"debug app")
        tests.write_bytes(b"debug tests")
        expected = self.storage()

        class FakeDevice:
            def __init__(self, api, serial, *, include_migration=True):
                self.api = api
                self.serial = serial
                self.include_migration = include_migration
                self.installed = []

            def install(self, path, upgrade=False):
                self.installed.append((Path(path), upgrade))

            def shell(self, *args, **kwargs):
                if args[0] != "am":
                    return ""
                role = "host" if self.api == 31 else "guest"
                lines = [
                    "INSTRUMENTATION_STATUS: trainchat_l01_history="
                    + json.dumps(expected["results"][role]["workloads"]),
                ]
                if self.include_migration:
                    lines.append("INSTRUMENTATION_STATUS: trainchat_l01_migration="
                                 + json.dumps(expected["results"][role]["migration"]))
                lines.append("INSTRUMENTATION_CODE: -1")
                lines.append("OK (2 tests)")
                return "\n".join(lines)

        devices = (FakeDevice(31, "emulator-31"), FakeDevice(36, "emulator-36"))
        report = measure_storage(devices, app, tests, self.policy)
        validate_storage(report, self.roles, self.policy)
        self.assertEqual("Retain current format for the measured workloads", report["storage_decision"])
        self.assertEqual(3, len(report["results"]["host"]["workloads"]))
        self.assertEqual(2, len(report["results"]["host"]["migration"]))
        self.assertTrue(all(upgrade for device in devices for _, upgrade in device.installed))

        broken = (FakeDevice(31, "emulator-31", include_migration=False), FakeDevice(36, "emulator-36"))
        with self.assertRaisesRegex(ValueError, "exactly one trainchat_l01_migration"):
            measure_storage(broken, app, tests, self.policy)

    def test_keyguard_privacy_requires_an_observable_trainchat_card(self):
        marker = "matrix-notification"
        published = (
            "NotificationRecord(0x1: pkg=dev.trainchat user=0 id=1001 importance=4 "
            "key=0|dev.trainchat|1001|null|10123: Notification(channel=messages category=msg vis=PRIVATE))\n"
            "      extras={\n"
            "        android.title=String (Peer)\n"
            "        android.text=String (Contents hidden)\n"
            "      }\n"
        )
        row = {"package": "com.android.systemui",
               "resource-id": "com.android.systemui:id/expandableNotificationRow",
               "bounds": "[0,0][1080,400]"}
        title = {"package": "com.android.systemui", "resource-id": "android:id/title",
                 "text": "Peer", "bounds": "[10,10][500,100]"}
        text = {"package": "com.android.systemui", "resource-id": "android:id/text",
                "text": "Contents hidden", "bounds": "[10,110][500,200]"}
        private = {"package": "com.android.systemui", "resource-id": "android:id/text",
                   "text": marker, "bounds": "[10,210][500,300]"}

        # PRIV-05: the TrainChat card is visible and the private text is hidden.
        verdict = keyguard_privacy_verdict([row, title, text], published, marker,
                                           keyguard_showing_now=True)
        self.assertFalse(verdict["private_text_observed"])
        self.assertTrue(verdict["message_notification_unique"])
        self.assertEqual("0|dev.trainchat|1001|null|10123", verdict["notification_key"])
        self.assertEqual(verdict["card_title_sha256"], verdict["record_title_sha256"])
        self.assertEqual("title", verdict["card_binding"])

        # PRIV-05b: API 36 fully redacted card has no title/text nodes, only
        # the app name; binding is by app name plus record uniqueness.
        app_name = {"package": "com.android.systemui",
                    "resource-id": "android:id/app_name_text",
                    "text": "TrainChat", "bounds": "[10,10][300,60]"}
        redacted = keyguard_privacy_verdict([row, app_name], published, marker,
                                            keyguard_showing_now=True)
        self.assertEqual("app_name_redacted", redacted["card_binding"])
        self.assertEqual(0, redacted["card_text_nodes"])
        self.assertFalse(redacted["private_text_observed"])
        # A redacted-looking row that still carries a text node is not proof.
        with self.assertRaises(ScenarioIncomplete):
            keyguard_privacy_verdict([row, app_name, text], published, marker,
                                     keyguard_showing_now=True)
        # Another app's name does not bind the row to the TrainChat record.
        other_app = dict(app_name, text="OtherChat")
        with self.assertRaises(ScenarioIncomplete):
            keyguard_privacy_verdict([row, other_app], published, marker,
                                     keyguard_showing_now=True)

        # PRIV-06: the private text is open on the card.
        with self.assertRaisesRegex(RuntimeError, "visible under keyguard"):
            keyguard_privacy_verdict([row, title, text, private], published, marker,
                                     keyguard_showing_now=True)
        # PRIV-01: an empty tree is incomplete, never a pass.
        with self.assertRaises(ScenarioIncomplete):
            keyguard_privacy_verdict([], published, marker, keyguard_showing_now=True)
        # PRIV-02: no keyguard.
        with self.assertRaises(ScenarioIncomplete):
            keyguard_privacy_verdict([row, title, text], published, marker,
                                     keyguard_showing_now=False)
        # PRIV-03: only another app's notification is published.
        with self.assertRaises(ScenarioIncomplete):
            keyguard_privacy_verdict([row, title, text],
                                     "NotificationRecord pkg=com.other id=1 key=0|com.other|1|null|1 "
                                     "category=msg vis=PRIVATE",
                                     marker, keyguard_showing_now=True)
        # PRIV-04: the card is hidden entirely.
        with self.assertRaises(ScenarioIncomplete):
            keyguard_privacy_verdict([{"package": "com.android.launcher", "text": "Home",
                                       "bounds": "[0,0][100,100]"}],
                                     published, marker, keyguard_showing_now=True)
        # PRIV-07: an arbitrary SystemUI element is not a notification row.
        arbitrary = {"package": "com.android.systemui",
                     "resource-id": "com.android.systemui:id/status_bar",
                     "text": "TrainChat New message", "bounds": "[0,0][1080,50]"}
        with self.assertRaisesRegex(ScenarioIncomplete, "message notification row"):
            keyguard_privacy_verdict([arbitrary], published, marker, keyguard_showing_now=True)
        # PRIV-08: the notification record has no key, so identity is unprovable.
        with self.assertRaises(
                ScenarioIncomplete):
            keyguard_privacy_verdict(
                [row, title, text],
                "NotificationRecord pkg=dev.trainchat id=1001 category=msg vis=PRIVATE",
                marker, keyguard_showing_now=True)
        # PRIV-09: a non-private notification cannot prove private redaction.
        with self.assertRaisesRegex(ScenarioIncomplete, "PRIVATE"):
            keyguard_privacy_verdict([row, title, text],
                                     published.replace("vis=PRIVATE", "vis=PUBLIC"),
                                     marker, keyguard_showing_now=True)
        # PRIV-10: a row without its public text is not the message card.
        no_text = dict(text)
        no_text.pop("text")
        with self.assertRaises(ScenarioIncomplete):
            keyguard_privacy_verdict([row, title, no_text], published, marker,
                                     keyguard_showing_now=True)
        # PRIV-11: a second message notification makes the card ambiguous.
        second = ("NotificationRecord(0x2: pkg=com.other id=7 key=0|com.other|7|null|2 "
                  "category=msg vis=PRIVATE)")
        with self.assertRaisesRegex(ScenarioIncomplete, "only message notification"):
            keyguard_privacy_verdict([row, title, text], published + "\n" + second,
                                     marker, keyguard_showing_now=True)
        # PRIV-12: a card title that does not hash-match the record is rejected.
        wrong = dict(title, text="Someone else")
        with self.assertRaisesRegex(ScenarioIncomplete, "title does not match"):
            keyguard_privacy_verdict([row, wrong, text], published, marker,
                                     keyguard_showing_now=True)

    def test_lock_keyguard_state_is_saved_and_restored_per_role(self):
        for host_state, guest_state in (("true", "true"), ("true", "false"),
                                        ("false", "true"), ("false", "false")):
            pair = {"host": self.LockDevice(host_state), "guest": self.LockDevice(guest_state)}
            with self.subTest(host=host_state, guest=guest_state):
                saved = keyguard_states(pair)
                self.assertEqual({"host": host_state, "guest": guest_state}, saved)
                prepare_keyguard(pair, saved)
                restore_keyguard(pair, saved)
                for role, state in saved.items():
                    writes = [args for args in pair[role].commands
                              if args[:2] == ("locksettings", "set-disabled")]
                    expected = ([("locksettings", "set-disabled", "false"),
                                 ("locksettings", "set-disabled", "true")]
                                if state == "true" else [])
                    self.assertEqual(expected, writes)

    def test_lock_partial_prepare_failure_restores_both_roles(self):
        pair = {"host": self.LockDevice("true", fail_set=True), "guest": self.LockDevice("true")}
        saved = keyguard_states(pair)
        try:
            with self.assertRaises(RuntimeError):
                prepare_keyguard(pair, saved)
        finally:
            restore_keyguard(pair, saved)

        writes = [args for args in pair["guest"].commands
                  if args[:2] == ("locksettings", "set-disabled")]
        self.assertEqual([("locksettings", "set-disabled", "true")], writes)

    def test_lock_missing_setting_is_not_written_back_as_null(self):
        pair = {"host": self.LockDevice(""), "guest": self.LockDevice("")}
        saved = keyguard_states(pair)
        prepare_keyguard(pair, saved)
        restore_keyguard(pair, saved)

        for device in pair.values():
            self.assertFalse([args for args in device.commands
                              if args[:2] == ("locksettings", "set-disabled")])

    class LockDevice:
        def __init__(self, disabled, fail_set=False):
            self.disabled = disabled
            self.fail_set = fail_set
            self.commands = []

        def shell(self, *args, optional=False):
            self.commands.append(args)
            if args[:2] == ("locksettings", "get-disabled"):
                return self.disabled
            if args[:2] == ("locksettings", "set-disabled"):
                if self.fail_set:
                    raise RuntimeError("adb failed")
                self.disabled = args[2]
            return ""

    def test_combined_cli_exit_zero_for_complete_same_candidate_report(self):
        self.commit = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
        rows = {row: self.passing_row(row) for row in ROWS if row not in ("U-01", "U-02")}
        input_path = self.input_report("complete-input.json", rows=rows)
        upgrades = [self.upgrade(role) for role in ("host", "guest", "legacy")]
        output = self.directory / "complete-output.json"
        result = subprocess.run(
            [sys.executable, str(Path(__file__).with_name("release_matrix.py")),
             "--candidate", str(self.apk), "--candidate-code", "38",
             "--output", str(output), "--combine", str(input_path),
             "--source-commit", self.commit,
             "--upgrade-evidence", *map(str, upgrades)],
            capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        report = json.loads(output.read_text(encoding="utf-8"))
        self.assertEqual("passed", report["result"])
        self.assertTrue(all(report["rows"][row]["result"] == "passed" for row in ROWS))
        validate_report(report, candidate=self.evidence.report["candidate"], version_code=38,
                        policy=self.policy, require_complete=True)

    def test_finish_rejects_complete_report_with_mixed_debug_artifacts(self):
        rows = {row: self.passing_row(row) for row in ROWS if row not in ("U-01", "U-02")}
        rows["C-01"]["checks"]["qr_fixture"]["tests"]["sha256"] = "d" * 64
        self.evidence.report["rows"].update(rows)
        attach_upgrades(self.evidence, [self.upgrade(role) for role in ("host", "guest", "legacy")])

        self.evidence.finish()

        report = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        self.assertEqual("failed", report["result"])
        self.assertIn("debug artifact identity mismatch for tests", report["error"])

    def test_combined_cli_exit_matches_incomplete_or_passed_result(self):
        self.commit = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
        storage_report = self.storage_report("storage.json")
        soak_report = self.soak_report("soak.json")
        output = self.directory / "out.json"
        command = [sys.executable, str(Path(__file__).with_name("release_matrix.py")),
                   "--candidate", str(self.apk), "--candidate-code", "38",
                   "--output", str(output), "--combine", str(soak_report), str(storage_report),
                   "--source-commit", self.commit]
        result = subprocess.run(command, capture_output=True, text=True)
        self.assertEqual(1, result.returncode)
        report = json.loads(output.read_text(encoding="utf-8"))
        self.assertEqual("passed", report["rows"]["L-01"]["result"])
        self.assertEqual("incomplete", report["result"])


    def test_migration_validation_rejects_failed_missing_and_over_budget(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        cases = []
        def mutate(change):
            storage = self.storage()
            change(storage)
            row = {"result": "passed", "expected": "L-01", "source": "fixture.json",
                   "checks": {**self.soak(), "large_history": storage}}
            return {**base, "rows": {"L-01": row}}

        cases.append((lambda d: d["results"]["host"].pop("migration"), "migration evidence"))
        cases.append((lambda d: d["results"]["host"]["migration"][0]["migration"].update(outcome="out_of_memory"),
                      "migration.outcome"))
        cases.append((lambda d: d["results"]["guest"]["migration"][1]["migration"].update(elapsed_ms=60001.0),
                      "migration took"))
        cases.append((lambda d: d["results"]["guest"]["migration"][0]["migration"].update(sampled_peak_pss_kib=300000),
                      "migration peak PSS"))
        cases.append((lambda d: d["results"]["host"]["migration"][0].update(messages_verified=False),
                      "migrated messages"))
        cases.append((lambda d: d["results"]["guest"]["migration"][1].update(photos_verified=False),
                      "migrated photos"))
        cases.append((lambda d: d["results"]["host"]["migration"][0].update(source_removed=False),
                      "legacy source"))
        cases.append((lambda d: d["results"]["host"]["migration"].pop(), "migration workloads"))
        cases.append((lambda d: d["results"]["host"]["migration"][0].update(format="2.4.1-per-room"),
                      "duplicate migration"))
        cases.append((lambda d: d["results"]["host"]["migration"][0].update(verify_error="boom"),
                      "verification"))
        for change, pattern in cases:
            with self.subTest(pattern=pattern):
                with self.assertRaisesRegex(ValueError, pattern):
                    validate_report(mutate(change), policy=self.policy)

    def test_failed_l01_row_keeps_failed_verdict_until_clean_rerun(self):
        failed_report = self.input_report(
            "failed-row.json",
            rows={"L-01": {"result": "failed", "expected": "L-01", "source": "failed-row.json",
                           "error": "run failed", "checks": {"large_history": self.storage()}}},
        )
        summary = Evidence(self.directory / "failed-summary.json", self.apk, (), 38)
        combine_runs(summary, [failed_report], source_commit=self.commit)
        self.assertEqual("failed", summary.report["rows"]["L-01"]["result"])
        self.assertIn("run failed", summary.report["rows"]["L-01"]["error"])

        empty_failed = self.input_report(
            "empty-failed.json",
            rows={"L-01": {"result": "failed", "expected": "L-01", "source": "empty-failed.json",
                           "error": "runner crashed", "checks": {}}},
        )
        summary_empty = Evidence(self.directory / "empty-summary.json", self.apk, (), 38)
        combine_runs(summary_empty, [empty_failed], source_commit=self.commit)
        self.assertEqual("failed", summary_empty.report["rows"]["L-01"]["result"])
        self.assertIn("runner crashed", summary_empty.report["rows"]["L-01"]["error"])

        passing_storage = self.storage_report("clean-storage.json")
        soak = self.soak_report("soak.json")
        summary2 = Evidence(self.directory / "clean-summary.json", self.apk, (), 38)
        combine_runs(summary2, [failed_report, passing_storage, soak], source_commit=self.commit)
        summary2.finish()
        l01 = summary2.report["rows"]["L-01"]
        self.assertEqual("failed", l01["result"])
        self.assertIn("run failed", l01["checks"]["superseded_storage_failures"][0]["error"])
        self.assertEqual("clean-storage.json", l01["checks"]["storage_source"])
        self.assertIn("run failed", l01["error"])

    def test_combine_rejects_non_passing_l01_component_rows(self):
        for result in ("running", "incomplete", "failed"):
            row = {"result": result, "expected": "L-01", "source": f"{result}.json",
                   "checks": {**self.soak(), "large_history": self.storage()}}
            if result == "failed":
                row["error"] = "L-01 run failed"
            bad = self.input_report(f"{result}.json", rows={"L-01": row})
            later = self.soak_report(f"{result}-partial.json")
            summary = Evidence(self.directory / f"summary-{result}.json", self.apk, (), 38)
            with self.subTest(result=result):
                combine_runs(summary, [bad, later], source_commit=self.commit)
                summary.finish()
                l01 = summary.report["rows"]["L-01"]
                self.assertEqual("failed", l01["result"])
                self.assertNotEqual("passed", summary.report["result"])
                self.assertIn(result, l01["error"])

    def test_combine_rejects_archived_failures_without_retry_policy(self):
        checks = {**self.soak(), "large_history": self.storage(),
                  "superseded_storage_failures": [{"source": "old.json", "error": "old failure"}]}
        report = self.soak_report("archived.json", checks=checks)
        summary = Evidence(self.directory / "archived-summary.json", self.apk, (), 38)
        combine_runs(summary, [report], source_commit=self.commit)
        summary.finish()
        l01 = summary.report["rows"]["L-01"]
        self.assertEqual("failed", l01["result"])
        self.assertIn("archived prior failures", l01["error"])

    def test_c03_approval_timeout_requires_policy_minimum(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        checks = self.row_checks("C-03")
        checks["approval_timeout_observed_s"] = 45.0
        with self.assertRaisesRegex(ValueError, "at least 60"):
            validate_report({**base, "rows": {"C-03": self.passing_row("C-03", checks)}},
                            policy=self.policy)
        checks["approval_timeout_observed_s"] = 60.0
        validate_report({**base, "rows": {"C-03": self.passing_row("C-03", checks)}},
                        policy=self.policy)

    def test_combine_cli_requires_source_commit(self):
        soak_report = self.soak_report("soak.json")
        storage_report = self.storage_report("storage.json")
        output = self.directory / "no-commit.json"
        result = subprocess.run(
            [sys.executable, str(Path(__file__).with_name("release_matrix.py")),
             "--candidate", str(self.apk), "--candidate-code", "38",
             "--output", str(output), "--combine", str(soak_report), str(storage_report)],
            capture_output=True, text=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("source-commit", result.stderr)

    def test_combine_cli_wrong_source_commit_replaces_stale_output(self):
        soak_report = self.soak_report("soak.json")
        output = self.directory / "stale-combine.json"
        output.write_text(json.dumps({"result": "passed", "stale": True}), encoding="utf-8")
        result = subprocess.run(
            [sys.executable, str(Path(__file__).with_name("release_matrix.py")),
             "--candidate", str(self.apk), "--candidate-code", "38",
             "--output", str(output), "--combine", str(soak_report),
             "--source-commit", "not-a-commit"],
            capture_output=True, text=True)
        self.assertNotEqual(0, result.returncode)
        report = json.loads(output.read_text(encoding="utf-8"))
        self.assertEqual("failed", report["result"])
        self.assertNotIn("stale", report)
        self.assertIn("source-commit", report["error"])

    def test_direct_matrix_source_commit_must_match_git_head(self):
        try:
            head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True,
                                           encoding="utf-8").strip()
        except (OSError, subprocess.CalledProcessError):
            self.skipTest("git checkout unavailable")
        wrong = "0" * 40 if head != "0" * 40 else "1" * 40
        result = subprocess.run(
            [sys.executable, str(Path(__file__).with_name("release_matrix.py")),
             "--candidate", str(self.apk), "--candidate-code", "38",
             "--output", str(self.directory / "direct.json"),
             "--host", "emulator-31", "--guest", "emulator-36",
             "--source-commit", wrong],
            capture_output=True, text=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("git HEAD", result.stderr)

    def test_combine_source_commit_must_match_git_head_even_if_inputs_match(self):
        head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
        self.commit = "0" * 40 if head != "0" * 40 else "1" * 40
        soak_report = self.soak_report("soak.json")
        output = self.directory / "wrong-head.json"
        result = subprocess.run(
            [sys.executable, str(Path(__file__).with_name("release_matrix.py")),
             "--candidate", str(self.apk), "--candidate-code", "38",
             "--output", str(output), "--combine", str(soak_report),
             "--source-commit", self.commit],
            capture_output=True, text=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("git HEAD", result.stderr)
        self.assertEqual("failed", json.loads(output.read_text(encoding="utf-8"))["result"])

    def test_soak_producer_preserves_restart_crash_evidence(self):
        class FakeTime:
            def __init__(self):
                self.now = 0.0

            def monotonic(self):
                return self.now

            def sleep(self, seconds):
                self.now += max(0.0, seconds)

        class FakeDevice:
            def __init__(self, serial, api, pid):
                self.serial = serial
                self.api = api
                self.pid = pid

            def shell(self, *args, **kwargs):
                if args[0] == "date":
                    stamp = datetime(2026, 12, 24, 10, 0, 0) + timedelta(seconds=clock.now)
                    return stamp.strftime("%m-%d %H:%M:%S.") + f"{stamp.microsecond // 1000:03d}"
                if args[0] == "pidof":
                    return str(self.pid)
                if args[0] == "dumpsys" and args[1] == "meminfo":
                    return "TOTAL PSS: 1234"
                if args[0] == "logcat":
                    return ""
                return ""

            def stop(self):
                self.pid += 400

            def label(self, label, **options):
                return {"text": label}

        clock = FakeTime()
        devices = (FakeDevice("emulator-31", 31, 100), FakeDevice("emulator-36", 36, 200))
        output = SimpleNamespace(write=lambda: None)
        photo = self.directory / "photo.png"

        def restore_with_delay(*args, **kwargs):
            clock.now += 2.0

        with mock.patch("release_matrix.time", clock), \
                mock.patch("release_matrix.exchange", lambda *a, **k: None), \
                mock.patch("release_matrix.assert_message_once", lambda *a, **k: None), \
                mock.patch("release_matrix.send_photo", lambda *a, **k: None), \
                mock.patch("release_matrix.restore", restore_with_delay), \
                mock.patch("release_matrix.observe_photo",
                           lambda device, caption: {"caption": caption,
                                                    "rgb_samples": [[255, 165, 0]] * 9}):
            checks = {}
            soak(devices, photo, 1800, 300, output, checks, self.policy)

        for role in ROLES:
            self.assertEqual({"soak", "restart"}, set(checks["crash_anr_evidence"][role]))
        validate_soak_checks(checks, self.roles, self.policy)
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        row = {"result": "passed", "expected": "L-01", "source": "producer.json",
               "checks": {**checks, "large_history": self.storage()}}
        validate_report({**base, "rows": {"L-01": row}}, policy=self.policy)

    def test_keyguard_verdict_roundtrips_through_validator(self):
        marker = "matrix-notification"
        published = (
            "NotificationRecord(0x1: pkg=dev.trainchat user=0 id=1001 importance=4 "
            "key=0|dev.trainchat|1001|null|10123: Notification(channel=messages category=msg vis=PRIVATE))\n"
            "      extras={\n"
            "        android.title=String (Peer)\n"
            "        android.text=String (Contents hidden)\n"
            "      }\n"
        )
        row = {"package": "com.android.systemui",
               "resource-id": "com.android.systemui:id/expandableNotificationRow",
               "bounds": "[0,0][1080,400]"}
        title = {"package": "com.android.systemui", "resource-id": "android:id/title",
                 "text": "Peer", "bounds": "[10,10][500,100]"}
        text = {"package": "com.android.systemui", "resource-id": "android:id/text",
                "text": "Contents hidden", "bounds": "[10,110][500,200]"}
        app_name = {"package": "com.android.systemui",
                    "resource-id": "android:id/app_name_text",
                    "text": "TrainChat", "bounds": "[10,10][300,60]"}
        title_verdict = keyguard_privacy_verdict([row, title, text], published, marker,
                                                 keyguard_showing_now=True)
        redacted_verdict = keyguard_privacy_verdict([row, app_name], published, marker,
                                                    keyguard_showing_now=True)
        self.assertEqual("title", title_verdict["card_binding"])
        self.assertFalse(title_verdict["public_text_observed"])
        self.assertEqual("app_name_redacted", redacted_verdict["card_binding"])
        self.assertFalse(redacted_verdict["public_text_observed"])
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))
        for verdict in (title_verdict, redacted_verdict):
            with self.subTest(binding=verdict["card_binding"]):
                checks = self.row_checks("N-01")
                checks["keyguard_privacy_evidence"] = verdict
                passing = self.passing_row("N-01", checks)
                validate_row_checks("N-01", passing, base["roles"], self.policy)
                validate_report({**base, "rows": {"N-01": passing}}, policy=self.policy)

        def rejected(verdict, mutate, pattern):
            evidence = copy.deepcopy(verdict)
            mutate(evidence)
            checks = self.row_checks("N-01")
            checks["keyguard_privacy_evidence"] = evidence
            with self.assertRaisesRegex(ValueError, pattern):
                validate_report({**base, "rows": {"N-01": self.passing_row("N-01", checks)}},
                                policy=self.policy)

        rejected(title_verdict, lambda e: e.update(public_text_observed=True), "public notification text")
        rejected(title_verdict, lambda e: e.update(card_text_sha256="f" * 64), "redacted placeholder")
        rejected(redacted_verdict, lambda e: e.update(public_text_observed=True), "public-text")
        title_public = copy.deepcopy(title_verdict)
        title_public.update(public_text_observed=True,
                            card_text_sha256=hashlib.sha256(PUBLIC_NOTIFICATION_TEXT.encode()).hexdigest())
        rejected(title_public, lambda e: e.update(public_text_observed=False), "redacted placeholder")

    def test_combine_partial_l01_recombination_does_not_poison_storage(self):
        storage_report = self.storage_report("storage.json")
        partial = Evidence(self.directory / "partial.json", self.apk, (), 38,
                           source_commit=self.commit)
        combine_runs(partial, [storage_report], source_commit=self.commit)
        partial_l01 = partial.report["rows"]["L-01"]
        self.assertEqual("incomplete", partial_l01["result"])
        self.assertIn("soak", partial_l01["reason"])
        self.assertNotIn("superseded_storage_failures", partial_l01["checks"])
        partial.finish()

        soak_report = self.soak_report("soak.json")
        summary = Evidence(self.directory / "recombined.json", self.apk, (), 38,
                           source_commit=self.commit)
        combine_runs(summary, [partial.path, soak_report], source_commit=self.commit)
        summary.finish()
        l01 = summary.report["rows"]["L-01"]
        self.assertEqual("passed", l01["result"])
        self.assertNotIn("error", l01)
        self.assertNotIn("superseded_storage_failures", l01["checks"])
        validate_report(summary.report, candidate=summary.report["candidate"], version_code=38,
                        policy=self.policy)

        # A diagnostic --skip-soak report carries the same non-error incomplete row.
        diagnostic = self.input_report(
            "diagnostic.json",
            rows={"L-01": {"result": "incomplete", "reason": "Scenario not run",
                           "expected": "L-01", "checks": {"large_history": self.storage()}}},
        )
        summary2 = Evidence(self.directory / "recombined-diagnostic.json", self.apk, (), 38,
                            source_commit=self.commit)
        combine_runs(summary2, [diagnostic, soak_report], source_commit=self.commit)
        summary2.finish()
        l01 = summary2.report["rows"]["L-01"]
        self.assertEqual("passed", l01["result"])
        self.assertNotIn("superseded_storage_failures", l01["checks"])

    def test_crash_anr_windows_suffixes_and_policy_types_are_validated(self):
        base = json.loads(self.evidence.path.read_text(encoding="utf-8"))

        def rejected(mutate, pattern):
            checks = {**self.soak(), "large_history": self.storage()}
            mutate(checks)
            row = {"result": "passed", "expected": "L-01", "source": "fixture.json", "checks": checks}
            with self.assertRaisesRegex(ValueError, pattern):
                validate_report({**base, "rows": {"L-01": row}}, policy=self.policy)

        def evidence(checks):
            return checks["crash_anr_evidence"]

        rejected(lambda c: evidence(c)["host"]["soak"].update(window_start="garbage"), "format")
        rejected(lambda c: evidence(c)["host"]["soak"].update(window_end="12-24 09:00:00.000"),
                 "must follow")
        rejected(lambda c: evidence(c)["host"]["soak"].update(window_end="12-24 10:10:00.000"),
                 "does not cover")
        rejected(lambda c: evidence(c)["host"]["restart"].update(
            window_start="12-24 10:20:00.000", window_end="12-24 10:20:05.000"),
            "starts before the soak duration")
        rejected(lambda c: evidence(c)["guest"]["restart"].update(window_end="12-24 10:31:00.000"),
                 "outside the soak observation window")

        def crash_line(line):
            def mutate(checks):
                record = checks["crash_anr_evidence"]["host"]["restart"]
                record["events"] = [line]
                record["log_sha256"] = hashlib.sha256(line.encode("utf-8")).hexdigest()
            return mutate

        for line in ("am_crash: [1,2,dev.trainchat,Process,1]",
                     "am_crash: [1,2,dev.trainchat.debug,Process,1]",
                     "am_crash: [1,2,dev.trainchat/.MainActivity,1]",
                     "am_anr: [1,2,dev.trainchat: Process,1]"):
            with self.subTest(line=line):
                rejected(crash_line(line), "crash or ANR")

        class CrashDevice:
            serial = "emulator-bad"

            def shell(self, *args, **kwargs):
                return "am_crash: [1,2,dev.trainchat.debug,Process,1]"

        with self.assertRaisesRegex(RuntimeError, "crash or ANR"):
            check_no_crash(CrashDevice(), "12-24 10:00:00.000")

        checks = self.row_checks("N-01")
        checks["keyguard_playback_states"]["host"] = 2.0
        with self.assertRaisesRegex(ValueError, "still running"):
            validate_report({**base, "rows": {"N-01": self.passing_row("N-01", checks)}},
                            policy=self.policy)

        for value in (0.5, 4.0):
            policy = copy.deepcopy(self.policy)
            policy["soak"]["minimum_exchanges"] = value
            path = self.write_json(f"policy-{value}.json", policy)
            with self.subTest(minimum_exchanges=value):
                with self.assertRaisesRegex(ValueError, "minimum_exchanges"):
                    load_policy(path)

    def test_upgrade_evidence_requires_fresh_source_bound_timestamps(self):
        def rejected(path, pattern):
            summary = Evidence(self.directory / f"summary-{path.name}.json", self.apk, (), 38,
                               source_commit=self.commit)
            with self.assertRaisesRegex(RuntimeError, pattern):
                attach_upgrades(summary, [path])

        host = json.loads(self.upgrade("host").read_text(encoding="utf-8"))
        missing = copy.deepcopy(host)
        missing.pop("started_at")
        rejected(self.write_json("upgrade-no-start.json", missing), "started_at")
        wrong_source = copy.deepcopy(host)
        wrong_source["source_commit"] = "b" * 40
        rejected(self.write_json("upgrade-wrong-source.json", wrong_source), "source_commit differs")
        future = copy.deepcopy(host)
        future["started_at"] = "2099-01-01T00:00:00+00:00"
        rejected(self.write_json("upgrade-future.json", future), "future")
        broken = copy.deepcopy(host)
        broken["started_at"] = "not-a-timestamp"
        rejected(self.write_json("upgrade-bad-start.json", broken), "ISO-8601")
        old_mtime = self.write_json("upgrade-stale.json", host)
        os.utime(old_mtime, (1, 1))
        rejected(old_mtime, "predates its started_at")


if __name__ == "__main__":
    unittest.main()
