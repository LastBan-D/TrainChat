# B01 · instrumentation запуска Rust-приложения

18.12.2026 · ветка `rust-rewrite` · локальные AVD.

В `android/app` добавлены `AndroidJUnitRunner`, AndroidX test core/JUnit/runner
и `TrainChatActivityLaunchTest`. Тест получает target context instrumentation,
проверяет пакет `dev.trainchat.app`, запускает `TrainChatActivity` через
`ActivityScenario` и убеждается, что Activity не закрылась. Успешный запуск
NativeActivity проверяет загрузку `libtrainchat_app.so` и JNI startup.

Проверки запускались из `android/` командами:

```text
./gradlew :app:assembleDebugAndroidTest --no-daemon
./gradlew :app:connectedDebugAndroidTest --no-daemon
python ../tools/check_android_test_results.py app/build/outputs/androidTest-results/connected/debug
```

Собрался `android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk`;
instrumentation manifest targetPackage и проверка target context указывают на
`dev.trainchat.app`. На каждом устройстве выполнились четыре теста, без ошибок и
пропусков. Набор проверяет старт Activity, передачу подготовленного текста в
ACTION_SEND, отсутствие Java exception marker в key error/logcat и три
последовательных цикла создания/закрытия Activity:

| AVD | API / page size | Тесты | Итог |
|---|---:|---:|---|
| `TC_RUST_API31_20261218` | 31 / 4 KB | 4 | passed |
| `TC_RUST_API36_20261218` | 36 / 4 KB | 4 | passed |
| `TC_RUST_API36_16K_20261218` | 36 / 16 KB | 4 | passed |

XML-отчёты и logcat сохранены Gradle в
`android/app/build/outputs/androidTest-results/connected/debug/` локально.
Физические устройства и полное UI/API покрытие остаются в B02–B09; B01
подтверждает старт NativeActivity, передачу очищенного экспорта в ACTION_SEND,
повторный Activity lifecycle и корректную пару APK/test APK на AVD. Вызовы
Java bridge методов непосредственно из worker-потока остаются открытой частью R13.

Дополнительно API 31: `pm list instrumentation` вывела
`dev.trainchat.app.test/androidx.test.runner.AndroidJUnitRunner`
(`target=dev.trainchat.app`); запуск точного класса через `am instrument -e class`
дал `OK (1 test)`. `tools/check_android_test_results.py` отказоустойчиво
проверяет каждый per-device XML, поэтому пустой class filter (`tests=0`), все
skipped и отсутствующий XML не считаются успешным прогоном; 5 unit-тестов
покрывают эти отказы и успешный отчёт.
