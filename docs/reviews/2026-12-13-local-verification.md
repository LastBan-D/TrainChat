# Локальная проверка 13.12.2026

Относится к G3 (переносы и тесты) и D1–D5 (документация). База:
`707d3b79324976c2086f8aab2273cbc74e3c4793` плюс незакоммиченный
diff рабочего дерева. Публичный `master` на момент проверки — `2b0ef4c`.

## Сборка и тесты

| Проверка | Результат |
|---|---|
| `:app:testDebugUnitTest` | 417 тестов, 0 failures, 0 errors, 0 skipped |
| `:app:connectedDebugAndroidTest` | API 31: 8/8; API 36: 8/8; `libraryToolbarOpensSystemDocumentPicker` есть в обеих ветках |
| `:app:lintDebug` | успешно, 0 errors |
| `:app:ktlintCheck` | успешно |
| `:app:detekt` | успешно |
| `:app:assembleDebug` | успешно, SHA-256 APK `a563c6d0c8e4bd398ed97250aaefe4dbc06a6b2ca87daae16321e150ec57fac5` |

Инструментированные тесты запускались на `TrainChat_API31` (Android 12)
и `TrainChat_API36` (Android 16), оба — эмуляторы. Физические телефоны
не участвовали.

## Размеры файлов

Способ подсчёта: физические строки `*.kt` из `app/src/main/java`, включая
пустые строки и комментарии; скрипт на Python считает
`len(text.splitlines())`. Файлов всего 112, файлов больше 700 строк — 0.

| Файл | Строк |
|---|---:|
| `connect/ConnectionManager.kt` | 694 |
| `chat/ChatRepository.kt` | 654 |
| `chat/SwitchableTransport.kt` | 519 |
| `chat/HistoryPersistence.kt` | 482 |
| `ui/screens/LibraryScreen.kt` | 465 |
| `data/RoomHistoryRepository.kt` | 453 |
| `ui/screens/ChatScreen.kt` | 445 |
| `ui/screens/RoomsScreen.kt` | 402 |

## Ссылки и документы

Локальные ссылки и якоря в README, CONTRIBUTING, RELEASE, PLAN, SETUP,
SECURITY, `docs/github-about.md` и `docs/releases/*.md` проверены
скриптом: битых нет. `git diff --check` — без ошибок (только
предупреждения Git о нормализации LF/CRLF).

Изменённые файлы D1–D3, D5: `README.md`, `CONTRIBUTING.md`, `RELEASE.md`,
`PLAN.md`, `.github/ISSUE_TEMPLATE/feature_request.md`,
`docs/github-about.md`, `docs/releases/2.4.0.md`,
`docs/reviews/2026-12-13-local-verification.md`,
`docs/reviews/2026-12-13-test-hygiene.md`,
`docs/reviews/playback-2026-12-13-local/README.md`.
`PLAN-NEXT.md` удалён: его заменил единый `PLAN.md`.

## GitHub

Публичная страница: About содержит «TrainChat — локальный совместный
просмотр фильмов по Wi-Fi», ссылки на Releases в About нет. Ссылка
`/releases/latest` открывает `v2.3.3`; APK в релизе доступен. Готовые
значения About сохранены в [docs/github-about.md](../github-about.md);
применить их без доступа к Settings репозитория нельзя.

Публичный `master` содержит `PLAN-2026-12-13.md`, `PLAN-2026-12-14.md` и
`PLAN-DEEPSEEK.md`, которых нет в локальном дереве; README на `master`
ссылается на устаревший план. Локальный README уже переведён на
`PLAN.md`. Обновление публичной страницы требует PR и доступа к GitHub.
