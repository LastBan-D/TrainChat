# R08 · Переходы состояния: разрыв, выход и сброс комнат

18.12.2026 · ветка `rust-rewrite` · R07 (`3a85133`) + R06 (`3f27c84`) + R08

Цель: различать временный разрыв связи, явный выход/отключение и сброс
комнат, не смешивая удаление истории сообщений с отзывом доверия гостей.

## R08.1 · Таблица переходов

| Событие | `SavedSession` (`last_session_v1`) | `PendingReply` (`pending_reply_v1` + RAM) | Доверие гостей (`trusted_guests_v1:<room>`) | Комнаты / история сообщений | Кэши и активные операции | Уведомления и действия |
|---|---|---|---|---|---|---|
| **Временный разрыв** (TCP/сеть, `Reconnecting`, `PeerLeft`) | сохраняется | сохраняется (RAM + диск, доставляется на следующем `PeerJoined` для той же комнаты в пределах TTL) | сохраняется | сохраняются | сохраняются; события старой сессии отбрасываются по `session_epoch` | уведомление остаётся; ack/ответ ждут соединения |
| **Явное «Отключиться»** (`disconnect()`) | очищается (`SavedSession::clear`) | очищается в RAM и на диске (`PendingReply::clear`) | **сохраняется** | комнаты и история **сохраняются** | `stop_session()` инвалидирует epoch/плеер; `clear_chat_state()` инвалидирует декодирование/сжатие фото | `cancel_chat_notification()`; действие уведомления больше не найдёт ответа |
| **Явный выход с корневого экрана** (`Back` → `exit_app`) | очищается | очищается в RAM и на диске | сохраняется | сохраняются | как при отключении | `cancel_chat_notification()` |
| **Очистить историю сообщений** (`clear_messages`) | сохраняется | сохраняется | **сохраняется** | удаляются только сообщения, вложения и реакции (одна транзакция R06); комнаты остаются | `clear_chat_state()` до UI: поздние ack игнорируются (карта сообщений пуста), декодирование/сжатие фото инвалидируются | не трогаются |
| **Очистить историю комнат** (`clear_rooms` — сброс) | удаляется в транзакции R06 | удаляется в транзакции R06 + RAM | удаляется в транзакции R06 (`trusted_guests_v1:*`) | удаляются комнаты, сообщения, реакции, вложения | при активной сессии `stop_session()`, иначе `session_epoch++`; `clear_chat_state()` и `reset_room_ui()` **до** обновления UI; `screen → Home` при активной/комнатной вкладке | `cancel_chat_notification()` сбрасывает `CHAT_HISTORY` и действие |
| **Повторный старт после сброса** | `SavedSession::load` → `None` — комната не восстанавливается | `PendingReply::load_checked` → `Missing`; старый Intent не находит привязки и отклоняется | ключей нет | комнат нет | — | старый Intent: «Нет активной комнаты — ответ не отправлен»; текст никуда не уходит |
| **Повторный старт после явного выхода** | `None` | `None` | сохраняется | история и комнаты на месте | — | — |
| **Повторный старт после разрыва/смерти процесса** | загружается (TTL 24 ч) | загружается с диска (`decide_pending_reply`: RAM пуста → диск → комната/TTL/привязка); отправка с исходным `message_id` | сохраняется | сохраняются | — | ответ уходит после `PeerJoined`; запись очищается только после подтверждения этого `action_id` |

### Инвалидирование до обновления UI

- `clear_chat_state()` увеличивает `image_decode_seq` и `image_request_seq` и
  очищает `pending_image_decodes`/`images_in_flight`; запоздалый результат
  декодирования фото сверяет `(seq, room_id)` и отбрасывается.
- Сброс/выход увеличивают `session_epoch` и останавливают сессию, поэтому
  поздние `AppEvent`, включая `Ack`, от старой сессии отбрасываются; после
  очистки карты сообщений `handle_ack` также не находит id.
- При `Err` транзакции `clear_rooms`/`clear_messages` (откат R06) UI, RAM,
  уведомления и тост успеха не трогаются — показывается только сообщение об
  ошибке.
- `CleanupPending` (commit прошёл, WAL/VACUUM не завершился) — данные уже
  удалены; UI обновляется, показывается предупреждение и повтор очистки в
  `tick()` (R06).

## R08.2 · Проверки

- `storage::tests::clear_rooms_reset_removes_binding_settings_and_keeps_unrelated`:
  сброс в одной транзакции удаляет комнаты, историю, `pending_reply_v1`,
  `last_session_v1`, `trusted_guests_v1:*`; несовпадающий префикс
  (`trusted_guests_v1x:keep`), язык/device_id и медиатека сохраняются.
- `storage::tests::clear_rooms_rollback_restores_rooms_and_history`: триггер
  `BEFORE DELETE ON rooms` прерывает сброс → `Err`; после повторного открытия
  живы комнаты, сообщения, вложения, а также `pending_reply_v1`,
  `last_session_v1`, `trusted_guests_v1:*` и несвязанные настройки (откат всей
  транзакции R06, ложного успеха нет).
- `storage::tests::clear_messages_keeps_trust_session_and_pending_reply`:
  удаление истории сообщений не отзывает доверие и не стирает сохранённую
  сессию/ожидающий ответ.
- `tests::r08_reset_clears_saved_session_pending_reply_and_trust_before_old_action`:
  после `clear_rooms` и «перезапуска» `SavedSession::load` и
  `PendingReply::load` возвращают `None`, `PendingReply::load_checked` —
  `Missing`, `decide_pending_reply` — `None` (старый Intent ничего не шлёт).
- `tests::r08_explicit_exit_keeps_history_and_trust_but_clears_pending_reply`:
  явный выход очищает `PendingReply` и `SavedSession`, но сохраняет историю,
  комнаты и доверие.
- `tests::r07_clear_after_confirmation_only_clears_confirmed_action`:
  подтверждение старого действия не стирает более новый ответ.

Полный прогон на момент коммита: `cargo test --locked --workspace` — 62 app +
21 integration + 109 core; `cargo clippy --locked --workspace --all-targets --
-D warnings` и `cargo fmt --all -- --check` чистые; Python tools — 62/62,
локали — 284 пары Rust/181 ключ Slint.
