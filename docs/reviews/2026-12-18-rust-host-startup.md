# R09 · Согласованный запуск хоста: AP → адрес → bind → HostReady

18.12.2026 · ветка `rust-rewrite` · R09

## R09.1 · Состояния запуска и отмены

Каждый запуск хоста получает монотонный номер `generation` (глобальный
`NEXT_HOST_GENERATION`), который хранится в `SessionHandle::generation()`.
События готовности/ошибки содержат этот номер; контроллер применяет их только
к текущей сессии.

| Состояние | Что происходит | Что опубликовано |
|---|---|---|
| **Ожидание сети / запуск AP** (`start_host_auto` → `spawn_blocking(start_hotspot_for(generation))`) | блокирующий запуск `LocalOnlyHotspot` для своего поколения; при отказе — лог и продолжение в общей сети | `bound_port = None`, `bound_addr = None`, QR/адрес/порт/SavedSession ещё не созданы; статус `Connecting` |
| **Выбор интерфейса и привязка** (после ответа AP) | `host_bind_address()` (AP при активном hotspot, иначе Wi-Fi/Ethernet) → `bind_host_listener_at`: bind на выбранный адрес, при `AddrInUse` fallback порта `:0`, при ошибке адреса — `0.0.0.0`; при отмене TCP закрывается (`drop`), `stop_hotspot_for(generation)` | до успешного bind ничего; при ошибке `bind` — `AppEvent::HostStartFailed { generation, error }` |
| **Готовность** | единый `HostReady { generation, address, port, preferred_port, used_fallback_port, wifi }`: `address` = IP привязанного слушателя (или адрес интерфейса при `0.0.0.0`), `port` = фактический порт; от него же считаются `RoomFilter` и UDP-ответчик; `bound_port`/`bound_addr` заполнены | `HostReady` → контроллер строит QR (`host_ready_artifacts`), запись комнаты, `SavedSession` и FGS-уведомление из одних и тех же `address/port/wifi`; статус `Waiting` |
| **Остановка** (до или после готовности) | `stop()` ставит `shutdown=true`; до готовности: после возврата блокирующего AP `stop_hotspot_for(generation)` и выход без bind/`HostReady`; после готовности: `discovery_task.abort()`, listener закрывается при завершении задачи, `stop_hotspot_for(generation)` | события остановленной сессии отбрасываются по `session_epoch`; `HostReady` не публикуется |

Защита от запоздалых запусков:

- `Platform::start_hotspot_for(generation)` / `stop_hotspot_for(generation)`:
  `AndroidPlatform` хранит `hotspot_owner: Mutex<Option<u64>>` и освобождает
  reservation только если владелец совпадает с переданным поколением;
  запоздалый `stop` старой сессии не гасит новую сеть.
- `HostReady`/`HostStartFailed` проверяют `generation == session.generation()`;
  события старого поколения игнорируются.
- Занятый порт: fallback на эфемерный порт фиксируется в `HostReady.port`,
  `SessionHandle::bound_port()/bound_addr()`, QR-коде, `SavedSession` и
  UDP-ответчике одновременно.

## R09.2 · Проверки (подставная платформа `R09Platform`)

- `engine::tests::r09_auto_host_waits_for_hotspot_ap_and_publishes_one_ready_result`:
  платформа сначала даёт `wlan0` `127.0.0.1/8`, после `start_hotspot_for`
  появляется AP `127.0.0.2/8`; `HostReady.address = 127.0.0.2`, порт совпадает
  с `listener.local_addr` (`SessionHandle::bound_addr`), SSID с пробелами
  сохранён, `PairingPayload::decode(QR)` даёт тот же адрес/порт/SSID/пароль,
  `SavedSession`/`RoomSummary` — те же адрес и порт, UDP `TC2Q → TC2A` приходит
  с `127.0.0.2` на том же порту.
- `engine::tests::r09_hotspot_failure_falls_back_to_shared_network_consistently`:
  отказ AP → `wifi = None`, адрес `127.0.0.1`, тот же порт в listener/QR/
  SavedSession/discovery.
- `engine::tests::r09_busy_port_fallback_updates_ready_qr_session_and_discovery`:
  занятый предпочитаемый порт → `used_fallback_port = true`, фактический порт
  в listener/QR/SavedSession/discovery совпадает и отличается от занятого.
- `engine::tests::r09_cancel_during_hotspot_start_releases_own_reservation_and_never_publishes`:
  отмена во время блокирующего запуска AP → `bound_port/addr` остаются `None`,
  reservation этого поколения закрыт один раз, `HostReady` не публикуется.
- `engine::tests::r09_late_old_generation_hotspot_callback_does_not_stop_new_session`:
  запоздалый callback AP старого поколения после старта нового хоста не
  отбирает владение и не останавливает новую сеть/слушатель; старого
  `HostReady` нет.

Полный прогон: `cargo test --locked --workspace` — 67 app + 21 integration +
109 core; `cargo clippy --locked --workspace --all-targets -- -D warnings` и
`cargo fmt --all -- --check` чистые; Android Clippy для `aarch64-linux-android`
(после изменений `android.rs`).
