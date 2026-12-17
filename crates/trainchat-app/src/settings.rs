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
            device_name: String::new(),
            dark_theme: false,
            pause_in_background: true,
            audio_offset_ms: 0,
            show_text_in_notifications: false,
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
        // Подставляем имя устройства с платформы для новых установок и для
        // старых сохранений с заглушкой «Устройство».
        let saved_name = settings.device_name.trim();
        if saved_name.is_empty() || saved_name == "Устройство" {
            let fallback: String = default_name.trim().chars().take(32).collect();
            settings.device_name = if fallback.is_empty() {
                "Устройство".into()
            } else {
                fallback
            };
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn device_name_defaults_to_platform_name() {
        let store = Store::open_in_memory().unwrap();
        let settings = AppSettings::load(&store, "Pixel 9");
        assert_eq!(settings.device_name, "Pixel 9");

        // Старые сохранения с заглушкой «Устройство» тоже заменяются.
        let stale = AppSettings {
            device_name: "Устройство".into(),
            ..Default::default()
        };
        stale.save(&store);
        assert_eq!(AppSettings::load(&store, "Pixel 9").device_name, "Pixel 9");

        let custom = AppSettings {
            device_name: "Гостиная".into(),
            ..Default::default()
        };
        custom.save(&store);
        assert_eq!(AppSettings::load(&store, "Pixel 9").device_name, "Гостиная");
    }

    #[test]
    fn notifications_hide_text_by_default() {
        assert!(!AppSettings::default().show_text_in_notifications);
    }
}
