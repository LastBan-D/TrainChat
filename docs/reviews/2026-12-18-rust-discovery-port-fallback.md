# R10 · Занятый порт: стабильный UDP-поиск и подтверждённый TCP-порт

18.12.2026 · ветка `rust-rewrite` · R10

## R10.1 · Формат discovery и согласование порта

- **Стабильная точка поиска.** UDP-ответчик хоста слушает `preferred_port`
  (порт из QR/SavedSession), даже когда TCP-слушатель ушёл на эфемерный
  fallback-порт. Раньше UDP привязывался к фактическому TCP-порту и после
  смены порта переставал отвечать на старый адрес.
- **Версия ответа.** `TC2A|2|<nonce>|<name>|<address>|<tcp_port>|<hmac>`,
  `hmac = HMAC-SHA256(PSK, "TC2A|2|<nonce>|<name>|<address>|<tcp_port>")`.
  `<tcp_port>` — фактический TCP-порт слушателя, аутентифицированный тем же
  PSK; порт проверяется на диапазон `1024..=65535`.
- **Совместимость.** Если TCP-порт совпадает с UDP-портом, хост отвечает
  прежним `TC2A|<nonce>|<name>|<address>|<hmac>` (v1): старые клиенты
  продолжают видеть хост на известном порту. Гость принимает и v1 (берёт
  известный ему порт запроса), и v2; версии кроме 2 и ответы с подменённым
  HMAC/адресом/неверным nonce отклоняются. Эталонные пары запрос/ответ и
  неподдерживаемая версия закреплены тестом
  `engine::tests::r10_discovery_format_reference_vectors_v1_v2_and_unsupported_version`.
- **Кандидат ≠ сохранённое состояние.** Ответ discovery меняет только
  локальные `host_address`/`host_port` задачи гостя для повторного connect.
  В `SavedSession` и запись комнаты адрес/порт попадают только после
  успешного рукопожатия и проверки `pinned_host_key` в `guest_connect_once`
  (`persist_confirmed_guest_endpoint` → `SavedSession::update_endpoint`,
  без продления TTL). Неподтверждённый кандидат не сохраняется.
- **Недоступный discovery.** Если ответа нет, гость пишет отдельный лог
  «хост не найден через UDP — адрес и порт не изменены» и продолжает
  попытки со старым адресом/портом; `find_host_by_udp` возвращает `None`
  (тест `r10_unreachable_discovery_returns_none_without_endpoint`).
- **Остановка во время поиска.** UDP-поиск и backoff-сон прерываются
  `shutdown_rx.changed()`; после поиска проверяется флаг остановки, чтобы
  выход не ждал остаток backoff.

## Найденный дефект R09 (исправлен вместе с R10)

Интеграционный тест с `start_host_auto` выявил: `TcpListener` из
`bind_host_listener_with_fallback` создаётся через `std::net::TcpListener` и
остаётся **блокирующим**. `tokio::net::TcpListener::from_std` (в отличие от
пути `start_host`, где вызывается `set_nonblocking(true)`) не переводит сокет
в неблокирующий режим. Первый же `listener.accept()` в `select!` навсегда
занимал worker Tokio, останавливая реактор/таймеры всего runtime: гость не
получал ответ рукопожатия, `JoinSet` не будился. Теперь перед `from_std`
вызывается `set_nonblocking(true)`; ошибка приводит к `HostStartFailed`.

## R10.2 · Проверки

- Действующий `host_restore_on_busy_port_falls_back_and_guest_connects_to_new_port`
  (гость знает новый порт) сохранён без изменений.
- `r10_busy_port_discovery_with_old_port_updates_guest_and_saved_session_twice`:
  гость знает только старый порт P1; хост уходит на fallback P2 → discovery
  сообщает P2, гость подключается, до подтверждения `SavedSession`/комната
  всё ещё с P1, после подтверждения — P2; сообщение доходит. Второе
  восстановление: занят уже P2 → хост на P3, гость (знающий P2 из
  SavedSession) находит P3 через discovery, снова проверяются
  неподтверждённое/подтверждённое состояние и запись P3.
- `r10_guest_stops_promptly_while_waiting_for_discovery`: `stop()` во время
  UDP-поиска завершает гостя быстрее 1 с (без ожидания backoff).
- `session::tests::saved_session_update_endpoint_only_for_confirmed_matching_guest_and_keeps_ttl`:
  обновление только своей гостевой комнаты, валидация адреса/порта, TTL не
  продлевается, хост-сессия не переписывается.
- `engine::tests::r10_discovery_format_reference_vectors_v1_v2_and_unsupported_version`,
  `engine::tests::r10_unreachable_discovery_returns_none_without_endpoint`.

Полный прогон 18.12.2026: `cargo fmt --all -- --check`; `cargo clippy --locked
--workspace --all-targets -- -D warnings`; `cargo test --locked --workspace` —
70 app + 23 integration + 109 core; `python -m tools.check_locales` (62 теста
`tools` — OK). Android/AVD-проверки смены порта (D05/F04) ожидают стенд B.
