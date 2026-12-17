//! Настройки приложения (хранятся в таблице settings SQLite одной JSON-строкой).

use serde::{Deserialize, Serialize};
use trainchat_core::storage::Store;

pub const SETTINGS_KEY: &str = "app_settings_v1";

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default)]
pub struct AppSettings {
    pub device_name: String,
    pub dark_theme: bool,
    pub pause_in_background: bool,
    pub audio_offset_ms: i64,
    pub show_text_in_notifications: bool,
    pub keep_screen_on_in_player: bool,
    pub power_saving: bool,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            device_name: "Устройство".into(),
            dark_theme: false,
            pause_in_background: true,
            audio_offset_ms: 0,
            show_text_in_notifications: true,
            keep_screen_on_in_player: true,
            power_saving: false,
        }
    }
}

impl AppSettings {
    pub fn load(store: &Store, default_name: &str) -> Self {
        let mut settings = store
            .setting(SETTINGS_KEY)
            .ok()
            .flatten()
            .and_then(|raw| serde_json::from_str::<AppSettings>(&raw).ok())
            .unwrap_or_default();
        if settings.device_name.trim().is_empty() {
            settings.device_name = default_name.chars().take(32).collect();
        }
        if settings.device_name.trim().is_empty() {
            settings.device_name = "Устройство".into();
        }
        settings.pause_in_background = true_or(settings.pause_in_background);
        settings.audio_offset_ms = settings.audio_offset_ms.clamp(-1000, 1000);
        settings
    }

    pub fn save(&self, store: &Store) {
        if let Ok(raw) = serde_json::to_string(self) {
            let _ = store.set_setting(SETTINGS_KEY, &raw);
        }
    }
}

fn true_or(value: bool) -> bool {
    value
}
