//! Хранилище TrainChat на SQLite.
//!
//! Новый формат вместо полной перезаписи JSON каждые 3 секунды:
//! - сообщения, комнаты, настройки и медиатека — таблицы SQLite (WAL,
//!   точечные `UPDATE`/`INSERT`, а не сериализация всей истории);
//! - вложения — отдельная таблица `attachments`, бинарные данные без base64;
//! - при заданном ключе вложения шифруются AES-256-GCM (AAD = id вложения).
//!
//! Ключ шифрования на Android оборачивается Android Keystore и передаётся
//! ядру платформенным слоем; сам SQLite лежит в приватном каталоге приложения.

use std::collections::HashMap;
use std::path::Path;

use rand_core::{OsRng, RngCore};
use rusqlite::{Connection, OptionalExtension, params};

use crate::crypto::{aes_gcm_decrypt, aes_gcm_encrypt};
use crate::error::{Error, Result};
use crate::model::{ChatMessage, MessageStatus, Movie, Role, RoomSummary};

const SCHEMA: &str = "
PRAGMA foreign_keys = ON;
CREATE TABLE IF NOT EXISTS rooms (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    role TEXT NOT NULL,
    psk BLOB,
    last_connected_at_millis INTEGER NOT NULL DEFAULT 0,
    host_address TEXT,
    port INTEGER NOT NULL DEFAULT 8988,
    host_signing_key BLOB
);
CREATE TABLE IF NOT EXISTS messages (
    id TEXT PRIMARY KEY,
    room_id TEXT NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    text TEXT NOT NULL,
    sent_at_millis INTEGER NOT NULL,
    is_mine INTEGER NOT NULL,
    status TEXT NOT NULL,
    reply_to TEXT,
    sender_id TEXT,
    sender_name TEXT,
    sender_key BLOB,
    is_system INTEGER NOT NULL DEFAULT 0,
    edited_at_millis INTEGER,
    deleted INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_messages_room_time
    ON messages(room_id, sent_at_millis, id);
CREATE TABLE IF NOT EXISTS attachments (
    id TEXT PRIMARY KEY,
    room_id TEXT NOT NULL,
    data BLOB NOT NULL
);
CREATE TABLE IF NOT EXISTS reactions (
    message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    emoji TEXT NOT NULL,
    count INTEGER NOT NULL,
    PRIMARY KEY (message_id, emoji)
);
CREATE TABLE IF NOT EXISTS settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS movies (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    path TEXT NOT NULL,
    size_bytes INTEGER,
    duration_ms INTEGER,
    sha256 TEXT,
    added_at_millis INTEGER NOT NULL,
    last_played_at_millis INTEGER,
    played INTEGER NOT NULL DEFAULT 0
);
";

pub struct Store {
    conn: Connection,
    at_rest_key: Option<[u8; 32]>,
}

impl Store {
    pub fn open(path: impl AsRef<Path>) -> Result<Self> {
        let path = path.as_ref();
        if let Some(parent) = path.parent()
            && !parent.as_os_str().is_empty()
        {
            std::fs::create_dir_all(parent)?;
        }
        let conn = Connection::open(path)?;
        let store = Self::from_connection(conn)?;
        store.conn.pragma_update(None, "journal_mode", "WAL")?;
        store.conn.pragma_update(None, "synchronous", "NORMAL")?;
        Ok(store)
    }

    pub fn open_in_memory() -> Result<Self> {
        Self::from_connection(Connection::open_in_memory()?)
    }

    fn from_connection(conn: Connection) -> Result<Self> {
        conn.execute_batch(SCHEMA)?;
        // Мягкая миграция ранних сборок Rust-версии: добавляем новые колонки,
        // если таблица rooms уже существовала без них.
        add_room_column_if_missing(&conn, "host_address", "TEXT")?;
        add_room_column_if_missing(&conn, "port", "INTEGER NOT NULL DEFAULT 8988")?;
        add_room_column_if_missing(&conn, "host_signing_key", "BLOB")?;
        Ok(Self {
            conn,
            at_rest_key: None,
        })
    }

    /// Включает шифрование вложений. Ключ должен быть 32 байта.
    pub fn set_at_rest_key(&mut self, key: [u8; 32]) {
        self.at_rest_key = Some(key);
    }

    fn seal_blob(&self, id: &str, data: &[u8]) -> Result<Vec<u8>> {
        match &self.at_rest_key {
            None => Ok(data.to_vec()),
            Some(key) => {
                let mut nonce = [0u8; 12];
                OsRng.fill_bytes(&mut nonce);
                let ciphertext = aes_gcm_encrypt(key, &nonce, data, Some(id.as_bytes()))?;
                let mut out = Vec::with_capacity(1 + nonce.len() + ciphertext.len());
                out.push(1);
                out.extend_from_slice(&nonce);
                out.extend_from_slice(&ciphertext);
                Ok(out)
            }
        }
    }

    fn open_blob(&self, id: &str, data: &[u8]) -> Result<Vec<u8>> {
        match &self.at_rest_key {
            None => Ok(data.to_vec()),
            Some(key) => {
                if data.len() < 1 + 12 + 16 || data[0] != 1 {
                    return Err(Error::crypto("attachment is not encrypted"));
                }
                let mut nonce = [0u8; 12];
                nonce.copy_from_slice(&data[1..13]);
                aes_gcm_decrypt(key, &nonce, &data[13..], Some(id.as_bytes()))
            }
        }
    }

    pub fn upsert_room(&self, room: &RoomSummary) -> Result<()> {
        self.conn.execute(
            "INSERT INTO rooms(id, name, role, psk, last_connected_at_millis, host_address, port, host_signing_key)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(id) DO UPDATE SET
               name = excluded.name,
               role = excluded.role,
               psk = excluded.psk,
               last_connected_at_millis = excluded.last_connected_at_millis,
               host_address = excluded.host_address,
               port = excluded.port,
               host_signing_key = excluded.host_signing_key",
            params![
                room.id,
                room.name,
                room.role.as_str(),
                room.psk,
                room.last_connected_at_millis,
                room.host_address,
                room.port,
                room.host_signing_key,
            ],
        )?;
        Ok(())
    }

    pub fn rooms(&self) -> Result<Vec<RoomSummary>> {
        let mut stmt = self.conn.prepare(
            "SELECT id, name, role, psk, last_connected_at_millis, host_address, port, host_signing_key
             FROM rooms ORDER BY last_connected_at_millis DESC, id",
        )?;
        let rows = stmt.query_map([], |row| {
            let role: String = row.get(2)?;
            Ok(RoomSummary {
                id: row.get(0)?,
                name: row.get(1)?,
                role: Role::parse(&role).unwrap_or(Role::Guest),
                psk: row.get(3)?,
                last_connected_at_millis: row.get(4)?,
                host_address: row.get(5)?,
                port: row.get::<_, i64>(6).unwrap_or(8988) as u16,
                host_signing_key: row.get(7)?,
            })
        })?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn delete_room(&self, room_id: &str) -> Result<()> {
        self.conn.execute(
            "DELETE FROM attachments WHERE room_id = ?1",
            params![room_id],
        )?;
        self.conn
            .execute("DELETE FROM rooms WHERE id = ?1", params![room_id])?;
        Ok(())
    }

    /// Очищает историю сообщений всех комнат (настройки и комнаты остаются).
    pub fn clear_messages(&self) -> Result<()> {
        self.conn.execute("DELETE FROM attachments", [])?;
        self.conn.execute("DELETE FROM reactions", [])?;
        self.conn.execute("DELETE FROM messages", [])?;
        Ok(())
    }

    /// Очищает список недавних комнат и каскадно связанную с ними историю
    /// сообщений, реакций и вложений.
    pub fn clear_rooms(&self) -> Result<()> {
        self.conn.execute("DELETE FROM attachments", [])?;
        self.conn.execute("DELETE FROM reactions", [])?;
        self.conn.execute("DELETE FROM messages", [])?;
        self.conn.execute("DELETE FROM rooms", [])?;
        Ok(())
    }

    /// Точечная запись сообщения: обновляется одна строка, а не вся история.
    pub fn upsert_message(&self, message: &ChatMessage) -> Result<()> {
        self.conn.execute(
            "INSERT INTO messages(
                id, room_id, text, sent_at_millis, is_mine, status, reply_to,
                sender_id, sender_name, sender_key, is_system, edited_at_millis, deleted
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)
             ON CONFLICT(id) DO UPDATE SET
                room_id = excluded.room_id,
                text = excluded.text,
                sent_at_millis = excluded.sent_at_millis,
                is_mine = excluded.is_mine,
                status = excluded.status,
                reply_to = excluded.reply_to,
                sender_id = excluded.sender_id,
                sender_name = excluded.sender_name,
                sender_key = excluded.sender_key,
                is_system = excluded.is_system,
                edited_at_millis = excluded.edited_at_millis,
                deleted = excluded.deleted",
            params![
                message.id,
                message.room_id,
                message.text,
                message.sent_at_millis,
                message.is_mine as i64,
                message.status.as_str(),
                message.reply_to,
                message.sender_id,
                message.sender_name,
                message.sender_key,
                message.is_system as i64,
                message.edited_at_millis,
                message.deleted as i64,
            ],
        )?;

        match &message.image {
            Some(image) => {
                let sealed = self.seal_blob(&message.id, image)?;
                self.conn.execute(
                    "INSERT INTO attachments(id, room_id, data) VALUES (?1, ?2, ?3)
                     ON CONFLICT(id) DO UPDATE SET data = excluded.data",
                    params![message.id, message.room_id, sealed],
                )?;
            }
            None => {
                self.conn
                    .execute("DELETE FROM attachments WHERE id = ?1", params![message.id])?;
            }
        }

        self.conn.execute(
            "DELETE FROM reactions WHERE message_id = ?1",
            params![message.id],
        )?;
        let mut stmt = self
            .conn
            .prepare("INSERT INTO reactions(message_id, emoji, count) VALUES (?1, ?2, ?3)")?;
        for (emoji, count) in &message.reactions {
            if *count > 0 {
                stmt.execute(params![message.id, emoji, *count as i64])?;
            }
        }
        Ok(())
    }

    pub fn upsert_messages(&self, messages: &[ChatMessage]) -> Result<()> {
        self.conn.execute_batch("BEGIN IMMEDIATE")?;
        let result = (|| -> Result<()> {
            for message in messages {
                self.upsert_message(message)?;
            }
            Ok(())
        })();
        match result {
            Ok(()) => {
                self.conn.execute_batch("COMMIT")?;
                Ok(())
            }
            Err(error) => {
                let _ = self.conn.execute_batch("ROLLBACK");
                Err(error)
            }
        }
    }

    pub fn load_messages(&self, room_id: &str) -> Result<Vec<ChatMessage>> {
        let mut stmt = self.conn.prepare(
            "SELECT m.id, m.room_id, m.text, m.sent_at_millis, m.is_mine, m.status,
                    m.reply_to, a.data, m.sender_id, m.sender_name, m.sender_key,
                    m.is_system, m.edited_at_millis, m.deleted
             FROM messages m
             LEFT JOIN attachments a ON a.id = m.id
             WHERE m.room_id = ?1
             ORDER BY m.sent_at_millis, m.rowid",
        )?;
        let mut index: HashMap<String, usize> = HashMap::new();
        let mut out: Vec<ChatMessage> = Vec::new();
        let rows = stmt.query_map(params![room_id], |row| {
            let status: String = row.get(5)?;
            let raw_image: Option<Vec<u8>> = row.get(7)?;
            let id: String = row.get(0)?;
            Ok((
                id.clone(),
                ChatMessage {
                    id,
                    room_id: row.get(1)?,
                    text: row.get(2)?,
                    sent_at_millis: row.get(3)?,
                    is_mine: row.get::<_, i64>(4)? != 0,
                    status: MessageStatus::parse(&status).unwrap_or(MessageStatus::Sent),
                    reply_to: row.get(6)?,
                    image: raw_image,
                    sender_id: row.get(8)?,
                    sender_name: row.get(9)?,
                    sender_key: row.get(10)?,
                    is_system: row.get::<_, i64>(11)? != 0,
                    reactions: Default::default(),
                    edited_at_millis: row.get(12)?,
                    deleted: row.get::<_, i64>(13)? != 0,
                },
            ))
        })?;
        for row in rows {
            let (id, mut message) = row?;
            if let Some(raw) = message.image.take() {
                // Повреждённое или нерасшифрованное вложение не должно
                // скрывать всю историю комнаты: показываем сообщение без фото.
                message.image = self.open_blob(&id, &raw).ok();
            }
            index.insert(id, out.len());
            out.push(message);
        }

        let mut reactions = self.conn.prepare(
            "SELECT r.message_id, r.emoji, r.count
             FROM reactions r JOIN messages m ON m.id = r.message_id
             WHERE m.room_id = ?1",
        )?;
        let reaction_rows = reactions.query_map(params![room_id], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, i64>(2)?,
            ))
        })?;
        for row in reaction_rows {
            let (message_id, emoji, count) = row?;
            if let Some(&position) = index.get(&message_id) {
                out[position].reactions.insert(emoji, count.max(0) as u32);
            }
        }
        Ok(out)
    }

    pub fn message(&self, room_id: &str, id: &str) -> Result<Option<ChatMessage>> {
        let mut all = self.load_messages(room_id)?;
        Ok(all.drain(..).find(|message| message.id == id))
    }

    pub fn set_message_status(&self, id: &str, status: MessageStatus) -> Result<()> {
        self.conn.execute(
            "UPDATE messages SET status = ?1 WHERE id = ?2",
            params![status.as_str(), id],
        )?;
        Ok(())
    }

    /// Один UPDATE на пачку сообщений вместо O(n) перезаписей всей истории.
    pub fn set_messages_status(&self, ids: &[String], status: MessageStatus) -> Result<()> {
        if ids.is_empty() {
            return Ok(());
        }
        self.conn.execute_batch("BEGIN IMMEDIATE")?;
        let result = (|| -> Result<()> {
            let mut stmt = self
                .conn
                .prepare("UPDATE messages SET status = ?1 WHERE id = ?2")?;
            for id in ids {
                stmt.execute(params![status.as_str(), id])?;
            }
            Ok(())
        })();
        match result {
            Ok(()) => {
                self.conn.execute_batch("COMMIT")?;
                Ok(())
            }
            Err(error) => {
                let _ = self.conn.execute_batch("ROLLBACK");
                Err(error)
            }
        }
    }

    pub fn edit_message(&self, id: &str, text: &str, edited_at_millis: i64) -> Result<()> {
        self.conn.execute(
            "UPDATE messages SET text = ?1, edited_at_millis = ?2 WHERE id = ?3",
            params![text, edited_at_millis, id],
        )?;
        Ok(())
    }

    pub fn delete_message(&self, id: &str) -> Result<()> {
        self.conn.execute(
            "UPDATE messages SET deleted = 1, text = '' WHERE id = ?1",
            params![id],
        )?;
        self.conn
            .execute("DELETE FROM attachments WHERE id = ?1", params![id])?;
        self.conn
            .execute("DELETE FROM reactions WHERE message_id = ?1", params![id])?;
        Ok(())
    }

    pub fn set_message_image(&self, room_id: &str, id: &str, image: Option<&[u8]>) -> Result<()> {
        match image {
            Some(bytes) => {
                let sealed = self.seal_blob(id, bytes)?;
                self.conn.execute(
                    "INSERT INTO attachments(id, room_id, data) VALUES (?1, ?2, ?3)
                     ON CONFLICT(id) DO UPDATE SET data = excluded.data",
                    params![id, room_id, sealed],
                )?;
            }
            None => {
                self.conn
                    .execute("DELETE FROM attachments WHERE id = ?1", params![id])?;
            }
        }
        Ok(())
    }

    pub fn set_reaction(
        &self,
        message_id: &str,
        emoji: &str,
        sender_id: &str,
        active: bool,
    ) -> Result<()> {
        let _ = sender_id;
        // Агрегированный счётчик: инкремент/декремент без пересборки списка.
        if active {
            self.conn.execute(
                "INSERT INTO reactions(message_id, emoji, count) VALUES (?1, ?2, 1)
                 ON CONFLICT(message_id, emoji) DO UPDATE SET count = count + 1",
                params![message_id, emoji],
            )?;
        } else {
            self.conn.execute(
                "UPDATE reactions SET count = count - 1
                 WHERE message_id = ?1 AND emoji = ?2 AND count > 0",
                params![message_id, emoji],
            )?;
            self.conn.execute(
                "DELETE FROM reactions WHERE message_id = ?1 AND emoji = ?2 AND count <= 0",
                params![message_id, emoji],
            )?;
        }
        Ok(())
    }

    pub fn setting(&self, key: &str) -> Result<Option<String>> {
        let value = self
            .conn
            .query_row(
                "SELECT value FROM settings WHERE key = ?1",
                params![key],
                |row| row.get::<_, String>(0),
            )
            .optional()?;
        Ok(value)
    }

    pub fn set_setting(&self, key: &str, value: &str) -> Result<()> {
        self.conn.execute(
            "INSERT INTO settings(key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )?;
        Ok(())
    }

    pub fn upsert_movie(&self, movie: &Movie) -> Result<()> {
        self.conn.execute(
            "INSERT INTO movies(id, name, path, size_bytes, duration_ms, sha256,
                                added_at_millis, last_played_at_millis, played)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT(id) DO UPDATE SET
               name = excluded.name,
               path = excluded.path,
               size_bytes = excluded.size_bytes,
               duration_ms = excluded.duration_ms,
               sha256 = excluded.sha256,
               added_at_millis = excluded.added_at_millis,
               last_played_at_millis = excluded.last_played_at_millis,
               played = excluded.played",
            params![
                movie.id,
                movie.name,
                movie.path,
                movie.size_bytes,
                movie.duration_ms,
                movie.sha256,
                movie.added_at_millis,
                movie.last_played_at_millis,
                movie.played as i64,
            ],
        )?;
        Ok(())
    }

    pub fn movies(&self) -> Result<Vec<Movie>> {
        let mut stmt = self.conn.prepare(
            "SELECT id, name, path, size_bytes, duration_ms, sha256,
                    added_at_millis, last_played_at_millis, played
             FROM movies ORDER BY added_at_millis DESC, name",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(Movie {
                id: row.get(0)?,
                name: row.get(1)?,
                path: row.get(2)?,
                size_bytes: row.get(3)?,
                duration_ms: row.get(4)?,
                sha256: row.get(5)?,
                added_at_millis: row.get(6)?,
                last_played_at_millis: row.get(7)?,
                played: row.get::<_, i64>(8)? != 0,
            })
        })?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn delete_movie(&self, id: &str) -> Result<()> {
        self.conn
            .execute("DELETE FROM movies WHERE id = ?1", params![id])?;
        Ok(())
    }

    pub fn attachment(&self, id: &str) -> Result<Option<Vec<u8>>> {
        let raw: Option<Vec<u8>> = self
            .conn
            .query_row(
                "SELECT data FROM attachments WHERE id = ?1",
                params![id],
                |row| row.get(0),
            )
            .optional()?;
        match raw {
            None => Ok(None),
            Some(raw) => Ok(Some(self.open_blob(id, &raw)?)),
        }
    }
}

/// Добавляет колонку только если её действительно нет. Ошибки `ALTER TABLE`
/// (блокировка, диск, права) нельзя проглатывать: иначе `Store::open` вернёт
/// успех, а последующие запросы комнат упадут из-за отсутствующей колонки.
fn add_room_column_if_missing(conn: &Connection, column: &str, definition: &str) -> Result<()> {
    debug_assert!(matches!(
        column,
        "host_address" | "port" | "host_signing_key"
    ));
    let mut stmt = conn.prepare("PRAGMA table_info(rooms)")?;
    let columns = stmt
        .query_map([], |row| row.get::<_, String>(1))?
        .collect::<std::result::Result<Vec<_>, _>>()?;
    drop(stmt);
    if !columns.iter().any(|name| name == column) {
        conn.execute(
            &format!("ALTER TABLE rooms ADD COLUMN {column} {definition}"),
            [],
        )?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn room() -> RoomSummary {
        RoomSummary {
            id: "room1".into(),
            name: "Кухня".into(),
            role: Role::Host,
            psk: Some(vec![7u8; 32]),
            last_connected_at_millis: 100,
            host_address: Some("192.168.1.10".into()),
            port: 8988,
            host_signing_key: Some(vec![4u8; 65]),
        }
    }

    #[test]
    fn old_rooms_schema_is_migrated() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("old.sqlite");
        {
            let conn = Connection::open(&path).unwrap();
            conn.execute_batch(
                "CREATE TABLE rooms (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    role TEXT NOT NULL,
                    psk BLOB,
                    last_connected_at_millis INTEGER NOT NULL DEFAULT 0
                );
                INSERT INTO rooms(id, name, role, psk, last_connected_at_millis)
                    VALUES ('old', 'Старая', 'guest', X'0707', 5);",
            )
            .unwrap();
        }
        let store = Store::open(&path).unwrap();
        let rooms = store.rooms().unwrap();
        assert_eq!(rooms.len(), 1);
        assert_eq!(rooms[0].id, "old");
        assert_eq!(rooms[0].port, 8988);
        assert!(rooms[0].host_address.is_none());
        assert!(rooms[0].host_signing_key.is_none());
        store.upsert_room(&room()).unwrap();
        assert_eq!(store.rooms().unwrap()[0], room());
    }

    #[test]
    fn undecryptable_attachment_is_skipped_not_fatal() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([9u8; 32]);
        store.upsert_room(&room()).unwrap();
        let mut message = ChatMessage::new_text("m1", "room1", "photo", 1, true);
        message.image = Some(vec![1, 2, 3, 4]);
        store.upsert_message(&message).unwrap();
        store.set_at_rest_key([8u8; 32]);
        let loaded = store.load_messages("room1").unwrap();
        assert_eq!(loaded.len(), 1);
        assert_eq!(loaded[0].text, "photo");
        assert!(loaded[0].image.is_none());
    }

    #[test]
    fn messages_roundtrip_with_reactions_and_image() {
        let store = Store::open_in_memory().unwrap();
        store.upsert_room(&room()).unwrap();

        let mut message = ChatMessage::new_text("m1", "room1", "привет", 1000, true);
        message.image = Some(vec![0xFF, 0xD8, 0xFF, 1, 2, 3]);
        message.reactions.insert("👍".into(), 2);
        message.reactions.insert("❤".into(), 1);
        store.upsert_message(&message).unwrap();

        let other = ChatMessage::new_text("m2", "room1", "ответ", 2000, false);
        store.upsert_message(&other).unwrap();

        let loaded = store.load_messages("room1").unwrap();
        assert_eq!(loaded.len(), 2);
        assert_eq!(loaded[0], message);
        assert_eq!(loaded[1], other);
        assert_eq!(
            loaded[0].image.as_deref(),
            Some(&[0xFF, 0xD8, 0xFF, 1, 2, 3][..])
        );
    }

    #[test]
    fn batch_status_update_is_single_pass() {
        let store = Store::open_in_memory().unwrap();
        store.upsert_room(&room()).unwrap();
        for index in 0..10 {
            let message = ChatMessage::new_text(
                format!("m{index}"),
                "room1",
                format!("text {index}"),
                index,
                false,
            );
            store.upsert_message(&message).unwrap();
        }
        let ids: Vec<String> = (0..10).map(|i| format!("m{i}")).collect();
        store
            .set_messages_status(&ids, MessageStatus::Read)
            .unwrap();
        for message in store.load_messages("room1").unwrap() {
            assert_eq!(message.status, MessageStatus::Read);
        }
        store
            .set_message_status("m0", MessageStatus::Delivered)
            .unwrap();
        let first = store.message("room1", "m0").unwrap().unwrap();
        assert_eq!(first.status, MessageStatus::Delivered);
    }

    #[test]
    fn attachment_encryption_roundtrip() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([9u8; 32]);
        store.upsert_room(&room()).unwrap();
        let mut message = ChatMessage::new_text("m1", "room1", "photo", 1, true);
        message.image = Some(vec![1, 2, 3, 4, 5, 6, 7, 8]);
        store.upsert_message(&message).unwrap();

        // В самой таблице лежит шифртекст, а не исходные байты.
        let raw: Vec<u8> = store
            .conn
            .query_row("SELECT data FROM attachments WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert_ne!(raw, vec![1, 2, 3, 4, 5, 6, 7, 8]);
        assert_eq!(raw[0], 1);

        let loaded = store.load_messages("room1").unwrap();
        assert_eq!(
            loaded[0].image.as_deref(),
            Some(&[1, 2, 3, 4, 5, 6, 7, 8][..])
        );

        // Без ключа расшифровать нельзя.
        let mut wrong = Store::open_in_memory().unwrap();
        wrong.set_at_rest_key([8u8; 32]);
        assert!(wrong.open_blob("m1", &raw).is_err());
    }

    #[test]
    fn settings_rooms_and_movies() {
        let store = Store::open_in_memory().unwrap();
        assert_eq!(store.setting("theme").unwrap(), None);
        store.set_setting("theme", "dark").unwrap();
        store.set_setting("theme", "light").unwrap();
        assert_eq!(store.setting("theme").unwrap().as_deref(), Some("light"));

        store.upsert_room(&room()).unwrap();
        let rooms = store.rooms().unwrap();
        assert_eq!(rooms, vec![room()]);

        let movie = Movie {
            id: "f1".into(),
            name: "Film".into(),
            path: "/movies/film.mkv".into(),
            size_bytes: Some(1024),
            duration_ms: Some(5000),
            sha256: None,
            added_at_millis: 10,
            last_played_at_millis: None,
            played: false,
        };
        store.upsert_movie(&movie).unwrap();
        assert_eq!(store.movies().unwrap(), vec![movie]);
    }

    #[test]
    fn deleting_message_removes_image_and_room_cascades() {
        let store = Store::open_in_memory().unwrap();
        store.upsert_room(&room()).unwrap();
        let mut message = ChatMessage::new_text("m1", "room1", "photo", 1, true);
        message.image = Some(vec![1, 2, 3]);
        message.reactions.insert("ok".into(), 1);
        store.upsert_message(&message).unwrap();

        store.delete_message("m1").unwrap();
        assert_eq!(store.attachment("m1").unwrap(), None);
        let loaded = store.load_messages("room1").unwrap();
        assert!(loaded[0].deleted);
        assert!(loaded[0].text.is_empty());

        store.delete_room("room1").unwrap();
        assert!(store.rooms().unwrap().is_empty());
        assert!(store.load_messages("room1").unwrap().is_empty());
    }

    #[test]
    fn sqlite_file_persists_incrementally() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("chat.sqlite");
        {
            let store = Store::open(&path).unwrap();
            store.upsert_room(&room()).unwrap();
            store
                .upsert_message(&ChatMessage::new_text("m1", "room1", "one", 1, true))
                .unwrap();
        }
        {
            let store = Store::open(&path).unwrap();
            store
                .upsert_message(&ChatMessage::new_text("m2", "room1", "two", 2, true))
                .unwrap();
            assert_eq!(store.load_messages("room1").unwrap().len(), 2);
        }
    }
}
