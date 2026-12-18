//! B02.2: debug-only канал наблюдения за тестовым состоянием.
//!
//! Только чтение: раз в 250 мс на потоке Slint снимается JSON-снимок
//! состояния контроллера, кладётся в статический слот (для JNI-метода
//! `DebugStateBridge.readState`) и зеркалируется в приватный файл
//! `files/debug-state.json` (доступен только `run-as` отладочной сборки).
//! В release модуль не компилируется (`debug_assertions` = false), а
//! Java-класс отсутствует в APK.

use std::cell::RefCell;
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

use slint::{Timer, TimerMode};

static SNAPSHOT: OnceLock<Mutex<String>> = OnceLock::new();

thread_local! {
    static TIMER: RefCell<Option<Timer>> = const { RefCell::new(None) };
}

fn slot() -> &'static Mutex<String> {
    SNAPSHOT.get_or_init(|| Mutex::new(String::new()))
}

/// Последний снимок состояния (читается из JNI на любом потоке).
pub(crate) fn snapshot() -> String {
    slot()
        .lock()
        .unwrap_or_else(|poison| poison.into_inner())
        .clone()
}

/// Запускает периодическое обновление снимка на потоке событий Slint.
pub(crate) fn start(data_dir: &std::path::Path, weak_ui: slint::Weak<crate::AppWindow>) {
    let path = data_dir.join("debug-state.json");
    let tmp_path = data_dir.join("debug-state.json.tmp");
    let mut last = String::new();
    let timer = Timer::default();
    timer.start(TimerMode::Repeated, Duration::from_millis(250), move || {
        if weak_ui.upgrade().is_none() {
            return;
        }
        let json = crate::with_app(|app| app.debug_state_json()).unwrap_or_default();
        if json.is_empty() || json == last {
            return;
        }
        *slot().lock().unwrap_or_else(|poison| poison.into_inner()) = json.clone();
        // Атомарная замена: читатель (`run-as ... cat files/debug-state.json`)
        // не должен увидеть частично записанный файл.
        let written = std::fs::write(&tmp_path, json.as_bytes())
            .and_then(|()| std::fs::rename(&tmp_path, &path))
            .is_ok();
        if written {
            last = json;
        }
    });
    TIMER.with(|cell| {
        *cell.borrow_mut() = Some(timer);
    });
}
