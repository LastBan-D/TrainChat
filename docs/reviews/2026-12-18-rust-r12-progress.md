# R12 · промежуточная очистка диагностических событий

18.12.2026 · ветка `rust-rewrite` · локальный кодовый проход.

## Инвентаризация и изменение

- Поток Rust: `send_log` → `sanitize_diagnostic_message` → `AppEvent::Log` →
  `AppController::handle_log` → `DiagnosticsLog::add` → `diagnostics_text` →
  `ACTION_SEND`. Адреса и управляющие символы очищаются при входе в поток и
  повторно при записи в кольцевой буфер.
- Статические вызовы app/engine проверены. Удалены SSID, имена комнат,
  участников и фильмов, room/message ID, имена Wi-Fi, host address, произвольные
  тексты Rust/SQLite/Java ошибок и detail удалённого сообщения. Безопасные
  порты, счётчики, смещения/размеры, allowlisted коды и статические категории
  ошибок остаются диагностическими параметрами.
- Android logcat: Keystore сообщает только операцию и класс исключения;
  `ExceptionDescribe()` удалён, так как он печатает Java stack/message в logcat.
  Логи Wi-Fi и MediaStore используют класс исключения, без Throwable.
  Ошибка открытия release URL не включает URL.
- Desktop stderr также больше не печатает текст/имя отправителя, clipboard,
  URL, выбранный путь и raw exception.

## Проверки

- `cargo fmt --all -- --check` — чисто.
- `cargo test --locked --workspace` — 76 app + 24 integration + 112 core,
  все прошли.
- `cargo clippy --locked --workspace --all-targets -- -D warnings` — чисто.
- Java compile: `:app:compileDebugJavaWithJavac` успешен с JDK 21.0.13.1.
- Тесты проверяют error-code allowlist, статические категории ошибок,
  редактирование адреса и newline injection.

## Открыто

Кодовая часть инвентаризации завершена, но R12 остаётся открытой до сквозной
проверки F08.1 на API 31/36: передать разные маркеры для имени, сети, сообщения,
адреса, QR, PSK, пароля и Java exception; сравнить `DiagnosticsLog.entries()`,
текст получателя ACTION_SEND и очищенный logcat; проверить порядок и полезные
категории событий. AVD сейчас разворачиваются.
