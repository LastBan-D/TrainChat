"""R03 guard: Media3 opt-in stays narrow and bound to the pinned Media3 version."""

from __future__ import annotations

import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
GRADLE = ROOT / "android" / "app" / "build.gradle.kts"
PLAYER = ROOT / "android" / "app" / "src" / "main" / "java" / "dev" / "trainchat" / "app" / "PlayerBridge.java"
SERVICE = ROOT / "android" / "app" / "src" / "main" / "java" / "dev" / "trainchat" / "app" / "PlaybackService.java"

MEDIA3_VERSION = re.compile(r'androidx\.media3:media3-[a-z0-9-]+:([0-9][0-9A-Za-z.\-+]*)')


def version_key(version: str) -> tuple[int, ...]:
    return tuple(int(part) for part in version.split("."))


class Media3OptInTest(unittest.TestCase):
    def test_media3_dependencies_are_pinned_to_one_version(self):
        text = GRADLE.read_text(encoding="utf-8")
        versions = MEDIA3_VERSION.findall(text)
        self.assertTrue(versions, "no Media3 dependencies found in android/app/build.gradle.kts")
        self.assertEqual(versions, [versions[0]] * len(versions), f"mixed Media3 versions: {sorted(set(versions))}")
        self.assertRegex(versions[0], r"^\d+\.\d+\.\d+$")
        self.assertNotRegex(text, r"androidx\.media3:[^\n]*:(\+|[0-9]+\.[0-9]+\.[0-9]+\+|\d+\+)")

    def test_opt_in_is_bound_to_pinned_media3_version(self):
        text = GRADLE.read_text(encoding="utf-8")
        version = MEDIA3_VERSION.findall(text)[0]
        for path in (PLAYER, SERVICE):
            source = path.read_text(encoding="utf-8")
            self.assertIn("@OptIn(markerClass = UnstableApi.class)", source, str(path))
            self.assertIn(
                version,
                source,
                f"{path.name} opt-in comment must mention pinned Media3 {version}",
            )

    def test_player_opt_in_is_limited_to_intercepting_adapter(self):
        source = PLAYER.read_text(encoding="utf-8")
        self.assertNotIn("SuppressLint(\"UnsafeOptInUsageError\")", source)
        opt_in_lines = [
            line.strip()
            for line in source.splitlines()
            if "OptIn(markerClass = UnstableApi.class)" in line
        ]
        self.assertEqual(opt_in_lines, ["@OptIn(markerClass = UnstableApi.class)"])
        self.assertRegex(
            source,
            r"@OptIn\(markerClass = UnstableApi\.class\)\n\s*static final class InterceptingPlayer extends ForwardingPlayer",
        )
        # Only the isolated adapter may use ForwardingPlayer / Commands.Builder.
        self.assertEqual(source.count("new ForwardingPlayer"), 0)
        self.assertEqual(source.count("ForwardingPlayer(real)"), 0)
        self.assertEqual(source.count("extends ForwardingPlayer"), 1)
        self.assertEqual(source.count("public Player.Commands getAvailableCommands()"), 1)

    def test_service_opt_in_is_limited_to_notification_provider_method(self):
        source = SERVICE.read_text(encoding="utf-8")
        self.assertNotIn("SuppressLint(\"UnsafeOptInUsageError\")", source)
        opt_in_lines = [
            line.strip()
            for line in source.splitlines()
            if "OptIn(markerClass = UnstableApi.class)" in line
        ]
        self.assertEqual(opt_in_lines, ["@OptIn(markerClass = UnstableApi.class)"])
        self.assertRegex(
            source,
            r"@OptIn\(markerClass = UnstableApi\.class\)\n\s*private void configureNotificationProvider\(\)",
        )
        self.assertEqual(source.count("new DefaultMediaNotificationProvider.Builder"), 1)

    def test_no_global_lint_suppression_of_unsafe_opt_in(self):
        gradle = GRADLE.read_text(encoding="utf-8")
        self.assertNotIn("UnsafeOptInUsageError", gradle)
        self.assertNotIn("abortOnError = false", gradle)
        self.assertNotIn("checkReleaseBuilds = false", gradle)


if __name__ == "__main__":
    unittest.main()
