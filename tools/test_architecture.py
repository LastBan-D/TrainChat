"""Architecture guardrails for package boundaries in the Android source tree."""

from __future__ import annotations

import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "app" / "src" / "main" / "java"
BOUNDARY_PAIRS = (
    ("chat", "data"),
    ("chat", "connect"),
    ("crypto", "proto"),
    ("di", "notify"),
)
# P1-13: UI must obtain infrastructure capabilities through di/holders rather
# than importing data/crypto/net/service directly.
UI_FORBIDDEN = frozenset({"data", "crypto", "net", "service"})
UI_MIGRATION_ALLOWLIST = frozenset()
PACKAGE_PATTERN = re.compile(r"^package dev\.trainchat\.([\w.]+)", re.MULTILINE)
IMPORT_PATTERN = re.compile(r"^import dev\.trainchat\.([\w.]+)", re.MULTILINE)
FULLY_QUALIFIED = re.compile(r"\bdev\.trainchat\.(\w+)")


def code_without_comments_or_strings(text: str) -> str:
    """Kotlin code with comments, KDoc and string literals blanked out."""
    result = []
    index = 0
    length = len(text)
    while index < length:
        if text.startswith('"""', index):
            end = text.find('"""', index + 3)
            index = length if end < 0 else end + 3
            result.append(" ")
        elif text[index] == '"':
            index += 1
            while index < length and text[index] != '"':
                index += 2 if text[index] == "\\" else 1
            index += 1
            result.append(" ")
        elif text.startswith("//", index):
            end = text.find("\n", index)
            index = length if end < 0 else end
            result.append(" ")
        elif text.startswith("/*", index):
            end = text.find("*/", index + 2)
            index = length if end < 0 else end + 2
            result.append(" ")
        else:
            result.append(text[index])
            index += 1
    return "".join(result)


def referenced_packages(text: str) -> set[str]:
    """Top-level TrainChat packages this Kotlin file depends on.

    Both imports and fully qualified references count; comments, KDoc and
    string literals do not.
    """
    package_match = PACKAGE_PATTERN.search(text)
    if package_match is None:
        return set()
    source_package = package_match.group(1).split(".", 1)[0]
    code = code_without_comments_or_strings(text)
    targets = {imported.split(".", 1)[0] for imported in IMPORT_PATTERN.findall(code)}
    targets.update(FULLY_QUALIFIED.findall(code))
    targets.discard(source_package)
    return targets


def import_graph() -> dict[str, set[str]]:
    graph: dict[str, set[str]] = {}
    for source in SOURCE.rglob("*.kt"):
        text = source.read_text(encoding="utf-8")
        package_match = PACKAGE_PATTERN.search(text)
        if package_match is None:
            continue
        source_package = package_match.group(1).split(".", 1)[0]
        graph.setdefault(source_package, set()).update(referenced_packages(text))
    return graph


def reachable(graph: dict[str, set[str]], source: str, target: str) -> bool:
    pending = [source]
    seen: set[str] = set()
    while pending:
        current = pending.pop()
        if current == target:
            return True
        if current in seen:
            continue
        seen.add(current)
        pending.extend(graph.get(current, ()))
    return False


class ArchitectureTest(unittest.TestCase):
    def test_forbidden_package_pairs_have_no_dependency_cycle(self) -> None:
        graph = import_graph()
        for left, right in BOUNDARY_PAIRS:
            with self.subTest(left=left, right=right):
                self.assertFalse(
                    reachable(graph, left, right) and reachable(graph, right, left),
                    f"package cycle detected between {left} and {right}",
                )

    def test_connection_and_chat_ports_are_declared(self) -> None:
        self.assertIn("interface RoomTransport", (SOURCE / "dev/trainchat/chat/RoomTransport.kt").read_text())
        self.assertIn("interface SessionHistory", (SOURCE / "dev/trainchat/connect/SessionHistory.kt").read_text())

    def test_connection_uses_a_transport_port_and_di_does_not_import_ui(self) -> None:
        connection_sources = "\n".join(
            path.read_text(encoding="utf-8")
            for path in (SOURCE / "dev/trainchat/connect").rglob("*.kt")
        )
        self.assertIn("import dev.trainchat.chat.ConnectionTransport", connection_sources)
        self.assertNotIn("import dev.trainchat.chat.SwitchableTransport", connection_sources)
        self.assertNotIn("ui", import_graph().get("di", set()))

    def test_ui_does_not_depend_on_infrastructure_packages(self) -> None:
        violations = []
        for source in sorted((SOURCE / "dev/trainchat/ui").rglob("*.kt")):
            rel = source.relative_to(SOURCE).as_posix()
            if rel in UI_MIGRATION_ALLOWLIST:
                continue
            deps = referenced_packages(source.read_text(encoding="utf-8")) & UI_FORBIDDEN
            if deps:
                violations.append(f"{rel}: {sorted(deps)}")
        self.assertEqual([], violations, "UI direct infrastructure dependencies found")

    def test_ui_migration_allowlist_only_lists_existing_files(self) -> None:
        existing = {p.relative_to(SOURCE).as_posix() for p in (SOURCE / "dev/trainchat/ui").rglob("*.kt")}
        self.assertTrue(UI_MIGRATION_ALLOWLIST.issubset(existing))

    def test_regular_import_is_a_dependency(self) -> None:
        text = ("package dev.trainchat.chat\n"
                "import dev.trainchat.data.MessageStore\n")
        self.assertIn("data", referenced_packages(text))

    def test_fully_qualified_reference_is_a_dependency(self) -> None:
        text = ("package dev.trainchat.chat\n"
                "val x = dev.trainchat.notify.NotificationReplyContext.isCurrentProcess\n")
        self.assertIn("notify", referenced_packages(text))

    def test_kdoc_reference_is_not_a_dependency(self) -> None:
        text = ("package dev.trainchat.chat\n"
                "/** See [dev.trainchat.notify.NotificationReplyContext]. */\n"
                "class X\n")
        self.assertNotIn("notify", referenced_packages(text))

    def test_single_line_comment_is_not_a_dependency(self) -> None:
        text = ("package dev.trainchat.chat\n"
                "// dev.trainchat.notify.NotificationReplyContext.matchesRoom\n"
                "class X\n")
        self.assertNotIn("notify", referenced_packages(text))

    def test_string_literal_is_not_a_dependency(self) -> None:
        text = ("package dev.trainchat.chat\n"
                'val name = "dev.trainchat.notify.NotificationReplyContext"\n')
        self.assertNotIn("notify", referenced_packages(text))

    def test_transitive_cycle_is_detected(self) -> None:
        graph = {"chat": {"notify"}, "notify": {"data"}, "data": {"chat"}}
        self.assertTrue(reachable(graph, "chat", "data"))
        self.assertTrue(reachable(graph, "data", "chat"))


if __name__ == "__main__":
    unittest.main()
