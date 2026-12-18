//! Последняя активная сессия для восстановления после смерти процесса.
//!
//! Хранится в таблице `settings` (значение шифруется ключом at-rest, когда
//! он задан) и живёт ограниченное время. Сохраняется только пока комната
//! активна; явное «Отключиться» или выход из приложения её очищают.

use serde::{Deserialize, Serialize};

use trainchat_core::crypto::identity::validate_public_key;
use trainchat_core::crypto::pairing::{PSK_SIZE, validate_manual_host};
use trainchat_core::crypto::room_id::room_id_of_psk;
use trainchat_core::model::Role;
use trainchat_core::storage::Store;

pub const SAVED_SESSION_KEY: &str = "last_session_v1";
pub const SAVED_SESSION_TTL_MS: i64 = 24 * 60 * 60 * 1000;
const SAVED_SESSION_VERSION: u8 = 1;

/// Ключ быстрый-ответа из уведомления в таблице `settings` (шифруется
/// ключом at-rest, когда он задан — как и [`SAVED_SESSION_KEY`]).
pub const PENDING_REPLY_KEY: &str = "pending_reply_v1";
/// Быстрый ответ живёт не дольше сессии восстановления: после TTL его
/// отправка адресату уже не ожидается, а текст лишний раз на диске не держим.
pub const PENDING_REPLY_TTL_MS: i64 = SAVED_SESSION_TTL_MS;
/// Та же граница, что у обычных сообщений чата в контроллере (MAX_MESSAGE_CHARS).
pub const PENDING_REPLY_MAX_CHARS: usize = 4000;
/// R07: версия 2 добавляет неизменяемую привязку к комнате
/// (`action_id`), исходный `message_id` для дедупликации и запрещает
/// автоматическую отправку записи старой версии 1 без такой привязки.
const PENDING_REPLY_VERSION: u8 = 2;

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct SavedSession {
    version: u8,
    pub role: Role,
    pub room_id: String,
    pub name: String,
    pub psk: Vec<u8>,
    pub port: u16,
    pub host_address: Option<String>,
    pub host_signing_key: Option<Vec<u8>>,
    pub saved_at_millis: i64,
}

impl SavedSession {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        role: Role,
        room_id: String,
        name: String,
        psk: Vec<u8>,
        port: u16,
        host_address: Option<String>,
        host_signing_key: Option<Vec<u8>>,
        saved_at_millis: i64,
    ) -> Self {
        Self {
            version: SAVED_SESSION_VERSION,
            role,
            room_id,
            name,
            psk,
            port,
            host_address,
            host_signing_key,
            saved_at_millis,
        }
    }

    /// Сохраняет сессию; `false`, если запись в настройки не удалась.
    pub fn save(&self, store: &Store) -> bool {
        match serde_json::to_string(self) {
            Ok(raw) => store.set_setting(SAVED_SESSION_KEY, &raw).is_ok(),
            Err(_) => false,
        }
    }

    /// Загружает сессию, если она не старше TTL и внутренне согласована.
    /// Просроченную или повреждённую запись удаляет.
    pub fn load(store: &Store, now_millis: i64) -> Option<Self> {
        let raw = store.setting(SAVED_SESSION_KEY).ok().flatten()?;
        let saved = serde_json::from_str::<Self>(&raw).ok();
        let Some(saved) = saved.filter(|saved| saved.is_usable(now_millis)) else {
            Self::clear(store);
            return None;
        };
        Some(saved)
    }

    pub fn clear(store: &Store) {
        let _ = store.set_setting(SAVED_SESSION_KEY, "");
    }

    fn is_usable(&self, now_millis: i64) -> bool {
        if self.version != SAVED_SESSION_VERSION
            || self.psk.len() != PSK_SIZE
            || !(1024..=65535).contains(&self.port)
        {
            return false;
        }
        if room_id_of_psk(&self.to_psk()) != self.room_id {
            return false;
        }
        if self.saved_at_millis <= 0 || now_millis < self.saved_at_millis {
            return false;
        }
        if now_millis - self.saved_at_millis >= SAVED_SESSION_TTL_MS {
            return false;
        }
        if let Some(key) = &self.host_signing_key
            && !validate_public_key(key)
        {
            return false;
        }
        match self.role {
            Role::Guest => self
                .host_address
                .as_deref()
                .is_some_and(validate_manual_host),
            Role::Host => self
                .host_address
                .as_deref()
                .is_none_or(validate_manual_host),
        }
    }

    pub fn to_psk(&self) -> [u8; PSK_SIZE] {
        let mut psk = [0u8; PSK_SIZE];
        if self.psk.len() == PSK_SIZE {
            psk.copy_from_slice(&self.psk);
        }
        psk
    }

    /// Копия сессии с другим портом (SEC-05a): при занятом сохранённом порте
    /// хост уходит на эфемерный, и вызывающий код пересохраняет сессию уже с
    /// фактическим портом, чтобы следующий restore и QR были актуальны.
    /// Метка времени не трогается: TTL восстановления от этого не продлевается.
    pub fn with_port(mut self, port: u16) -> Self {
        self.port = port;
        self
    }

    /// R10: обновляет адрес/порт сохранённой гостевой сессии только после
    /// ПОДТВЕРЖДЁННОГО подключения (ключ хоста проверен в рукопожатии).
    /// Неподтверждённые discovery-кандидаты сюда не попадают. Метка
    /// `saved_at_millis` не продлевается. `true` — запись относилась к этой
    /// комнате и теперь актуальна.
    pub fn update_endpoint(
        store: &Store,
        room_id: &str,
        host_address: &str,
        port: u16,
        now_millis: i64,
    ) -> bool {
        let Some(mut saved) = Self::load(store, now_millis) else {
            return false;
        };
        if saved.room_id != room_id || saved.role != Role::Guest {
            return false;
        }
        if saved.host_address.as_deref() == Some(host_address) && saved.port == port {
            return true;
        }
        if !validate_manual_host(host_address) || !(1024..=65535).contains(&port) {
            return false;
        }
        saved.host_address = Some(host_address.to_string());
        saved.port = port;
        saved.save(store)
    }
}

/// Быстрый ответ из уведомления, дождавшийся восстановления соединения
/// (SEC-05b). В отличие от прежнего только in-memory `pending_reply` в
/// контроллере, переживает смерть процесса: контроллер сохраняет его при
/// получении `PlatformEvent::NotificationReply`, подхватывает при холодном
/// старте/восстановлении сессии и очищает только после успешной отправки.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PendingReply {
    version: u8,
    /// Исходный ID сообщения, созданного при получении ответа: повторная
    /// отправка после восстановления использует тот же ID, чтобы получатель
    /// дедуплицировал сообщение, а не создал дубль.
    pub message_id: String,
    /// Комната исходного уведомления (неизменяемая привязка ответа).
    pub room_id: String,
    pub text: String,
    /// Идентификатор действия конкретного уведомления (R07): очищаем только
    /// запись подтверждённого действия, не задевая более новый ответ.
    pub action_id: String,
    pub saved_at_millis: i64,
}

/// Явный результат загрузки ожидающего ответа (R07).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PendingReplyLoad {
    /// Записи нет (или она уже очищена).
    Missing,
    /// Запись старого формата без привязки к комнате/действию (v1) или
    /// повреждённая: автоотправка запрещена, запись удалена из хранилища.
    LegacyRefused,
    /// Пригодная запись, привязанная к комнате и действию.
    Ready(PendingReply),
}

impl PendingReply {
    /// Собирает ответ, только если он реально отправляем: комната и действие
    /// заданы, текст непустой (после trim) и не длиннее лимита чата, ID
    /// сообщения задан. Иначе `None` — сохранять и отправлять нечего.
    pub fn new(
        message_id: String,
        room_id: String,
        action_id: String,
        text: String,
        saved_at_millis: i64,
    ) -> Option<Self> {
        let reply = Self {
            version: PENDING_REPLY_VERSION,
            message_id,
            room_id,
            action_id,
            text,
            saved_at_millis,
        };
        reply.is_usable(saved_at_millis).then_some(reply)
    }

    /// Сохраняет ответ; `false` — запись не сохранена (например, БД недоступна).
    pub fn save(&self, store: &Store) -> bool {
        if !self.is_usable(self.saved_at_millis) {
            return false;
        }
        match serde_json::to_string(self) {
            Ok(raw) => store.set_setting(PENDING_REPLY_KEY, &raw).is_ok(),
            Err(_) => false,
        }
    }

    /// Загружает ответ с явным различением старой записи без привязки (v1):
    /// такая запись удаляется и не отправляется автоматически.
    pub fn load_checked(store: &Store, now_millis: i64) -> PendingReplyLoad {
        let Some(raw) = store.setting(PENDING_REPLY_KEY).ok().flatten() else {
            return PendingReplyLoad::Missing;
        };
        if raw.is_empty() {
            return PendingReplyLoad::Missing;
        }
        match serde_json::from_str::<Self>(&raw) {
            Ok(reply) if reply.is_usable(now_millis) => PendingReplyLoad::Ready(reply),
            Ok(_) => {
                Self::clear(store);
                PendingReplyLoad::Missing
            }
            Err(_) => {
                // v1 не содержал message_id/action_id; также сюда попадает
                // повреждённый JSON — в обоих случаях автоотправка запрещена.
                Self::clear(store);
                PendingReplyLoad::LegacyRefused
            }
        }
    }

    /// Загружает ответ, если он не старше TTL и внутренне согласован.
    /// Просроченную, повреждённую или старую запись без привязки удаляет.
    pub fn load(store: &Store, now_millis: i64) -> Option<Self> {
        match Self::load_checked(store, now_millis) {
            PendingReplyLoad::Ready(reply) => Some(reply),
            PendingReplyLoad::Missing | PendingReplyLoad::LegacyRefused => None,
        }
    }

    pub fn clear(store: &Store) {
        let _ = store.set_setting(PENDING_REPLY_KEY, "");
    }

    /// Очищает сохранённый ответ, только если он относится к этой комнате:
    /// ответ для другой (уже новой) комнаты случайной очисткой не теряем.
    /// Просроченная запись и так удаляется внутри `load`.
    pub fn clear_if_room(store: &Store, room_id: &str, now_millis: i64) {
        match Self::load(store, now_millis) {
            Some(reply) if reply.room_id == room_id => Self::clear(store),
            _ => {}
        }
    }

    /// R07: удаляет только подтверждённое действие. Запись должна совпасть
    /// и по комнате, и по `action_id`; иначе более новый ответ остаётся.
    pub fn clear_if_action(store: &Store, room_id: &str, action_id: &str, now_millis: i64) {
        if let Some(reply) = Self::load(store, now_millis)
            && reply.room_id == room_id
            && reply.action_id == action_id
        {
            Self::clear(store);
        }
    }

    pub(crate) fn is_usable(&self, now_millis: i64) -> bool {
        if self.version != PENDING_REPLY_VERSION
            || self.message_id.trim().is_empty()
            || self.room_id.trim().is_empty()
            || self.action_id.trim().is_empty()
            || self.text.trim().is_empty()
            || self.text.chars().count() > PENDING_REPLY_MAX_CHARS
        {
            return false;
        }
        if self.saved_at_millis <= 0 || now_millis < self.saved_at_millis {
            return false;
        }
        now_millis - self.saved_at_millis < PENDING_REPLY_TTL_MS
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample(role: Role, now: i64) -> SavedSession {
        let psk = vec![7u8; PSK_SIZE];
        SavedSession::new(
            role,
            room_id_of_psk(&[7u8; PSK_SIZE]),
            "Комната".into(),
            psk,
            8988,
            Some("192.168.1.10".into()),
            None,
            now,
        )
    }

    #[test]
    fn saved_session_roundtrip_and_clear() {
        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        let saved = sample(Role::Guest, now);
        saved.save(&store);
        let loaded = SavedSession::load(&store, now + 1_000).unwrap();
        assert_eq!(loaded.role, Role::Guest);
        assert_eq!(loaded.room_id, saved.room_id);
        assert_eq!(loaded.to_psk(), [7u8; PSK_SIZE]);
        SavedSession::clear(&store);
        assert!(SavedSession::load(&store, now + 1_000).is_none());
    }

    #[test]
    fn expired_or_inconsistent_session_is_rejected() {
        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        sample(Role::Host, now).save(&store);
        assert!(
            SavedSession::load(&store, now + SAVED_SESSION_TTL_MS + 1).is_none(),
            "сессия старше TTL не должна восстанавливаться"
        );

        let mut invalid = sample(Role::Guest, now);
        invalid.room_id = "другой-идентификатор".into();
        invalid.save(&store);
        assert!(SavedSession::load(&store, now + 1).is_none());

        let mut no_address = sample(Role::Guest, now);
        no_address.host_address = None;
        no_address.save(&store);
        assert!(SavedSession::load(&store, now + 1).is_none());
    }

    #[test]
    fn saved_session_with_port_keeps_restore_deadline() {
        let now = 1_700_000_000_000;
        let moved = sample(Role::Host, now).with_port(12345);
        assert_eq!(moved.port, 12345);
        assert_eq!(
            moved.saved_at_millis, now,
            "with_port не должен продлевать TTL"
        );
        assert!(moved.is_usable(now + 1_000));
    }

    fn pending_reply(room: &str, action: &str, text: &str, now: i64) -> PendingReply {
        PendingReply::new(
            format!("m-msg-{action}"),
            room.into(),
            action.into(),
            text.into(),
            now,
        )
        .unwrap()
    }

    #[test]
    fn pending_reply_roundtrip_clear_and_room_guard() {
        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        let reply = pending_reply("room-1", "n-1", "уже иду", now);
        assert!(reply.save(&store));
        let loaded = PendingReply::load(&store, now + 1_000).unwrap();
        assert_eq!(loaded.room_id, "room-1");
        assert_eq!(loaded.action_id, "n-1");
        assert_eq!(loaded.message_id, "m-msg-n-1");
        assert_eq!(loaded.text, "уже иду");
        assert_eq!(loaded.saved_at_millis, now);

        // Чужая комната сохранённый ответ не сбрасывает, своя — сбрасывает.
        PendingReply::clear_if_room(&store, "room-2", now + 2_000);
        assert!(PendingReply::load(&store, now + 2_000).is_some());
        PendingReply::clear_if_room(&store, "room-1", now + 3_000);
        assert!(PendingReply::load(&store, now + 3_000).is_none());

        reply.save(&store);
        PendingReply::clear(&store);
        assert!(PendingReply::load(&store, now + 1_000).is_none());
    }

    #[test]
    fn pending_reply_rejects_empty_overlong_and_expired() {
        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        assert!(
            PendingReply::new("m".into(), "room".into(), "act".into(), "   ".into(), now).is_none()
        );
        assert!(
            PendingReply::new("m".into(), "  ".into(), "act".into(), "текст".into(), now).is_none()
        );
        assert!(
            PendingReply::new("m".into(), "room".into(), "  ".into(), "текст".into(), now)
                .is_none()
        );
        assert!(
            PendingReply::new(
                "  ".into(),
                "room".into(),
                "act".into(),
                "текст".into(),
                now
            )
            .is_none()
        );
        assert!(
            PendingReply::new(
                "m".into(),
                "room".into(),
                "act".into(),
                "x".repeat(PENDING_REPLY_MAX_CHARS + 1),
                now
            )
            .is_none()
        );
        assert!(
            PendingReply::new(
                "m".into(),
                "room".into(),
                "act".into(),
                "x".repeat(PENDING_REPLY_MAX_CHARS),
                now
            )
            .is_some()
        );

        pending_reply("room", "act", "текст", now).save(&store);
        assert!(
            PendingReply::load(&store, now + PENDING_REPLY_TTL_MS + 1).is_none(),
            "ответ старше TTL не должен отправляться"
        );
        // Запись «из будущего» (сбой часов) тоже неusable и удаляется.
        pending_reply("room", "act", "текст", now).save(&store);
        assert!(PendingReply::load(&store, now - 1).is_none());
    }

    #[test]
    fn legacy_v1_record_without_binding_is_refused_and_removed() {
        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        // Ровно формат старой версии 1: без message_id/action_id.
        let legacy = format!(
            "{{\"version\":1,\"room_id\":\"room-1\",\"text\":\"старый ответ\",\"saved_at_millis\":{now}}}"
        );
        store.set_setting(PENDING_REPLY_KEY, &legacy).unwrap();
        assert_eq!(
            PendingReply::load_checked(&store, now + 1_000),
            PendingReplyLoad::LegacyRefused
        );
        assert!(PendingReply::load(&store, now + 1_000).is_none());
        // Запись удалена: повторная загрузка уже ничего не находит.
        assert_eq!(
            PendingReply::load_checked(&store, now + 1_000),
            PendingReplyLoad::Missing
        );
        // Повреждённый JSON тоже отказ, а не автоотправка.
        store.set_setting(PENDING_REPLY_KEY, "{not-json").unwrap();
        assert_eq!(
            PendingReply::load_checked(&store, now + 1_000),
            PendingReplyLoad::LegacyRefused
        );
    }

    #[test]
    fn pending_reply_clear_if_action_only_removes_confirmed_action() {
        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        let old = pending_reply("room-1", "n-old", "старый", now);
        old.save(&store);
        // Новый ответ с другим действием заменяет запись на диске.
        let new = pending_reply("room-1", "n-new", "новый", now + 10);
        new.save(&store);
        // Завершение старого действия не должно стереть новый ответ.
        PendingReply::clear_if_action(&store, "room-1", "n-old", now + 20);
        assert_eq!(PendingReply::load(&store, now + 30), Some(new.clone()));
        // Несовпадение комнаты тоже не стирает запись.
        PendingReply::clear_if_action(&store, "room-2", "n-new", now + 40);
        assert_eq!(PendingReply::load(&store, now + 50), Some(new.clone()));
        // Подтверждённое действие очищается, и только оно.
        PendingReply::clear_if_action(&store, "room-1", "n-new", now + 60);
        assert!(PendingReply::load(&store, now + 70).is_none());
    }

    #[test]
    fn saved_session_update_endpoint_only_for_confirmed_matching_guest_and_keeps_ttl() {
        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        // Нет сохранённой сессии — обновление не создаёт новую запись.
        assert!(!SavedSession::update_endpoint(
            &store,
            "room-missing",
            "127.0.0.1",
            51234,
            now
        ));
        assert!(SavedSession::load(&store, now).is_none());
        let saved = sample(Role::Guest, now);
        saved.save(&store);
        assert!(SavedSession::update_endpoint(
            &store,
            &saved.room_id,
            "127.0.0.1",
            51234,
            now + 1_000
        ));
        let updated = SavedSession::load(&store, now + 2_000).unwrap();
        assert_eq!(updated.host_address.as_deref(), Some("127.0.0.1"));
        assert_eq!(updated.port, 51234);
        assert_eq!(
            updated.saved_at_millis, now,
            "обновление endpoint не должно продлевать TTL"
        );
        // Чужая комната не меняется.
        assert!(!SavedSession::update_endpoint(
            &store,
            "другая-комната",
            "127.0.0.1",
            40000,
            now + 3_000
        ));
        assert_eq!(SavedSession::load(&store, now + 4_000).unwrap().port, 51234);
        // Некорректный адрес/порт отклоняются.
        assert!(!SavedSession::update_endpoint(
            &store,
            &saved.room_id,
            "bad host",
            80,
            now + 5_000
        ));
        // Хост-сессия не обновляется как гостевая.
        let host = sample(Role::Host, now);
        host.save(&store);
        assert!(!SavedSession::update_endpoint(
            &store,
            &host.room_id,
            "127.0.0.1",
            50000,
            now + 6_000
        ));
        // Просроченная сессия не обновляется и не воскресает.
        let expired = sample(Role::Guest, now);
        expired.save(&store);
        assert!(!SavedSession::update_endpoint(
            &store,
            &expired.room_id,
            "127.0.0.1",
            51234,
            now + SAVED_SESSION_TTL_MS + 1
        ));
        assert!(SavedSession::load(&store, now + SAVED_SESSION_TTL_MS + 2).is_none());
    }

    #[test]
    fn pending_reply_save_failure_reported() {
        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        let reply = pending_reply("room-1", "n-1", "текст", now);
        assert!(reply.save(&store));
        // Запись с просроченным/невалидным временем не сохраняется.
        let mut invalid = reply.clone();
        invalid.saved_at_millis = 0;
        assert!(!invalid.save(&store));
    }
}
