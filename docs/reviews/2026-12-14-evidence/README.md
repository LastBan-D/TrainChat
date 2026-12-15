# Доказательства прогонов 14.12.2026

Каталог перенесён из временного `C:\Temp\tc-g31-1412`, чтобы результаты
открывались из чистой копии репозитория. База — `707d3b7` плюс локальный
diff G3; данные относятся к локальной debug-сборке, не к релизной подписи.

## G3.1. Стабильность истории

| Каталог | Попытки | Состав | Результат |
|---|---:|---|---|
| `run1` … `run20` | 20 (в репозитории оставлен `run1`, остальные — дубли и удалены при очистке 2.4.1) | по одному XML, 3 теста `HistoryRecoveryTest` | 0 failures, 0 errors, 0 skipped |
| `run21` … `run23` | 3 | по 57 XML, 420 тестов | 0 failures, 0 errors, 0 skipped |
| `before.xml` | 1 | исходный сбой | 1 failure: `expected:<[seed, z, a]> but was:<[seed, a, z]>` |

Исходный сбой воспроизведён при одинаковых метках времени и ID `z`, `a`;
подробный разбор — в
[отчёте 14.12](../2026-12-14-local-regression.md#g31-почему-падала-проверка-порядка).

## G3.2. Инструментированные тесты

`TEST-TrainChat_API31(AVD) - 12.xml` и `TEST-TrainChat_API36(AVD) - 16.xml`:
по 8 тестов, 0 failures/errors/skipped, включая
`libraryToolbarOpensSystemDocumentPicker` и оба
`ReleasedHistoryMigrationTest`.

Итоговый повтор 14.12 после стабилизации диалога разрешений также дал
8/8 на обоих API; его XML остаётся в `app/build/outputs/androidTest-results`
и пересобирается командой `connectedDebugAndroidTest`.

## G1. Историческая серия 14.12

Каталоги `normal-1`, `normal-2`, `power-saving-1`, `power-saving-2`
содержат `metadata.json`, калибровки, `playback.tsv` и `analysis.txt`
(если он был создан). В `power-saving-1` зафиксирован прогон с p95 213 мс,
из-за которого серия не была зачтена. `normal-3` — прерванная попытка:
есть метаданные и калибровки, но нет `playback.tsv`.

`host-events.tsv` и `guest-events.tsv` для этой серии отсутствуют:
сбор событий `Player.Listener` был добавлен после неё, серия остановлена.
Зачётная серия с событиями и трассами — в
[playback-2026-12-14-final](../playback-2026-12-14-final/README.md).

## Ограничения

- Все прогоны выполнены на эмуляторах; физические телефоны не участвовали.
- Временные `*.log`, `*.err` и вспомогательные PowerShell-скрипты не
  переносились. XML, TSV, JSON и `analysis.txt` достаточны для пересчёта
  p95 командой `tools/playback_trace.py`.
- APK серии — `a563c6d0c8e4bd398ed97250aaefe4dbc06a6b2ca87daae16321e150ec57fac5`
  (сборка 13.12, использованная в замерах 14.12).
