# Этап 3. Локальные проверки 2.4.0 — 14.12.2026

Рабочее дерево проверено на базе `db4d650` (уже влито в `origin/master`
через PR #4). Ветка PR: `plan/2.4-release` от `origin/master` (`c01f7e4`).
Проверки выполнены на итоговом дереве после подъёма версии до `2.4.0 / 36`.
Локальные журналы: `C:\Temp\tc-release-240\stage3\2026-12-14-01`.

## Проверки

| Команда | Результат |
|---|---|
| `:app:testDebugUnitTest --rerun` | 420 тестов, 0 failures, 0 errors, 0 skipped |
| `:app:lintDebug` | 0 errors, 20 warnings, 4 hints |
| `:app:ktlintCheck` | успешно |
| `:app:detekt` | успешно |
| `:app:assembleDebug` | успешно, `2.4.0-dev (36)` |
| Python `unittest discover -s tools` | 7/7, OK |
| `:app:connectedDebugAndroidTest` | API 31 — 8/8, API 36 — 8/8, exit 0 |

Unit XML: 57 файлов, 420 `testcase`; в `ConnectionManagerTest` вошли
`first signed chat after welcome crosses the room with its author` и
`late handshake of stale attempt does not close new session`.

Instrumented XML: `TEST-TrainChat_API31(AVD) - 12.xml` и
`TEST-TrainChat_API36(AVD) - 16.xml` — по 8 тестов, 0 failures/errors/skipped;
`test-result-exit-code.txt` — `0`. Прогон был на чистой установке приложения
и test APK.

Lint: предыдущий отчёт `2026-12-13-local-verification.md` фиксировал только
`0 errors`; число предупреждений там не записано. Текущее значение —
20 warnings, 4 hints, ошибок нет. `RELEASE.md` требует не превышать
зафиксированное число; базовое число в отчёте отсутствует, это отмечено для PR.

## Debug APK

| Параметр | Значение |
|---|---|
| Путь | `app/build/outputs/apk/debug/app-debug.apk` |
| Версия | `2.4.0-dev` (`versionCode 36`) |
| Размер | 54 005 731 байт |
| SHA-256 | `E2FABA379354D98FC57CACE912C705C3A32DF9388020E466E9C0793C8DCACDEB` |

После подъёма версии unit, lint, ktlint, detekt, assembleDebug и instrumented
прогнаны повторно на этом дереве.

## P-02 вручную на debug-эмуляторах

1. API 31 и API 36 выбрали `clip.mp4`; обе стороны показали «Синхронно».
2. На API 36 выбран `alternate.mp4`. Обе стороны показали «Разные файлы» и
   подсказку с именем файла собеседника (`clip.mp4` / `alternate.mp4`).
3. После возврата на `clip.mp4` статус снова «Синхронно».
4. Пауза/seek: после `+10` API 36 показал «Синхронно · +141 мс», у конца файла —
   «Синхронно · +66 мс», позиции 0:59 и 1:00. Полная матрица P-01/P-02
   повторяется на подписанном кандидате в этапе 6.

## Версия и документы

- `app/build.gradle.kts`: `versionName = "2.4.0"`, `versionCode = 36`.
- `CHANGELOG.md`: раздел 2.4.0 с проверками и несовместимостью с 2.3.3.
- `docs/releases/2.4.0.md`: статус кандидата, проверки, ограничение QR-стенда.
- `README.md`: версия 2.4.0, результаты проверок и необходимость обновить оба
  устройства.

## Осталось до завершения этапа

- PR относительно актуального `origin/master`, описание исправлений и
  ручных проверок.
- Обязательные статусы CI и SHA принятого коммита.
- G5: проверить, входит ли CodeQL в обязательные статусы; локально `gh` CLI
  не установлен, правила ветки нужно смотреть на GitHub.
- После merge — сборка подписанного кандидата из принятого SHA (этап 4).
