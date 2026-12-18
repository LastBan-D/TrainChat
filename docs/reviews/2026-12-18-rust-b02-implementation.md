# B02 / B02.1 / B02.2 · Доступность Slint на Android и debug-only канал состояния

18.12.2026 · ветка `rust-rewrite`. Закрывает открытый дефект из
`docs/reviews/2026-12-18-rust-b02-accessibility.md`: раньше UI Automator видел
только два generic `android.view.View` без текста, роли и `resource-id`.

## Причина и выбранное решение

- В Slint 1.19.1 Android-бэкенд (`i-slint-backend-android-activity`) не
  реализует accessibility: `slint/accessibility` включает AccessKit только у
  winit-бэкенда. Актуальная версия на crates.io — та же 1.19.1; поддержка
  Android в апстриме находится в открытом PR `#14976` (AccessKit через
  `accesskit_android`), а публичный бэкпорт серии на 1.19.1 требует vendoring
  или форка нескольких крейтов Slint.
- Реализован собственный мост без форка Slint:
  - `crates/trainchat-app/src/android_a11y.rs` (только Android) на потоке
    событий Slint обходит дерево `ItemRc` через публичные API
    `i-slint-core = "=1.19.1"` (`WindowInner::from_pub`, `ItemRc`,
    `accessible_descendents`, `accessible_string_property`,
    `supported_accessibility_actions`, `accessible_action`, попапы окна) и
    раз в 150 мс публикует JSON-снимок;
  - `android/app/src/main/java/dev/trainchat/app/AccessibilityBridge.java`
    добавляет в Activity прозрачное для касаний хост-представление и отдаёт
    снимок как виртуальное дерево `AccessibilityNodeProvider`;
  - стабильный `resource-id` = `dev.trainchat.app:id/<accessible-id>`
    (не зависит от локали), `content-desc` = `accessible-label` (локализуется
    через штатный `.po`), роль → Android-класс (`Button`, `EditText`,
    `TextView`, `Switch`, `SeekBar`, …), действия (`click`, `focus`,
    `setText`, `increment`/`decrement`, `expand`) выполняются в очереди
    событий Slint через `slint::invoke_from_event_loop`.
- В `app.slint` добавлены `accessible-role`/`accessible-id`/`accessible-label`/
  `accessible-enabled`/`accessible-checked`/`accessible-action-*`:
  - `TcButton`, `TcTextButton`, `TcIconButton` (с `a11y-id` и `label`);
  - `TcOutlinedField` → `TextInput` с подписью-плейсхолдером и id;
  - `TcSlider` (min/max/value/шаг, increment/decrement), `TcSwitch`,
    `TcSettingRow`;
  - кнопка отправки сообщения, нижняя навигация (с `selected`), кнопки
    Back/диалогов/листалок;
  - декоративные внутренние `Text` внутри кнопок/полей/навигации получили
    `accessible-role: none`, чтобы не дублировать узлы.
- Новые строки добавлены в `ui/i18n/en/LC_MESSAGES/trainchat-app.po`
  (`tools/check_locales.py` — OK, 192 ключа Slint / 279 Rust `tr!`).

## B02.2 · Debug-only канал чтения состояния

- `android/app/src/debug/java/dev/trainchat/app/DebugStateBridge.java` —
  класс только debug-набора исходников; нативный метод `readState()`.
- `crates/trainchat-app/src/debug_state.rs` компилируется только при
  `#[cfg(all(target_os = "android", debug_assertions))]`: раз в 250 мс снимает
  JSON состояния контроллера на потоке Slint, держит последний снимок в
  памяти и пишет его в приватный файл `files/debug-state.json`.
- Только чтение, без команд изменения; никаких новых Activity/Service/
  Receiver/Provider и `exported`-компонентов в манифесте нет. Снаружи
  доступен только `adb shell run-as dev.trainchat.app cat files/debug-state.json`
  отладочной сборки (или instrumentation-тесту в том же процессе).
- Поля снимка: `screen`, `phase`, `role`, `room_id`, `connected`,
  `has_session`, `messages`, `english` (без текстов сообщений, ключей и имён).
- Release: Rust-символ `Java_dev_trainchat_app_DebugStateBridge_readState` и
  строка `debug-state.json` в release-библиотеке отсутствуют; в
  release-классах `javac` нет `DebugStateBridge.class`. Список компонентов
  merged-манифеста debug и release идентичен (9 компонентов, ни один
  debug-only не экспортирован).

## Исправления по ревью

Первая версия моста прошла ревью (`reviewer`), блокирующие замечания исправлены:

- **JNI local references**: все вызовы Rust→Java в `android_a11y.rs` идут через
  `with_env` (`attach_current_thread_permanently` + `with_local_frame(16)` +
  `clear_pending_exception`), `GlobalRef` создаётся внутри кадра; блокировка
  `SNAPSHOT` отпускается до `notifyTreeChanged`.
- **Жизненный цикл Activity**: `sHostView` — `volatile`; `install` заменяет
  прежний хост, `uninstall(activity)` вызывается из `TrainChatActivity.onDestroy`
  и снимает только хост этой Activity. Проверено на AVD: Home → системный
  «Назад» (PID процесса не изменился) → повторный запуск → `home_start` снова в
  дереве.
- **Гонка старта**: если Java-хост ещё не создан (он появляется в `onCreate`
  после `super.onCreate`, который уже запускает Rust-поток), `install`
  повторяет попытку каждые 50 мс (до 100 попыток), а не отключает мост навсегда.
- **Виртуальные id**: мёртвые компоненты удаляются до назначения id, их id
  возвращаются в пул; при исчерпании пула/индекса > 16 бит узел пропускается
  (fail closed), без насыщения и совпадающих id; попадание в кэш `ItemTree`
  проверяет, что `ItemTreeWeak` ещё поднимается; `item_rc_for_node_id` принимает
  только id из множества `valid_node_ids` последнего снимка, поэтому устаревший
  id (в том числе после переиспользования id компонента) отклоняется до
  создания `ItemRc`. Добавлены unit-тесты
  `component_ids_are_bounded_and_recycled`, `node_index_must_fit_into_id_bits`.
- **Действия**: Rust `action_allowed` проверяет `enabled` и то же условие
  поддержки действия, что и при построении снимка; Java `performAction`
  отклоняет неизвестный id, `enabled=false` и действие, отсутствующее в
  `actions` узла. `TrainChatAccessibilityTest` дополнительно проверяет, что
  disabled `chat_send` возвращает `false` на `ACTION_CLICK`.
- Дополнительно: Java кэширует разобранный JSON и индекс `id → node`;
  `CheckBox` → `android.widget.CheckBox`; `debug_state.rs` пишет файл
  атомарно (`.tmp` + `rename`); `focused_node` возвращает `0` без фокуса,
  `findFocus` выставляет `focused=true`; `finally` теста best-effort отключает
  сохранённую сессию при падении до штатной уборки.
- `visible` в снимке для части видимых Slint-обёрток равен `false`
  (`ItemRc::is_visible()` проверяет пересечение clip/geometry), поэтому
  отклонение действий по `visible=false` не включено; фильтрация скрытых
  поддеревьев остаётся отдельной задачей.

## Проверка

Автоматика:

- `cargo +1.96 fmt --all -- --check`;
- `cargo +1.96 test --locked --workspace` — 90 unit `trainchat-app`
  (включая новый `b04_debug_state_json_reflects_screen_phase_and_session`),
  25 интеграционных `two_peers`, 112 `trainchat-core`;
- `cargo +1.96 clippy --locked --workspace --all-targets -- -D warnings`;
- Android Clippy: `cargo +1.96 ndk ... clippy --locked --lib -p trainchat-app -- -D warnings`
  для `arm64-v8a`/`x86_64` (debug) и `x86_64 --release`;
- `python -m unittest discover -s tools` — 71 тест;
  `tools/check_locales.py`, `tools/check_slint_callbacks.py` — OK;
- `python tools/check_locales.py`: 192/279; `check_slint_callbacks.py`: 56
  callback-ов зарегистрированы по одному разу.

Instrumentation на AVD (`scripts/build-android.sh debug`, затем
`am instrument -w dev.trainchat.app.test/androidx.test.runner.AndroidJUnitRunner`):

| AVD | API / страницы | Тесты | Результат |
|---|---:|---:|---|
| `emulator-5560` (`TC_RUST_API31_20261218`) | 31 / 4 KB | 5 (`TrainChatActivityLaunchTest` ×4 + `TrainChatAccessibilityTest`) | 5/5 OK |
| `emulator-5556` (`TC_RUST_API36_20261218`) | 36 / 4 KB | 5 | 5/5 OK |
| `emulator-5558` (`TC_RUST_API36_16K_20261218`) | 36 / 16 KB | 5 | 5/5 OK |

`TrainChatAccessibilityTest` без координатных нажатий проходит по дереву
доступности: Home (`home_start`) → sheet (`sheet_create_room`) → Create
(`create_join`) → Join (`join_toggle_methods`, `join_code` = `EditText`) →
Create (`back`, `create_room`) → открытая комната (`create_close_room`, состояние
`phase=Hosting`, `role=host`, `has_session=true`) → чат (`chat_message` =
`EditText`, `chat_send` disabled при пустом поле) → отключение
(`chat_disconnect`, `dialog_confirm`, `has_session=false`). Все переходы
выполнены через `AccessibilityNodeInfo.performAction(ACTION_CLICK)`, а не через
`input tap`. Тест проходит повторно на том же AVD без `pm clear`; после
исправлений по ревью — на всех трёх AVD (API 31, API 36, API 36 16 KB), а также
два прогона подряд на `emulator-5556`.

UI Automator (`uiautomator dump`, новые артефакты в `docs/reviews/`):

- `artifacts-rust-b02-api31-home-ui.xml`, `artifacts-rust-b02-api31-home.png`;
- `artifacts-rust-b02-api36-home-ui.xml`, `artifacts-rust-b02-api36-home.png`;
- `artifacts-rust-b02-api36-sheet-ui.xml`, `...-create-ui.xml`,
  `...-join-ui.xml`, `...-join-advanced-ui.xml`, `...-chat-ui.xml`;
- `artifacts-rust-b02-api36-home-ru-ui.xml` — после переключения языка на
  русский: те же `resource-id` (`home_start`, `nav_home`, `nav_library`,
  `nav_rooms`, `nav_settings`), подписи `content-desc` на русском
  («Начать», «Главная», …); в английской версии — `Start`, `Home`, …;
- `artifacts-rust-b02-release-check.txt` — выдержка проверок release/debug
  символов и классов.

Примеры из XML (API 36, английская локаль):

```text
Button  rid=dev.trainchat.app:id/home_start desc=Start click=true [95,483][389,588]
Button  rid=dev.trainchat.app:id/sheet_create_room desc=Create room click=true
Button  rid=dev.trainchat.app:id/create_join desc=Join click=true
Button  rid=dev.trainchat.app:id/join_toggle_methods desc=Other connection methods click=true
EditText rid=dev.trainchat.app:id/join_code desc=Room code click=true
EditText rid=dev.trainchat.app:id/chat_message desc=Message click=true
Button  rid=dev.trainchat.app:id/chat_send desc=Send message click=false en=false
```

Debug-состояние (пример на открытой комнате в чате):

```json
{"connected":false,"english":true,"has_session":true,"messages":0,"phase":"Hosting","role":"host","room_id":"97944f7d","screen":"chat"}
```

## Границы

- Полный release-APK локально не собирался: `packageRelease` требует
  `keystore.properties` (fail-closed проверка в `build.gradle.kts`). Проверены
  отдельно release-библиотека Rust (`cargo ndk ... --release`) и
  release-компиляция Java (`:app:compileReleaseJavaWithJavac`), а также
  merged-манифесты debug/release.
- В собственном провайдере не реализованы диапазонные `RangeInfo` для
  слайдеров, текстовые `TextRun`-узлы и выделение текста; для B02 нужны роль,
  подпись, id, состояние и действия click/focus/setText/scroll/expand.
- События hover для touch exploration TalkBack приходят в нативную очередь
  ввода NativeActivity и без хука в Android-бэкенде Slint (он есть в
  апстримном PR `#14976`) до нашего представления не доходят: программный
  обход дерева, `ACTION_CLICK` и `ACTION_FOCUS` работают, но ручной проход
  TalkBack с исследованием касанием остаётся в объёме F07.
