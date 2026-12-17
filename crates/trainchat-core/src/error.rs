use std::fmt;

/// Общий тип ошибок ядра. Не зависит от платформы и легко сериализуется
/// в строку на границе с UI/платформой.
#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("I/O: {0}")]
    Io(#[from] std::io::Error),
    #[error("storage: {0}")]
    Storage(#[from] rusqlite::Error),
    #[error("frame too large: {0} > {1}")]
    FrameTooLarge(usize, usize),
    #[error("malformed frame: {0}")]
    MalformedFrame(String),
    #[error("serialization: {0}")]
    Codec(String),
    #[error("crypto: {0}")]
    Crypto(String),
    #[error("invalid input: {0}")]
    Invalid(String),
    #[error("not found: {0}")]
    NotFound(String),
    #[error("protocol: {0}")]
    Protocol(String),
    #[error("closed: {0}")]
    Closed(String),
    #[error("timeout: {0}")]
    Timeout(String),
}

impl Error {
    pub fn invalid(message: impl fmt::Display) -> Self {
        Self::Invalid(message.to_string())
    }

    pub fn crypto(message: impl fmt::Display) -> Self {
        Self::Crypto(message.to_string())
    }

    pub fn protocol(message: impl fmt::Display) -> Self {
        Self::Protocol(message.to_string())
    }

    pub fn closed(message: impl fmt::Display) -> Self {
        Self::Closed(message.to_string())
    }

    pub fn codec(message: impl fmt::Display) -> Self {
        Self::Codec(message.to_string())
    }
}

pub type Result<T> = std::result::Result<T, Error>;
