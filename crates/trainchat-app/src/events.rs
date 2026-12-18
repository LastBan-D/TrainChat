//! События приложения: из сетевого движка и платформенного слоя в UI-поток.

use std::time::{SystemTime, UNIX_EPOCH};

use crate::platform::WifiCredentials;
use trainchat_core::diagnostics::LogLevel;
use trainchat_core::model::ChatMessage;
use trainchat_core::proto::{MediaInfo, Participant};

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ConnectionStatus {
    Idle,
    Starting,
    Waiting,
    Connecting,
    AwaitingApproval,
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
            ConnectionStatus::AwaitingApproval => (
                "Ожидаем подтверждение".into(),
                "Хост должен разрешить вход в комнату".into(),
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

/// R09: единый согласованный результат готовности хоста: один адрес и
/// фактический порт для TCP-слушателя, фильтра подсети, UDP-ответчика,
/// QR-кода и SavedSession. Публикуется только после успешной привязки.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HostReady {
    /// Номер запуска хоста (монотонный); запоздалые события старого запуска
    /// не должны менять состояние нового.
    pub generation: u64,
    /// Адрес для QR/SavedSession (совпадает с адресом привязки слушателя,
    /// если интерфейс определён).
    pub address: String,
    /// Фактический порт слушателя (после fallback при занятом порте).
    pub port: u16,
    pub preferred_port: u16,
    pub used_fallback_port: bool,
    /// Креды локальной точки доступа, если она поднялась до привязки.
    pub wifi: Option<WifiCredentials>,
}

#[derive(Clone, Debug)]
pub enum AppEvent {
    /// Служебная обёртка: событие движка с поколением сессии. Контроллер
    /// отбрасывает такие события, если сессия уже остановлена или заменена.
    Session {
        epoch: u64,
        event: Box<AppEvent>,
    },
    Log {
        level: LogLevel,
        message: String,
    },
    Status(ConnectionStatus),
    PeerJoined {
        id: String,
        name: String,
        room_id: String,
        /// Ключ подписи хоста, полученный в `Welcome` (только для гостя).
        /// Нужен для TOFU-закрепления при первом ручном подключении.
        host_key: Option<Vec<u8>>,
        /// R10: подтверждённые адрес и TCP-порт хоста (только для гостя,
        /// после проверки ключа). Контроллер обновляет UI и комнату, не
        /// доверяя устаревшим полям формы.
        host_address: Option<String>,
        host_port: Option<u16>,
    },
    PeerLeft {
        name: String,
        room_id: String,
    },
    /// Хост получил валидный Hello и спрашивает пользователя, пускать ли гостя.
    JoinRequest {
        id: String,
        name: String,
        room_id: String,
        /// Ключ подписи гостя из проверенного Hello: по нему хост узнаёт
        /// ранее одобренное устройство и может подтвердить вход автоматически.
        key: Vec<u8>,
    },
    /// Запрос на подключение закрыт (решение принято, таймаут или гость ушёл).
    JoinRequestClosed {
        room_id: String,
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
    /// Гость/хост снял свою реакцию: message_id, emoji, sender_id.
    ReactionRemoved(String, String, String),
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
    /// Результат фонового сжатия выбранного фото. `request_id` и `room_id`
    /// позволяют отбросить устаревший результат, если пользователь успел
    /// отменить выбор, уйти из комнаты или выбрать другое фото.
    ImagePrepared {
        request_id: u64,
        room_id: String,
        result: std::result::Result<Vec<u8>, String>,
    },
    Toast(String),
    /// R09: хост готов — адрес/порт/AP согласованы для listener, фильтра,
    /// UDP-ответчика, QR и SavedSession.
    HostReady(HostReady),
    /// R09: запуск хоста не удался до готовности (bind и т.п.).
    HostStartFailed {
        generation: u64,
        error: String,
    },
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
