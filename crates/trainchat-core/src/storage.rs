//! Хранилище TrainChat на SQLite.
//!
//! Новый формат вместо полной перезаписи JSON каждые 3 секунды:
//! - сообщения, комнаты, настройки и медиатека — таблицы SQLite (WAL,
//!   точечные `UPDATE`/`INSERT`, а не сериализация всей истории);
//! - вложения — отдельная таблица `attachments`, бинарные данные без base64;
//! - при заданном ключе (`Store::set_at_rest_key`) чувствительные поля
//!   шифруются AES-256-GCM с уникальным случайным nonce на каждую запись:
//!   `messages.text/sender_name/reply_to`, `rooms.name/psk/host_address`,
//!   `settings.value`, `movies.name/path/sha256`. AAD привязан к таблице,
//!   полю и id строки (см. `at_rest_aad`);
//! - вложения шифруются тем же ключом в прежнем формате `[1][nonce][ct+tag]`
//!   с AAD из идентификаторов комнаты и сообщения (см. `message_aad_id`).
//!   Для сообщений эта же пара служит id строки при вычислении AAD полей.
//!
//! Формат новых полей версионирован: текст — `tcenc:v1:<base64(nonce||ct+tag)>`,
//! BLOB (PSK) — `b"tcenc:v1:" || nonce || ct+tag`. Значения без префикса
//! `tcenc:` считаются унаследованным открытым текстом: при заданном ключе они
//! читаются и перешифровываются (автоматически в `set_at_rest_key` и/или явно
//! через `migrate_at_rest`), а при записи сразу сохраняются как шифртекст.
//! Открытые значения, начинающиеся с `tcenc:`, зарезервированы под шифртекст.
//!
//! Очистка истории и миграция завершаются `VACUUM` и усечением WAL
//! (`PRAGMA wal_checkpoint(TRUNCATE)`), чтобы старые открытые и зашифрованные
//! записи не оставались в свободных страницах и WAL; для соединения включён
//! `PRAGMA secure_delete = ON`.
//!
//! Ключ шифрования на Android оборачивается Android Keystore и передаётся
//! ядру платформенным слоем; сам SQLite лежит в приватном каталоге приложения.

use std::collections::HashMap;
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use rand_core::{OsRng, RngCore};
use rusqlite::{Connection, OptionalExtension, params};

use crate::crypto::{KEY_SIZE, NONCE_SIZE, TAG_SIZE, aes_gcm_decrypt, aes_gcm_encrypt};
use crate::error::{Error, Result};
use crate::model::{ChatMessage, MessageStatus, Movie, Role, RoomSummary};

/// Имя следующего вложенного сейвпоинта (`Store::in_transaction`): SQLite
/// допускает вложенные транзакции только через уникальные savepoint-имена.
static NEXT_SAVEPOINT: AtomicU64 = AtomicU64::new(0);

/// Исход операции очистки БД, за которой следует очистка WAL/VACUUM.
///
/// `Err(_)`, возвращённый методом очистки, означает откат транзакции: ни одна
/// строка не удалена, прежние данные и вложения читаются как раньше.
///
/// [`CleanupOutcome::CleanupPending`] означает, что удаление уже
/// зафиксировано (`COMMIT` прошёл), но финальный `checkpoint`/`VACUUM` не
/// удался (например, WAL занят читателем). Логически данные удалены; старые
/// страницы/WAL требуется очистить повтором [`Store::retry_purge_removed_data`].
#[derive(Debug)]
pub enum CleanupOutcome {
    Clean,
    CleanupPending(Error),
}

/// R27: метаданные сообщения для проверки авторства/статуса без чтения
/// текста, вложения и реакций.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MessageMeta {
    pub is_mine: bool,
    pub is_system: bool,
    pub deleted: bool,
    pub status: MessageStatus,
    pub sender_id: Option<String>,
    pub sender_key: Option<Vec<u8>>,
}

const SCHEMA: &str = "
PRAGMA secure_delete = ON;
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

const CHAT_SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS messages (
    id TEXT NOT NULL,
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
    deleted INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (room_id, id)
);
CREATE INDEX IF NOT EXISTS idx_messages_room_time
    ON messages(room_id, sent_at_millis, id);
CREATE TABLE IF NOT EXISTS attachments (
    id TEXT NOT NULL,
    room_id TEXT NOT NULL,
    data BLOB NOT NULL,
    PRIMARY KEY (room_id, id),
    FOREIGN KEY (room_id, id) REFERENCES messages(room_id, id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS reactions (
    room_id TEXT NOT NULL,
    message_id TEXT NOT NULL,
    emoji TEXT NOT NULL,
    count INTEGER NOT NULL,
    PRIMARY KEY (room_id, message_id, emoji),
    FOREIGN KEY (room_id, message_id) REFERENCES messages(room_id, id) ON DELETE CASCADE
);
";

/// Корень служебного префикса at-rest конвертов. Открытые значения,
/// начинающиеся с `tcenc:`, зарезервированы под шифртекст и не возвращаются
/// вызывающему как plaintext.
const AT_REST_PREFIX_ROOT: &str = "tcenc:";
/// Текущая версия текстового конверта: `tcenc:v1:<base64(nonce || ct+tag)>`.
const AT_REST_TEXT_PREFIX: &str = "tcenc:v1:";
/// Магия бинарного конверта (PSK): `tcenc:v1:` + nonce(12) + ct+tag.
const AT_REST_BLOB_MAGIC: &[u8] = b"tcenc:v1:";
/// Домен AAD, чтобы шифртекст хранилища нельзя было переиспользовать в
/// протокольных/других контекстах с тем же ключом.
const AT_REST_AAD_DOMAIN: &[u8] = b"trainchat:storage-at-rest:v1";

/// AAD = домен || 0 || таблица || 0 || поле || 0 || id строки.
/// Таблица и поле — константы без NUL, id идёт последним, поэтому склейка
/// однозначна: подмена строки, поля или таблицы ломает проверку GCM.
fn at_rest_aad(table: &str, field: &str, id: &str) -> Vec<u8> {
    let mut aad =
        Vec::with_capacity(AT_REST_AAD_DOMAIN.len() + table.len() + field.len() + id.len() + 3);
    aad.extend_from_slice(AT_REST_AAD_DOMAIN);
    aad.push(0);
    aad.extend_from_slice(table.as_bytes());
    aad.push(0);
    aad.extend_from_slice(field.as_bytes());
    aad.push(0);
    aad.extend_from_slice(id.as_bytes());
    aad
}

/// Шифрует значение поля: случайный 12-байтный nonce + AES-256-GCM.
/// Возвращает `nonce || ciphertext || tag`.
fn seal_field(
    key: &[u8; KEY_SIZE],
    table: &str,
    field: &str,
    id: &str,
    plaintext: &[u8],
) -> Result<Vec<u8>> {
    let mut nonce = [0u8; NONCE_SIZE];
    OsRng.fill_bytes(&mut nonce);
    let aad = at_rest_aad(table, field, id);
    let ciphertext = aes_gcm_encrypt(key, &nonce, plaintext, Some(&aad))?;
    let mut out = Vec::with_capacity(NONCE_SIZE + ciphertext.len());
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&ciphertext);
    Ok(out)
}

/// Расшифровывает `nonce || ciphertext || tag`, проверяя AAD таблицы/поля/id.
fn open_field(
    key: &[u8; KEY_SIZE],
    table: &str,
    field: &str,
    id: &str,
    payload: &[u8],
) -> Result<Vec<u8>> {
    if payload.len() < NONCE_SIZE + TAG_SIZE {
        return Err(Error::crypto(format!(
            "ciphertext for {table}.{field} (id {id:?}) is truncated"
        )));
    }
    let (nonce, ciphertext) = payload.split_at(NONCE_SIZE);
    let mut nonce_bytes = [0u8; NONCE_SIZE];
    nonce_bytes.copy_from_slice(nonce);
    let aad = at_rest_aad(table, field, id);
    aes_gcm_decrypt(key, &nonce_bytes, ciphertext, Some(&aad)).map_err(|_| {
        Error::crypto(format!(
            "cannot decrypt {table}.{field} (id {id:?}): ciphertext is corrupted or the at-rest key changed"
        ))
    })
}

/// Унаследованное открытое текстовое поле (не конверт `tcenc:`).
fn is_legacy_text(raw: &str) -> bool {
    !raw.starts_with(AT_REST_PREFIX_ROOT)
}

/// Унаследованное открытое BLOB-поле (не конверт `tcenc:`).
fn is_legacy_blob(raw: &[u8]) -> bool {
    !raw.starts_with(AT_REST_PREFIX_ROOT.as_bytes())
}

/// Прежний формат вложений: `[1][nonce 12][ciphertext+tag]`.
fn attachment_is_sealed(raw: &[u8]) -> bool {
    raw.len() >= 1 + NONCE_SIZE + TAG_SIZE && raw[0] == 1
}

/// Запечатывает текстовое поле заданным ключом (не текущим ключом `Store`).
fn seal_text_with_key(
    key: &[u8; KEY_SIZE],
    table: &str,
    field: &str,
    id: &str,
    value: &str,
) -> Result<String> {
    let sealed = seal_field(key, table, field, id, value.as_bytes())?;
    let mut out = String::with_capacity(AT_REST_TEXT_PREFIX.len() + sealed.len().div_ceil(3) * 4);
    out.push_str(AT_REST_TEXT_PREFIX);
    BASE64_STANDARD.encode_string(sealed, &mut out);
    Ok(out)
}

/// Открывает только запечатанное (`tcenc:v1:`) текстовое поле заданным ключом,
/// без legacy/downgrade-проверок вызывающего `Store`. Нужна ротации: публичный
/// `open_text` при `at_rest_ready` отклоняет plaintext, но ротация должна
/// открывать конверты старым ключом в обход этой проверки.
fn open_sealed_text_with_key(
    key: &[u8; KEY_SIZE],
    table: &str,
    field: &str,
    id: &str,
    raw: &str,
) -> Result<String> {
    let Some(encoded) = raw.strip_prefix(AT_REST_TEXT_PREFIX) else {
        return Err(Error::crypto(format!(
            "unsupported at-rest ciphertext version in {table}.{field} (id {id:?})"
        )));
    };
    let payload = BASE64_STANDARD.decode(encoded).map_err(|_| {
        Error::crypto(format!(
            "malformed at-rest ciphertext in {table}.{field} (id {id:?})"
        ))
    })?;
    let plaintext = open_field(key, table, field, id, &payload)?;
    String::from_utf8(plaintext).map_err(|_| {
        Error::crypto(format!(
            "at-rest plaintext for {table}.{field} (id {id:?}) is not valid UTF-8"
        ))
    })
}

/// Запечатывает BLOB-поле заданным ключом в бинарный конверт.
fn seal_blob_with_key(
    key: &[u8; KEY_SIZE],
    table: &str,
    field: &str,
    id: &str,
    value: &[u8],
) -> Result<Vec<u8>> {
    let sealed = seal_field(key, table, field, id, value)?;
    let mut out = Vec::with_capacity(AT_REST_BLOB_MAGIC.len() + sealed.len());
    out.extend_from_slice(AT_REST_BLOB_MAGIC);
    out.extend_from_slice(&sealed);
    Ok(out)
}

/// Открывает только запечатанное BLOB-поле заданным ключом (см.
/// [`open_sealed_text_with_key`] о bypass-пути без downgrade-проверок).
fn open_sealed_blob_with_key(
    key: &[u8; KEY_SIZE],
    table: &str,
    field: &str,
    id: &str,
    raw: &[u8],
) -> Result<Vec<u8>> {
    let Some(payload) = raw.strip_prefix(AT_REST_BLOB_MAGIC) else {
        return Err(Error::crypto(format!(
            "unsupported at-rest ciphertext version in {table}.{field} (id {id:?})"
        )));
    };
    open_field(key, table, field, id, payload)
}

/// Запечатывает вложение заданным ключом в формате `[1][nonce][ct+tag]`
/// (AAD = составной id из `message_aad_id`).
fn seal_attachment_with_key(key: &[u8; KEY_SIZE], id: &str, data: &[u8]) -> Result<Vec<u8>> {
    let mut nonce = [0u8; NONCE_SIZE];
    OsRng.fill_bytes(&mut nonce);
    let ciphertext = aes_gcm_encrypt(key, &nonce, data, Some(id.as_bytes()))?;
    let mut out = Vec::with_capacity(1 + nonce.len() + ciphertext.len());
    out.push(1);
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&ciphertext);
    Ok(out)
}

/// Открывает вложение заданным ключом; незапечаданные данные — ошибка.
fn open_attachment_with_key(key: &[u8; KEY_SIZE], id: &str, data: &[u8]) -> Result<Vec<u8>> {
    if !attachment_is_sealed(data) {
        return Err(Error::crypto("attachment is not encrypted"));
    }
    let mut nonce = [0u8; NONCE_SIZE];
    nonce.copy_from_slice(&data[1..1 + NONCE_SIZE]);
    aes_gcm_decrypt(key, &nonce, &data[1 + NONCE_SIZE..], Some(id.as_bytes()))
}

// Длина в байтах отделяет комнату от произвольного id без неоднозначной склейки.
fn message_aad_id(room: &str, id: &str) -> String {
    format!("room:{}:{room}{id}", room.len())
}

/// Строки комнат/сообщений/фильмов для прохода перешифровки.
type RoomRowForReseal = (String, String, Option<Vec<u8>>, Option<String>);
type MessageRowForReseal = (String, String, String, Option<String>, Option<String>);
type MovieRowForReseal = (String, String, String, Option<String>);

/// Режим перешифровки в транзакции: миграция legacy текущим ключом либо
/// ротация ключом `old_key` в `new_key` ключ.
#[derive(Clone, Copy)]
enum AtRestReseal<'a> {
    Migrate,
    Rotate {
        old_key: &'a [u8; KEY_SIZE],
        new_key: &'a [u8; KEY_SIZE],
    },
}

pub struct Store {
    conn: Connection,
    at_rest_key: Option<[u8; 32]>,
    /// true только после успешного `set_at_rest_key`: после этого открытый
    /// текст в защищённых полях — признак downgrade-атаки, а не легаси.
    at_rest_ready: bool,
    /// R06: тестовый инжектор отказа уже ПОСЛЕ commit (очистка WAL/VACUUM).
    #[cfg(test)]
    fail_next_cleanup: std::sync::atomic::AtomicBool,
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

    fn from_connection(mut conn: Connection) -> Result<Self> {
        conn.execute_batch(SCHEMA)?;
        let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        tx.execute_batch(CHAT_SCHEMA)?;
        let version: i64 = tx.pragma_query_value(None, "user_version", |r| r.get(0))?;
        if !(0..=2).contains(&version) {
            return Err(Error::invalid("unsupported chat schema version"));
        }
        let legacy: bool = tx.query_row(
            "SELECT pk = 0 FROM pragma_table_info('messages') WHERE name = 'room_id'",
            [],
            |r| r.get(0),
        )?;
        if legacy {
            // Старый id был глобальным. Сохраняем порядок сообщений с равным временем.
            tx.execute_batch(
                "
                DROP INDEX idx_messages_room_time;
                ALTER TABLE reactions RENAME TO old_reactions;
                ALTER TABLE attachments RENAME TO old_attachments;
                ALTER TABLE messages RENAME TO old_messages;
            ",
            )?;
            tx.execute_batch(CHAT_SCHEMA)?;
            tx.execute_batch(
                "
                INSERT INTO messages SELECT * FROM old_messages ORDER BY rowid;
                INSERT INTO attachments SELECT * FROM old_attachments;
                INSERT INTO reactions(room_id, message_id, emoji, count)
                  SELECT m.room_id, r.message_id, r.emoji, r.count
                  FROM old_reactions r LEFT JOIN old_messages m ON m.id = r.message_id;
                DROP TABLE old_reactions;
                DROP TABLE old_attachments;
                DROP TABLE old_messages;
                PRAGMA user_version = 1;
            ",
            )?;
        } else if version == 0 {
            tx.pragma_update(None, "user_version", 2)?;
        }
        // Мягкая миграция ранних сборок Rust-версии: добавляем новые колонки,
        // если таблица rooms уже существовала без них.
        add_room_column_if_missing(&tx, "host_address", "TEXT")?;
        add_room_column_if_missing(&tx, "port", "INTEGER NOT NULL DEFAULT 8988")?;
        add_room_column_if_missing(&tx, "host_signing_key", "BLOB")?;
        tx.commit()?;
        Ok(Self {
            conn,
            at_rest_key: None,
            at_rest_ready: false,
            #[cfg(test)]
            fail_next_cleanup: std::sync::atomic::AtomicBool::new(false),
        })
    }

    /// Включает шифрование чувствительных полей и вложений. Ключ — 32 байта.
    ///
    /// Если в БД остались поля старого открытого формата, они перешифровываются
    /// этим ключом. Ошибка миграции возвращается вызывающему и означает, что
    /// открывать сессию с этой БД нельзя (fail-closed).
    pub fn set_at_rest_key(&mut self, key: [u8; 32]) -> Result<()> {
        self.at_rest_key = Some(key);
        self.migrate_at_rest()?;
        self.at_rest_ready = true;
        Ok(())
    }

    /// Ротирует at-rest ключ: перешифровывает каждое защищённое значение
    /// (все поля из [`Store::migrate_at_rest`], включая вложения в формате
    /// `[1][nonce][ct+tag]`) старым ключом в новый внутри одной транзакции
    /// `BEGIN IMMEDIATE`/`COMMIT` и возвращает число перешифрованных значений.
    ///
    /// - Ключ ещё не установлен — эквивалент `set_at_rest_key(new_key)`
    ///   (legacy plaintext мигрируется новым ключом).
    /// - `new_key` равен текущему — `Ok(0)`, идемпотентно, БД не трогается.
    /// - Иначе: каждое значение открывается старым ключом и запечатывается
    ///   новым. Plaintext при `at_rest_ready == true` — признак downgrade:
    ///   ротация падает (как публичное чтение), а не «отмывает» его новым
    ///   ключом; plaintext до первой установки ключа (`at_rest_ready == false`)
    ///   мигрируется новым ключом.
    ///
    /// При любой ошибке (неверный старый ключ, битый/неподдерживаемый
    /// шифртекст, downgrade-plaintext) — `ROLLBACK`, текущий ключ и БД не
    /// меняются: данные остаются читаемыми старым ключом (fail-closed, без
    /// частичной порчи). После успешного `COMMIT` ключ заменяется на новый,
    /// выставляется `at_rest_ready`, а при `> 0` миграций вызывается
    /// `purge_removed_data` (как в `migrate_at_rest`), чтобы старые
    /// шифртексты не остались в свободных страницах/WAL. Если упадёт уже
    /// purge после коммита, ошибка вернётся, но БД и ключ в памяти уже на
    /// новом ключе — состояние согласовано, история не теряется.
    pub fn rotate_at_rest_key(&mut self, new_key: [u8; 32]) -> Result<usize> {
        let Some(old_key) = self.at_rest_key else {
            // Эквивалент set_at_rest_key, но с числом перешифрованных значений.
            self.at_rest_key = Some(new_key);
            let migrated = self.migrate_at_rest()?;
            self.at_rest_ready = true;
            return Ok(migrated);
        };
        if old_key == new_key {
            return Ok(0);
        }
        self.conn.execute_batch("BEGIN IMMEDIATE")?;
        match self.rotate_at_rest_in_tx(&old_key, &new_key) {
            Ok(rotated) => {
                if let Err(error) = self.conn.execute_batch("COMMIT") {
                    let _ = self.conn.execute_batch("ROLLBACK");
                    return Err(error.into());
                }
                self.at_rest_key = Some(new_key);
                self.at_rest_ready = true;
                if rotated > 0 {
                    self.purge_removed_data()?;
                }
                Ok(rotated)
            }
            Err(error) => {
                let _ = self.conn.execute_batch("ROLLBACK");
                Err(error)
            }
        }
    }

    fn at_rest_key(&self) -> Option<&[u8; KEY_SIZE]> {
        self.at_rest_key.as_ref()
    }

    /// Шифрует текстовое поле в конверт `tcenc:v1:<base64(nonce||ct+tag)>`.
    /// Без ключа возвращает значение как есть (режим unit-тестов/открытой БД).
    fn seal_text(&self, table: &str, field: &str, id: &str, value: &str) -> Result<String> {
        let Some(key) = self.at_rest_key() else {
            return Ok(value.to_owned());
        };
        seal_text_with_key(key, table, field, id, value)
    }

    /// Обратное к [`Store::seal_text`]: plaintext-совместимый разбор.
    /// Без префикса `tcenc:` значение считается старым открытым текстом.
    fn open_text(&self, table: &str, field: &str, id: &str, raw: &str) -> Result<String> {
        let Some(key) = self.at_rest_key() else {
            if raw.starts_with(AT_REST_PREFIX_ROOT) {
                return Err(Error::crypto(format!(
                    "{table}.{field} (id {id:?}) is encrypted at rest, but no at-rest key is set"
                )));
            }
            return Ok(raw.to_owned());
        };
        if !raw.starts_with(AT_REST_PREFIX_ROOT) {
            if self.at_rest_ready {
                return Err(Error::crypto(format!(
                    "downgrade: {table}.{field} (id {id:?}) is plaintext after at-rest key was installed"
                )));
            }
            return Ok(raw.to_owned());
        }
        open_sealed_text_with_key(key, table, field, id, raw)
    }

    fn seal_opt_text(
        &self,
        table: &str,
        field: &str,
        id: &str,
        value: Option<&str>,
    ) -> Result<Option<String>> {
        value
            .map(|value| self.seal_text(table, field, id, value))
            .transpose()
    }

    fn open_opt_text(
        &self,
        table: &str,
        field: &str,
        id: &str,
        raw: Option<&str>,
    ) -> Result<Option<String>> {
        raw.map(|raw| self.open_text(table, field, id, raw))
            .transpose()
    }

    /// Шифрует BLOB-поле в бинарный конверт `b"tcenc:v1:" || nonce || ct+tag`.
    fn seal_blob_field(&self, table: &str, field: &str, id: &str, value: &[u8]) -> Result<Vec<u8>> {
        let Some(key) = self.at_rest_key() else {
            return Ok(value.to_vec());
        };
        seal_blob_with_key(key, table, field, id, value)
    }

    /// Обратное к [`Store::seal_blob_field`]; значения без `tcenc:` — старый
    /// открытый BLOB.
    fn open_blob_field(&self, table: &str, field: &str, id: &str, raw: &[u8]) -> Result<Vec<u8>> {
        let Some(key) = self.at_rest_key() else {
            if raw.starts_with(AT_REST_PREFIX_ROOT.as_bytes()) {
                return Err(Error::crypto(format!(
                    "{table}.{field} (id {id:?}) is encrypted at rest, but no at-rest key is set"
                )));
            }
            return Ok(raw.to_vec());
        };
        if !raw.starts_with(AT_REST_PREFIX_ROOT.as_bytes()) {
            if self.at_rest_ready {
                return Err(Error::crypto(format!(
                    "downgrade: {table}.{field} (id {id:?}) is plaintext after at-rest key was installed"
                )));
            }
            return Ok(raw.to_vec());
        }
        open_sealed_blob_with_key(key, table, field, id, raw)
    }

    fn seal_opt_blob(
        &self,
        table: &str,
        field: &str,
        id: &str,
        value: Option<&[u8]>,
    ) -> Result<Option<Vec<u8>>> {
        value
            .map(|value| self.seal_blob_field(table, field, id, value))
            .transpose()
    }

    fn open_opt_blob(
        &self,
        table: &str,
        field: &str,
        id: &str,
        raw: Option<&[u8]>,
    ) -> Result<Option<Vec<u8>>> {
        raw.map(|raw| self.open_blob_field(table, field, id, raw))
            .transpose()
    }

    fn seal_blob(&self, id: &str, data: &[u8]) -> Result<Vec<u8>> {
        match &self.at_rest_key {
            None => Ok(data.to_vec()),
            Some(key) => seal_attachment_with_key(key, id, data),
        }
    }

    fn open_blob(&self, id: &str, data: &[u8]) -> Result<Vec<u8>> {
        match &self.at_rest_key {
            None => Ok(data.to_vec()),
            Some(key) => open_attachment_with_key(key, id, data),
        }
    }

    /// Перешифровывает унаследованные открытые значения (`tcenc:`-конверты не
    /// трогает) текущим ключом и уплотняет файл, чтобы plaintext не остался в
    /// свободных страницах/WAL. Возвращает число перешифрованных значений;
    /// повторный вызов после успешной миграции возвращает `0`. Без ключа — `0`.
    ///
    /// Обычно вызывать не нужно: `set_at_rest_key` уже запускает миграцию.
    /// Метод полезен, если нужен явный результат/ошибка или повтор после сбоя.
    pub fn migrate_at_rest(&self) -> Result<usize> {
        if self.at_rest_key.is_none() {
            return Ok(0);
        }
        self.conn.execute_batch("BEGIN IMMEDIATE")?;
        let result = self.migrate_at_rest_in_tx();
        match result {
            Ok(migrated) => {
                self.conn.execute_batch("COMMIT")?;
                if migrated > 0 {
                    self.purge_removed_data()?;
                }
                Ok(migrated)
            }
            Err(error) => {
                let _ = self.conn.execute_batch("ROLLBACK");
                Err(error)
            }
        }
    }

    fn migrate_at_rest_in_tx(&self) -> Result<usize> {
        self.reseal_at_rest_in_tx(AtRestReseal::Migrate)
    }

    fn rotate_at_rest_in_tx(
        &self,
        old_key: &[u8; KEY_SIZE],
        new_key: &[u8; KEY_SIZE],
    ) -> Result<usize> {
        self.reseal_at_rest_in_tx(AtRestReseal::Rotate { old_key, new_key })
    }

    /// Текстовое поле для перешифровки: `None` — значение не трогаем (уже
    /// конверт при миграции legacy), `Some` — новая строка для `UPDATE`.
    /// Ротация идёт в обход публичных `open_*`: запечатанное открывается
    /// напрямую старым ключом, иначе `at_rest_ready` заблокировал бы саму
    /// ротацию как downgrade. Plaintext при ротации обрабатывается как в
    /// публичном чтении: до установки ключа — legacy (мигрируем новым
    /// ключом), после — downgrade-ошибка с откатом всей ротации.
    fn reseal_text_field(
        &self,
        mode: AtRestReseal<'_>,
        table: &str,
        field: &str,
        id: &str,
        raw: &str,
    ) -> Result<Option<String>> {
        match mode {
            AtRestReseal::Migrate => {
                if is_legacy_text(raw) {
                    Ok(Some(self.seal_text(table, field, id, raw)?))
                } else {
                    Ok(None)
                }
            }
            AtRestReseal::Rotate { old_key, new_key } => {
                if is_legacy_text(raw) {
                    if self.at_rest_ready {
                        return Err(Error::crypto(format!(
                            "downgrade: {table}.{field} (id {id:?}) is plaintext after at-rest key was installed"
                        )));
                    }
                    Ok(Some(seal_text_with_key(new_key, table, field, id, raw)?))
                } else {
                    let plain = open_sealed_text_with_key(old_key, table, field, id, raw)?;
                    Ok(Some(seal_text_with_key(new_key, table, field, id, &plain)?))
                }
            }
        }
    }

    /// BLOB-вариант [`Store::reseal_text_field`] (бинарный конверт `tcenc:v1:`).
    fn reseal_blob_field(
        &self,
        mode: AtRestReseal<'_>,
        table: &str,
        field: &str,
        id: &str,
        raw: &[u8],
    ) -> Result<Option<Vec<u8>>> {
        match mode {
            AtRestReseal::Migrate => {
                if is_legacy_blob(raw) {
                    Ok(Some(self.seal_blob_field(table, field, id, raw)?))
                } else {
                    Ok(None)
                }
            }
            AtRestReseal::Rotate { old_key, new_key } => {
                if is_legacy_blob(raw) {
                    if self.at_rest_ready {
                        return Err(Error::crypto(format!(
                            "downgrade: {table}.{field} (id {id:?}) is plaintext after at-rest key was installed"
                        )));
                    }
                    Ok(Some(seal_blob_with_key(new_key, table, field, id, raw)?))
                } else {
                    let plain = open_sealed_blob_with_key(old_key, table, field, id, raw)?;
                    Ok(Some(seal_blob_with_key(new_key, table, field, id, &plain)?))
                }
            }
        }
    }

    /// Вложение для перешифровки. Формат один и тот же (`[1][nonce][ct+tag]`,
    /// AAD = id): при ротации перешифровывается старым ключом в новый,
    /// незапечатанное — legacy до установки ключа и downgrade после.
    fn reseal_attachment(
        &self,
        mode: AtRestReseal<'_>,
        id: &str,
        raw: &[u8],
    ) -> Result<Option<Vec<u8>>> {
        match mode {
            AtRestReseal::Migrate => {
                if attachment_is_sealed(raw) {
                    Ok(None)
                } else {
                    Ok(Some(self.seal_blob(id, raw)?))
                }
            }
            AtRestReseal::Rotate { old_key, new_key } => {
                if attachment_is_sealed(raw) {
                    let plain = open_attachment_with_key(old_key, id, raw)?;
                    Ok(Some(seal_attachment_with_key(new_key, id, &plain)?))
                } else if self.at_rest_ready {
                    Err(Error::crypto(format!(
                        "downgrade: attachments.data (id {id:?}) is plaintext after at-rest key was installed"
                    )))
                } else {
                    Ok(Some(seal_attachment_with_key(new_key, id, raw)?))
                }
            }
        }
    }

    fn fetch_rooms_for_reseal(&self) -> Result<Vec<RoomRowForReseal>> {
        let mut stmt = self
            .conn
            .prepare("SELECT id, name, psk, host_address FROM rooms")?;
        let rows = stmt
            .query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, Option<Vec<u8>>>(2)?,
                    row.get::<_, Option<String>>(3)?,
                ))
            })?
            .collect::<std::result::Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    fn fetch_messages_for_reseal(&self) -> Result<Vec<MessageRowForReseal>> {
        let mut stmt = self
            .conn
            .prepare("SELECT room_id, id, text, sender_name, reply_to FROM messages")?;
        let rows = stmt
            .query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, Option<String>>(3)?,
                    row.get::<_, Option<String>>(4)?,
                ))
            })?
            .collect::<std::result::Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    fn fetch_settings_for_reseal(&self) -> Result<Vec<(String, String)>> {
        let mut stmt = self.conn.prepare("SELECT key, value FROM settings")?;
        let rows = stmt
            .query_map([], |row| {
                Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
            })?
            .collect::<std::result::Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    fn fetch_movies_for_reseal(&self) -> Result<Vec<MovieRowForReseal>> {
        let mut stmt = self
            .conn
            .prepare("SELECT id, name, path, sha256 FROM movies")?;
        let rows = stmt
            .query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, Option<String>>(3)?,
                ))
            })?
            .collect::<std::result::Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    fn fetch_attachments_for_reseal(&self) -> Result<Vec<(String, String, Vec<u8>)>> {
        let mut stmt = self
            .conn
            .prepare("SELECT room_id, id, data FROM attachments")?;
        let rows = stmt
            .query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, Vec<u8>>(2)?,
                ))
            })?
            .collect::<std::result::Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    /// Общий проход перешифровки для миграции legacy-plaintext текущим ключом
    /// ([`AtRestReseal::Migrate`]) и ротации ключом в новый
    /// ([`AtRestReseal::Rotate`]): одни и те же таблицы/поля, разница только в
    /// `reseal_*_field`. Вызывающий обязан держать транзакцию.
    fn reseal_at_rest_in_tx(&self, mode: AtRestReseal<'_>) -> Result<usize> {
        let mut resealed = 0usize;

        for (id, name, psk, host_address) in self.fetch_rooms_for_reseal()? {
            let new_name = self.reseal_text_field(mode, "rooms", "name", &id, &name)?;
            let new_psk = match psk.as_deref() {
                Some(raw) => self.reseal_blob_field(mode, "rooms", "psk", &id, raw)?,
                None => None,
            };
            let new_host_address = match host_address.as_deref() {
                Some(raw) => self.reseal_text_field(mode, "rooms", "host_address", &id, raw)?,
                None => None,
            };
            if new_name.is_some() || new_psk.is_some() || new_host_address.is_some() {
                resealed += usize::from(new_name.is_some())
                    + usize::from(new_psk.is_some())
                    + usize::from(new_host_address.is_some());
                self.conn.execute(
                    "UPDATE rooms SET name = ?1, psk = ?2, host_address = ?3 WHERE id = ?4",
                    params![
                        new_name.unwrap_or(name),
                        new_psk.or(psk),
                        new_host_address.or(host_address),
                        id
                    ],
                )?;
            }
        }

        // v1 — таблицы уже разделены по комнатам, но старые конверты ещё
        // привязаны к одному id. Мигрируем их один раз при получении ключа.
        let legacy: bool = self.conn.query_row(
            "SELECT user_version = 1 FROM pragma_user_version",
            [],
            |r| r.get(0),
        )?;
        for (room, id, text, sender_name, reply_to) in self.fetch_messages_for_reseal()? {
            let scoped = message_aad_id(&room, &id);
            let reseal = |field: &str, raw: &str| -> Result<Option<String>> {
                if legacy && !is_legacy_text(raw) {
                    let plain = self.open_text("messages", field, &id, raw)?;
                    return Ok(Some(self.seal_text("messages", field, &scoped, &plain)?));
                }
                self.reseal_text_field(mode, "messages", field, &scoped, raw)
            };
            let new_text = reseal("text", &text)?;
            let new_sender_name = match sender_name.as_deref() {
                Some(raw) => reseal("sender_name", raw)?,
                None => None,
            };
            let new_reply_to = match reply_to.as_deref() {
                Some(raw) => reseal("reply_to", raw)?,
                None => None,
            };
            if new_text.is_some() || new_sender_name.is_some() || new_reply_to.is_some() {
                resealed += usize::from(new_text.is_some())
                    + usize::from(new_sender_name.is_some())
                    + usize::from(new_reply_to.is_some());
                self.conn.execute(
                    "UPDATE messages SET text = ?1, sender_name = ?2, reply_to = ?3 WHERE id = ?4 AND room_id = ?5",
                    params![
                        new_text.unwrap_or(text),
                        new_sender_name.or(sender_name),
                        new_reply_to.or(reply_to),
                        id, room
                    ],
                )?;
            }
        }

        for (key, value) in self.fetch_settings_for_reseal()? {
            if let Some(sealed) = self.reseal_text_field(mode, "settings", "value", &key, &value)? {
                self.conn.execute(
                    "UPDATE settings SET value = ?1 WHERE key = ?2",
                    params![sealed, key],
                )?;
                resealed += 1;
            }
        }

        for (id, name, path, sha256) in self.fetch_movies_for_reseal()? {
            let new_name = self.reseal_text_field(mode, "movies", "name", &id, &name)?;
            let new_path = self.reseal_text_field(mode, "movies", "path", &id, &path)?;
            let new_sha256 = match sha256.as_deref() {
                Some(raw) => self.reseal_text_field(mode, "movies", "sha256", &id, raw)?,
                None => None,
            };
            if new_name.is_some() || new_path.is_some() || new_sha256.is_some() {
                resealed += usize::from(new_name.is_some())
                    + usize::from(new_path.is_some())
                    + usize::from(new_sha256.is_some());
                self.conn.execute(
                    "UPDATE movies SET name = ?1, path = ?2, sha256 = ?3 WHERE id = ?4",
                    params![
                        new_name.unwrap_or(name),
                        new_path.unwrap_or(path),
                        new_sha256.or(sha256),
                        id
                    ],
                )?;
            }
        }

        for (room, id, data) in self.fetch_attachments_for_reseal()? {
            let scoped = message_aad_id(&room, &id);
            let sealed = if legacy && attachment_is_sealed(&data) {
                Some(self.seal_blob(&scoped, &self.open_blob(&id, &data)?)?)
            } else {
                self.reseal_attachment(mode, &scoped, &data)?
            };
            if let Some(sealed) = sealed {
                self.conn.execute(
                    "UPDATE attachments SET data = ?1 WHERE id = ?2 AND room_id = ?3",
                    params![sealed, id, room],
                )?;
                resealed += 1;
            }
        }

        if legacy {
            self.conn.pragma_update(None, "user_version", 2)?;
        }
        Ok(resealed)
    }

    /// Сбрасывает WAL в основной файл и усекает его.
    fn checkpoint_wal(&self) -> Result<()> {
        // PRAGMA возвращает строку (busy, log, checkpointed). busy != 0 значит,
        // что другой читатель не дал усечь WAL; не считаем это ошибкой здесь —
        // следующий VACUUM сам потребует монопольного доступа и сообщит busy.
        let _ = self
            .conn
            .query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |row| {
                Ok((
                    row.get::<_, i64>(0)?,
                    row.get::<_, i64>(1)?,
                    row.get::<_, i64>(2)?,
                ))
            })?;
        Ok(())
    }

    /// Выполняет изменение БД атомарно: `BEGIN IMMEDIATE`/`COMMIT` на верхнем
    /// уровне либо `SAVEPOINT`/`RELEASE`, если соединение уже находится во
    /// внешней транзакции. При любой ошибке изменения откатываются (включая
    /// отказ `COMMIT`), наружу возвращается ошибка.
    fn in_transaction<T>(&self, body: impl FnOnce() -> Result<T>) -> Result<T> {
        if !self.conn.is_autocommit() {
            let savepoint = format!("tc_sp_{}", NEXT_SAVEPOINT.fetch_add(1, Ordering::Relaxed));
            self.conn.execute_batch(&format!("SAVEPOINT {savepoint}"))?;
            match body() {
                Ok(value) => match self.conn.execute_batch(&format!("RELEASE {savepoint}")) {
                    Ok(()) => Ok(value),
                    Err(error) => {
                        let _ = self.conn.execute_batch(&format!(
                            "ROLLBACK TO {savepoint}; RELEASE {savepoint}"
                        ));
                        Err(error.into())
                    }
                },
                Err(error) => {
                    let _ = self
                        .conn
                        .execute_batch(&format!("ROLLBACK TO {savepoint}; RELEASE {savepoint}"));
                    Err(error)
                }
            }
        } else {
            self.conn.execute_batch("BEGIN IMMEDIATE")?;
            match body() {
                Ok(value) => match self.conn.execute_batch("COMMIT") {
                    Ok(()) => Ok(value),
                    Err(error) => {
                        let _ = self.conn.execute_batch("ROLLBACK");
                        Err(error.into())
                    }
                },
                Err(error) => {
                    let _ = self.conn.execute_batch("ROLLBACK");
                    Err(error)
                }
            }
        }
    }

    /// После успешного COMMIT очистки: разделяет ошибку очистки WAL/VACUUM
    /// (данные уже удалены) от ошибки изменения БД (откат, данные на месте).
    fn finish_cleanup(&self) -> CleanupOutcome {
        #[cfg(test)]
        if self.fail_next_cleanup.swap(false, Ordering::SeqCst) {
            return CleanupOutcome::CleanupPending(Error::invalid(
                "injected cleanup failure after commit",
            ));
        }
        match self.purge_removed_data() {
            Ok(()) => CleanupOutcome::Clean,
            Err(error) => CleanupOutcome::CleanupPending(error),
        }
    }

    /// Повтор очистки WAL/VACUUM после [`CleanupOutcome::CleanupPending`].
    pub fn retry_purge_removed_data(&self) -> Result<()> {
        self.purge_removed_data()
    }

    /// Удаляет старые версии строк из файла: WAL → VACUUM → WAL.
    /// `secure_delete = ON` затирает освобождённые ячейки, VACUUM пересобирает
    /// файл без свободных страниц, а чекпоинты не дают старым кадрам WAL
    /// пережить очистку.
    fn purge_removed_data(&self) -> Result<()> {
        self.checkpoint_wal()?;
        self.conn.execute_batch("VACUUM")?;
        // VACUUM в режиме WAL сам пишет через WAL — усекаем его ещё раз.
        self.checkpoint_wal()?;
        Ok(())
    }

    pub fn upsert_room(&self, room: &RoomSummary) -> Result<()> {
        let name = self.seal_text("rooms", "name", &room.id, &room.name)?;
        let psk = self.seal_opt_blob("rooms", "psk", &room.id, room.psk.as_deref())?;
        let host_address = self.seal_opt_text(
            "rooms",
            "host_address",
            &room.id,
            room.host_address.as_deref(),
        )?;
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
                name,
                room.role.as_str(),
                psk,
                room.last_connected_at_millis,
                host_address,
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
        let rows = stmt
            .query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, Option<Vec<u8>>>(3)?,
                    row.get::<_, i64>(4)?,
                    row.get::<_, Option<String>>(5)?,
                    row.get::<_, i64>(6).unwrap_or(8988),
                    row.get::<_, Option<Vec<u8>>>(7)?,
                ))
            })?
            .collect::<std::result::Result<Vec<_>, _>>()?;
        drop(stmt);
        let mut out = Vec::with_capacity(rows.len());
        for (id, name, role, psk, last_connected_at_millis, host_address, port, host_signing_key) in
            rows
        {
            let name = self.open_text("rooms", "name", &id, &name)?;
            let psk = self.open_opt_blob("rooms", "psk", &id, psk.as_deref())?;
            let host_address =
                self.open_opt_text("rooms", "host_address", &id, host_address.as_deref())?;
            out.push(RoomSummary {
                id,
                name,
                role: Role::parse(&role).unwrap_or(Role::Guest),
                psk,
                last_connected_at_millis,
                host_address,
                port: port as u16,
                host_signing_key,
            });
        }
        Ok(out)
    }

    pub fn delete_room(&self, room_id: &str) -> Result<CleanupOutcome> {
        self.in_transaction(|| {
            self.conn.execute(
                "DELETE FROM attachments WHERE room_id = ?1",
                params![room_id],
            )?;
            self.conn
                .execute("DELETE FROM rooms WHERE id = ?1", params![room_id])?;
            Ok(())
        })?;
        Ok(self.finish_cleanup())
    }

    /// Очищает историю сообщений всех комнат (настройки и комнаты остаются).
    pub fn clear_messages(&self) -> Result<CleanupOutcome> {
        self.in_transaction(|| {
            self.conn.execute("DELETE FROM attachments", [])?;
            self.conn.execute("DELETE FROM reactions", [])?;
            self.conn.execute("DELETE FROM messages", [])?;
            Ok(())
        })?;
        Ok(self.finish_cleanup())
    }

    /// Сбрасывает комнаты и связанные данные: комнаты, историю сообщений,
    /// реакции и вложения, а также привязанные к комнатам служебные записи
    /// settings (`pending_reply_v1`, `last_session_v1`, `trusted_guests_v1:*`).
    /// Несвязанные настройки и медиатека сохраняются. Всё выполняется в одной
    /// транзакции R06: при ошибке не меняется ничего.
    pub fn clear_rooms(&self) -> Result<CleanupOutcome> {
        self.in_transaction(|| {
            self.conn.execute("DELETE FROM attachments", [])?;
            self.conn.execute("DELETE FROM reactions", [])?;
            self.conn.execute("DELETE FROM messages", [])?;
            self.conn.execute("DELETE FROM rooms", [])?;
            self.conn.execute(
                "DELETE FROM settings
                 WHERE key IN ('pending_reply_v1', 'last_session_v1')
                    OR key GLOB 'trusted_guests_v1:*'",
                [],
            )?;
            Ok(())
        })?;
        Ok(self.finish_cleanup())
    }

    /// Точечная запись сообщения (текст, вложение и реакции) атомарно: при
    /// ошибке любого шага или отказе COMMIT не меняется ничего. Если
    /// вызывающий уже открыл внешнюю транзакцию, используется SAVEPOINT.
    pub fn upsert_message(&self, message: &ChatMessage) -> Result<()> {
        self.in_transaction(|| self.write_message_row(message))
    }

    /// Запись одной строки с вложениями и реакциями БЕЗ открытия своей
    /// транзакции: вызывающий (`upsert_message`/`upsert_messages`) уже держит
    /// транзакцию или savepoint.
    fn write_message_row(&self, message: &ChatMessage) -> Result<()> {
        let scoped = message_aad_id(&message.room_id, &message.id);
        let text = self.seal_text("messages", "text", &scoped, &message.text)?;
        let reply_to =
            self.seal_opt_text("messages", "reply_to", &scoped, message.reply_to.as_deref())?;
        let sender_name = self.seal_opt_text(
            "messages",
            "sender_name",
            &scoped,
            message.sender_name.as_deref(),
        )?;
        let changed = self.conn.execute(
            "INSERT INTO messages(
                id, room_id, text, sent_at_millis, is_mine, status, reply_to,
                sender_id, sender_name, sender_key, is_system, edited_at_millis, deleted
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)
             ON CONFLICT(room_id, id) DO UPDATE SET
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
                deleted = excluded.deleted
             WHERE messages.sender_key IS excluded.sender_key
               AND messages.sender_id IS excluded.sender_id
               AND messages.is_mine = excluded.is_mine
               AND messages.is_system = excluded.is_system",
            params![
                message.id,
                message.room_id,
                text,
                message.sent_at_millis,
                message.is_mine as i64,
                message.status.as_str(),
                reply_to,
                message.sender_id,
                sender_name,
                message.sender_key,
                message.is_system as i64,
                message.edited_at_millis,
                message.deleted as i64,
            ],
        )?;

        if changed != 1 {
            return Err(Error::invalid("message author cannot change"));
        }

        match &message.image {
            Some(image) => {
                let sealed = self.seal_blob(&scoped, image)?;
                self.conn.execute(
                    "INSERT INTO attachments(id, room_id, data) VALUES (?1, ?2, ?3)
                     ON CONFLICT(room_id, id) DO UPDATE SET data = excluded.data",
                    params![message.id, message.room_id, sealed],
                )?;
            }
            None => {
                self.conn.execute(
                    "DELETE FROM attachments WHERE id = ?1 AND room_id = ?2",
                    params![message.id, message.room_id],
                )?;
            }
        }

        self.conn.execute(
            "DELETE FROM reactions WHERE message_id = ?1 AND room_id = ?2",
            params![message.id, message.room_id],
        )?;
        let mut stmt = self.conn.prepare(
            "INSERT INTO reactions(message_id, emoji, count, room_id) VALUES (?1, ?2, ?3, ?4)",
        )?;
        for (emoji, count) in &message.reactions {
            if *count > 0 {
                stmt.execute(params![message.id, emoji, *count as i64, message.room_id])?;
            }
        }
        Ok(())
    }

    /// Пакетная запись в одной транзакции (или savepoint внешней транзакции):
    /// ошибка любой строки, вложения или реакции откатывает весь пакет.
    pub fn upsert_messages(&self, messages: &[ChatMessage]) -> Result<()> {
        self.in_transaction(|| {
            for message in messages {
                self.write_message_row(message)?;
            }
            Ok(())
        })
    }

    pub fn load_messages(&self, room_id: &str) -> Result<Vec<ChatMessage>> {
        let mut stmt = self.conn.prepare(
            "SELECT m.id, m.room_id, m.text, m.sent_at_millis, m.is_mine, m.status,
                    m.reply_to, a.data, m.sender_id, m.sender_name, m.sender_key,
                    m.is_system, m.edited_at_millis, m.deleted
             FROM messages m
             LEFT JOIN attachments a ON a.id = m.id AND a.room_id = m.room_id
             WHERE m.room_id = ?1
             ORDER BY m.sent_at_millis, m.rowid",
        )?;
        let mut index: HashMap<String, usize> = HashMap::new();
        let mut out: Vec<ChatMessage> = Vec::new();
        let rows = stmt
            .query_map(params![room_id], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, i64>(3)?,
                    row.get::<_, i64>(4)?,
                    row.get::<_, String>(5)?,
                    row.get::<_, Option<String>>(6)?,
                    row.get::<_, Option<Vec<u8>>>(7)?,
                    row.get::<_, Option<String>>(8)?,
                    row.get::<_, Option<String>>(9)?,
                    row.get::<_, Option<Vec<u8>>>(10)?,
                    row.get::<_, i64>(11)?,
                    row.get::<_, Option<i64>>(12)?,
                    row.get::<_, i64>(13)?,
                ))
            })?
            .collect::<std::result::Result<Vec<_>, _>>()?;
        drop(stmt);
        for (
            id,
            room_id,
            text,
            sent_at_millis,
            is_mine,
            status,
            reply_to,
            raw_image,
            sender_id,
            sender_name,
            sender_key,
            is_system,
            edited_at_millis,
            deleted,
        ) in rows
        {
            // Ошибка расшифровки текста — явная ошибка загрузки (например,
            // сменился ключ), а не тихий пропуск сообщения.
            let scoped = message_aad_id(&room_id, &id);
            let text = self.open_text("messages", "text", &scoped, &text)?;
            let reply_to =
                self.open_opt_text("messages", "reply_to", &scoped, reply_to.as_deref())?;
            let sender_name =
                self.open_opt_text("messages", "sender_name", &scoped, sender_name.as_deref())?;
            // Повреждённое или нерасшифрованное вложение не должно скрывать
            // всю историю комнаты: показываем сообщение без фото.
            let image = raw_image
                .as_deref()
                .and_then(|raw| self.open_blob(&scoped, raw).ok());
            let message = ChatMessage {
                id: id.clone(),
                room_id,
                text,
                sent_at_millis,
                is_mine: is_mine != 0,
                status: MessageStatus::parse(&status).unwrap_or(MessageStatus::Sent),
                reply_to,
                image,
                sender_id,
                sender_name,
                sender_key,
                is_system: is_system != 0,
                reactions: Default::default(),
                edited_at_millis,
                deleted: deleted != 0,
            };
            index.insert(id, out.len());
            out.push(message);
        }

        let mut reactions = self.conn.prepare(
            "SELECT r.message_id, r.emoji, r.count
             FROM reactions r WHERE r.room_id = ?1",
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

    /// R27.1: точечное чтение одного сообщения по составному ключу
    /// `(room_id, id)`: не читает и не расшифровывает остальные строки
    /// комнаты, вложения других сообщений и их реакции.
    pub fn message(&self, room_id: &str, id: &str) -> Result<Option<ChatMessage>> {
        let row = self
            .conn
            .query_row(
                "SELECT m.id, m.room_id, m.text, m.sent_at_millis, m.is_mine, m.status,
                        m.reply_to, a.data, m.sender_id, m.sender_name, m.sender_key,
                        m.is_system, m.edited_at_millis, m.deleted
                 FROM messages m
                 LEFT JOIN attachments a ON a.id = m.id AND a.room_id = m.room_id
                 WHERE m.room_id = ?1 AND m.id = ?2",
                params![room_id, id],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, String>(2)?,
                        row.get::<_, i64>(3)?,
                        row.get::<_, i64>(4)?,
                        row.get::<_, String>(5)?,
                        row.get::<_, Option<String>>(6)?,
                        row.get::<_, Option<Vec<u8>>>(7)?,
                        row.get::<_, Option<String>>(8)?,
                        row.get::<_, Option<String>>(9)?,
                        row.get::<_, Option<Vec<u8>>>(10)?,
                        row.get::<_, i64>(11)?,
                        row.get::<_, Option<i64>>(12)?,
                        row.get::<_, i64>(13)?,
                    ))
                },
            )
            .optional()?;
        let Some((
            row_id,
            row_room_id,
            raw_text,
            sent_at_millis,
            is_mine,
            status,
            reply_to_raw,
            raw_image,
            sender_id,
            sender_name_raw,
            sender_key,
            is_system,
            edited_at_millis,
            deleted,
        )) = row
        else {
            return Ok(None);
        };
        let scoped = message_aad_id(&row_room_id, &row_id);
        let text = self.open_text("messages", "text", &scoped, &raw_text)?;
        let reply_to =
            self.open_opt_text("messages", "reply_to", &scoped, reply_to_raw.as_deref())?;
        let sender_name = self.open_opt_text(
            "messages",
            "sender_name",
            &scoped,
            sender_name_raw.as_deref(),
        )?;
        let image = raw_image
            .as_deref()
            .and_then(|raw| self.open_blob(&scoped, raw).ok());
        let mut reactions = std::collections::BTreeMap::new();
        {
            let mut stmt = self.conn.prepare(
                "SELECT emoji, count FROM reactions WHERE room_id = ?1 AND message_id = ?2",
            )?;
            let rows = stmt.query_map(params![room_id, id], |row| {
                Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?))
            })?;
            for row in rows {
                let (emoji, count) = row?;
                reactions.insert(emoji, count.max(0) as u32);
            }
        }
        Ok(Some(ChatMessage {
            id: row_id,
            room_id: row_room_id,
            text,
            sent_at_millis,
            is_mine: is_mine != 0,
            status: MessageStatus::parse(&status).unwrap_or(MessageStatus::Sent),
            reply_to,
            image,
            sender_id,
            sender_name,
            sender_key,
            is_system: is_system != 0,
            reactions,
            edited_at_millis,
            deleted: deleted != 0,
        }))
    }

    /// R27.1/R27.3: только метаданные для проверки авторства, статуса,
    /// удалённости и системности — без чтения и расшифровки текста,
    /// вложений и реакций.
    pub fn message_meta(&self, room_id: &str, id: &str) -> Result<Option<MessageMeta>> {
        self.conn
            .query_row(
                "SELECT is_mine, is_system, deleted, status, sender_id, sender_key
                 FROM messages WHERE room_id = ?1 AND id = ?2",
                params![room_id, id],
                |row| {
                    let status: String = row.get(3)?;
                    Ok(MessageMeta {
                        is_mine: row.get::<_, i64>(0)? != 0,
                        is_system: row.get::<_, i64>(1)? != 0,
                        deleted: row.get::<_, i64>(2)? != 0,
                        status: MessageStatus::parse(&status).unwrap_or(MessageStatus::Sent),
                        sender_id: row.get(4)?,
                        sender_key: row.get(5)?,
                    })
                },
            )
            .optional()
            .map_err(Into::into)
    }

    pub fn set_message_status(&self, room_id: &str, id: &str, status: MessageStatus) -> Result<()> {
        self.conn.execute(
            "UPDATE messages SET status = ?1 WHERE id = ?2 AND room_id = ?3",
            params![status.as_str(), id, room_id],
        )?;
        Ok(())
    }

    /// Один UPDATE на пачку сообщений вместо O(n) перезаписей всей истории.
    pub fn set_messages_status(
        &self,
        room_id: &str,
        ids: &[String],
        status: MessageStatus,
    ) -> Result<()> {
        if ids.is_empty() {
            return Ok(());
        }
        self.in_transaction(|| {
            let mut stmt = self
                .conn
                .prepare("UPDATE messages SET status = ?1 WHERE id = ?2 AND room_id = ?3")?;
            for id in ids {
                stmt.execute(params![status.as_str(), id, room_id])?;
            }
            Ok(())
        })
    }

    pub fn edit_message(
        &self,
        room_id: &str,
        id: &str,
        text: &str,
        edited_at_millis: i64,
    ) -> Result<()> {
        let text = self.seal_text("messages", "text", &message_aad_id(room_id, id), text)?;
        self.conn.execute(
            "UPDATE messages SET text = ?1, edited_at_millis = ?2 WHERE id = ?3 AND room_id = ?4",
            params![text, edited_at_millis, id, room_id],
        )?;
        Ok(())
    }

    pub fn delete_message(&self, room_id: &str, id: &str) -> Result<CleanupOutcome> {
        self.in_transaction(|| {
            // При заданном ключе даже пустой текст храним конвертом, чтобы не
            // смешивать открытые значения с шифртекстом в одной колонке.
            let empty = self.seal_text("messages", "text", &message_aad_id(room_id, id), "")?;
            self.conn.execute(
                "UPDATE messages SET deleted = 1, text = ?1 WHERE id = ?2 AND room_id = ?3",
                params![empty, id, room_id],
            )?;
            self.conn.execute(
                "DELETE FROM attachments WHERE id = ?1 AND room_id = ?2",
                params![id, room_id],
            )?;
            self.conn.execute(
                "DELETE FROM reactions WHERE message_id = ?1 AND room_id = ?2",
                params![id, room_id],
            )?;
            Ok(())
        })?;
        // Затираем старый шифртекст (текст/вложение) в файле и WAL.
        // Ошибка здесь — CleanupPending: удаление уже зафиксировано.
        Ok(self.finish_cleanup())
    }

    pub fn set_message_image(&self, room_id: &str, id: &str, image: Option<&[u8]>) -> Result<()> {
        match image {
            Some(bytes) => {
                let sealed = self.seal_blob(&message_aad_id(room_id, id), bytes)?;
                self.conn.execute(
                    "INSERT INTO attachments(id, room_id, data) VALUES (?1, ?2, ?3)
                     ON CONFLICT(room_id, id) DO UPDATE SET data = excluded.data",
                    params![id, room_id, sealed],
                )?;
            }
            None => {
                self.conn.execute(
                    "DELETE FROM attachments WHERE id = ?1 AND room_id = ?2",
                    params![id, room_id],
                )?;
            }
        }
        Ok(())
    }

    pub fn set_reaction(
        &self,
        room_id: &str,
        message_id: &str,
        emoji: &str,
        sender_id: &str,
        active: bool,
    ) -> Result<()> {
        let _ = sender_id;
        // Агрегированный счётчик: инкремент/декремент без пересборки списка.
        // Уменьшение и удаление нулевой строки — одна транзакция (или
        // savepoint), чтобы счётчик не остался без строки при сбое.
        self.in_transaction(|| {
            if active {
                self.conn.execute(
                    "INSERT INTO reactions(message_id, emoji, count, room_id) VALUES (?1, ?2, 1, ?3)
                     ON CONFLICT(room_id, message_id, emoji) DO UPDATE SET count = count + 1",
                    params![message_id, emoji, room_id],
                )?;
            } else {
                self.conn.execute(
                    "UPDATE reactions SET count = count - 1
                     WHERE room_id = ?3 AND message_id = ?1 AND emoji = ?2 AND count > 0",
                    params![message_id, emoji, room_id],
                )?;
                self.conn.execute(
                    "DELETE FROM reactions WHERE room_id = ?3 AND message_id = ?1 AND emoji = ?2 AND count <= 0",
                    params![message_id, emoji, room_id],
                )?;
            }
            Ok(())
        })
    }

    pub fn setting(&self, key: &str) -> Result<Option<String>> {
        let raw = self
            .conn
            .query_row(
                "SELECT value FROM settings WHERE key = ?1",
                params![key],
                |row| row.get::<_, String>(0),
            )
            .optional()?;
        match raw {
            None => Ok(None),
            Some(raw) => Ok(Some(self.open_text("settings", "value", key, &raw)?)),
        }
    }

    pub fn set_setting(&self, key: &str, value: &str) -> Result<()> {
        let value = self.seal_text("settings", "value", key, value)?;
        self.conn.execute(
            "INSERT INTO settings(key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )?;
        Ok(())
    }

    pub fn upsert_movie(&self, movie: &Movie) -> Result<()> {
        let name = self.seal_text("movies", "name", &movie.id, &movie.name)?;
        let path = self.seal_text("movies", "path", &movie.id, &movie.path)?;
        let sha256 = self.seal_opt_text("movies", "sha256", &movie.id, movie.sha256.as_deref())?;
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
                name,
                path,
                movie.size_bytes,
                movie.duration_ms,
                sha256,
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
        let rows = stmt
            .query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, Option<i64>>(3)?,
                    row.get::<_, Option<i64>>(4)?,
                    row.get::<_, Option<String>>(5)?,
                    row.get::<_, i64>(6)?,
                    row.get::<_, Option<i64>>(7)?,
                    row.get::<_, i64>(8)?,
                ))
            })?
            .collect::<std::result::Result<Vec<_>, _>>()?;
        drop(stmt);
        let mut out = Vec::with_capacity(rows.len());
        for (
            id,
            name,
            path,
            size_bytes,
            duration_ms,
            sha256,
            added_at_millis,
            last_played_at_millis,
            played,
        ) in rows
        {
            let name = self.open_text("movies", "name", &id, &name)?;
            let path = self.open_text("movies", "path", &id, &path)?;
            let sha256 = self.open_opt_text("movies", "sha256", &id, sha256.as_deref())?;
            out.push(Movie {
                id,
                name,
                path,
                size_bytes,
                duration_ms,
                sha256,
                added_at_millis,
                last_played_at_millis,
                played: played != 0,
            });
        }
        Ok(out)
    }

    pub fn delete_movie(&self, id: &str) -> Result<()> {
        self.conn
            .execute("DELETE FROM movies WHERE id = ?1", params![id])?;
        self.purge_removed_data()
    }

    pub fn attachment(&self, room_id: &str, id: &str) -> Result<Option<Vec<u8>>> {
        let raw: Option<Vec<u8>> = self
            .conn
            .query_row(
                "SELECT data FROM attachments WHERE id = ?1 AND room_id = ?2",
                params![id, room_id],
                |row| row.get(0),
            )
            .optional()?;
        match raw {
            None => Ok(None),
            Some(raw) => Ok(Some(self.open_blob(&message_aad_id(room_id, id), &raw)?)),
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

    const MSG_TEXT_MARKER: &str = "TC-MARKER-MESSAGE-TEXT-7f3a";
    const MSG_SENDER_MARKER: &str = "TC-MARKER-SENDER-NAME-7f3a";
    const MSG_REPLY_MARKER: &str = "TC-MARKER-REPLY-TO-7f3a";
    const ROOM_NAME_MARKER: &str = "TC-MARKER-ROOM-NAME-7f3a";
    const ROOM_PSK_MARKER: &[u8] = b"TC-MARKER-ROOM-PSK-7f3a";
    const ROOM_HOST_MARKER: &str = "TC-MARKER-HOST-ADDRESS-7f3a";
    const SETTING_MARKER: &str = "TC-MARKER-SETTING-VALUE-7f3a";
    const MOVIE_NAME_MARKER: &str = "TC-MARKER-MOVIE-NAME-7f3a";
    const MOVIE_PATH_MARKER: &str = "TC-MARKER-MOVIE-PATH-7f3a";
    const MOVIE_SHA_MARKER: &str = "TC-MARKER-MOVIE-SHA-7f3a";
    const IMAGE_MARKER: &[u8] = b"TC-MARKER-ATTACHMENT-IMAGE-7f3a";

    fn sensitive_markers() -> Vec<&'static [u8]> {
        vec![
            MSG_TEXT_MARKER.as_bytes(),
            MSG_SENDER_MARKER.as_bytes(),
            MSG_REPLY_MARKER.as_bytes(),
            ROOM_NAME_MARKER.as_bytes(),
            ROOM_PSK_MARKER,
            ROOM_HOST_MARKER.as_bytes(),
            SETTING_MARKER.as_bytes(),
            MOVIE_NAME_MARKER.as_bytes(),
            MOVIE_PATH_MARKER.as_bytes(),
            MOVIE_SHA_MARKER.as_bytes(),
            IMAGE_MARKER,
        ]
    }

    fn sqlite_files(path: &Path) -> Vec<std::path::PathBuf> {
        let mut files = vec![path.to_path_buf()];
        for suffix in ["-wal", "-journal"] {
            let mut name = path.as_os_str().to_os_string();
            name.push(suffix);
            files.push(name.into());
        }
        files
    }

    fn file_contains(path: &Path, needle: &[u8]) -> bool {
        assert!(!needle.is_empty(), "test marker must not be empty");
        match std::fs::read(path) {
            Ok(bytes) => bytes.windows(needle.len()).any(|window| window == needle),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => false,
            Err(error) => panic!("cannot read {}: {error}", path.display()),
        }
    }

    fn any_sqlite_file_contains(path: &Path, needle: &[u8]) -> bool {
        sqlite_files(path)
            .iter()
            .any(|file| file_contains(file, needle))
    }

    fn assert_absent_from_sqlite_files(path: &Path, needles: &[&[u8]]) {
        for file in sqlite_files(path) {
            for needle in needles {
                assert!(
                    !file_contains(&file, needle),
                    "{:?} leaked into {}",
                    String::from_utf8_lossy(needle),
                    file.display()
                );
            }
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

    // --- COMP-05: golden-фикстура «реальной БД 0.1.0» ---
    //
    // Замороженный DDL старой схемы. Ключевое отличие от текущей SCHEMA:
    // таблица rooms ещё без host_address / port / host_signing_key (их
    // добавляет `add_room_column_if_missing` при открытии). Остальные
    // таблицы приведены в исходном открытом (plaintext) виде, как их писал
    // код до at-rest шифрования. Менять этот DDL нельзя: фикстура должна
    // оставаться старой БД, иначе тест перестанет что-либо доказывать.
    const GOLDEN_OLD_010_DDL: &str = "
        CREATE TABLE rooms (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            role TEXT NOT NULL,
            psk BLOB,
            last_connected_at_millis INTEGER NOT NULL DEFAULT 0
        );
        CREATE TABLE messages (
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
        CREATE INDEX idx_messages_room_time
            ON messages(room_id, sent_at_millis, id);
        CREATE TABLE attachments (
            id TEXT PRIMARY KEY,
            room_id TEXT NOT NULL,
            data BLOB NOT NULL
        );
        CREATE TABLE reactions (
            message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
            emoji TEXT NOT NULL,
            count INTEGER NOT NULL,
            PRIMARY KEY (message_id, emoji)
        );
        CREATE TABLE settings (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );
        CREATE TABLE movies (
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

    const GOLDEN_KEY: [u8; 32] = [0xC5; 32];
    const GOLDEN_WRONG_KEY: [u8; 32] = [0xD6; 32];
    const GOLDEN_HOST_ROOM_ID: &str = "golden-host";
    const GOLDEN_GUEST_ROOM_ID: &str = "golden-guest";
    const GOLDEN_ROOM_HOST_NAME: &str = "Golden host room TC-GOLDEN-ROOM-HOST-010";
    const GOLDEN_ROOM_GUEST_NAME: &str = "Golden guest room TC-GOLDEN-ROOM-GUEST-010";
    const GOLDEN_PSK: &[u8] = b"TC-GOLDEN-PSK-010-0123456789";
    const GOLDEN_MSG1_ID: &str = "m-golden-1";
    const GOLDEN_MSG1_TEXT: &str = "Golden message one TC-GOLDEN-MSG1-010";
    const GOLDEN_MSG2_TEXT: &str = "Golden message two TC-GOLDEN-MSG2-010";
    const GOLDEN_MSG3_TEXT: &str = "Golden guest message TC-GOLDEN-MSG3-010";
    const GOLDEN_SENDER_NAME: &str = "Golden sender TC-GOLDEN-SENDER-010";
    const GOLDEN_SENDER_ID: &str = "golden-peer-1";
    const GOLDEN_IMAGE: &[u8] = b"TC-GOLDEN-IMAGE-010-0123456789";
    const GOLDEN_SETTING_SESSION: &str = "TC-GOLDEN-SETTING-SESSION-010";
    const GOLDEN_MOVIE1_NAME: &str = "Golden movie TC-GOLDEN-MOVIE1-010";
    const GOLDEN_MOVIE1_PATH: &str = "/movies/TC-GOLDEN-MOVIE1-010.mkv";
    const GOLDEN_MOVIE1_SHA: &str = "TC-GOLDEN-SHA1-010";
    const GOLDEN_MOVIE2_NAME: &str = "Golden movie TC-GOLDEN-MOVIE2-010";
    const GOLDEN_MOVIE2_PATH: &str = "/movies/TC-GOLDEN-MOVIE2-010.mkv";

    /// Чувствительный plaintext фикстуры: до миграции обязан лежать в файле
    /// открыто, после `set_at_rest_key` — отсутствовать в файле и WAL.
    /// Сюда не входят ids/ключи настроек/sender_key (не шифруются) и
    /// reply_to (это id сообщения, он и так открыт как PK).
    fn golden_markers() -> Vec<&'static [u8]> {
        vec![
            GOLDEN_ROOM_HOST_NAME.as_bytes(),
            GOLDEN_ROOM_GUEST_NAME.as_bytes(),
            GOLDEN_PSK,
            GOLDEN_MSG1_TEXT.as_bytes(),
            GOLDEN_MSG2_TEXT.as_bytes(),
            GOLDEN_MSG3_TEXT.as_bytes(),
            GOLDEN_SENDER_NAME.as_bytes(),
            GOLDEN_IMAGE,
            GOLDEN_SETTING_SESSION.as_bytes(),
            GOLDEN_MOVIE1_NAME.as_bytes(),
            GOLDEN_MOVIE1_PATH.as_bytes(),
            GOLDEN_MOVIE1_SHA.as_bytes(),
            GOLDEN_MOVIE2_NAME.as_bytes(),
            GOLDEN_MOVIE2_PATH.as_bytes(),
        ]
    }

    fn golden_room_host() -> RoomSummary {
        RoomSummary {
            id: GOLDEN_HOST_ROOM_ID.into(),
            name: GOLDEN_ROOM_HOST_NAME.into(),
            role: Role::Host,
            psk: Some(GOLDEN_PSK.to_vec()),
            last_connected_at_millis: 1_700_000_000_001,
            host_address: None,
            port: 8988,
            host_signing_key: None,
        }
    }

    fn golden_room_guest() -> RoomSummary {
        // psk = NULL в старой БД: миграция не должна терять строку или падать.
        RoomSummary {
            id: GOLDEN_GUEST_ROOM_ID.into(),
            name: GOLDEN_ROOM_GUEST_NAME.into(),
            role: Role::Guest,
            psk: None,
            last_connected_at_millis: 0,
            host_address: None,
            port: 8988,
            host_signing_key: None,
        }
    }

    fn golden_message_1() -> ChatMessage {
        let mut message = ChatMessage {
            id: GOLDEN_MSG1_ID.into(),
            room_id: GOLDEN_HOST_ROOM_ID.into(),
            text: GOLDEN_MSG1_TEXT.into(),
            sent_at_millis: 1000,
            is_mine: true,
            status: MessageStatus::Sent,
            reply_to: None,
            image: Some(GOLDEN_IMAGE.to_vec()),
            sender_id: Some(GOLDEN_SENDER_ID.into()),
            sender_name: Some(GOLDEN_SENDER_NAME.into()),
            sender_key: Some(vec![0xA0, 0xA1, 0xA2, 0xA3]),
            is_system: false,
            reactions: Default::default(),
            edited_at_millis: None,
            deleted: false,
        };
        message.reactions.insert("👍".into(), 2);
        message
    }

    fn golden_message_2() -> ChatMessage {
        // sender_id/sender_name/sender_key = NULL: миграция обязана их
        // сохранить и не считать перешифрованными.
        ChatMessage {
            id: "m-golden-2".into(),
            room_id: GOLDEN_HOST_ROOM_ID.into(),
            text: GOLDEN_MSG2_TEXT.into(),
            sent_at_millis: 2000,
            is_mine: false,
            status: MessageStatus::Read,
            reply_to: Some(GOLDEN_MSG1_ID.into()),
            image: None,
            sender_id: None,
            sender_name: None,
            sender_key: None,
            is_system: true,
            reactions: Default::default(),
            edited_at_millis: Some(2500),
            deleted: false,
        }
    }

    fn golden_message_3() -> ChatMessage {
        // Сообщение второй (guest) комнаты: миграция не должна терять
        // строки чужих комнат.
        ChatMessage {
            id: "m-golden-3".into(),
            room_id: GOLDEN_GUEST_ROOM_ID.into(),
            text: GOLDEN_MSG3_TEXT.into(),
            sent_at_millis: 500,
            is_mine: false,
            status: MessageStatus::Failed,
            reply_to: None,
            image: None,
            sender_id: None,
            sender_name: None,
            sender_key: None,
            is_system: false,
            reactions: Default::default(),
            edited_at_millis: None,
            deleted: false,
        }
    }

    fn golden_movie_1() -> Movie {
        Movie {
            id: "f-golden-1".into(),
            name: GOLDEN_MOVIE1_NAME.into(),
            path: GOLDEN_MOVIE1_PATH.into(),
            size_bytes: Some(4_096),
            duration_ms: Some(90_000),
            sha256: Some(GOLDEN_MOVIE1_SHA.into()),
            added_at_millis: 1_700_000_000_002,
            last_played_at_millis: Some(1_700_000_000_003),
            played: true,
        }
    }

    fn golden_movie_2() -> Movie {
        // size/duration/sha/last_played = NULL в старой БД.
        Movie {
            id: "f-golden-2".into(),
            name: GOLDEN_MOVIE2_NAME.into(),
            path: GOLDEN_MOVIE2_PATH.into(),
            size_bytes: None,
            duration_ms: None,
            sha256: None,
            added_at_millis: 1_699_000_000_002,
            last_played_at_millis: None,
            played: false,
        }
    }

    /// Создаёт файл «БД 0.1.0»: только старый DDL + plaintext-данные,
    /// без участия текущего `Store` (иначе фикстура будет новой схемой).
    fn create_golden_old_010_db(path: &Path) {
        let conn = Connection::open(path).unwrap();
        conn.execute_batch("PRAGMA foreign_keys = ON;").unwrap();
        conn.execute_batch(GOLDEN_OLD_010_DDL).unwrap();

        conn.execute(
            "INSERT INTO rooms(id, name, role, psk, last_connected_at_millis)
             VALUES (?1, ?2, 'host', ?3, 1700000000001)",
            params![GOLDEN_HOST_ROOM_ID, GOLDEN_ROOM_HOST_NAME, GOLDEN_PSK],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO rooms(id, name, role, psk, last_connected_at_millis)
             VALUES (?1, ?2, 'guest', NULL, 0)",
            params![GOLDEN_GUEST_ROOM_ID, GOLDEN_ROOM_GUEST_NAME],
        )
        .unwrap();

        conn.execute(
            "INSERT INTO messages(id, room_id, text, sent_at_millis, is_mine, status,
                reply_to, sender_id, sender_name, sender_key, is_system,
                edited_at_millis, deleted)
             VALUES (?1, ?2, ?3, 1000, 1, 'sent', NULL, ?4, ?5, X'A0A1A2A3', 0, NULL, 0)",
            params![
                GOLDEN_MSG1_ID,
                GOLDEN_HOST_ROOM_ID,
                GOLDEN_MSG1_TEXT,
                GOLDEN_SENDER_ID,
                GOLDEN_SENDER_NAME,
            ],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO messages(id, room_id, text, sent_at_millis, is_mine, status,
                reply_to, sender_id, sender_name, sender_key, is_system,
                edited_at_millis, deleted)
             VALUES ('m-golden-2', ?1, ?2, 2000, 0, 'read', ?3, NULL, NULL, NULL, 1, 2500, 0)",
            params![GOLDEN_HOST_ROOM_ID, GOLDEN_MSG2_TEXT, GOLDEN_MSG1_ID],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO messages(id, room_id, text, sent_at_millis, is_mine, status,
                reply_to, sender_id, sender_name, sender_key, is_system,
                edited_at_millis, deleted)
             VALUES ('m-golden-3', ?1, ?2, 500, 0, 'failed', NULL, NULL, NULL, NULL, 0, NULL, 0)",
            params![GOLDEN_GUEST_ROOM_ID, GOLDEN_MSG3_TEXT],
        )
        .unwrap();

        // Вложение и реакция — тоже в исходном открытом виде.
        conn.execute(
            "INSERT INTO attachments(id, room_id, data) VALUES (?1, ?2, ?3)",
            params![GOLDEN_MSG1_ID, GOLDEN_HOST_ROOM_ID, GOLDEN_IMAGE],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO reactions(message_id, emoji, count) VALUES (?1, '👍', 2)",
            params![GOLDEN_MSG1_ID],
        )
        .unwrap();

        conn.execute(
            "INSERT INTO settings(key, value) VALUES ('session', ?1), ('theme', 'dark')",
            params![GOLDEN_SETTING_SESSION],
        )
        .unwrap();

        conn.execute(
            "INSERT INTO movies(id, name, path, size_bytes, duration_ms, sha256,
                added_at_millis, last_played_at_millis, played)
             VALUES ('f-golden-1', ?1, ?2, 4096, 90000, ?3, 1700000000002, 1700000000003, 1)",
            params![GOLDEN_MOVIE1_NAME, GOLDEN_MOVIE1_PATH, GOLDEN_MOVIE1_SHA],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO movies(id, name, path, size_bytes, duration_ms, sha256,
                added_at_millis, last_played_at_millis, played)
             VALUES ('f-golden-2', ?1, ?2, NULL, NULL, NULL, 1699000000002, NULL, 0)",
            params![GOLDEN_MOVIE2_NAME, GOLDEN_MOVIE2_PATH],
        )
        .unwrap();
    }

    fn room_columns(conn: &Connection) -> Vec<(String, Option<String>)> {
        let mut stmt = conn.prepare("PRAGMA table_info(rooms)").unwrap();
        let columns = stmt
            .query_map([], |row| {
                Ok((row.get::<_, String>(1)?, row.get::<_, Option<String>>(4)?))
            })
            .unwrap()
            .collect::<std::result::Result<Vec<_>, _>>()
            .unwrap();
        drop(stmt);
        columns
    }

    fn assert_golden_values(store: &Store) {
        // rooms(): порядок — last_connected_at_millis DESC (host, затем guest).
        assert_eq!(
            store.rooms().unwrap(),
            vec![golden_room_host(), golden_room_guest()]
        );
        assert_eq!(
            store.load_messages(GOLDEN_HOST_ROOM_ID).unwrap(),
            vec![golden_message_1(), golden_message_2()]
        );
        assert_eq!(
            store.load_messages(GOLDEN_GUEST_ROOM_ID).unwrap(),
            vec![golden_message_3()]
        );
        assert_eq!(
            store.setting("session").unwrap().as_deref(),
            Some(GOLDEN_SETTING_SESSION)
        );
        assert_eq!(store.setting("theme").unwrap().as_deref(), Some("dark"));
        // movies(): порядок — added_at_millis DESC.
        assert_eq!(
            store.movies().unwrap(),
            vec![golden_movie_1(), golden_movie_2()]
        );
        assert_eq!(
            store
                .attachment(GOLDEN_HOST_ROOM_ID, GOLDEN_MSG1_ID)
                .unwrap()
                .as_deref(),
            Some(GOLDEN_IMAGE)
        );
    }

    #[test]
    fn same_id_is_independent_across_rooms_after_rotation_and_reopen() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("rooms.db");
        let mut store = Store::open(&path).unwrap();
        store.set_at_rest_key([7; 32]).unwrap();
        let mut a = ChatMessage::new_text("same", "room1", "first", 1, true);
        a.sender_key = Some(vec![1]);
        a.image = Some(vec![1, 2, 3]);
        a.reactions.insert("ok".into(), 1);
        let mut b = ChatMessage::new_text("same", "room2", "second", 2, false);
        b.sender_key = Some(vec![2]);
        b.image = Some(vec![4, 5, 6]);
        b.reactions.insert("ok".into(), 2);
        for m in [&a, &b] {
            store
                .upsert_room(&RoomSummary {
                    id: m.room_id.clone(),
                    ..room()
                })
                .unwrap();
            store.upsert_message(m).unwrap();
        }
        let mut wrong = b.clone();
        wrong.sender_key = Some(vec![3]);
        assert!(store.upsert_message(&wrong).is_err());
        store.rotate_at_rest_key([8; 32]).unwrap();
        drop(store);
        let mut store = Store::open(&path).unwrap();
        store.set_at_rest_key([8; 32]).unwrap();
        assert_eq!(store.load_messages("room1").unwrap(), vec![a]);
        assert_eq!(store.load_messages("room2").unwrap(), vec![b.clone()]);
        store
            .set_message_status("room1", "same", MessageStatus::Delivered)
            .unwrap();
        store
            .set_messages_status("room1", &["same".into()], MessageStatus::Read)
            .unwrap();
        store
            .set_reaction("room1", "same", "ok", "guest", true)
            .unwrap();
        store
            .set_message_image("room1", "same", Some(&[9]))
            .unwrap();
        store.edit_message("room1", "same", "edited", 3).unwrap();
        let edited = store.message("room1", "same").unwrap().unwrap();
        assert_eq!(edited.text, "edited");
        assert_eq!(edited.status, MessageStatus::Read);
        assert_eq!(edited.reactions["ok"], 2);
        assert_eq!(edited.image, Some(vec![9]));
        assert_eq!(store.load_messages("room2").unwrap(), vec![b.clone()]);
        store.delete_message("room1", "same").unwrap();
        assert!(store.message("room1", "same").unwrap().unwrap().deleted);
        assert_eq!(store.attachment("room1", "same").unwrap(), None);
        store.delete_room("room1").unwrap();
        assert_eq!(store.load_messages("room2").unwrap(), vec![b]);
    }

    #[test]
    fn message_point_lookup_uses_composite_key_and_keeps_content() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([7; 32]).unwrap();
        store.upsert_room(&room()).unwrap();
        for index in 0..40 {
            let mut background = ChatMessage::new_text(
                format!("bg-{index}"),
                "room1",
                format!("background {index}"),
                index,
                true,
            );
            background.image = Some(vec![index as u8; 8]);
            store.upsert_message(&background).unwrap();
        }
        let mut target = ChatMessage::new_text("target", "room1", "искомое", 100, true);
        target.reply_to = Some("bg-0".into());
        target.sender_name = Some("Я".into());
        target.sender_key = Some(vec![5, 6, 7]);
        target.image = Some(vec![9, 8, 7, 6]);
        target.reactions.insert("ok".into(), 2);
        store.upsert_message(&target).unwrap();

        let query = "SELECT m.id, m.room_id, m.text, m.sent_at_millis, m.is_mine, m.status,
                            m.reply_to, a.data, m.sender_id, m.sender_name, m.sender_key,
                            m.is_system, m.edited_at_millis, m.deleted
                     FROM messages m
                     LEFT JOIN attachments a ON a.id = m.id AND a.room_id = m.room_id
                     WHERE m.room_id = ?1 AND m.id = ?2";
        let plan: Vec<String> = store
            .conn
            .prepare(&format!("EXPLAIN QUERY PLAN {query}"))
            .unwrap()
            .query_map(params!["room1", "target"], |row| row.get::<_, String>(3))
            .unwrap()
            .collect::<std::result::Result<Vec<_>, _>>()
            .unwrap();
        let plan_text = plan.join("\n");
        assert!(
            plan_text
                .contains("SEARCH m USING INDEX sqlite_autoindex_messages_1 (room_id=? AND id=?)"),
            "message lookup must use composite PK: {plan_text}"
        );
        assert!(
            plan_text.contains(
                "SEARCH a USING INDEX sqlite_autoindex_attachments_1 (room_id=? AND id=?)"
            ),
            "attachment lookup must use composite PK without table scan: {plan_text}"
        );

        let meta_plan: String = store
            .conn
            .query_row(
                "EXPLAIN QUERY PLAN SELECT is_mine, is_system, deleted, status, sender_id, sender_key
                 FROM messages WHERE room_id = ?1 AND id = ?2",
                params!["room1", "target"],
                |row| row.get::<_, String>(3),
            )
            .unwrap();
        assert!(
            meta_plan.contains(
                "SEARCH messages USING INDEX sqlite_autoindex_messages_1 (room_id=? AND id=?)"
            ),
            "metadata lookup must use composite PK: {meta_plan}"
        );

        // Вложение другого сообщения повреждено: точечное чтение target
        // не должно зависеть от всей истории комнаты.
        store
            .conn
            .execute(
                "UPDATE attachments SET data = X'00' WHERE room_id = 'room1' AND id = 'bg-0'",
                [],
            )
            .unwrap();
        assert_eq!(
            store.message("room1", "target").unwrap(),
            Some(target.clone())
        );
        assert_eq!(
            store.message_meta("room1", "target").unwrap(),
            Some(MessageMeta {
                is_mine: true,
                is_system: false,
                deleted: false,
                status: target.status,
                sender_id: target.sender_id.clone(),
                sender_key: target.sender_key.clone(),
            })
        );
        // Повреждённое вложение самого выбранного сообщения сохраняет
        // прежнее поведение: сообщение читается без фото (ошибки нет).
        store
            .conn
            .execute(
                "UPDATE attachments SET data = X'00' WHERE room_id = 'room1' AND id = 'target'",
                [],
            )
            .unwrap();
        let without_image = store.message("room1", "target").unwrap().unwrap();
        assert_eq!(without_image.image, None);
        assert_eq!(without_image.text, "искомое");
        assert_eq!(without_image.reactions.get("ok"), Some(&2));
    }

    #[test]
    fn message_lookup_isolates_corrupted_row_missing_and_other_room() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r27.db");
        let mut store = Store::open(&path).unwrap();
        store.set_at_rest_key([7; 32]).unwrap();
        for room_id in ["room1", "room2"] {
            store
                .upsert_room(&RoomSummary {
                    id: room_id.into(),
                    ..room()
                })
                .unwrap();
        }
        let mut healthy = ChatMessage::new_text("healthy", "room1", "здоровое", 10, false);
        healthy.image = Some(vec![1, 2, 3, 4]);
        healthy.reactions.insert("ok".into(), 1);
        healthy.sender_id = Some("guest".into());
        healthy.sender_key = Some(vec![1, 2]);
        let corrupt = ChatMessage::new_text("corrupt", "room1", "испорченное", 11, false);
        let other = ChatMessage::new_text("shared", "room2", "другая комната", 12, false);
        let same_id_room1 = ChatMessage::new_text("shared", "room1", "первая комната", 13, true);
        for message in [&healthy, &corrupt, &other, &same_id_room1] {
            store.upsert_message(message).unwrap();
        }
        {
            let raw = Connection::open(&path).unwrap();
            raw.execute(
                "UPDATE messages SET text = 'tcenc:v1:broken' WHERE room_id = 'room1' AND id = 'corrupt'",
                [],
            )
            .unwrap();
        }

        let loaded = store.message("room1", "healthy").unwrap().unwrap();
        assert_eq!(loaded, healthy);
        assert!(store.message("room1", "corrupt").is_err());
        assert_eq!(store.message("room1", "absent").unwrap(), None);
        assert_eq!(
            store.message("room2", "shared").unwrap(),
            Some(other.clone())
        );
        assert_eq!(
            store.message("room1", "shared").unwrap().unwrap().text,
            "первая комната"
        );

        // Метаданные выбранной строки читаются без расшифровки текста;
        // отсутствие записи отличается от ошибки выбранной строки.
        assert_eq!(
            store
                .message_meta("room1", "healthy")
                .unwrap()
                .map(|m| m.sender_id),
            Some(Some("guest".into()))
        );
        assert!(store.message_meta("room1", "corrupt").unwrap().is_some());
        assert_eq!(store.message_meta("room1", "absent").unwrap(), None);

        // Повторное открытие сохраняет те же результаты.
        drop(store);
        let mut reopened = Store::open(&path).unwrap();
        reopened.set_at_rest_key([7; 32]).unwrap();
        assert_eq!(reopened.message("room1", "healthy").unwrap(), Some(healthy));
        assert!(reopened.message("room1", "corrupt").is_err());
        assert_eq!(reopened.message("room1", "absent").unwrap(), None);
        assert_eq!(reopened.message("room2", "shared").unwrap(), Some(other));
    }

    #[test]
    fn message_lookup_reads_deleted_row_and_legacy_migrated_schema() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([7; 32]).unwrap();
        store.upsert_room(&room()).unwrap();
        let mut deleted = ChatMessage::new_text("gone", "room1", "до удаления", 1, true);
        deleted.image = Some(vec![1, 2]);
        deleted.reactions.insert("ok".into(), 1);
        store.upsert_message(&deleted).unwrap();
        store.delete_message("room1", "gone").unwrap();
        let loaded = store.message("room1", "gone").unwrap().unwrap();
        assert!(loaded.deleted);
        assert_eq!(loaded.text, "");
        assert_eq!(loaded.image, None);
        assert!(loaded.reactions.is_empty());
        assert_eq!(store.message("room1", "never-existed").unwrap(), None);

        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("golden-r27.sqlite");
        create_golden_old_010_db(&path);
        let mut migrated = Store::open(&path).unwrap();
        migrated.set_at_rest_key(GOLDEN_KEY).unwrap();
        let first = migrated
            .message(GOLDEN_HOST_ROOM_ID, GOLDEN_MSG1_ID)
            .unwrap()
            .expect("golden message 1");
        assert_eq!(first, golden_message_1());
        assert_eq!(
            migrated.message(GOLDEN_HOST_ROOM_ID, "missing").unwrap(),
            None
        );
    }

    #[test]
    fn moving_encrypted_fields_between_rooms_with_same_id_fails_authentication() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([9; 32]).unwrap();
        for id in ["a", "b"] {
            store
                .upsert_room(&RoomSummary {
                    id: id.into(),
                    ..room()
                })
                .unwrap();
            let mut msg = ChatMessage::new_text("x", id, id, 1, true);
            msg.image = Some(vec![9, 1, 2]);
            store.upsert_message(&msg).unwrap();
        }
        store.conn.execute_batch("
            UPDATE attachments SET data=(SELECT data FROM attachments WHERE room_id='a') WHERE room_id='b';
            UPDATE messages SET text=(SELECT text FROM messages WHERE room_id='a') WHERE room_id='b';
        ").unwrap();
        assert!(store.attachment("b", "x").is_err());
        assert!(store.load_messages("b").is_err());
        assert_eq!(store.load_messages("a").unwrap()[0].text, "a");
    }

    #[test]
    fn encrypted_global_ids_rebind_once_and_wrong_key_rolls_back() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("legacy.db");
        create_golden_old_010_db(&path);
        let key = [42; 32];
        let msg = golden_message_1();
        {
            let conn = Connection::open(&path).unwrap();
            let old_text =
                seal_text_with_key(&key, "messages", "text", &msg.id, &msg.text).unwrap();
            let old_image = seal_attachment_with_key(&key, &msg.id, GOLDEN_IMAGE).unwrap();
            conn.execute(
                "UPDATE messages SET text=?1 WHERE id=?2",
                params![old_text, msg.id],
            )
            .unwrap();
            conn.execute(
                "UPDATE attachments SET data=?1 WHERE id=?2",
                params![old_image, msg.id],
            )
            .unwrap();
        }
        let mut store = Store::open(&path).unwrap();
        assert!(store.set_at_rest_key([1; 32]).is_err());
        assert_eq!(
            store
                .conn
                .pragma_query_value(None, "user_version", |r| r.get::<_, i64>(0))
                .unwrap(),
            1
        );
        drop(store);
        for _ in 0..2 {
            let mut store = Store::open(&path).unwrap();
            store.set_at_rest_key(key).unwrap();
            assert_golden_values(&store);
            assert_eq!(store.migrate_at_rest().unwrap(), 0);
        }
    }

    #[test]
    fn invalid_legacy_attachment_rolls_back_schema_change() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("broken.db");
        create_golden_old_010_db(&path);
        {
            let conn = Connection::open(&path).unwrap();
            conn.execute("UPDATE attachments SET room_id='missing'", [])
                .unwrap();
        }
        assert!(Store::open(&path).is_err());
        let conn = Connection::open(&path).unwrap();
        assert_eq!(
            conn.query_row(
                "SELECT pk FROM pragma_table_info('messages') WHERE name='room_id'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
            0
        );
        assert_eq!(
            conn.query_row("SELECT count(*) FROM messages", [], |r| r.get::<_, i64>(0))
                .unwrap(),
            3
        );
        conn.execute(
            "UPDATE attachments SET room_id=?1",
            params![GOLDEN_HOST_ROOM_ID],
        )
        .unwrap();
        drop(conn);
        assert_golden_values(&Store::open(&path).unwrap());
    }

    #[test]
    fn golden_old_010_database_migrates_schema_and_preserves_all_data() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("golden-0.1.0.sqlite");
        create_golden_old_010_db(&path);

        // Фикстура действительно старая: в rooms ровно исходные пять колонок,
        // а чувствительные значения лежат в файле открытым текстом.
        {
            let conn = Connection::open(&path).unwrap();
            let columns = room_columns(&conn);
            let names: Vec<&str> = columns.iter().map(|(name, _)| name.as_str()).collect();
            assert_eq!(
                names,
                vec!["id", "name", "role", "psk", "last_connected_at_millis"]
            );
        }
        let markers = golden_markers();
        for marker in &markers {
            assert!(
                any_sqlite_file_contains(&path, marker),
                "golden fixture should contain {:?} in plaintext before migration",
                String::from_utf8_lossy(marker)
            );
        }

        // Открытие текущим Store: схема rooms мигрирует на месте.
        let mut store = Store::open(&path).unwrap();
        {
            let columns = room_columns(&store.conn);
            let names: Vec<&str> = columns.iter().map(|(name, _)| name.as_str()).collect();
            for added in ["host_address", "port", "host_signing_key"] {
                assert!(
                    names.contains(&added),
                    "rooms lost column {added}: {names:?}"
                );
            }
            // Старым строкам порт достаётся из DDL новой колонки.
            let port_default = columns
                .iter()
                .find(|(name, _)| name == "port")
                .map(|(_, default)| default.clone());
            assert_eq!(port_default, Some(Some("8988".to_string())));
        }

        // До установки ключа все унаследованные данные читаются как раньше,
        // включая строки с NULL (psk гостя, sender/movie NULL-поля).
        assert_golden_values(&store);
        for room in store.rooms().unwrap() {
            assert_eq!(room.port, 8988);
            assert!(room.host_address.is_none());
            assert!(room.host_signing_key.is_none());
        }

        // set_at_rest_key перешифровывает legacy plaintext на месте.
        store.set_at_rest_key(GOLDEN_KEY).unwrap();
        assert_golden_values(&store);
        assert_eq!(store.migrate_at_rest().unwrap(), 0);
        assert_absent_from_sqlite_files(&path, &markers);
        let raw_text: String = store
            .conn
            .query_row(
                "SELECT text FROM messages WHERE id = ?1",
                params![GOLDEN_MSG1_ID],
                |row| row.get(0),
            )
            .unwrap();
        assert!(raw_text.starts_with(AT_REST_TEXT_PREFIX));
        drop(store);

        // Без ключа и с неверным ключом чтение обязано падать ошибкой,
        // а не возвращать пустой/мусорный результат; попытки не портят БД.
        {
            let store = Store::open(&path).unwrap();
            let error = store.rooms().unwrap_err();
            assert!(matches!(error, Error::Crypto(_)), "{error:?}");
            assert!(store.load_messages(GOLDEN_HOST_ROOM_ID).is_err());
            assert!(store.setting("session").is_err());
            assert!(store.movies().is_err());
        }
        {
            let mut store = Store::open(&path).unwrap();
            store.set_at_rest_key(GOLDEN_WRONG_KEY).unwrap();
            let error = store.load_messages(GOLDEN_HOST_ROOM_ID).unwrap_err();
            assert!(matches!(error, Error::Crypto(_)), "{error:?}");
            assert!(error.to_string().contains("messages.text"), "{error}");
            assert!(store.rooms().is_err());
            assert!(store.setting("session").is_err());
            assert!(store.movies().is_err());
        }

        // Повторные переоткрытия уже мигрированной БД (верным ключом)
        // идемпотентны: схема не ломается, данные не меняются.
        for _ in 0..2 {
            let mut reopened = Store::open(&path).unwrap();
            reopened.set_at_rest_key(GOLDEN_KEY).unwrap();
            assert_golden_values(&reopened);
            assert_eq!(reopened.migrate_at_rest().unwrap(), 0);
        }
        assert_absent_from_sqlite_files(&path, &markers);
    }

    #[test]
    fn golden_old_010_migrate_at_rest_counts_every_legacy_field_including_nulls() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("golden-count.sqlite");
        create_golden_old_010_db(&path);

        let mut store = Store::open(&path).unwrap();
        // Ключ в обход автоматической миграции — чтобы увидеть точный счёт:
        // миграция, тихо теряющая строки или пропускающая NULL-строки,
        // даст число меньше ожидаемого.
        store.at_rest_key = Some(GOLDEN_KEY);
        let migrated = store.migrate_at_rest().unwrap();
        // rooms: host(name, psk) + guest(name) = 3 (host_address после
        // миграции схемы NULL у обеих);
        // messages: m1(text, sender_name) + m2(text, reply_to) + m3(text) = 5;
        // вложение m1 = 1; settings: session + theme = 2;
        // movies: f1(name, path, sha256) + f2(name, path) = 5.
        assert_eq!(migrated, 16);
        assert_eq!(store.migrate_at_rest().unwrap(), 0);
        assert_golden_values(&store);
    }

    #[test]
    fn undecryptable_attachment_is_skipped_not_fatal() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([9u8; 32]).unwrap();
        store.upsert_room(&room()).unwrap();
        let mut message = ChatMessage::new_text("m1", "room1", "photo", 1, true);
        message.image = Some(vec![1, 2, 3, 4]);
        store.upsert_message(&message).unwrap();
        // Портим именно шифртекст вложения, не меняя ключ и текст сообщения.
        let mut raw: Vec<u8> = store
            .conn
            .query_row("SELECT data FROM attachments WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let last = raw.len() - 1;
        raw[last] ^= 0xFF;
        store
            .conn
            .execute(
                "UPDATE attachments SET data = ?1 WHERE id = 'm1'",
                params![raw],
            )
            .unwrap();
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
            .set_messages_status("room1", &ids, MessageStatus::Read)
            .unwrap();
        for message in store.load_messages("room1").unwrap() {
            assert_eq!(message.status, MessageStatus::Read);
        }
        store
            .set_message_status("room1", "m0", MessageStatus::Delivered)
            .unwrap();
        let first = store.message("room1", "m0").unwrap().unwrap();
        assert_eq!(first.status, MessageStatus::Delivered);
    }

    #[test]
    fn statuses_survive_repeated_load() {
        let store = Store::open_in_memory().unwrap();
        store.upsert_room(&room()).unwrap();
        for index in 0..6 {
            store
                .upsert_message(&ChatMessage::new_text(
                    format!("m{index}"),
                    "room1",
                    format!("text {index}"),
                    index,
                    true,
                ))
                .unwrap();
        }
        let delivered: Vec<String> = (0..3).map(|i| format!("m{i}")).collect();
        let read: Vec<String> = (3..6).map(|i| format!("m{i}")).collect();
        store
            .set_messages_status("room1", &delivered, MessageStatus::Delivered)
            .unwrap();
        store
            .set_messages_status("room1", &read, MessageStatus::Read)
            .unwrap();

        // Повторные загрузки не откатывают Delivered/Read обратно в Sent.
        for _ in 0..3 {
            let loaded = store.load_messages("room1").unwrap();
            for id in &delivered {
                assert_eq!(
                    loaded.iter().find(|m| &m.id == id).unwrap().status,
                    MessageStatus::Delivered
                );
            }
            for id in &read {
                assert_eq!(
                    loaded.iter().find(|m| &m.id == id).unwrap().status,
                    MessageStatus::Read
                );
            }
        }
    }

    #[test]
    fn reaction_removal_persists_and_is_scoped_to_message() {
        let store = Store::open_in_memory().unwrap();
        store.upsert_room(&room()).unwrap();

        let mut first = ChatMessage::new_text("m1", "room1", "one", 1, true);
        first.reactions.insert("👍".into(), 2);
        first.reactions.insert("❤".into(), 1);
        let mut second = ChatMessage::new_text("m2", "room1", "two", 2, false);
        second.reactions.insert("👍".into(), 1);
        store.upsert_messages(&[first, second]).unwrap();

        // Снятие реакции у m1 не трогает ни другой эмодзи, ни другую запись.
        store.set_reaction("room1", "m1", "👍", "g", false).unwrap();
        {
            let loaded = store.load_messages("room1").unwrap();
            assert_eq!(loaded[0].reactions.get("👍"), Some(&1));
            assert_eq!(loaded[0].reactions.get("❤"), Some(&1));
            assert_eq!(loaded[1].reactions.get("👍"), Some(&1));
        }

        // Обнуление удаляет строку реакции, счётчик не уходит в минус.
        store.set_reaction("room1", "m1", "👍", "g", false).unwrap();
        {
            let loaded = store.load_messages("room1").unwrap();
            assert!(!loaded[0].reactions.contains_key("👍"));
            assert_eq!(loaded[0].reactions.get("❤"), Some(&1));
            assert_eq!(loaded[1].reactions.get("👍"), Some(&1));
        }
        store.set_reaction("room1", "m1", "👍", "g", false).unwrap();
        let loaded = store.load_messages("room1").unwrap();
        assert!(!loaded[0].reactions.contains_key("👍"));
        assert_eq!(loaded[1].reactions.get("👍"), Some(&1));
    }

    #[test]
    fn attachment_encryption_roundtrip() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([9u8; 32]).unwrap();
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
        wrong.set_at_rest_key([8u8; 32]).unwrap();
        assert!(
            wrong
                .open_blob(&message_aad_id("room1", "m1"), &raw)
                .is_err()
        );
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

        store.delete_message("room1", "m1").unwrap();
        assert_eq!(store.attachment("room1", "m1").unwrap(), None);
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

    fn marker_room() -> RoomSummary {
        let mut room = room();
        room.name = ROOM_NAME_MARKER.into();
        room.psk = Some(ROOM_PSK_MARKER.to_vec());
        room.host_address = Some(ROOM_HOST_MARKER.into());
        room
    }

    fn marker_message() -> ChatMessage {
        let mut message = ChatMessage::new_text("m1", "room1", MSG_TEXT_MARKER, 10, true);
        message.sender_name = Some(MSG_SENDER_MARKER.into());
        message.reply_to = Some(MSG_REPLY_MARKER.into());
        message.image = Some(IMAGE_MARKER.to_vec());
        message
    }

    fn marker_movie() -> Movie {
        Movie {
            id: "f1".into(),
            name: MOVIE_NAME_MARKER.into(),
            path: MOVIE_PATH_MARKER.into(),
            size_bytes: Some(2048),
            duration_ms: Some(6000),
            sha256: Some(MOVIE_SHA_MARKER.into()),
            added_at_millis: 10,
            last_played_at_millis: Some(20),
            played: true,
        }
    }

    #[test]
    fn sensitive_fields_roundtrip_with_key_and_ciphertext_inside() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([0x5A; 32]).unwrap();

        let mut room = room();
        room.name = "Секретное-имя-комнаты-101".into();
        room.psk = Some(b"psk-secret-marker-0123456789".to_vec());
        room.host_address = Some("10.20.30.40".into());
        store.upsert_room(&room).unwrap();

        let mut message = ChatMessage::new_text("m1", "room1", "Секретный-текст-101", 10, true);
        message.sender_name = Some("Алиса-Секретная-101".into());
        message.reply_to = Some("m0-reply-101".into());
        message.image = Some(vec![9, 8, 7, 6, 5]);
        store.upsert_message(&message).unwrap();

        // Второе сообщение с тем же текстом/именем: nonce обязан отличаться.
        let mut twin = ChatMessage::new_text("m2", "room1", "Секретный-текст-101", 20, true);
        twin.sender_name = Some("Алиса-Секретная-101".into());
        store.upsert_message(&twin).unwrap();

        store
            .set_setting("session_token", "secret-token-101")
            .unwrap();
        let movie = Movie {
            id: "f1".into(),
            name: "Секретный-фильм-101".into(),
            path: "/secret/movies/101.mkv".into(),
            size_bytes: Some(1024),
            duration_ms: Some(5000),
            sha256: Some("sha-secret-101".into()),
            added_at_millis: 10,
            last_played_at_millis: None,
            played: false,
        };
        store.upsert_movie(&movie).unwrap();

        // Публичный API возвращает обычные значения.
        assert_eq!(store.rooms().unwrap(), vec![room]);
        let loaded = store.load_messages("room1").unwrap();
        assert_eq!(loaded, vec![message, twin]);
        assert_eq!(
            store.setting("session_token").unwrap().as_deref(),
            Some("secret-token-101")
        );
        assert_eq!(store.movies().unwrap(), vec![movie]);

        // В SQLite лежат только версионированные конверты.
        let raw_room_name: String = store
            .conn
            .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(raw_room_name.starts_with(AT_REST_TEXT_PREFIX));
        assert!(!raw_room_name.contains("Секретное-имя-комнаты-101"));
        let raw_psk: Vec<u8> = store
            .conn
            .query_row("SELECT psk FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(raw_psk.starts_with(AT_REST_BLOB_MAGIC));
        assert_ne!(raw_psk, b"psk-secret-marker-0123456789");
        let raw_host: String = store
            .conn
            .query_row(
                "SELECT host_address FROM rooms WHERE id = 'room1'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert!(raw_host.starts_with(AT_REST_TEXT_PREFIX));
        assert!(!raw_host.contains("10.20.30.40"));

        let raw_text_m1: String = store
            .conn
            .query_row("SELECT text FROM messages WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_text_m2: String = store
            .conn
            .query_row("SELECT text FROM messages WHERE id = 'm2'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(raw_text_m1.starts_with(AT_REST_TEXT_PREFIX));
        assert!(raw_text_m2.starts_with(AT_REST_TEXT_PREFIX));
        assert_ne!(raw_text_m1, raw_text_m2, "nonce must be unique per write");
        assert!(!raw_text_m1.contains("Секретный-текст-101"));
        let raw_reply: String = store
            .conn
            .query_row("SELECT reply_to FROM messages WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(raw_reply.starts_with(AT_REST_TEXT_PREFIX));
        assert!(!raw_reply.contains("m0-reply-101"));
        let raw_sender_m1: String = store
            .conn
            .query_row(
                "SELECT sender_name FROM messages WHERE id = 'm1'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        let raw_sender_m2: String = store
            .conn
            .query_row(
                "SELECT sender_name FROM messages WHERE id = 'm2'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert!(raw_sender_m1.starts_with(AT_REST_TEXT_PREFIX));
        assert!(raw_sender_m2.starts_with(AT_REST_TEXT_PREFIX));
        assert_ne!(
            raw_sender_m1, raw_sender_m2,
            "nonce must be unique per write"
        );
        assert!(!raw_sender_m1.contains("Алиса-Секретная-101"));

        let raw_setting: String = store
            .conn
            .query_row(
                "SELECT value FROM settings WHERE key = 'session_token'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert!(raw_setting.starts_with(AT_REST_TEXT_PREFIX));
        assert!(!raw_setting.contains("secret-token-101"));

        let raw_movie_name: String = store
            .conn
            .query_row("SELECT name FROM movies WHERE id = 'f1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_movie_path: String = store
            .conn
            .query_row("SELECT path FROM movies WHERE id = 'f1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_movie_sha: String = store
            .conn
            .query_row("SELECT sha256 FROM movies WHERE id = 'f1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        for raw in [&raw_movie_name, &raw_movie_path, &raw_movie_sha] {
            assert!(raw.starts_with(AT_REST_TEXT_PREFIX), "{raw}");
        }
        assert!(!raw_movie_name.contains("Секретный-фильм-101"));
        assert!(!raw_movie_path.contains("/secret/movies/101.mkv"));
        assert!(!raw_movie_sha.contains("sha-secret-101"));
    }

    #[test]
    fn wrong_key_reports_a_clear_decryption_error() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([9u8; 32]).unwrap();
        store.upsert_room(&room()).unwrap();
        store
            .upsert_message(&ChatMessage::new_text("m1", "room1", "секрет", 1, true))
            .unwrap();

        // Ключ сменился: текст не должен вернуться мусором или пустотой.
        store.set_at_rest_key([8u8; 32]).unwrap();
        let error = store.load_messages("room1").unwrap_err();
        assert!(matches!(error, Error::Crypto(_)), "{error:?}");
        let text = error.to_string();
        assert!(text.contains("messages.text"), "{text}");
        assert!(text.contains("key"), "{text}");
        assert!(store.rooms().is_err());
    }

    #[test]
    fn ciphertext_is_bound_to_table_field_and_row() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([0x33; 32]).unwrap();
        store.upsert_room(&room()).unwrap();
        let mut m1 = ChatMessage::new_text("m1", "room1", "alpha", 1, true);
        m1.sender_name = Some("alice".into());
        store.upsert_message(&m1).unwrap();
        store
            .upsert_message(&ChatMessage::new_text("m2", "room1", "beta", 2, true))
            .unwrap();
        store.set_setting("token_a", "secret-a").unwrap();
        store.set_setting("token_b", "secret-b").unwrap();

        let raw_text_m1: String = store
            .conn
            .query_row("SELECT text FROM messages WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_text_m2: String = store
            .conn
            .query_row("SELECT text FROM messages WHERE id = 'm2'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_sender_m1: String = store
            .conn
            .query_row(
                "SELECT sender_name FROM messages WHERE id = 'm1'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        let raw_token_a: String = store
            .conn
            .query_row(
                "SELECT value FROM settings WHERE key = 'token_a'",
                [],
                |row| row.get(0),
            )
            .unwrap();

        // 1. Привязка к id строки: text от m1 не расшифровывается как text m2.
        store
            .conn
            .execute(
                "UPDATE messages SET text = ?1 WHERE id = 'm2'",
                params![raw_text_m1],
            )
            .unwrap();
        let error = store.load_messages("room1").unwrap_err();
        assert!(error.to_string().contains("messages.text"), "{error}");
        store
            .conn
            .execute(
                "UPDATE messages SET text = ?1 WHERE id = 'm2'",
                params![raw_text_m2],
            )
            .unwrap();
        assert_eq!(store.load_messages("room1").unwrap().len(), 2);

        // 2. Привязка к полю: sender_name той же строки не подходит для text.
        store
            .conn
            .execute(
                "UPDATE messages SET text = ?1 WHERE id = 'm1'",
                params![raw_sender_m1],
            )
            .unwrap();
        let error = store.load_messages("room1").unwrap_err();
        assert!(error.to_string().contains("messages.text"), "{error}");
        store
            .conn
            .execute(
                "UPDATE messages SET text = ?1 WHERE id = 'm1'",
                params![raw_text_m1],
            )
            .unwrap();
        assert_eq!(store.load_messages("room1").unwrap().len(), 2);

        // 3. Привязка к таблице: значение настройки не подходит для messages.
        store
            .conn
            .execute(
                "UPDATE messages SET text = ?1 WHERE id = 'm1'",
                params![raw_token_a],
            )
            .unwrap();
        let error = store.load_messages("room1").unwrap_err();
        assert!(error.to_string().contains("messages.text"), "{error}");
        store
            .conn
            .execute(
                "UPDATE messages SET text = ?1 WHERE id = 'm1'",
                params![raw_text_m1],
            )
            .unwrap();
        assert_eq!(store.load_messages("room1").unwrap().len(), 2);

        // 4. Привязка к id настройки: значение token_a не подходит для token_b.
        store
            .conn
            .execute(
                "UPDATE settings SET value = ?1 WHERE key = 'token_b'",
                params![raw_token_a],
            )
            .unwrap();
        assert!(store.setting("token_b").is_err());
        assert_eq!(
            store.setting("token_a").unwrap().as_deref(),
            Some("secret-a")
        );
    }

    #[test]
    fn sqlite_files_contain_no_plaintext_markers() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("chat.sqlite");
        let mut store = Store::open(&path).unwrap();
        // Не даём WAL автоматически сбрасываться: проверяем и основной файл,
        // и журнал WAL, пока записи ещё находятся в нём.
        store
            .conn
            .pragma_update(None, "wal_autocheckpoint", 0)
            .unwrap();
        store.set_at_rest_key([0x42; 32]).unwrap();
        let room = marker_room();
        store.upsert_room(&room).unwrap();
        let message = marker_message();
        store.upsert_message(&message).unwrap();
        store.set_setting("session", SETTING_MARKER).unwrap();
        let movie = marker_movie();
        store.upsert_movie(&movie).unwrap();

        // Шифртекст действительно попал на диск (в основной файл или WAL).
        assert!(any_sqlite_file_contains(
            &path,
            AT_REST_TEXT_PREFIX.as_bytes()
        ));
        assert!(any_sqlite_file_contains(&path, AT_REST_BLOB_MAGIC));
        assert_absent_from_sqlite_files(&path, &sensitive_markers());

        // Перезапись поверх конверта тоже не оставляет открытого текста.
        let edited_text = "TC-MARKER-EDITED-TEXT-7f3a";
        let mut edited = message;
        edited.text = edited_text.into();
        store.upsert_message(&edited).unwrap();
        let mut markers = sensitive_markers();
        markers.push(edited_text.as_bytes());
        assert_absent_from_sqlite_files(&path, &markers);
        assert_eq!(store.load_messages("room1").unwrap()[0].text, edited_text);
    }

    #[test]
    fn clearing_messages_and_rooms_purges_markers_and_old_ciphertext() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("clear.sqlite");
        let mut store = Store::open(&path).unwrap();
        store.set_at_rest_key([0x55; 32]).unwrap();

        let room = marker_room();
        store.upsert_room(&room).unwrap();
        let message = marker_message();
        store.upsert_message(&message).unwrap();
        store
            .upsert_message(&ChatMessage::new_text(
                "m2",
                "room1",
                MSG_TEXT_MARKER,
                20,
                false,
            ))
            .unwrap();
        store.set_setting("session", SETTING_MARKER).unwrap();
        let movie = marker_movie();
        store.upsert_movie(&movie).unwrap();

        // Запоминаем шифртексты строк до очистки.
        let raw_message_text: String = store
            .conn
            .query_row("SELECT text FROM messages WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_sender_name: String = store
            .conn
            .query_row(
                "SELECT sender_name FROM messages WHERE id = 'm1'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        let raw_reply_to: String = store
            .conn
            .query_row("SELECT reply_to FROM messages WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_image: Vec<u8> = store
            .conn
            .query_row("SELECT data FROM attachments WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_room_name: String = store
            .conn
            .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_psk: Vec<u8> = store
            .conn
            .query_row("SELECT psk FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_host: String = store
            .conn
            .query_row(
                "SELECT host_address FROM rooms WHERE id = 'room1'",
                [],
                |row| row.get(0),
            )
            .unwrap();

        // Ещё до очистки в файлах нет открытого текста.
        let markers = sensitive_markers();
        assert_absent_from_sqlite_files(&path, &markers);

        store.clear_messages().unwrap();
        assert!(store.load_messages("room1").unwrap().is_empty());
        assert_eq!(store.attachment("room1", "m1").unwrap(), None);
        // Старый шифртекст сообщений и вложения тоже не остаётся в файле/WAL.
        let old_message_ciphertext: &[&[u8]] = &[
            raw_message_text.as_bytes(),
            raw_sender_name.as_bytes(),
            raw_reply_to.as_bytes(),
            raw_image.as_slice(),
        ];
        assert_absent_from_sqlite_files(&path, old_message_ciphertext);
        assert_absent_from_sqlite_files(&path, &markers);
        assert_eq!(store.rooms().unwrap(), vec![room.clone()]);
        assert_eq!(
            store.setting("session").unwrap().as_deref(),
            Some(SETTING_MARKER)
        );
        assert_eq!(store.movies().unwrap(), vec![movie.clone()]);

        // Возвращаем сообщение, чтобы clear_rooms проверил и каскад истории.
        store.upsert_message(&message).unwrap();
        store.clear_rooms().unwrap();
        assert!(store.rooms().unwrap().is_empty());
        assert!(store.load_messages("room1").unwrap().is_empty());
        assert_eq!(store.attachment("room1", "m1").unwrap(), None);
        let old_room_ciphertext: &[&[u8]] = &[
            raw_room_name.as_bytes(),
            raw_psk.as_slice(),
            raw_host.as_bytes(),
        ];
        assert_absent_from_sqlite_files(&path, old_room_ciphertext);
        assert_absent_from_sqlite_files(&path, old_message_ciphertext);
        assert_absent_from_sqlite_files(&path, &markers);
        // Настройки и медиатека переживают clear_rooms и читаются.
        assert_eq!(
            store.setting("session").unwrap().as_deref(),
            Some(SETTING_MARKER)
        );
        assert_eq!(store.movies().unwrap(), vec![movie]);
    }

    #[test]
    fn legacy_plaintext_database_is_migrated_on_set_at_rest_key() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("legacy.sqlite");
        let markers = sensitive_markers();
        let room = marker_room();
        let message = marker_message();
        let movie = marker_movie();
        {
            // Старая сборка: ключ не задан, все поля лежат открытым текстом.
            let store = Store::open(&path).unwrap();
            store.upsert_room(&room).unwrap();
            store.upsert_message(&message).unwrap();
            store.set_setting("session", SETTING_MARKER).unwrap();
            store.upsert_movie(&movie).unwrap();
            store
                .conn
                .execute_batch("PRAGMA wal_checkpoint(TRUNCATE)")
                .unwrap();
        }
        // До миграции открытый текст реально присутствует в файле.
        for marker in &markers {
            assert!(
                any_sqlite_file_contains(&path, marker),
                "legacy database should contain {:?} in plaintext",
                String::from_utf8_lossy(marker)
            );
        }

        let mut store = Store::open(&path).unwrap();
        // set_at_rest_key автоматически перешифровывает унаследованные поля.
        store.set_at_rest_key([0x66; 32]).unwrap();

        // Публичный API читает старые значения без изменений.
        assert_eq!(store.rooms().unwrap(), vec![room.clone()]);
        assert_eq!(store.load_messages("room1").unwrap(), vec![message.clone()]);
        assert_eq!(
            store.setting("session").unwrap().as_deref(),
            Some(SETTING_MARKER)
        );
        assert_eq!(store.movies().unwrap(), vec![movie.clone()]);

        // В основном файле и WAL открытого текста больше нет.
        assert_absent_from_sqlite_files(&path, &markers);
        let raw_text: String = store
            .conn
            .query_row("SELECT text FROM messages WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(raw_text.starts_with(AT_REST_TEXT_PREFIX));
        let raw_room_name: String = store
            .conn
            .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(raw_room_name.starts_with(AT_REST_TEXT_PREFIX));
        let raw_psk: Vec<u8> = store
            .conn
            .query_row("SELECT psk FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(raw_psk.starts_with(AT_REST_BLOB_MAGIC));
        let raw_image: Vec<u8> = store
            .conn
            .query_row("SELECT data FROM attachments WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(attachment_is_sealed(&raw_image));
        assert_ne!(raw_image.as_slice(), IMAGE_MARKER);

        // Повторная миграция ничего не находит.
        assert_eq!(store.migrate_at_rest().unwrap(), 0);
        drop(store);

        // Переоткрытие с тем же ключом читает уже зашифрованную БД.
        let mut reopened = Store::open(&path).unwrap();
        reopened.set_at_rest_key([0x66; 32]).unwrap();
        assert_eq!(reopened.rooms().unwrap(), vec![room]);
        assert_eq!(reopened.load_messages("room1").unwrap(), vec![message]);
        assert_eq!(
            reopened.setting("session").unwrap().as_deref(),
            Some(SETTING_MARKER)
        );
        assert_eq!(reopened.movies().unwrap(), vec![movie]);
        assert_absent_from_sqlite_files(&path, &markers);
    }

    #[test]
    fn explicit_migrate_at_rest_reports_rewritten_fields_and_is_idempotent() {
        // Старая in-memory БД без ключа.
        let mut store = Store::open_in_memory().unwrap();
        let room = marker_room();
        store.upsert_room(&room).unwrap();
        let message = marker_message();
        store.upsert_message(&message).unwrap();
        store.set_setting("session", SETTING_MARKER).unwrap();
        let movie = marker_movie();
        store.upsert_movie(&movie).unwrap();

        // Ключ выставлен в обход автоматической миграции.
        store.at_rest_key = Some([0x11; 32]);
        let migrated = store.migrate_at_rest().unwrap();
        // rooms: name, psk, host_address (3); messages: text, sender_name,
        // reply_to (3); вложение (1); settings.value (1); movies: name, path,
        // sha256 (3).
        assert_eq!(migrated, 11);
        assert_eq!(store.migrate_at_rest().unwrap(), 0);

        assert_eq!(store.rooms().unwrap(), vec![room]);
        assert_eq!(store.load_messages("room1").unwrap(), vec![message]);
        assert_eq!(
            store.setting("session").unwrap().as_deref(),
            Some(SETTING_MARKER)
        );
        assert_eq!(store.movies().unwrap(), vec![movie]);

        let raw_text: String = store
            .conn
            .query_row("SELECT text FROM messages WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_room_name: String = store
            .conn
            .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_setting: String = store
            .conn
            .query_row(
                "SELECT value FROM settings WHERE key = 'session'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert!(raw_text.starts_with(AT_REST_TEXT_PREFIX));
        assert!(raw_room_name.starts_with(AT_REST_TEXT_PREFIX));
        assert!(raw_setting.starts_with(AT_REST_TEXT_PREFIX));
        let raw_image: Vec<u8> = store
            .conn
            .query_row("SELECT data FROM attachments WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert!(attachment_is_sealed(&raw_image));
        assert_ne!(raw_image, IMAGE_MARKER);
    }

    #[test]
    fn delete_message_purges_old_ciphertext_from_files() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("delete.sqlite");
        let mut store = Store::open(&path).unwrap();
        store.set_at_rest_key([0x77; 32]).unwrap();
        store.upsert_room(&room()).unwrap();
        let doomed = marker_message();
        store.upsert_message(&doomed).unwrap();
        let kept = ChatMessage::new_text("m2", "room1", "kept-message", 20, false);
        store.upsert_message(&kept).unwrap();

        let raw_text: String = store
            .conn
            .query_row("SELECT text FROM messages WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_image: Vec<u8> = store
            .conn
            .query_row("SELECT data FROM attachments WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let markers = sensitive_markers();
        assert_absent_from_sqlite_files(&path, &markers);

        store.delete_message("room1", "m1").unwrap();
        // Старый шифртекст удалённого текста и вложения вычищен из файла/WAL.
        assert_absent_from_sqlite_files(&path, &[raw_text.as_bytes(), raw_image.as_slice()]);
        assert_absent_from_sqlite_files(&path, &markers);
        assert_eq!(store.attachment("room1", "m1").unwrap(), None);
        let loaded = store.load_messages("room1").unwrap();
        assert_eq!(loaded.len(), 2);
        assert!(loaded[0].deleted);
        assert!(loaded[0].text.is_empty());
        assert!(loaded[0].image.is_none());
        assert_eq!(loaded[1], kept);
    }

    #[test]
    fn plaintext_injection_after_key_install_is_rejected() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([0x11; 32]).unwrap();
        store
            .set_setting("trusted_guests_v1:abc", "attacker-key")
            .unwrap();
        // Имитация записи в файл БД вне приложения: подменяем шифртекст plaintext-ом.
        store
            .conn
            .execute(
                "UPDATE settings SET value = 'attacker-key' WHERE key = 'trusted_guests_v1:abc'",
                [],
            )
            .unwrap();
        let error = store.setting("trusted_guests_v1:abc").unwrap_err();
        assert!(matches!(error, Error::Crypto(_)), "{error:?}");
        assert!(error.to_string().contains("downgrade"), "{error}");
    }

    fn seed_all_protected_fields(store: &Store) {
        store.upsert_room(&marker_room()).unwrap();
        store.upsert_message(&marker_message()).unwrap();
        store.set_setting("session", SETTING_MARKER).unwrap();
        store.upsert_movie(&marker_movie()).unwrap();
    }

    fn assert_all_protected_fields(store: &Store) {
        assert_eq!(store.rooms().unwrap(), vec![marker_room()]);
        assert_eq!(
            store.load_messages("room1").unwrap(),
            vec![marker_message()]
        );
        assert_eq!(
            store.setting("session").unwrap().as_deref(),
            Some(SETTING_MARKER)
        );
        assert_eq!(store.movies().unwrap(), vec![marker_movie()]);
        assert_eq!(
            store.attachment("room1", "m1").unwrap().as_deref(),
            Some(IMAGE_MARKER)
        );
    }

    // rooms: name/psk/host_address (3) + messages: text/sender_name/reply_to
    // (3) + вложение (1) + settings.value (1) + movies: name/path/sha256 (3).
    const ALL_PROTECTED_COUNT: usize = 11;

    #[test]
    fn rotate_at_rest_key_roundtrip_all_fields_and_attachment() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("rotate.sqlite");
        let key_a = [0xA1; 32];
        let key_b = [0xB2; 32];
        let raw_room_name_a: String;
        let raw_image_a: Vec<u8>;
        {
            let mut store = Store::open(&path).unwrap();
            store.set_at_rest_key(key_a).unwrap();
            seed_all_protected_fields(&store);
            raw_room_name_a = store
                .conn
                .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                    row.get(0)
                })
                .unwrap();
            raw_image_a = store
                .conn
                .query_row("SELECT data FROM attachments WHERE id = 'm1'", [], |row| {
                    row.get(0)
                })
                .unwrap();

            let rotated = store.rotate_at_rest_key(key_b).unwrap();
            assert_eq!(rotated, ALL_PROTECTED_COUNT);
            assert_eq!(store.at_rest_key, Some(key_b));
            assert!(store.at_rest_ready);

            // Все поля и вложение читаются новым ключом как раньше.
            assert_all_protected_fields(&store);

            // Шифртексты реально переписаны (не только ключ в памяти).
            let raw_room_name_b: String = store
                .conn
                .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                    row.get(0)
                })
                .unwrap();
            assert!(raw_room_name_b.starts_with(AT_REST_TEXT_PREFIX));
            assert_ne!(raw_room_name_b, raw_room_name_a);
            let raw_image_b: Vec<u8> = store
                .conn
                .query_row("SELECT data FROM attachments WHERE id = 'm1'", [], |row| {
                    row.get(0)
                })
                .unwrap();
            assert!(attachment_is_sealed(&raw_image_b));
            assert_ne!(raw_image_b, raw_image_a);
        }
        // Переоткрытие: новый ключ читает историю, старый — уже нет.
        let mut reopened_b = Store::open(&path).unwrap();
        reopened_b.set_at_rest_key(key_b).unwrap();
        assert_all_protected_fields(&reopened_b);
        drop(reopened_b);
        let mut reopened_a = Store::open(&path).unwrap();
        reopened_a.set_at_rest_key(key_a).unwrap();
        assert!(reopened_a.load_messages("room1").is_err());
    }

    #[test]
    fn rotate_at_rest_key_same_key_is_idempotent() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([0xA1; 32]).unwrap();
        seed_all_protected_fields(&store);
        let raw_text_before: String = store
            .conn
            .query_row("SELECT text FROM messages WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();

        assert_eq!(store.rotate_at_rest_key([0xA1; 32]).unwrap(), 0);
        assert_eq!(
            store.rotate_at_rest_key([0xB2; 32]).unwrap(),
            ALL_PROTECTED_COUNT
        );
        // Повторная ротация тем же (уже новым) ключом — no-op.
        assert_eq!(store.rotate_at_rest_key([0xB2; 32]).unwrap(), 0);

        let raw_text_after: String = store
            .conn
            .query_row("SELECT text FROM messages WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert_ne!(raw_text_after, raw_text_before);
        assert_all_protected_fields(&store);
    }

    #[test]
    fn rotate_at_rest_key_with_wrong_current_key_fails_and_preserves_data() {
        let mut store = Store::open_in_memory().unwrap();
        let key_a = [0xA1; 32];
        store.set_at_rest_key(key_a).unwrap();
        seed_all_protected_fields(&store);
        let raw_room_name: String = store
            .conn
            .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();

        // Неверный «текущий» ключ: ротация обязана упасть fail-closed.
        store.at_rest_key = Some([0xEE; 32]);
        let error = store.rotate_at_rest_key([0xB2; 32]).unwrap_err();
        assert!(matches!(error, Error::Crypto(_)), "{error:?}");
        // Ключ не заменён, БД не переписана.
        assert_eq!(store.at_rest_key, Some([0xEE; 32]));
        let raw_room_name_after: String = store
            .conn
            .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert_eq!(raw_room_name_after, raw_room_name);

        // Старым (правильным) ключом данные по-прежнему читаются.
        store.at_rest_key = Some(key_a);
        assert_all_protected_fields(&store);
    }

    #[test]
    fn rotate_at_rest_key_rolls_back_partial_work_on_corrupt_ciphertext() {
        let mut store = Store::open_in_memory().unwrap();
        let key_a = [0xA1; 32];
        store.set_at_rest_key(key_a).unwrap();
        seed_all_protected_fields(&store);
        let raw_room_name: String = store
            .conn
            .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let raw_image: Vec<u8> = store
            .conn
            .query_row("SELECT data FROM attachments WHERE id = 'm1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        let mut corrupt_image = raw_image.clone();
        let last = corrupt_image.len() - 1;
        corrupt_image[last] ^= 0xFF;
        store
            .conn
            .execute(
                "UPDATE attachments SET data = ?1 WHERE id = 'm1'",
                params![corrupt_image],
            )
            .unwrap();

        // Вложения обрабатываются последними: rooms/messages/settings/movies
        // уже перешифрованы внутри транзакции к моменту ошибки — откат обязан
        // вернуть их байт-в-байт.
        let error = store.rotate_at_rest_key([0xB2; 32]).unwrap_err();
        assert!(matches!(error, Error::Crypto(_)), "{error:?}");
        assert_eq!(store.at_rest_key, Some(key_a));
        let raw_room_name_after: String = store
            .conn
            .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert_eq!(raw_room_name_after, raw_room_name);

        store
            .conn
            .execute(
                "UPDATE attachments SET data = ?1 WHERE id = 'm1'",
                params![raw_image],
            )
            .unwrap();
        assert_all_protected_fields(&store);
    }

    #[test]
    fn rotate_at_rest_key_plaintext_after_key_install_is_downgrade_and_rolls_back() {
        let mut store = Store::open_in_memory().unwrap();
        let key_a = [0xA1; 32];
        store.set_at_rest_key(key_a).unwrap();
        seed_all_protected_fields(&store);
        let raw_setting: String = store
            .conn
            .query_row(
                "SELECT value FROM settings WHERE key = 'session'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        let raw_room_name: String = store
            .conn
            .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        // Выбранное поведение: plaintext при установленном ключе — downgrade,
        // ротация не «отмывает» его новым ключом, а падает без порчи.
        store
            .conn
            .execute(
                "UPDATE settings SET value = 'attacker-plaintext' WHERE key = 'session'",
                [],
            )
            .unwrap();

        let error = store.rotate_at_rest_key([0xB2; 32]).unwrap_err();
        assert!(error.to_string().contains("downgrade"), "{error}");
        assert_eq!(store.at_rest_key, Some(key_a));
        let raw_room_name_after: String = store
            .conn
            .query_row("SELECT name FROM rooms WHERE id = 'room1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert_eq!(raw_room_name_after, raw_room_name);

        store
            .conn
            .execute(
                "UPDATE settings SET value = ?1 WHERE key = 'session'",
                params![raw_setting],
            )
            .unwrap();
        assert_all_protected_fields(&store);
    }

    #[test]
    fn rotate_at_rest_key_migrates_legacy_plaintext_before_first_key() {
        // (а) Ключ не установлен: ротация эквивалентна set_at_rest_key.
        let mut store = Store::open_in_memory().unwrap();
        seed_all_protected_fields(&store);
        let rotated = store.rotate_at_rest_key([0xA1; 32]).unwrap();
        assert_eq!(rotated, ALL_PROTECTED_COUNT);
        assert!(store.at_rest_ready);
        assert_all_protected_fields(&store);

        // (б) Ключ записан вручную, но база ещё legacy (`at_rest_ready ==
        // false`): plaintext мигрируется новым ключом ротации.
        let mut legacy = Store::open_in_memory().unwrap();
        seed_all_protected_fields(&legacy);
        legacy.at_rest_key = Some([0xA1; 32]);
        let rotated = legacy.rotate_at_rest_key([0xB2; 32]).unwrap();
        assert_eq!(rotated, ALL_PROTECTED_COUNT);
        assert_eq!(legacy.at_rest_key, Some([0xB2; 32]));
        assert!(legacy.at_rest_ready);
        assert_all_protected_fields(&legacy);
    }

    #[test]
    fn plaintext_injection_after_rotation_is_still_rejected() {
        let mut store = Store::open_in_memory().unwrap();
        store.set_at_rest_key([0xA1; 32]).unwrap();
        seed_all_protected_fields(&store);
        store.rotate_at_rest_key([0xB2; 32]).unwrap();

        store
            .conn
            .execute(
                "UPDATE settings SET value = 'attacker-plaintext' WHERE key = 'session'",
                [],
            )
            .unwrap();
        let error = store.setting("session").unwrap_err();
        assert!(error.to_string().contains("downgrade"), "{error}");

        store
            .conn
            .execute(
                "UPDATE messages SET text = 'attacker-plaintext' WHERE id = 'm1'",
                [],
            )
            .unwrap();
        let error = store.load_messages("room1").unwrap_err();
        assert!(error.to_string().contains("downgrade"), "{error}");
    }

    #[test]
    fn rotate_at_rest_key_on_empty_database() {
        let mut store = Store::open_in_memory().unwrap();
        // Без ключа и без данных, затем с ключом и повторной ротацией.
        assert_eq!(store.rotate_at_rest_key([0xA1; 32]).unwrap(), 0);
        assert!(store.at_rest_ready);
        assert_eq!(store.rotate_at_rest_key([0xA1; 32]).unwrap(), 0);
        assert_eq!(store.rotate_at_rest_key([0xB2; 32]).unwrap(), 0);
        assert_eq!(store.at_rest_key, Some([0xB2; 32]));

        assert!(store.rooms().unwrap().is_empty());
        assert!(store.load_messages("room1").unwrap().is_empty());
        assert_eq!(store.setting("session").unwrap(), None);
        assert!(store.movies().unwrap().is_empty());
    }

    #[test]
    fn connection_enables_secure_delete() {
        let store = Store::open_in_memory().unwrap();
        let enabled: i64 = store
            .conn
            .query_row("PRAGMA secure_delete", [], |row| row.get(0))
            .unwrap();
        assert_eq!(enabled, 1);
    }

    // ── R06: атомарность записи/очистки и исходы WAL ────────────────────

    fn r06_room(id: &str) -> RoomSummary {
        RoomSummary {
            id: id.into(),
            name: format!("Комната {id}"),
            role: Role::Host,
            psk: Some(vec![3u8; 32]),
            last_connected_at_millis: 1,
            host_address: None,
            port: 8988,
            host_signing_key: None,
        }
    }

    fn r06_message(id: &str, room_id: &str, text: &str, sent_at: i64) -> ChatMessage {
        let mut message = ChatMessage::new_text(id, room_id, text, sent_at, true);
        message.image = Some(vec![0xAA, 0xBB, id.len() as u8, 0xCC]);
        message.reactions.insert("👍".into(), 2);
        message.reactions.insert("🔥".into(), 1);
        message
    }

    fn r06_reopen(path: &Path, key: Option<[u8; 32]>) -> Store {
        let mut store = Store::open(path).unwrap();
        if let Some(key) = key {
            store.set_at_rest_key(key).unwrap();
        }
        store
    }

    #[test]
    fn second_row_failure_rolls_back_batch_and_restores_both_rooms() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r06-batch.sqlite");
        let key = Some([0x31u8; 32]);
        let original_r1 = {
            let store = r06_reopen(&path, key);
            store.upsert_room(&r06_room("r1")).unwrap();
            store.upsert_room(&r06_room("r2")).unwrap();
            let m1 = r06_message("m1", "r1", "старое в комнате 1", 1);
            let m2 = r06_message("m2", "r2", "старое в комнате 2", 2);
            store.upsert_messages(&[m1.clone(), m2.clone()]).unwrap();
            assert_eq!(store.load_messages("r1").unwrap(), vec![m1.clone()]);
            assert_eq!(store.load_messages("r2").unwrap(), vec![m2.clone()]);
            (m1, m2)
        };

        {
            let store = r06_reopen(&path, key);
            store
                .conn
                .execute_batch(
                    "CREATE TRIGGER fail_second_row BEFORE INSERT ON messages
                     WHEN NEW.id = 'new-2'
                     BEGIN SELECT RAISE(ABORT, 'injected second row failure'); END;",
                )
                .unwrap();
            let new1 = r06_message("new-1", "r1", "новая строка 1", 10);
            let new2 = r06_message("new-2", "r2", "новая строка 2", 20);
            let error = store.upsert_messages(&[new1, new2]).unwrap_err();
            assert!(
                error.to_string().contains("injected second row failure"),
                "{error}"
            );
            // Даже до повторного открытия первая строка не видна и вложение
            // new-1 не осталось.
            assert_eq!(
                store.load_messages("r1").unwrap(),
                vec![original_r1.0.clone()]
            );
            assert_eq!(store.attachment("r1", "new-1").unwrap(), None);
        }

        // После повторного открытия обе комнаты содержат исходные данные.
        let reopened = r06_reopen(&path, key);
        assert_eq!(reopened.load_messages("r1").unwrap(), vec![original_r1.0]);
        assert_eq!(reopened.load_messages("r2").unwrap(), vec![original_r1.1]);
        assert_eq!(reopened.attachment("r1", "new-1").unwrap(), None);
        assert_eq!(reopened.attachment("r2", "new-2").unwrap(), None);
    }

    #[test]
    fn reaction_insert_failure_rolls_back_message_text_attachment_and_reactions() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r06-reaction.sqlite");
        let key = Some([0x32u8; 32]);
        let original = {
            let store = r06_reopen(&path, key);
            store.upsert_room(&r06_room("r1")).unwrap();
            let message = r06_message("m1", "r1", "Старый текст", 1);
            store.upsert_message(&message).unwrap();
            message
        };

        {
            let store = r06_reopen(&path, key);
            store
                .conn
                .execute_batch(
                    "CREATE TRIGGER fail_reaction BEFORE INSERT ON reactions
                     WHEN NEW.message_id = 'm1' AND NEW.emoji = '🔥'
                     BEGIN SELECT RAISE(ABORT, 'injected reaction failure'); END;",
                )
                .unwrap();
            let mut edited = r06_message("m1", "r1", "Новый текст", 1);
            edited.image = Some(vec![9, 9, 9, 9, 9]);
            edited.reactions.insert("😀".into(), 4);
            let error = store.upsert_message(&edited).unwrap_err();
            assert!(
                error.to_string().contains("injected reaction failure"),
                "{error}"
            );
            assert_eq!(store.load_messages("r1").unwrap(), vec![original.clone()]);
        }
        // Повторное открытие: текст, вложение и реакции остались прежними.
        let reopened = r06_reopen(&path, key);
        assert_eq!(
            reopened.load_messages("r1").unwrap(),
            vec![original.clone()]
        );

        // Новая строка с реакцией, на которой прерывается вставка реакции:
        // строка и вложение не остаются.
        {
            let store = r06_reopen(&path, key);
            store
                .conn
                .execute_batch(
                    "CREATE TRIGGER fail_new_reaction BEFORE INSERT ON reactions
                     WHEN NEW.message_id = 'm-new'
                     BEGIN SELECT RAISE(ABORT, 'injected new reaction failure'); END;",
                )
                .unwrap();
            let new_message = r06_message("m-new", "r1", "Не должна остаться", 5);
            assert!(store.upsert_message(&new_message).is_err());
            assert_eq!(store.load_messages("r1").unwrap(), vec![original.clone()]);
            assert_eq!(store.attachment("r1", "m-new").unwrap(), None);
        }
        let reopened = r06_reopen(&path, key);
        assert_eq!(reopened.load_messages("r1").unwrap(), vec![original]);
        assert_eq!(reopened.attachment("r1", "m-new").unwrap(), None);
    }

    #[test]
    fn commit_failure_rolls_back_and_redelivery_creates_exactly_one_record() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r06-commit.sqlite");
        let key = Some([0x33u8; 32]);
        {
            let store = r06_reopen(&path, key);
            store.upsert_room(&r06_room("r1")).unwrap();
            // Отложенный FK: ошибка возникает именно на COMMIT, а не на INSERT.
            store
                .conn
                .execute_batch(
                    "CREATE TABLE commit_probe(
                         room_id TEXT,
                         message_id TEXT,
                         FOREIGN KEY(room_id, message_id)
                           REFERENCES messages(room_id, id)
                           DEFERRABLE INITIALLY DEFERRED
                     );
                     CREATE TRIGGER fail_on_commit AFTER INSERT ON messages
                     WHEN NEW.id = 'commit-fail'
                     BEGIN
                         INSERT INTO commit_probe VALUES ('missing-room', 'missing-id');
                     END;",
                )
                .unwrap();
            let doomed = r06_message("commit-fail", "r1", "не сохранять", 1);
            let error = store.upsert_message(&doomed).unwrap_err();
            assert!(error.to_string().contains("FOREIGN KEY"), "{error}");
            assert!(store.load_messages("r1").unwrap().is_empty());
            assert_eq!(store.attachment("r1", "commit-fail").unwrap(), None);
        }
        // После отказа COMMIT записи нет и после повторного открытия.
        let reopened = r06_reopen(&path, key);
        assert!(reopened.load_messages("r1").unwrap().is_empty());
        drop(reopened);

        // Повторная доставка после отката: убираем причину отказа и создаём
        // ровно одну запись.
        let store = r06_reopen(&path, key);
        store
            .conn
            .execute_batch("DROP TRIGGER fail_on_commit;")
            .unwrap();
        let redelivered = r06_message("commit-fail", "r1", "теперь сохраняется", 1);
        store.upsert_message(&redelivered).unwrap();
        assert_eq!(
            store.load_messages("r1").unwrap(),
            vec![redelivered.clone()]
        );
        // Повторная доставка после успешного COMMIT не добавляет вторую строку.
        store
            .upsert_messages(std::slice::from_ref(&redelivered))
            .unwrap();
        assert_eq!(store.load_messages("r1").unwrap(), vec![redelivered]);
    }

    #[test]
    fn external_transaction_uses_savepoint_and_failure_keeps_outer_changes() {
        let store = Store::open_in_memory().unwrap();
        store.upsert_room(&r06_room("r1")).unwrap();
        store
            .conn
            .execute_batch(
                "CREATE TRIGGER fail_bad BEFORE INSERT ON messages
                 WHEN NEW.id = 'bad'
                 BEGIN SELECT RAISE(ABORT, 'injected nested failure'); END;",
            )
            .unwrap();

        // Savepoint внутри внешней транзакции: успешная запись откатывается
        // вместе с внешней транзакцией.
        store.conn.execute_batch("BEGIN IMMEDIATE").unwrap();
        store
            .upsert_message(&r06_message("rolled-back", "r1", "откат", 1))
            .unwrap();
        store.conn.execute_batch("ROLLBACK").unwrap();
        assert!(store.load_messages("r1").unwrap().is_empty());

        // Ошибка вложенного savepoint не ломает внешнюю транзакцию: прежние
        // и последующие изменения фиксируются, сбойная строка отсутствует.
        store.conn.execute_batch("BEGIN IMMEDIATE").unwrap();
        store
            .upsert_message(&r06_message("good-1", "r1", "до ошибки", 1))
            .unwrap();
        assert!(
            store
                .upsert_message(&r06_message("bad", "r1", "сбой", 2))
                .is_err()
        );
        store
            .upsert_message(&r06_message("good-2", "r1", "после ошибки", 3))
            .unwrap();
        store.conn.execute_batch("COMMIT").unwrap();

        let loaded: Vec<String> = store
            .load_messages("r1")
            .unwrap()
            .into_iter()
            .map(|message| message.id)
            .collect();
        assert_eq!(loaded, vec!["good-1".to_string(), "good-2".to_string()]);
    }

    #[test]
    fn clear_messages_rollback_keeps_everything_and_outcome_is_error() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r06-clear-rollback.sqlite");
        let key = Some([0x34u8; 32]);
        let (m1, m2) = {
            let store = r06_reopen(&path, key);
            store.upsert_room(&r06_room("r1")).unwrap();
            store.upsert_room(&r06_room("r2")).unwrap();
            let m1 = r06_message("m1", "r1", "первое", 1);
            let m2 = r06_message("m2", "r2", "второе", 2);
            store.upsert_messages(&[m1.clone(), m2.clone()]).unwrap();
            store
                .conn
                .execute_batch(
                    "CREATE TRIGGER fail_clear BEFORE DELETE ON messages
                     WHEN OLD.id = 'm2'
                     BEGIN SELECT RAISE(ABORT, 'injected clear failure'); END;",
                )
                .unwrap();
            let error = store.clear_messages().unwrap_err();
            assert!(
                error.to_string().contains("injected clear failure"),
                "{error}"
            );
            (m1, m2)
        };
        // Откат: после повторного открытия на месте и сообщения, и вложения,
        // и реакции, и комнаты.
        let reopened = r06_reopen(&path, key);
        assert_eq!(reopened.load_messages("r1").unwrap(), vec![m1]);
        assert_eq!(reopened.load_messages("r2").unwrap(), vec![m2]);
        assert!(reopened.attachment("r1", "m1").unwrap().is_some());
        assert!(reopened.attachment("r2", "m2").unwrap().is_some());
        assert_eq!(reopened.rooms().unwrap().len(), 2);
    }

    #[test]
    fn clear_rooms_rollback_restores_rooms_and_history() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r06-clear-rooms.sqlite");
        let key = Some([0x35u8; 32]);
        let original = {
            let store = r06_reopen(&path, key);
            store.upsert_room(&r06_room("r1")).unwrap();
            let message = r06_message("m1", "r1", "история комнаты", 1);
            store.upsert_message(&message).unwrap();
            // R08: связанные записи, которые сброс комнат обязан удалить.
            store
                .set_setting("pending_reply_v1", "pending-marker")
                .unwrap();
            store
                .set_setting("last_session_v1", "session-marker")
                .unwrap();
            store
                .set_setting("trusted_guests_v1:r1", "[\"guest\"]")
                .unwrap();
            store
                .set_setting("trusted_guests_v1:r2", "[\"guest2\"]")
                .unwrap();
            store.set_setting("unrelated_setting", "keep-me").unwrap();
            store
                .conn
                .execute_batch(
                    "CREATE TRIGGER fail_rooms BEFORE DELETE ON rooms
                     WHEN OLD.id = 'r1'
                     BEGIN SELECT RAISE(ABORT, 'injected rooms failure'); END;",
                )
                .unwrap();
            let error = store.clear_rooms().unwrap_err();
            assert!(
                error.to_string().contains("injected rooms failure"),
                "{error}"
            );
            message
        };
        let reopened = r06_reopen(&path, key);
        assert_eq!(reopened.rooms().unwrap(), vec![r06_room("r1")]);
        assert_eq!(
            reopened.load_messages("r1").unwrap(),
            vec![original.clone()]
        );
        assert!(reopened.attachment("r1", "m1").unwrap().is_some());
        // Откат затронул и служебные записи settings — они тоже на месте.
        assert_eq!(
            reopened.setting("pending_reply_v1").unwrap().as_deref(),
            Some("pending-marker")
        );
        assert_eq!(
            reopened.setting("last_session_v1").unwrap().as_deref(),
            Some("session-marker")
        );
        assert_eq!(
            reopened.setting("trusted_guests_v1:r1").unwrap().as_deref(),
            Some("[\"guest\"]")
        );
        assert_eq!(
            reopened.setting("trusted_guests_v1:r2").unwrap().as_deref(),
            Some("[\"guest2\"]")
        );
        assert_eq!(
            reopened.setting("unrelated_setting").unwrap().as_deref(),
            Some("keep-me")
        );
    }

    #[test]
    fn clear_rooms_reset_removes_binding_settings_and_keeps_unrelated() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r08-reset.sqlite");
        let key = Some([0x37u8; 32]);
        let movie = Movie {
            id: "movie-1".into(),
            name: "Фильм".into(),
            path: "/movies/a.mkv".into(),
            size_bytes: Some(10),
            duration_ms: Some(1000),
            sha256: None,
            added_at_millis: 1,
            last_played_at_millis: None,
            played: false,
        };
        {
            let store = r06_reopen(&path, key);
            store.upsert_room(&r06_room("r1")).unwrap();
            store.upsert_room(&r06_room("r2")).unwrap();
            store
                .upsert_message(&r06_message("m1", "r1", "исчезнет", 1))
                .unwrap();
            store.upsert_movie(&movie).unwrap();
            store
                .set_setting("pending_reply_v1", "{\"version\":2}")
                .unwrap();
            store
                .set_setting("last_session_v1", "{\"version\":1}")
                .unwrap();
            store
                .set_setting("trusted_guests_v1:r1", "[\"a\"]")
                .unwrap();
            store
                .set_setting("trusted_guests_v1:r2", "[\"b\"]")
                .unwrap();
            store
                .set_setting("trusted_guests_v1x:keep", "not-matched")
                .unwrap();
            store.set_setting("language", "en").unwrap();
            store.set_setting("device_id", "device-1").unwrap();

            assert!(matches!(
                store.clear_rooms().unwrap(),
                CleanupOutcome::Clean
            ));
        }
        let reopened = r06_reopen(&path, key);
        assert!(reopened.rooms().unwrap().is_empty());
        assert!(reopened.load_messages("r1").unwrap().is_empty());
        for removed in [
            "pending_reply_v1",
            "last_session_v1",
            "trusted_guests_v1:r1",
            "trusted_guests_v1:r2",
        ] {
            assert_eq!(
                reopened.setting(removed).unwrap(),
                None,
                "{removed} должно быть удалено сбросом комнат"
            );
        }
        // Несвязанные настройки и медиатека переживают сброс.
        assert_eq!(
            reopened
                .setting("trusted_guests_v1x:keep")
                .unwrap()
                .as_deref(),
            Some("not-matched")
        );
        assert_eq!(reopened.setting("language").unwrap().as_deref(), Some("en"));
        assert_eq!(
            reopened.setting("device_id").unwrap().as_deref(),
            Some("device-1")
        );
        assert_eq!(reopened.movies().unwrap().len(), 1);
        assert_eq!(reopened.movies().unwrap()[0].id, "movie-1");
    }

    #[test]
    fn clear_messages_keeps_trust_session_and_pending_reply() {
        let store = Store::open_in_memory().unwrap();
        store.upsert_room(&r06_room("r1")).unwrap();
        store
            .upsert_message(&r06_message("m1", "r1", "история", 1))
            .unwrap();
        store
            .set_setting("pending_reply_v1", "pending-reply-keep")
            .unwrap();
        store
            .set_setting("last_session_v1", "session-keep")
            .unwrap();
        store
            .set_setting("trusted_guests_v1:r1", "[\"trusted\"]")
            .unwrap();

        assert!(matches!(
            store.clear_messages().unwrap(),
            CleanupOutcome::Clean
        ));
        // Удаление только истории сообщений не отзывает доверие и не рвёт
        // сохранённую сессию/ожидающий ответ (в отличие от сброса комнат).
        assert!(store.load_messages("r1").unwrap().is_empty());
        assert_eq!(store.rooms().unwrap(), vec![r06_room("r1")]);
        assert_eq!(
            store.setting("pending_reply_v1").unwrap().as_deref(),
            Some("pending-reply-keep")
        );
        assert_eq!(
            store.setting("last_session_v1").unwrap().as_deref(),
            Some("session-keep")
        );
        assert_eq!(
            store.setting("trusted_guests_v1:r1").unwrap().as_deref(),
            Some("[\"trusted\"]")
        );
    }

    #[test]
    fn delete_message_rollback_keeps_text_attachment_and_reactions() {
        let store = Store::open_in_memory().unwrap();
        store.upsert_room(&r06_room("r1")).unwrap();
        let message = r06_message("m1", "r1", "не удалять", 1);
        store.upsert_message(&message).unwrap();
        store
            .conn
            .execute_batch(
                "CREATE TRIGGER fail_delete_message BEFORE DELETE ON reactions
                 WHEN OLD.message_id = 'm1'
                 BEGIN SELECT RAISE(ABORT, 'injected delete_message failure'); END;",
            )
            .unwrap();
        let error = store.delete_message("r1", "m1").unwrap_err();
        assert!(
            error
                .to_string()
                .contains("injected delete_message failure"),
            "{error}"
        );
        assert_eq!(store.load_messages("r1").unwrap(), vec![message]);
        assert!(store.attachment("r1", "m1").unwrap().is_some());
    }

    #[test]
    fn cleanup_pending_wal_is_reported_separately_and_retry_succeeds() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r06-cleanup-pending.sqlite");
        let key = Some([0x36u8; 32]);
        let store = r06_reopen(&path, key);
        store.upsert_room(&r06_room("r1")).unwrap();
        let message = r06_message("m1", "r1", "удаляемая история", 1);
        store.upsert_message(&message).unwrap();

        // Отказ ПОСЛЕ commit: удаление уже применено, но очистка WAL/VACUUM
        // не завершилась и требует повтора.
        store.fail_next_cleanup.store(true, Ordering::SeqCst);
        let outcome = store.clear_messages().unwrap();
        match outcome {
            CleanupOutcome::CleanupPending(error) => {
                assert!(
                    error.to_string().contains("injected cleanup failure"),
                    "{error}"
                );
            }
            CleanupOutcome::Clean => panic!("ожидался CleanupPending после отказа очистки"),
        }
        // Изменение БД уже зафиксировано: логически история удалена.
        assert!(store.load_messages("r1").unwrap().is_empty());
        assert_eq!(store.attachment("r1", "m1").unwrap(), None);
        assert!(store.rooms().unwrap().iter().any(|room| room.id == "r1"));

        // Повтор очистки завершается успешно, следующая очистка снова чистая.
        store.retry_purge_removed_data().unwrap();
        assert!(matches!(
            store.clear_messages().unwrap(),
            CleanupOutcome::Clean
        ));
        drop(store);
        let reopened = r06_reopen(&path, key);
        assert!(reopened.load_messages("r1").unwrap().is_empty());
        assert_eq!(reopened.attachment("r1", "m1").unwrap(), None);
        assert_eq!(reopened.rooms().unwrap(), vec![r06_room("r1")]);
    }
}
