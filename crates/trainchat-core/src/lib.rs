//! Ядро TrainChat (Rust, новый формат).
//!
//! Не зависит от Android: протокол, криптография, SQLite-хранилище, домен
//! чата, синхронизация воспроизведения и шифрованный TCP-транспорт.
//! Платформенные вещи (Keystore, плеер, UI) подключаются отдельными крейтами.

pub mod chat;
pub mod crypto;
pub mod diagnostics;
pub mod error;
pub mod frame;
pub mod model;
pub mod net;
pub mod proto;
pub mod storage;
pub mod sync;

pub use error::{Error, Result};
