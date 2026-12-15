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


def import_graph() -> dict[str, set[str]]:
    graph: dict[str, set[str]] = {}
    package_pattern = re.compile(r"^package dev\.trainchat\.([\w.]+)", re.MULTILINE)
    import_pattern = re.compile(r"^import dev\.trainchat\.([\w.]+)", re.MULTILINE)
    for source in SOURCE.rglob("*.kt"):
        text = source.read_text(encoding="utf-8")
        package_match = package_pattern.search(text)
        if package_match is None:
            continue
        source_package = package_match.group(1).split(".", 1)[0]
        graph.setdefault(source_package, set())
        for imported in import_pattern.findall(text):
            target_package = imported.split(".", 1)[0]
            if target_package != source_package:
                graph[source_package].add(target_package)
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


if __name__ == "__main__":
    unittest.main()
