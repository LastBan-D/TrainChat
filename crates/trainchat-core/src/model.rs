//! Модели предметной области, общие для хранилища, чата и UI.

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Role {
    Host,
    Guest,
}

impl Role {
    pub fn as_str(self) -> &'static str {
        match self {
            Role::Host => "host",
            Role::Guest => "guest",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        match value {
            "host" => Some(Role::Host),
            "guest" => Some(Role::Guest),
            _ => None,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MessageStatus {
    Sending,
    Sent,
    Delivered,
    Read,
    Failed,
}

impl MessageStatus {
    pub fn as_str(self) -> &'static str {
        match self {
            MessageStatus::Sending => "sending",
            MessageStatus::Sent => "sent",
            MessageStatus::Delivered => "delivered",
            MessageStatus::Read => "read",
            MessageStatus::Failed => "failed",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        match value {
            "sending" => Some(MessageStatus::Sending),
            "sent" => Some(MessageStatus::Sent),
            "delivered" => Some(MessageStatus::Delivered),
            "read" => Some(MessageStatus::Read),
            "failed" => Some(MessageStatus::Failed),
            _ => None,
        }
    }
}

/// Сообщение чата. Вложения хранятся бинарно (`image`), без base64.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct ChatMessage {
    pub id: String,
    pub room_id: String,
    pub text: String,
    pub sent_at_millis: i64,
    pub is_mine: bool,
    pub status: MessageStatus,
    pub reply_to: Option<String>,
    pub image: Option<Vec<u8>>,
    pub sender_id: Option<String>,
    pub sender_name: Option<String>,
    pub sender_key: Option<Vec<u8>>,
    pub is_system: bool,
    pub reactions: BTreeMap<String, u32>,
    pub edited_at_millis: Option<i64>,
    pub deleted: bool,
}

impl ChatMessage {
    pub fn new_text(
        id: impl Into<String>,
        room_id: impl Into<String>,
        text: impl Into<String>,
        sent_at_millis: i64,
        is_mine: bool,
    ) -> Self {
        Self {
            id: id.into(),
            room_id: room_id.into(),
            text: text.into(),
            sent_at_millis,
            is_mine,
            status: if is_mine {
                MessageStatus::Sending
            } else {
                MessageStatus::Sent
            },
            reply_to: None,
            image: None,
            sender_id: None,
            sender_name: None,
            sender_key: None,
            is_system: false,
            reactions: BTreeMap::new(),
            edited_at_millis: None,
            deleted: false,
        }
    }
}

/// Комната в списке недавних.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct RoomSummary {
    pub id: String,
    pub name: String,
    pub role: Role,
    pub psk: Option<Vec<u8>>,
    pub last_connected_at_millis: i64,
    /// Адрес хоста (для гостя — чтобы переподключиться из списка недавних).
    #[serde(default)]
    pub host_address: Option<String>,
    /// Порт комнаты (по умолчанию 8988).
    #[serde(default = "default_room_port")]
    pub port: u16,
    /// Закреплённый ключ подписи хоста (из QR-кода) для повторных подключений.
    #[serde(default)]
    pub host_signing_key: Option<Vec<u8>>,
}

fn default_room_port() -> u16 {
    8988
}

/// Метка времени последнего изменения истории комнаты для инкрементальной
/// досылки в UI и бэкапа.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct HistoryCursor {
    pub revision: u64,
}

/// Фильм в медиатеке.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Movie {
    pub id: String,
    pub name: String,
    pub path: String,
    pub size_bytes: Option<i64>,
    pub duration_ms: Option<i64>,
    pub sha256: Option<String>,
    pub added_at_millis: i64,
    pub last_played_at_millis: Option<i64>,
    pub played: bool,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn status_roundtrip() {
        for status in [
            MessageStatus::Sending,
            MessageStatus::Sent,
            MessageStatus::Delivered,
            MessageStatus::Read,
            MessageStatus::Failed,
        ] {
            assert_eq!(MessageStatus::parse(status.as_str()), Some(status));
        }
        assert_eq!(MessageStatus::parse("unknown"), None);
        assert_eq!(Role::parse("host"), Some(Role::Host));
        assert_eq!(Role::parse("guest"), Some(Role::Guest));
        assert_eq!(Role::parse("other"), None);
    }
}
