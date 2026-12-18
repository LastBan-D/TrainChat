# B04 · Жизненный цикл `AppController` с подставными Platform, Store и часами

18.12.2026 · ветка `rust-rewrite` · Rust 1.96 · Android API 31+ / host

## Что изменено

- Новый модуль `crates/trainchat-app/src/controller_core.rs` — чистая модель
  сессии без Slint:
  - `SessionPhase`: `Idle`, `Hosting`, `Joining`, `Connected`, `Restoring`,
    `Left`;
  - `SessionLifecycle` хранит общее с фоновым гейтом поколение
    (`Arc<AtomicU64>`), фазу и флаг закрытого окна;
  - `decide(EventScope)` возвращает `Decision { apply, next_phase, effects,
    skip }`: `Session { epoch }` проверяет поколение и активность,
    `Room { event_room, current_room }` — активность и совпадение комнаты,
    `Global` — только незакрытое окно;
  - `on_peer_joined` переводит сессию в `Connected` и добавляет эффект
    `MarkConnected` только при первом принятом событии; повтор того же
    `PeerJoined` применяется без лишнего перехода; `on_peer_left` возвращает
    исходную фазу (`Hosting`/`Joining`) с эффектом `MarkDisconnected`;
  - `close_window` терминален: `start_host`/`start_join` после него
    возвращают `None`, `begin_restore` не меняет фазу.
- `AppController`:
  - поле `session_epoch` заменено на `lifecycle: RefCell<SessionLifecycle>`;
    `new_session_events` больше не выделяет поколение сам — его выделяют
    `start_host_room`/`start_guest_room` (`start_host`/`start_join`);
  - `stop_session` вызывает `leave()`, `shutdown` — `close_window()` до
    остановки сессии, сброс всех комнат без сессии — `invalidate()`;
  - `restore_last_session` отказывает после закрытия окна, входит в фазу
    `Restoring` и возвращается в `Idle`, если восстановить нечего;
    `start_host_room`/`start_guest_room` не запускают сессию после
    закрытия окна;
  - `handle_event` принимает решение через модель: после `shutdown` события
    не дают эффектов, события без обёртки `Session` (`ImagePrepared`)
    применяются только к активной сессии; `PeerJoined`, `PeerLeft`,
    `JoinRequest`, `JoinRequestClosed`, `MessageUpsert` используют проверку
    активной сессии и комнаты;
  - добавлено поле `clock: Arc<dyn Fn() -> i64 + Send + Sync>` и
    `AppController::now_millis()`; все вызовы `now_millis()` в методах
    контроллера переведены на подставные часы (в проде — системные);
    `build_item` получает `now_millis` параметром (дата-разделитель в
    `MessageItem` тоже считается по подставным часам);
  - из `join_room` выделен `start_guest_room(host, port, psk, host_name,
    host_signing_key, wifi_credentials)`; `restore_guest_session` вызывает его
    напрямую, без чтения полей Slint.
- Тесты (`#[cfg(test)] mod b04` в `lib.rs`, без Slint-окна через
  `slint::Weak::default()`, с `RecordingPlatform`, `Store::open_in_memory()`,
  `SoftwareIdentity` и `AtomicI64`-часами):
  - `b04_connect_a_leave_connect_b_drops_late_a_and_repeats_b_once` —
    запуск A → выход (SavedSession/PendingReply/уведомления/плеер очищены,
    история комнаты сохранена) → запуск B → поздние `PeerJoined`/`Status`/
    `MessageUpsert` поколения A отброшены → `PeerJoined` B применён,
    повтор B не дублирует вызовы Platform/Store → сообщение B уведомляет один
    раз → `shutdown` закрывает приём событий;
  - `b04_disconnect_blocks_events_even_with_matching_room_and_epoch` — после
    выхода прежнее поколение, «текущее» поколение и событие без обёртки не
    меняют состояние и не вызывают платформу;
  - `b04_restore_uses_substituted_clock_and_ttl` — просроченная запись по
    подставным часам не восстанавливается (`Idle`), затем в пределах TTL
    восстанавливаются хост (`Hosting`) и гость (`Joining`, `SavedSession`
    обновляется временем часов);
  - `b04_filters_wrong_room_and_global_events_and_uses_fake_clock_for_date_label` —
    при текущем поколении B события чужой комнаты A (`PeerJoined`, `PeerLeft`,
    `JoinRequest`, `JoinRequestClosed`, `MessageUpsert`, `ImagePrepared`)
    отбрасываются без эффектов; глобальные `Log`/`Toast` применяются до
    `shutdown` и отбрасываются после; `date_label` сообщения совпадает с
    датой по подставным часам;
  - `b04_platform_callbacks_run_without_borrowing_controller_cells` — хук
    внутри `RecordingPlatform` проверяет, что в момент вызовов платформы
    `state` и `lifecycle` не заняты `RefCell`;
  - `b04_with_app_does_not_hold_app_cell_across_callback` — повторный вход
    через `with_app` из callback не упирается в занятый `APP`.
- Unit-тесты модели в `controller_core.rs`: все шесть фаз, отказ по
  устаревшему epoch/чужой комнате, повтор `PeerJoined` без повторного
  `MarkConnected`, `PeerJoined → PeerLeft → PeerJoined` с повторным
  `MarkConnected`, отказ всех областей и запусков после закрытия окна.

## Проверки

- `cargo +1.96 fmt --all -- --check` — чисто.
- `cargo +1.96 test --locked --workspace` — 89 unit-тестов `trainchat-app`
  (81 + 2 модели + 6 контроллера), 25 интеграционных `two_peers`, 112
  `trainchat-core`; все прошли.
- `cargo +1.96 clippy --locked --workspace --all-targets -- -D warnings` —
  чисто.
- Android Clippy (`cargo +1.96 ndk ... -t arm64-v8a -t x86_64 --platform 31
  clippy --locked --lib -p trainchat-app -- -D warnings`) — чисто для обеих
  ABI.

## Границы

- Подставные часы покрывают `now_millis()` (TTL сессии/ответа, границы
  сессии, логи, дата-разделитель сообщений); `Instant::now()` в
  плеере/типинге и `tick()` не менялись.
- Store — реальный SQLite in-memory (`Store::open_in_memory()`), а не
  отдельный трейт; подмена на уровне хранилища остаётся in-memory базой.
- Сценарии с живым Slint-окном (`create_room`/`join_room`, читающие поля UI)
  по-прежнему проверяются на AVD в B02/B09; B04 закрывает логику контроллера
  без UI-бэкенда.
