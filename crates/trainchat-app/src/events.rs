//! События приложения: из сетевого движка и платформенного слоя в UI-поток.

use std::time::{SystemTime, UNIX_EPOCH};

use trainchat_core::diagnostics::LogLevel;
use trainchat_core::model::ChatMessage;
use trainchat_core::proto::{MediaInfo, Participant};

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ConnectionStatus {
    Idle,
    Starting,
    Waiting,
    Connecting,
    Connected,
    Reconnecting,
    Error(String),
}

impl ConnectionStatus {
    /// (заголовок, подробность, kind: 0 нейтрально, 1 занято, 2 ожидание, 3 успех, 4 ошибка)
    pub fn view(&self) -> (String, String, i32) {
        match self {
            ConnectionStatus::Idle => (
                "Не подключено".into(),
                "Создайте комнату или присоединитесь".into(),
                0,
            ),
            ConnectionStatus::Starting => (
                "Открываем комнату".into(),
                "Готовим локальное соединение".into(),
                1,
            ),
            ConnectionStatus::Waiting => (
                "Комната открыта".into(),
                "Ждём гостя — покажите QR-код".into(),
                2,
            ),
            ConnectionStatus::Connecting => (
                "Подключаемся".into(),
                "Открываем локальное соединение".into(),
                1,
            ),
            ConnectionStatus::Connected => ("Подключено".into(), "Можно смотреть фильм".into(), 3),
            ConnectionStatus::Reconnecting => (
                "Восстанавливаем связь".into(),
                "Соединение пропало, пытаемся вернуться".into(),
                2,
            ),
            ConnectionStatus::Error(message) => (
                "Ошибка подключения".into(),
                if message.trim().is_empty() {
                    "Проверьте QR-код и повторите".into()
                } else {
                    message.clone()
                },
                4,
            ),
        }
    }
}

#[derive(Clone, Debug)]
pub enum AppEvent {
    Log {
        level: LogLevel,
        message: String,
    },
    Status(ConnectionStatus),
    PeerJoined {
        id: String,
        name: String,
    },
    PeerLeft {
        name: String,
    },
    Participants(Vec<Participant>),
    MessageUpsert {
        message: ChatMessage,
    },
    MessageEdited {
        id: String,
        text: String,
        edited_at_millis: i64,
    },
    MessageDeleted {
        id: String,
    },
    ReactionAdded {
        id: String,
        emoji: String,
    },
    Ack {
        ids: Vec<String>,
        read: bool,
    },
    Typing {
        active: bool,
        name: Option<String>,
    },
    MediaChanged {
        media: Option<MediaInfo>,
        from_host: bool,
    },
    SyncInfo {
        offset_ms: Option<i64>,
        playing: Option<bool>,
        samples: usize,
    },
    Toast(String),
}

pub fn now_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub fn now_nanos() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos().min(i64::MAX as u128) as i64)
        .unwrap_or(0)
}
