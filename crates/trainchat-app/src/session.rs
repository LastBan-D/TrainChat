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

    pub fn save(&self, store: &Store) {
        if let Ok(raw) = serde_json::to_string(self) {
            let _ = store.set_setting(SAVED_SESSION_KEY, &raw);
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
}
