#!/usr/bin/env python3
"""Пересчёт метрик синхронизации плееров по трассе замеров.

Трасса — TSV со столбцами:
    time_from_host_play_ms  device        event  position_ms  player_state  is_playing  speed  connection

`event` = sample для отсчётов, остальные значения (play/seek/pause/rejoin/alternate)
отмечают момент сценария. `player_state` — состояние ExoPlayer (2 — буферизация,
3 — готов). Время дано в миллисекундах от запуска воспроизведения на хосте.

Методика (совпадает с планом 14.12):
  * отсчёт гостя сопоставляется с ближайшим отсчётом хоста, предел 75 мс;
  * позиция хоста приводится к моменту отсчёта гостя с учётом скорости;
  * из стабильной выборки исключаются первые 4 с после старта воспроизведения,
    окно перемотки, отсчёты в буферизации и отсчёты, где один из плееров
    остановлен или отключён;
  * устойчивое восстановление после перемотки — первая серия не короче 1 с,
    целиком лежащая в пределах 100 мс;
  * расхождение на паузе — медиана |гость − хост| в окне вокруг события pause.

Запуск:
    python tools/playback_trace.py docs/reviews/2026-12-14-playback.tsv
    python tools/playback_trace.py docs/reviews/*.tsv
"""

from __future__ import annotations

import argparse
import csv
import statistics
import sys
from pathlib import Path

TARGET_MS = 100.0
MATCH_LIMIT_MS = 75.0
START_SKIP_MS = 4000.0
SEEK_WINDOW_BEFORE_MS = 1000.0
SEEK_WINDOW_AFTER_MS = 3000.0
SUSTAIN_MS = 1000.0
PAUSE_WINDOW_MS = 600.0


def load(path: Path) -> tuple[dict[str, list[dict]], list[dict]]:
    samples: dict[str, list[dict]] = {"host": [], "guest": []}
    events: list[dict] = []
    with path.open(encoding="utf-8") as handle:
        for row in csv.DictReader(handle, delimiter="\t"):
            item = {
                "t": float(row["time_from_host_play_ms"]),
                "device": row["device"],
            }
            if row["event"] == "sample":
                role = row["device"].split("_")[0]
                item.update(
                    pos=float(row["position_ms"]),
                    state=row["player_state"],
                    playing=row["is_playing"] == "1",
                    speed=float(row["speed"] or 1.0),
                    conn=row["connection"],
                )
                samples[role].append(item)
            else:
                item["event"] = row["event"]
                events.append(item)
    for series in samples.values():
        series.sort(key=lambda s: s["t"])
    return samples, events


def ready(sample: dict) -> bool:
    """Плеер готов, воспроизводит и соединение есть."""
    return (
        sample["state"] == "3"
        and sample["playing"]
        and sample["conn"] == "Connected"
    )


def stable_diffs(
    samples: dict[str, list[dict]],
    events: list[dict],
    start_skip_ms: float = START_SKIP_MS,
) -> list[tuple[float, float]]:
    """Пары (время, гость − хост) по стабильной выборке."""
    host = samples["host"]
    seek = next((e["t"] for e in events if e["event"] == "seek"), None)
    diffs: list[tuple[float, float]] = []
    for guest_sample in samples["guest"]:
        t = guest_sample["t"]
        if t < start_skip_ms:
            continue
        if seek is not None and seek - SEEK_WINDOW_BEFORE_MS <= t <= seek + SEEK_WINDOW_AFTER_MS:
            continue
        if not ready(guest_sample):
            continue
        nearest = min(host, key=lambda h: abs(h["t"] - t))
        if abs(nearest["t"] - t) > MATCH_LIMIT_MS or not ready(nearest):
            continue
        # Приводим позицию хоста к моменту отсчёта гостя с учётом скорости.
        host_at_guest = nearest["pos"] + (t - nearest["t"]) * nearest["speed"]
        diffs.append((t, guest_sample["pos"] - host_at_guest))
    return diffs


def percentile(values: list[float], p: float) -> float:
    if not values:
        return float("nan")
    ordered = sorted(values)
    index = min(len(ordered) - 1, int(round(p / 100.0 * (len(ordered) - 1))))
    return ordered[index]


def recovery_ms(diffs: list[tuple[float, float]], from_ms: float) -> float | None:
    """Первая серия не короче SUSTAIN_MS внутри TARGET_MS после from_ms."""
    run_start: float | None = None
    previous_t: float | None = None
    for t, diff in diffs:
        if t < from_ms:
            continue
        if abs(diff) <= TARGET_MS:
            if run_start is None:
                run_start = t
            elif previous_t is not None and t - previous_t > 2 * SUSTAIN_MS:
                # Разрыв в отсчётах: считаем серию новой.
                run_start = t
        else:
            run_start = None
        previous_t = t
        if run_start is not None and t - run_start >= SUSTAIN_MS:
            return run_start - from_ms
    return None


def pause_diff(samples: dict[str, list[dict]], events: list[dict]) -> float | None:
    pause = next((e["t"] for e in events if e["event"] == "pause"), None)
    if pause is None:
        return None
    host = [s for s in samples["host"] if abs(s["t"] - pause) <= PAUSE_WINDOW_MS]
    guest = [s for s in samples["guest"] if abs(s["t"] - pause) <= PAUSE_WINDOW_MS]
    if not host or not guest:
        return None
    # Сравниваем медианы, чтобы одиночный выброс не задавал результат.
    return statistics.median(s["pos"] for s in guest) - statistics.median(
        s["pos"] for s in host
    )


def report(path: Path, start_skip_ms: float) -> None:
    samples, events = load(path)
    diffs = stable_diffs(samples, events, start_skip_ms)
    magnitudes = [abs(d) for _, d in diffs]
    seek = next((e["t"] for e in events if e["event"] == "seek"), None)

    print(f"=== {path} ===")
    print(
        "отсчётов: "
        f"хост {len(samples['host'])}, гость {len(samples['guest'])}; "
        f"в стабильной выборке {len(diffs)}"
    )
    print(
        "стабильный |гость−хост|, мс: "
        f"p50 {percentile(magnitudes, 50):.0f}, "
        f"p95 {percentile(magnitudes, 95):.0f}, "
        f"p99 {percentile(magnitudes, 99):.0f}, "
        f"max {max(magnitudes, default=float('nan')):.0f}"
    )
    verdict = "PASS" if percentile(magnitudes, 95) <= TARGET_MS else "FAIL"
    print(f"критерий p95 ≤ {TARGET_MS:.0f} мс: {verdict}")

    pause = pause_diff(samples, events)
    if pause is not None:
        print(f"расхождение на паузе (медиана): {pause:+.0f} мс")

    if seek is not None:
        recovered = recovery_ms(diffs, seek)
        if recovered is None:
            print("восстановление после перемотки: не достигнуто")
        else:
            print(f"восстановление после перемотки: {recovered / 1000:.2f} с")
    print()


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("traces", nargs="+", type=Path)
    parser.add_argument(
        "--start-skip-ms",
        type=float,
        default=START_SKIP_MS,
        help=f"исключить первые N мс после старта (по умолчанию {START_SKIP_MS:.0f})",
    )
    args = parser.parse_args(argv)
    for trace in args.traces:
        report(trace, args.start_skip_ms)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
