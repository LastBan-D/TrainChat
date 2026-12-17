# TrainChat 3.0.0 (Rust) — аудит безопасности SEC-01

> Дата: 17.12.2026  
> Ветка: `rust-rewrite` @ `0d44a27` (аудит) → исправления в `fd16914`, `cb4df2c`, `30b06af`  
> Область: `trainchat-core` (crypto/proto/storage), движок `trainchat-app`, JNI и Java-мост  
> Статус: **blockers закрыты; остаточный риск принят владельцем (SEC-01-6/7)**

## Находки и исправления

| ID | Серьёзность | Проблема | Исправление |
|---|---|---|---|
| SEC-01-1 | **High** | `key_proof` в Hello не привязан к сессии: replay Hello доверенного гостя обходил approve хоста. `SessionMaterial::binding()` не использовался. | `hello_proof_payload_with_binding` (домен `hello-binding`), обязательный `binding_proof` в Hello, проверка на хосте; regression-тесты replay (`fd16914`) |
| SEC-01-2 | **High** | При недоступности Keystore ключи тихо писались открытыми файлами (`identity.key`, `attachments.key`). | Fail-closed на Android: файловый fallback не компилируется под Android, `AndroidPlatform::new` возвращает ошибку запуска с причиной; унаследованный открытый at-rest ключ одноразово мигрируется в Keystore-обёртку (`fd16914`) |
| SEC-01-3 | Medium | `open_text` принимал plaintext после установки at-rest ключа (обход AAD/GCM); результат миграции игнорировался. | `set_at_rest_key -> Result` (fail-closed), `at_rest_ready` отказывает plaintext после установки ключа; тест downgrade-инъекции |
| SEC-01-4 | Medium | JNI-исключения не проверялись и не очищались (pending exception на потоке). | Централизованный `with_env`: `exception_check/describe/clear`, fail-closed; юнит-тест логики решения |
| SEC-01-5 | Medium | Хост ретранслировал неподписанный `MediaUpdate` от гостя как «от хоста» (`from_host: true`). | `MediaUpdate` исключён из relay; источник медиа — только хост; интеграционный тест |

## Принятый риск (не блокирует 3.0.0)

- **SEC-01-6 (Low):** нет zeroization долгоживущих секретов (PSK, at-rest ключ)
  в памяти процесса. Требуется дамп процесса/core dump; принимается до 3.1.
- **SEC-01-7 (Low):** автоочистка sensitive clipboard — best-effort (Android 10+
  запрещает фоновое чтение буфера; превью скрывает `EXTRA_IS_SENSITIVE` на API 33+).
  Задокументировано в `docs/rust-rewrite.md`.

## Проверено и корректно

- Nonce: счётчики send/recv раздельные, 4 нуля + BE64, сброс только при новом
  handshake; переполнение `u64::MAX` проверяется.
- Канал fail-closed при любой ошибке AES-GCM; HMAC-теги рукопожатия сравниваются
  constant-time (`verify_truncated_left`).
- Подписи чата/правок/удалений/реакций/ack/reaction-remove/команд плеера
  проверяются с привязкой `sender_id` к аутентифицированному ключу;
  авторство реакции — пара `(sender_id, sender_key)` (исправлено при ревью CHAT-02).
- AAD at-rest: домен/таблица/поле/id; plaintext в файле/WAL после очистки отсутствует
  (тесты `sqlite_files_contain_no_plaintext_markers`).
- `FLAG_SECURE` на экранах кода, `allowBackup=false`, неэкспортируемые Activity
  для reply/QR, пароли Wi-Fi не попадают в логи и `Debug` (`WifiCredentials` редактирован).

## Остаётся проверить на устройстве (TEST-02/06)

- Инвалидация Keystore на реальных OEM-прошивках (fallback теперь fail-closed —
  поведение при отказе нужно подтвердить smoke-тестом).
- JNI-исключения на живом процессе (round-trip Java → Rust → Java).
- Hotspot/UDP/bindSocket на targetSdk 36 (hidden API заменён на публичный
  `bindProcessToNetwork`; на железе не валидировано).
