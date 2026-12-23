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
  * восстановление оценивается сразу после перемотки до следующего события
    сценария. Серия в допуске длится от 1 с, разрыв между отсчётами
    ограничен 250 мс. Устойчивая серия продолжается до конца окна;
  * расхождение на паузе — разность медианных позиций гостя и хоста.

Запуск:
    python tools/playback_trace.py docs/reviews/2026-12-14-playback.tsv
    python tools/playback_trace.py docs/reviews/*.tsv

С --calibration итоговый вердикт и код возврата определяются только
калиброванным сравнением (исходное сравнение остаётся диагностикой).
p95-остаток линейной калибровки не должен превышать CALIBRATION_RESIDUAL_MS;
иначе калибровка отклоняется.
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
RECOVERY_GAP_MS = 250.0
PAUSE_WINDOW_MS = 600.0
CALIBRATION_RESIDUAL_MS = 25.0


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


def paired_diffs(
    samples: dict[str, list[dict]],
    start_ms: float = float("-inf"),
    end_ms: float = float("inf"),
    clock_rates: tuple[float, float] | None = None,
) -> list[tuple[float, float | None]]:
    """Пары (время, гость − хост). Отсутствие валидной пары прерывает серию."""
    host = [s for s in samples["host"] if start_ms <= s["t"] < end_ms]
    diffs: list[tuple[float, float | None]] = []
    for guest_sample in samples["guest"]:
        t = guest_sample["t"]
        if not start_ms <= t < end_ms:
            continue
        if not host or not ready(guest_sample):
            diffs.append((t, None))
            continue
        nearest = min(host, key=lambda h: abs(h["t"] - t))
        if abs(nearest["t"] - t) > MATCH_LIMIT_MS or not ready(nearest):
            diffs.append((t, None))
            continue
        delta = t - nearest["t"]
        if clock_rates is None:
            host_at_guest = nearest["pos"] + delta * nearest["speed"]
            diff = guest_sample["pos"] - host_at_guest
        else:
            # Приводим обе позиции к середине интервала между отсчётами,
            # используя независимо замеренную скорость медиачасов.
            host_rate, guest_rate = clock_rates
            host_at_midpoint = nearest["pos"] + delta / 2 * nearest["speed"] * host_rate
            guest_at_midpoint = guest_sample["pos"] - delta / 2 * guest_sample["speed"] * guest_rate
            diff = guest_at_midpoint - host_at_midpoint
        diffs.append((t, diff))
    return diffs


def stable_diffs(
    samples: dict[str, list[dict]],
    events: list[dict],
    start_skip_ms: float = START_SKIP_MS,
    clock_rates: tuple[float, float] | None = None,
) -> list[tuple[float, float]]:
    seeks = [e["t"] for e in events if e["event"] == "seek"]
    return [
        (t, diff)
        for t, diff in paired_diffs(samples, clock_rates=clock_rates)
        if diff is not None
        and t >= start_skip_ms
        and not any(
            seek - SEEK_WINDOW_BEFORE_MS <= t <= seek + SEEK_WINDOW_AFTER_MS
            for seek in seeks
        )
    ]


def percentile(values: list[float], p: float) -> float:
    if not values:
        return float("nan")
    ordered = sorted(values)
    index = min(len(ordered) - 1, int(round(p / 100.0 * (len(ordered) - 1))))
    return ordered[index]


def recovery_ms(
    diffs: list[tuple[float, float | None]], from_ms: float, until_ms: float
) -> tuple[float | None, float | None]:
    """Начало первой секундной серии и серии до конца наблюдаемого окна."""
    first: float | None = None
    run_start: float | None = None
    previous_t: float | None = None
    for t, diff in diffs:
        if not from_ms <= t < until_ms:
            continue
        if previous_t is not None and t - previous_t > RECOVERY_GAP_MS:
            run_start = None
        if diff is None or abs(diff) > TARGET_MS:
            run_start = None
        elif run_start is None:
            run_start = t
        previous_t = t
        if first is None and run_start is not None and t - run_start >= SUSTAIN_MS:
            first = run_start - from_ms
    stable = None
    if (
        run_start is not None
        and previous_t is not None
        and previous_t - run_start >= SUSTAIN_MS
        and until_ms - previous_t <= RECOVERY_GAP_MS
    ):
        stable = run_start - from_ms
    return first, stable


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


def settled_pause_diff(samples: dict[str, list[dict]], events: list[dict]) -> float | None:
    pause = next((e["t"] for e in events if e["event"] == "pause"), None)
    if pause is None:
        return None
    end = min((e["t"] for e in events if e["t"] > pause), default=pause + 2500)
    positions = {}
    for role, series in samples.items():
        positions[role] = [
            s["pos"] for s in series
            if pause + PAUSE_WINDOW_MS <= s["t"] < min(end, pause + 2500)
            and s["state"] == "3" and not s["playing"] and s["conn"] == "Connected"
        ]
    if not positions["host"] or not positions["guest"]:
        return None
    return statistics.median(positions["guest"]) - statistics.median(positions["host"])


def calibration_rate(path: Path) -> tuple[float, int, float]:
    with path.open(encoding="utf-8") as handle:
        rows = list(csv.DictReader(handle, delimiter="\t"))
    if not rows:
        raise ValueError(f"{path}: empty calibration")
    start = int(rows[0]["elapsed_realtime_ns"])
    points = []
    for row in rows:
        t = (int(row["elapsed_realtime_ns"]) - start) / 1e6
        if t >= 2000 and row["playback_state"] == "3" and row["is_playing"] == "true" and float(row["speed"]) == 1:
            points.append((t, float(row["position_ms"])))
    if len(points) < 20 or points[-1][0] - points[0][0] < 5000:
        raise ValueError(f"{path}: insufficient steady samples at speed 1.0")
    times, positions = zip(*points)
    if any(b <= a for a, b in zip(times, times[1:])) or any(
        b < a for a, b in zip(positions, positions[1:])
    ):
        raise ValueError(f"{path}: nonmonotonic calibration")
    slope, intercept = statistics.linear_regression(times, positions)
    if not (slope > 0):
        raise ValueError(f"{path}: calibration slope must be positive (got {slope:.6f})")
    residual = percentile([abs(p - (slope * t + intercept)) for t, p in points], 95)
    if residual > CALIBRATION_RESIDUAL_MS:
        raise ValueError(
            f"{path}: calibration p95 residual {residual:.1f} ms exceeds {CALIBRATION_RESIDUAL_MS:g} ms"
        )
    return slope, len(points), residual


def report(path: Path, start_skip_ms: float, clock_rates: tuple[float, float] | None = None) -> str:
    samples, events = load(path)
    diffs = stable_diffs(samples, events, start_skip_ms, clock_rates)
    magnitudes = [abs(d) for _, d in diffs]

    method = "историческая методика" if clock_rates is None else "калиброванное сопоставление"
    print(f"=== {path} ({method}) ===")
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
    if not magnitudes:
        verdict = "недостаточно данных"
    else:
        verdict = "PASS" if percentile(magnitudes, 95) <= TARGET_MS else "FAIL"
    print(f"критерий p95 ≤ {TARGET_MS:.0f} мс: {verdict}")

    pause = pause_diff(samples, events)
    if pause is not None:
        print(f"расхождение на паузе (медиана): {pause:+.0f} мс")
    settled_pause = settled_pause_diff(samples, events)
    if settled_pause is not None:
        print(f"расхождение после остановки обоих плееров: {settled_pause:+.0f} мс")

    observation_end = max((s["t"] for s in samples["guest"]), default=0.0) + 1
    for seek in (e["t"] for e in events if e["event"] == "seek"):
        end = min((e["t"] for e in events if e["t"] > seek), default=observation_end)
        pairs = paired_diffs(samples, seek, end, clock_rates)
        first, stable = recovery_ms(pairs, seek, end)
        print(f"перемотка на {seek / 1000:.2f} с ({len(pairs)} отсчётов гостя):")
        for label, delay in (("первая серия ≥ 1 с", first), ("устойчивая серия", stable)):
            result = f"{delay / 1000:.2f} с" if delay is not None else "не подтверждена"
            print(f"  {label}: {result}")
    print()
    return verdict


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("traces", nargs="+", type=Path)
    parser.add_argument(
        "--calibration", nargs=2, type=Path, metavar=("HOST", "GUEST"),
        help="TSV калибровки хоста и гостя для одной трассы",
    )
    parser.add_argument(
        "--start-skip-ms",
        type=float,
        default=START_SKIP_MS,
        help=f"исключить первые N мс после старта (по умолчанию {START_SKIP_MS:.0f})",
    )
    args = parser.parse_args(argv)
    if args.calibration and len(args.traces) != 1:
        parser.error("--calibration requires exactly one trace")
    exit_code = 0
    for trace in args.traces:
        if not args.calibration:
            if report(trace, args.start_skip_ms) != "PASS":
                exit_code = 1
            continue
        try:
            host, guest = (calibration_rate(path) for path in args.calibration)
        except (OSError, ValueError, KeyError) as error:
            parser.error(str(error))
        for role, (rate, count, residual) in (("host", host), ("guest", guest)):
            print(f"{role}: {rate:.6f} мс/мс, n={count}, p95 остатка {residual:.1f} мс")
        if report(trace, args.start_skip_ms, (host[0], guest[0])) != "PASS":
            exit_code = 1
    return exit_code


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
