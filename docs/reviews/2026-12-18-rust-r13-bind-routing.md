# R13.2 · Исходы привязки сокета к Wi-Fi и запрет обхода сети

18.12.2026 · ветка `rust-rewrite` · Android API 31+ · Rust 1.96

## Что изменено

- `Platform::bind_socket_to_wifi` возвращает `BindOutcome` вместо `bool`:
  `NotRequired` (сеть не выбрана), `Bound` (сокет привязан), `Failed`
  (обязательная сеть выбрана, привязка не удалась). `AndroidPlatform`
  сопоставляет коды Java, а ошибка/неизвестный код JNI считается `Failed`
  (fail-closed).
- `WifiBridge.bindSocket(int)` возвращает `BIND_NOT_REQUIRED` (0),
  `BIND_BOUND` (1) или `BIND_FAILED` (-1). Скрытое поле
  `FileDescriptor.descriptor` и `bindProcessToNetwork` удалены: используется
  публичный `ParcelFileDescriptor.fromFd(fd)`, который создаёт дубликат fd;
  `try-with-resources` закрывает только дубликат, исходный дескриптор остаётся
  во владении Rust. Процесс целиком больше не привязывается, поэтому HTTPS и
  остальные сокеты сохраняют маршрут по умолчанию. Если выбранная сеть
  потеряна в `onLost` до `disconnectWifi()`, callback ещё зарегистрирован и
  `bindSocket` возвращает `BIND_FAILED`, а не `BIND_NOT_REQUIRED`: обход через
  другой интерфейс запрещён и после потери сети.
- `engine.rs`: при `Failed` TCP-попытка завершается временной ошибкой до
  `connect`, а UDP-поиск возвращает `UdpDiscoveryOutcome::BindFailed`, не
  отправляет запрос и логируется отдельно от «хост не найден».
  `NotRequired` (например, Wi-Fi хоста не подключился) по-прежнему разрешает
  обычный маршрут; `Bound` разрешает подключение через выбранную сеть.
- После отмены/остановки задачи сокет закрывается, а его привязка исчезает
  вместе с сокетом; глобальной привязки процесса больше нет.

## Проверки

- `cargo +1.96 fmt --all -- --check` — чисто.
- `cargo +1.96 test --locked --workspace` — 81 unit-тест `trainchat-app`,
  25 интеграционных `two_peers`, 112 тестов `trainchat-core`; все прошли.
  Добавлены `r13_required_wifi_bind_failure_blocks_tcp_without_plain_route`
  (проверяет ошибку до TCP connect и отсутствие входящего соединения) и
  `r13_required_wifi_bind_failure_blocks_udp_discovery` (проверяет отсутствие
  UDP-пакета на локальном приёмнике), а также полный цикл гостя
  `guest_does_not_connect_when_selected_wifi_bind_fails` (успешный
  `connect_wifi`, затем `BindOutcome::Failed`: статус `Reconnecting` и ни
  одного TCP-подключения к локальному слушателю).
- `cargo +1.96 clippy --locked --workspace --all-targets -- -D warnings` — чисто.
- Android Clippy (`cargo +1.96 ndk ... -p trainchat-app -- -D warnings`) для
  `arm64-v8a` и `x86_64` — чисто.
- `gradlew :app:compileDebugJavaWithJavac :app:testDebugUnitTest :app:lintDebug`
  — успешно; lint: 0 ошибок, 8 предупреждений (предупреждение
  `DiscouragedPrivateApi` исчезло).

## Границы

Фактическая маршрутизация уже созданного сокета и освобождение сети после
отмены на реальном Android-стеке остаются проверкой D04/B09. R13.1 (вызовы
каждого моста с потока Slint/Tokio и восстановление после JNI-исключения)
остаётся открытым; R13.2 закрыт на уровне контракта платформы, движка,
Java-моста и host-тестов.
