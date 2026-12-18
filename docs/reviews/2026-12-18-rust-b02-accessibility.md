# B02 · API 31/36 и доступность Slint

18.12.2026 · ветка `rust-rewrite` · локальные AVD `TC_RUST_API31_20261218` и `TC_RUST_API36_20261218`.

Для обоих AVD установлен debug APK `dev.trainchat.app` версии 3.0.0, данные очищены командой `pm clear dev.trainchat.app`, приложение запущено явно через `TrainChatActivity`. Сняты первый экран и состояние после нажатия Start, открывающего sheet Watch together с действиями Create room и Join. Изображения сохранены рядом с этим отчётом как `artifacts-rust-b02-api31-first.png`, `artifacts-rust-b02-api36-first.png`, `artifacts-rust-b02-api31-after.png`, `artifacts-rust-b02-api36-after.png`.

Скриншоты показывают видимые заголовки и действия. UI Automator `uiautomator dump` снят для обоих состояний на обоих API; XML сохранён как `artifacts-rust-b02-api31-ui.xml`, `...-api36-ui.xml`, `...-api31-after-ui.xml`, `...-api36-after-ui.xml`. Во всех четырёх дампах дерево окна содержит только два generic `android.view.View` для Slint surface. У них пусты `text`, `content-desc` и `resource-id`; кнопки, подписи и поля Slint недоступны тесту по роли и имени. Следовательно, визуальное наличие кнопок не подтверждает доступность для TalkBack/UI Automator.

Открытый дефект: включённая Cargo feature `slint/accessibility` не даёт Android accessibility tree через текущий NativeActivity backend. B02 остаётся открытым. До закрытия требуются проверяемые имена/роли/действия на Android и тестовый debug-only канал чтения состояния, который отсутствует в release. Идентификаторы должны переживать RU/EN переключение; после добавления нужно переснять XML и проверить Home, Create, Join и поле сообщения автоматизированно.

**Обновление 18.12.2026:** дефект закрыт собственным мостом `android_a11y.rs` + `AccessibilityBridge.java` (стабильные `resource-id`, локализуемые подписи, действия через `AccessibilityNodeProvider`) и debug-only каналом `DebugStateBridge`; повторные XML/PNG и проверки — в `docs/reviews/2026-12-18-rust-b02-implementation.md`.
