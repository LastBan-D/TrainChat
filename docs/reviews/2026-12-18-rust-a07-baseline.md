# A07 · зависимости и Rust baseline

18.12.2026 · ветка `rust-rewrite` · локальная проверка Rust 1.96.1.

## Cargo audit

`cargo +1.96 audit --deny warnings` завершился кодом 1 из-за семи предупреждений
о неподдерживаемых crate. Advisory DB загружена в этот день; блокирующих
уязвимостей в выводе нет. `cargo tree --locked --target all -i <crate>` показал
следующие владельцы и область применения:

| Crate | Владелец и цель | Решение |
|---|---|---|
| `bincode 2.0.1` | `typed-index-collections` → Slint compiler, build/proc-macro path; не библиотека, связанная в APK | Прямого использования в проекте нет; версия приходит через Slint. Cargo audit не предлагает исправление. Следить за Slint/typed-index-collections, не форкать сериализацию транзитивно. |
| `chrono 0.4.46` | Прямая зависимость `trainchat-app` и `i-slint-core`; присутствует в Android и host графе | `time` может заменить только вызовы приложения после поведенческого сравнения; Slint всё равно оставляет `chrono`. Исправление предупреждения требует upstream обновления/перехода Slint. |
| `pin-utils 0.1.1` | `spin_on` → Slint renderer/build graph | Транзитивная; `cargo audit` не указывает исправленную версию. Удалять через fork нельзя без доказательства эквивалентной future/pin реализации. |
| `ttf-parser 0.25.1` | `owned_ttf_parser` → `ab_glyph` → `sctk-adwaita` → `winit`; desktop backend | Host desktop, не Android APK. Замена требует обновления Slint/winit цепочки и визуального сравнения шрифтов. Исправленной версии audit не нашёл. |
| `zbus_names 4.3.5` | `zbus`/`atspi` → `accesskit_unix` → Slint winit; Linux desktop accessibility/file dialog | Не входит в Android runtime. Не отключать accessibility; ждать поддерживаемого обновления upstream. |
| `zvariant 5.15.1` | Linux desktop IPC/accessibility через `zbus`, `ashpd` и `atspi` | Транзитивная desktop-цепочка; audit не предлагает исправление. Обновлять только согласованным набором zbus/ashpd/accesskit/Slint. |
| `zvariant_derive 5.15.1` | Proc macro для `zvariant` в той же desktop-цепочке | Только compile-time транзитивная зависимость; обновлять синхронно с `zvariant`. |

Для всех семи advisory помечены именно как unmaintained, без известной
уязвимости и без доступной cargo-audit версии исправления. Не добавлять
искусственные прямые pin-зависимости: это не исправит статус и может нарушить
совместимость Slint. Повторять `cargo audit --deny warnings` при обновлении
lockfile/Slint; A07 для аудита отмечает эти семь crate как оценённый остаточный
риск.

## Измерения до оптимизации

| Метрика | Конфигурация и метод | Результат |
|---|---|---|
| Debug APK | `android/app/build/outputs/apk/debug/app-debug.apk` | 171,499,308 байт; SHA-256 `a90715ef097da8c7d1bcb58f9a5b00b8ed57af24079369d84c889dbbf4178412` |
| Release APK | временная CI-подпись, `android/app/build/outputs/apk/release/app-release.apk` | 58,287,144 байт; SHA-256 `59b027dbf509257948dc15f90ee23a6e54ac2bf57d315292cfc3457c28904b58` |
| `libtrainchat_app.so` | arm64-v8a / x86_64 из `android/app/src/main/jniLibs` | 267,101,312 / 267,119,496 байт |
| `libc++_shared.so` | arm64-v8a / x86_64 из `android/app/src/main/jniLibs` | 9,485,032 / 9,091,400 байт |
| Запуск после force-stop | API 31 Google APIs x86_64 AVD (image build `SE1A.220826.008`), сборка debug; `adb shell am force-stop`, затем `am start -W` | 1,184 ms до первого отображения; `LaunchState: COLD` |
| PSS после первого экрана | тот же API 31 AVD, немедленный `dumpsys meminfo dev.trainchat.app` | 97,997 KiB PSS; 179,684 KiB RSS |
| Запуск после force-stop | API 36 Google APIs x86_64 AVD (image build `BE2A.250530.026.F3`), сборка debug; `adb shell am force-stop`, затем `am start -W` | 1,094 ms до первого отображения; `LaunchState: COLD` |
| PSS после первого экрана | тот же API 36 AVD, немедленный `dumpsys meminfo dev.trainchat.app` | 84,795 KiB PSS; 184,568 KiB RSS |
| Запуск после force-stop, 16 KB | API 36 Google APIs x86_64 16-KB AVD, `PAGE_SIZE=16384`, тот же сценарий | 1,896 ms; `LaunchState: COLD` |
| PSS после первого экрана, 16 KB | тот же 16-KB AVD, немедленный `dumpsys meminfo` | 97,248 KiB PSS; 184,940 KiB RSS |
| LLVM source-line coverage | Rust 1.96.1, `cargo +1.96 llvm-cov --locked --workspace --summary-only --fail-under-lines 40` | 63.88% lines, 64.63% regions, 60.89% functions; 214 теста (78 app, 24 integration, 112 core), порог 40% пройден |

Снимки размеров относятся к собранным здесь debug и временному release APK;
они не являются production release. Android startup и PSS — отдельные
одиночные прогоны AVD, не macrobenchmark: это исходный ориентир для повторения
той же команды/образа и не оценка физического телефона. Coverage line — gate CI;
ветви LLVM для этого workspace не инструментированы (отчёт показывает `-`).

## Вывод для A07

Семь advisory разобраны по владельцам, Android/host/build областям и доступным
вариантам. APK, библиотеки, холодный запуск API 31/36 и 16-KB запуск, PSS и coverage
сняты с описанной методикой. A07 остаётся открытой до измерения памяти после
открытия истории и отдельного сценария первого запуска с миграцией. Не
оптимизировать до повторного измерения на зафиксированном SHA и одинаковом AVD
образе. Физические устройства, повторные старты и статистический cold-start
benchmark остаются ограничениями и не подменяются этими baseline данными.
