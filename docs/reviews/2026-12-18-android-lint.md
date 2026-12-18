# R03 · Android lint: Media3 opt-in и решения по предупреждениям

18.12.2026 · ветка `rust-rewrite` · модуль `android/app` · AGP 9.5.3 · Media3 **1.11.1**

Исходный прогон аудита: `lintDebug` падал с **40 ошибками** и 11
предупреждениями. После R02 (ветка SSID в `WifiBridge`), R03 и R13.2 осталось
**0 ошибок и 8 предупреждений**; `gradlew :app:lintDebug` завершается
успешно. Полный XML сохранён в
[`evidence/2026-12-18-android-lint.xml`](evidence/2026-12-18-android-lint.xml).

## Что изменено

- `PlayerBridge`: `ForwardingPlayer`-адаптер для `MediaSession` вынесен в
  отдельный вложенный класс `InterceptingPlayer`; единственный
  `@OptIn(markerClass = UnstableApi.class)` стоит на нём. `PlayerBridge`, UI и
  тесты opt-in не требуют. Дополнительно запрещены мутации плейлиста
  (`add*`, `replace*`, `move*`, `remove*`, `setMediaItem`/`setMediaItems`) —
  раньше `ForwardingPlayer` делегировал их напрямую в ExoPlayer.
- `PlaybackService`: создание `DefaultMediaNotificationProvider` вынесено в
  `configureNotificationProvider()` с единственным `@OptIn(...)`; сам сервис
  и `MediaSession` opt-in не требуют.
- Opt-in привязан к версии: версия Media3 закреплена в
  `android/app/build.gradle.kts` (все `androidx.media3:*` на `1.11.1`), в
  комментариях у обоих opt-in указана `1.11.1`, а
  `tools/test_media3_optin.py` падает при обновлении зависимости без
  пересмотра этих мест или при глобальном подавлении lint.
- `PlayerBridge.releaseInternal()` теперь отцепляет `PlayerView` от старого
  `ExoPlayer` до `release()`; при смене фильма старый экземпляр освобождается,
  новый привязывается к `PlayerView`, а `PlaybackService.rebindSession()`
  пересоздаёт `MediaSession` поверх нового адаптера.
- `PlayerBridge.ensureView()`: `LayoutInflater.inflate` получает non-null
  `android.R.id.content` (устранено `InflateParams`).
- `NativeBridge.clearSensitiveClipboard`: убрана всегда-истинная ветка
  `SDK_INT >= 28` (устранено `ObsoleteSdkInt`, minSdk 31).

## Тесты

- `android/app/src/test/.../InterceptingPlayerTest.java` (4): команды
  play/pause/stop/seek/±10 с преобразуются в события Rust и не вызывают
  мутаций обёрнутого плеера; мутации плейлиста, навигация и `release()`
  блокируются; фильтр `getAvailableCommands` скрывает prev/next/default.
- `android/app/src/test/.../HotspotStateTest.java` (15, R02).
- `:app:testDebugUnitTest` — 19/19; JVM-тесты используют
  `unitTests.isReturnDefaultValues = true` (заглушки android.jar для
  `SparseBooleanArray` внутри Media3 `FlagSet`).
- `python -m unittest discover -s tools` — 62/62 (включая
  `test_media3_optin.py`).

## Проверка воспроизведения

`replace/rebind` при смене фильма и число живых `MediaSession`/ExoPlayer до и
после закрытия требуют Android runtime. Юнит-тест проверяет контракт адаптера
(старый экземпляр не получает команд, `release()` сессии не освобождает
плеер моста); фактическая проверка на AVD выполняется в **E04–E05** и будет
добавлена в отчёт этапа.

## Таблица решений по 11 предупреждениям исходного прогона

| # | Предупреждение | Место | Решение |
|---|---|---|---|
| 1 | `DiscouragedPrivateApi` (доступ к `FileDescriptor.descriptor`) | `WifiBridge.java` (`bindSocket`) | **Исправлено (R13.2)**: скрытое поле и `bindProcessToNetwork` заменены на `ParcelFileDescriptor.fromFd` (дубликат fd, исходный остаётся у Rust); исходы bind разделены на `BIND_NOT_REQUIRED`/`BIND_BOUND`/`BIND_FAILED`. |
| 2 | `OldTargetApi` | `android/app/build.gradle.kts:70` | **Принято**: `targetSdk 36` зафиксирован решением D-05; предупреждение информационное (Android 17 ещё не целевой). |
| 3 | `InflateParams` | `PlayerBridge.java` | **Исправлено**: inflate с non-null parent (`android.R.id.content`). |
| 4 | `GradleDependency` (доступен compileSdk 37) | `android/app/build.gradle.kts:63` | **Принято**: `compileSdk 36` зафиксирован D-05 вместе с NDK 28.2.13676358 и build-tools 37.0.0. |
| 5 | `LockedOrientationActivity` (portrait) | `AndroidManifest.xml:77` (`QrScanActivity`) | **Принято**: сканер QR намеренно портретный; Android 16 игнорирует лок на больших экранах, сценарий камеры не ломается. |
| 6 | `DiscouragedApi` (screenOrientation игнорируется Android 16) | `AndroidManifest.xml:77` | **Принято** вместе с #5; доступность/поворот сканера пересматриваются в F07. |
| 7 | `ExportedService` (`PlaybackService`) | `AndroidManifest.xml:97` | **Принято**: `MediaSessionService` должен быть видим системным медиа-контролам (шторка/локскрин); все команды перехватывает `InterceptingPlayer` → Rust-синхронизация. |
| 8 | `ObsoleteSdkInt` (`SDK_INT >= 28`) | `NativeBridge.java:727` | **Исправлено**: minSdk 31, ветка удалена. |
| 9 | `StaticFieldLeak` (`PlayerView`) | `PlayerBridge.java:41` | **Принято**: overlay живёт в пределах player-экрана, `PlayerBridge.release()` отцепляет и обнуляет `playerView` (вызывается Rust `player_release()`); конфигурационные изменения Activity обрабатывает сама. |
| 10 | `ClickableViewAccessibility` | `PlayerBridge.java:329` | **Принято до F07**: поверхность видео принимает жесты (тап/двойной тап) через `GestureDetector`; доступная альтернатива двойному тапу и кнопкам проверяется в F07. |
| 11 | `SetTextI18n` (строка камеры) | `QrScanActivity.java:64` | **Принято до F05**: перенос видимых Java-строк в `values`/`values-en` запланирован в F05. |

Итог: 3 исправлено, 8 принято с привязкой к задачам плана; ошибок lint — 0.
