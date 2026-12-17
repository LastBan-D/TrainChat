//! Платформенный слой: всё, что зависит от ОС (Android / десктоп).
//!
//! Ядро и UI не знают про Android: они работают через трейт [`Platform`].
//! На Android тонкая Java-обёртка даёт Keystore, уведомления, foreground
//! service, выбор файлов, камеру для QR и ExoPlayer; вся остальная логика —
//! в Rust.

use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use rand_core::{OsRng, RngCore};
use trainchat_core::crypto::identity::{DeviceSigner, SoftwareIdentity};
use trainchat_core::error::{Error, Result};

#[cfg(not(target_os = "android"))]
pub mod desktop;

#[cfg(target_os = "android")]
pub mod android;

/// Выбранный пользователем видеофайл (URI на Android, путь на десктопе).
#[derive(Clone, Debug)]
pub struct PickedVideo {
    pub name: String,
    pub path: String,
    pub size_bytes: Option<i64>,
    pub duration_ms: Option<i64>,
}

/// События от платформы (Java-колбэки, диалоги выбора файлов).
#[derive(Clone, Debug)]
pub enum PlatformEvent {
    QrScanned(String),
    ImagePicked(Vec<u8>),
    VideoPicked(PickedVideo),
    NotificationReply(String),
    OpenChat,
    Foreground(bool),
    BackPressed,
}

pub trait Platform: Send + Sync {
    fn data_dir(&self) -> PathBuf;
    fn device_name(&self) -> String;
    fn device_id(&self) -> String;
    fn identity(&self) -> Arc<dyn DeviceSigner>;
    /// 32-байтный ключ шифрования вложений в SQLite.
    fn attachment_key(&self) -> [u8; 32];
    fn local_address(&self) -> Option<String> {
        detect_local_ipv4()
    }
    /// Забирает накопленные события платформы (без блокировки UI).
    fn take_events(&self) -> Vec<PlatformEvent>;

    // Уведомления и сервис
    fn set_foreground_service(&self, active: bool, title: &str, text: &str);
    fn notify_message(&self, sender: &str, text: &str);
    /// Убирает уведомление о новом сообщении после успешной отправки ответа.
    fn cancel_chat_notification(&self) {}

    // Диалоги/жесты
    fn start_qr_scan(&self) -> bool {
        false
    }
    fn pick_image(&self) -> bool {
        false
    }
    fn pick_video(&self) -> bool {
        false
    }
    fn copy_text(&self, text: &str);
    /// Копирует приватный текст (код комнаты, сообщение): на Android такой
    /// клип помечается sensitive и по возможности очищается автоматически.
    fn copy_sensitive_text(&self, text: &str) {
        self.copy_text(text);
    }
    /// Запрещает скриншоты/превью в списке задач на экранах с кодом комнаты.
    fn set_secure_screen(&self, _secure: bool) {}
    fn set_keep_screen_on(&self, _on: bool) {}
    fn exit_app(&self) {}

    // Плеер (на десктопе — симулятор позиции, на Android — ExoPlayer)
    fn player_load(&self, _path: &str) {}
    fn player_play(&self) {}
    fn player_pause(&self) {}
    fn player_seek(&self, _position_ms: i64) {}
    fn player_set_speed(&self, _speed: f64) {}
    fn player_set_bounds(&self, _x: f32, _y: f32, _w: f32, _h: f32) {}
    fn player_release(&self) {}
    fn player_position_ms(&self) -> i64 {
        0
    }
    fn player_duration_ms(&self) -> i64 {
        0
    }
    fn player_is_playing(&self) -> bool {
        false
    }
    fn player_is_ended(&self) -> bool {
        false
    }
}

/// Очередь платформенных событий (общая для десктопа и Android).
#[derive(Clone, Default)]
pub struct EventQueue {
    inner: Arc<Mutex<VecDeque<PlatformEvent>>>,
}

impl EventQueue {
    pub fn push(&self, event: PlatformEvent) {
        let mut guard = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.push_back(event);
    }

    pub fn drain(&self) -> Vec<PlatformEvent> {
        let mut guard = self
            .inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.drain(..).collect()
    }
}

/// Локальный IPv4-адрес, по которому до устройства можно достучаться в LAN.
///
/// Сначала пробуем адреса приватных подсетей: маршрут к напрямую
/// подключённой LAN-подсети выбирается через локальный интерфейс даже при
/// наличии другого маршрута по умолчанию (например, мобильного интернета).
/// Пакеты при этом не отправляются: `connect` у UDP лишь выбирает маршрут.
pub fn detect_local_ipv4() -> Option<String> {
    let socket = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    for probe in [
        "192.168.1.1:80",
        "192.168.43.1:80",
        "10.0.0.1:80",
        "192.168.0.1:80",
        "172.16.0.1:80",
        "8.8.8.8:80",
    ] {
        if socket.connect(probe).is_ok()
            && let Ok(address) = socket.local_addr()
        {
            let ip = address.ip();
            if !ip.is_loopback() && !ip.is_unspecified() {
                return Some(ip.to_string());
            }
        }
    }
    None
}

pub fn random_bytes(count: usize) -> Vec<u8> {
    let mut bytes = vec![0u8; count];
    OsRng.fill_bytes(&mut bytes);
    bytes
}

pub fn random_hex(bytes: usize) -> String {
    random_bytes(bytes)
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

pub fn load_or_create_identity(path: &std::path::Path) -> Result<Arc<dyn DeviceSigner>> {
    if let Ok(bytes) = std::fs::read(path)
        && bytes.len() == 32
    {
        let identity = SoftwareIdentity::from_secret_bytes(&bytes)
            .map_err(|error| Error::crypto(error.to_string()))?;
        return Ok(Arc::new(identity));
    }
    let secret = random_bytes(32);
    let identity = SoftwareIdentity::from_secret_bytes(&secret)
        .map_err(|error| Error::crypto(error.to_string()))?;
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    std::fs::write(path, &secret)?;
    Ok(Arc::new(identity))
}

pub fn load_or_create_file_key(path: &std::path::Path) -> [u8; 32] {
    if let Ok(bytes) = std::fs::read(path)
        && bytes.len() == 32
    {
        let mut key = [0u8; 32];
        key.copy_from_slice(&bytes);
        return key;
    }
    let mut key = [0u8; 32];
    OsRng.fill_bytes(&mut key);
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let _ = std::fs::write(path, key);
    key
}

pub fn default_device_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .ok()
        .filter(|name| !name.trim().is_empty())
        .map(|name| name.chars().take(24).collect())
        .unwrap_or_else(|| "Компьютер".into())
}
