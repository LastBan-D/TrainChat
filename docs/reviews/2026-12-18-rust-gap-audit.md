# TrainChat · сверка переноса на 18.12.2026

Срез `d6f4235` ветки `rust-rewrite`. На момент проверки `origin/HEAD` указывал на `master` (`166310f`), удалённого тега `v3.0.0` не было. Сравнение исходников, тестов, сборок и документов по подсистемам. Для динамических проверок Android ниже указаны пробелы. [Очередь работ](../rust-rewrite-migration-plan.md).

## Что проверено локально

Windows, Cargo 1.99.1. `cargo test --locked --workspace` прошёл, 46 тестов приложения, 21 интеграционный тест, 95 тестов ядра. `cargo fmt --all -- --check` без вывода. `python -m unittest discover -s tools` прошёл, 35 тестов. `python -m tools.check_locales` сообщил о 181 ключе Slint и 267 парах Rust. В CI закреплён Rust 1.96. Результаты CI из журнала 17–18 декабря относятся к прежним коммитам.

## Карта старого и нового кода

Пути слева относительно `app/src/main/java/dev/trainchat/`, справа относительно `crates/trainchat-{core,app}/src/` и `android/app/src/main/java/dev/trainchat/app/`. В последней колонке указаны границы имеющихся доказательств.

| Kotlin 2.4.x | Rust и Android 3.0 | Что осталось доказать или реализовать |
|---|---|---|
| crypto, proto, transport | core/crypto, proto.rs, frame.rs, net.rs | Переход на tc2 и новый handshake. Проверить ошибки старого QR через камеру, граничные размеры и порядок кадров, отказ при неверном ключе |
| connect, net, RoomRouter | engine.rs, WifiBridge, core/net.rs | В two_peers есть два гостя, отказ проверки ключа и fallback на обычный TCP при сбое Wi-Fi. Проверить границы сети при fallback, 8 гостей и отказ девятому |
| chat, MessageStore | chat.rs, storage.rs, engine.rs, lib.rs | Есть тесты повторного подключения, ack, снятия реакций. Нужны полная матрица ретрансляции, чтение истории с фото, независимость комнат |
| data, SessionRestorePolicy | storage.rs, session.rs, NativeBridge | rotate_at_rest_key и тесты есть в core. В app есть trust_guest и forget_trusted_guests, требуется выборочный отзыв и согласование ключа с Keystore при сбое |
| notify, service | TrainChatService, ReplyActivity, NativeBridge, PendingReply | Повторное открытие Store покрыто. Нужна проверка настоящего завершения процесса, повторной доставки Intent, разрешений и перехода в нужный чат |
| media, MovieLibrary, ThumbnailLoader | media_util.rs, lib.rs, MediaStoreBridge | Сканер присутствует. Проверить дедуп разных URI, миниатюры видео и переключение сетки. thumbnail в декодере фото чата не подтверждает паритет видеотеки |
| PlaybackController, sync, PlaybackService | sync.rs, engine.rs, PlayerBridge, PlaybackService | Команды и математические тесты есть. Замерять реальные позиции Media3 на двух устройствах, включая команды MediaSession, фоновую паузу и энергосбережение |
| ui, AppNavHost, theme | ui/app.slint, lib.rs, settings.rs, events.rs | Preview существует. В файле 68 строк с callback, включая внутренние компоненты. Старое число 45 нельзя использовать как знаменатель покрытия публичного API |
| diagnostics, update | diagnostics.rs, lib.rs, NativeBridge | Проверить состав экспорта, отсутствие секретов, ручной запрос releases/latest, обработку 2.x, сетевых ошибок и лимита запросов |
| MainActivity, TrainChatApplication | android_entry.rs, platform/android.rs, TrainChatActivity, QrScanActivity | Проверить пересоздание Activity, обработку ошибок JNI, возврат из камеры и SAF. DesktopPlatform пригоден для разработки |
| androidTest, baselineprofile | tests/two_peers.rs, tools/, android/app | В новом модуле отсутствуют androidTest и конфигурация runner. Нужны замена тестов, замер запуска и решение по профилю |

## Почему прежние галочки требуют пересмотра

1. **LOC-01/02.** `tools/check_locales.py` проверяет XML и исходники под `app/src/main`, а у `android/app/src/main/res` есть только `values/strings.xml` без английской пары. Зелёная проверка не гарантирует перевод системных поверхностей.
2. **TEST-02/03/04.** `tools/playback_probe/run.py` вызывает `dev.trainchat.PlaybackProbe` и `dev.trainchat.test`. `tools/process_death_smoke.py` знает новый пакет, но зависит от XML дерева UI. В `rust-ci.yml` нет запуска этих сценариев. Сначала подтвердить доступность узлов Slint на AVD.
3. **REL-02/04/06.** В `android/app/build.gradle.kts` стоит `isMinifyEnabled = false`. Манифест удаляет WAKE_LOCK через `tools:node="remove"`. Проверять итоговый APK. В `verify-tag.yml` сверка отпечатка условная. Сборка с временным ключом не подтверждает production-подпись.
4. **CI-04.** В `scripts/build-android.sh` обе команды cargo ndk build без `--locked`, неизвестный режим ведёт к debug. Каталог jniLibs общий. В `rust-ci.yml` тесты используют `--locked`, clippy без него, отдельного `--frozen` нет.
5. **CUT-04.** `tools/test_architecture.py` читает RoomTransport.kt и SessionHistory.kt. `tools/test_locales.py`, `tools/check_locales.py`, корневой Gradle и `ci.yml` также зависят от Kotlin. Простое удаление `app/` сломает проверки даже в Rust CI через unittest discover.
6. **SEC-01/03.** Сохранить границы [аудита](2026-12-17-rust-security-audit.md), [проверки JNI](2026-12-17-rust-jni-checklist.md) и [доступности](2026-12-17-rust-accessibility.md). Эти документы не заменяют измерения на Android. В этом проходе APK, AVD, production-ключи и публикация не проверялись.
