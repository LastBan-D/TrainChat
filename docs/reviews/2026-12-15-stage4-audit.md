# Аудит закрытия этапа 4 — 15.12.2026

## Итог

Реализации R4-01…R4-05 и автоматизированные проверки завершены. На текущем исходном состоянии прошли 475 unit/Robolectric тестов, 10 instrumented-тестов на API 31 и 10 на API 36, `lintDebug`, `ktlintCheck` и `detekt`. Дополнительно выполнен API 36 cold-start macrobenchmark на текущем коде. Результаты ограничены AVD: физическое/OEM-устройство не проверялось.

Пункты плана закрыты с указанными оговорками: Accessibility Scanner в AVD не установлен и ручное озвучивание TalkBack не проверялось; производительность отображает высокий frame-overrun в эмуляторе и не является доказательством плавности. Семантика проверена Compose UI-тестами и выгрузкой Android accessibility tree; явные нарушения контраста проверены расчётом и тестом.

## Изменение верхнего расположения

На скриншоте пользователя показан системный Android DocumentsUI picker: заголовок `sdk_gphone64_x86_64` и кнопка «Назад» принадлежат ОС и отображаются вне оконного layout приложения. TrainChat не может сдвинуть панели этого системного приложения. В самом приложении устранён дублирующий `statusBarsPadding()` в слоте верхней панели, из-за которого маршрут истории резервировал inset дважды; верхний отступ главного содержимого уменьшен с 12 до 4 dp. Проверка на API 31 подтвердила, что элементы верхней панели остаются ниже status bar и доступны.

## Результаты по задачам

| ID | Результат |
|---|---|
| R4-01 | Семантика и доступность: добавлены описания кнопок и нестандартных действий сообщений, статусы отправки вынесены в `stateDescription`; пустой click у `combinedClickable` заменён открытием меню действий по нажатию/долгому нажатию. `AccessibilityContrastTest` проверяет пары цветов в светлой/тёмной темах и белый текст на чёрном scrim плеера: все проверенные пары проходят WCAG AA ≥4.5:1. UI smoke test проверяет подписи навигации и отсутствие переполнения видимых labels при масштабе шрифта 200%; accessibility tree Home сохранён. Ручная речь TalkBack и Scanner не оценивались.
| R4-02 | Удаление сообщения и отключение чата требуют подтверждения; Back/выход из активной комнаты объясняет, что комната продолжит работу. Поиск библиотеки показывает пустое состояние и сброс. `navigateSingle()` использует single-top, отправка сообщения защищена `submitInFlight`. UI smoke test проходит для сброса поиска и подтверждения удаления.
| R4-03 | Добавлены Android resources и plural forms для оставшихся видимых сообщений/ошибок и числа видео; lint не выявил hardcoded text или ошибок ресурсов. Существующие Empty/Loading/Error состояния сохранены. Верхние поля ввода используют saveable state. Проверены API 36 при 200% масштабе текста, landscape и tablet override; отдельный контейнер ограничен 960 dp и центрируется, системные insets применяются Scaffold. Скриншоты сохранены в evidence.
| R4-04 | Baseline Profile присутствует (15,546 строк, сгенерирован ранее на этапе 2). Текущий `coldStartup` benchmark на API 36 AVD, 5 итераций: `timeToInitialDisplayMs` медиана 848.9 мс (min 795.1, max 1493.5); `frameDurationCpuMs` P90 277.4 мс; `frameOverrunMs` P90 407.1 мс. Это хуже кадрового бюджета и не позволяет утверждать отсутствие jank. Этап 3 уже включал 20 мин 24 с на двух AVD без ANR/FATAL; прирост PSS составил около 1.2 MB и 3.6 MB, отдельный heap/leak profiler не использовался. В текущем изменении добавлены UI и строки, нет новых фоновых медиапотоков. Эти данные закрывают измерение, но не аппаратную оценку производительности.
| R4-05 | `DiagnosticsLog` маскирует IPv4/MAC и сетевые поля с метками `ssid/network/interface/peer/host/device/name`; добавлен regression unit test. Остальные механизмы уже были в коде и перепроверены: install token шифруется Android Keystore AES-GCM, clipboard очищается по таймеру, Join использует FLAG_SECURE, playback/chat notification channels помечены private. В рамках этапа 4 эти свойства не меняли.

## Проверки и артефакты

| Проверка | Результат |
|---|---|
| `:app:testDebugUnitTest` | 475 тестов; 0 failures, 0 errors. Включает 14 `UiSmokeTest`, тесты контраста и маскирования диагностических данных. |
| `:app:connectedDebugAndroidTest` | 10/10 API 31 и 10/10 API 36. API 31 и API 36 — AVD. XML API 36 сохранён рядом; API 31 результат прошёл при финальном прогоне, итоговый XML затем был заменён прогоном API 36. |
| `:app:lintDebug :app:ktlintCheck :app:detekt --no-parallel --max-workers=2` | Успешно. Lint без ошибок; остались существующие Android compatibility warnings/hints. |
| `:baselineprofile:connectedBenchmarkReleaseAndroidTest` | Успешно после передачи `androidx.benchmark.suppressErrors=EMULATOR`; cold-start test прошёл, profile-generation test skipped по условию test runner. Benchmark специально предупреждает, что AVD цифры не представляют физические устройства. |
| UI адаптивность | API 36: portrait при масштабе 100% и 200%, landscape, tablet override. Окно/плотность эмулятора возвращены к исходным значениям. |
| `git diff --check` | Пройдено; Git сообщил только предупреждения о переводе LF в CRLF для нескольких изменённых файлов. |

Скриншоты: [home](evidence/2026-12-15-stage4/home.png), [200% font](evidence/2026-12-15-stage4/font-scale-200.png), [landscape](evidence/2026-12-15-stage4/landscape.png), [tablet](evidence/2026-12-15-stage4/tablet.png). Автоматизированные артефакты: [instrumented API 36](evidence/2026-12-15-stage4/instrumented-api36.xml), [cold-start JSON](evidence/2026-12-15-stage4/cold-start-api36.json), [benchmark XML](evidence/2026-12-15-stage4/benchmark-api36.xml), [accessibility tree Home](evidence/2026-12-15-stage4/accessibility-tree-home.xml).

## Ограничения

- Системный DocumentsUI picker на пользовательском скриншоте управляется Android. В приложении исправлены реальные insets/отступы, но системное окно и его toolbar не принадлежат TrainChat.
- Ручной прогон TalkBack по Chat/Player/Library/Join и Accessibility Scanner не выполнен: Scanner package отсутствует в AVD. Автоматические семантические проверки прошли, но это не заменяет прослушивание TalkBack.
- Frame timing и startup измерены на API 36 AVD; у эмулятора высокий frame-overrun. Реальное устройство и отдельный leak profiler не использовались.
- Изменения выполнены в debug/source tree; release APK не пересобирался и не является новым кандидатом на публикацию. Debug application ID получил суффикс `.debug`, чтобы проверять его рядом с установленной подписанной версией без удаления её данных.
