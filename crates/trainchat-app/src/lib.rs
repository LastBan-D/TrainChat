//! TrainChat: приложение на Rust + Slint 1.19.
//!
//! Здесь живёт UI-контроллер: он связывает Slint-окно, сетевой движок
//! (`engine.rs`), SQLite-хранилище и платформенный слой (`platform/`).

#[cfg(target_os = "android")]
mod android_a11y;
#[cfg(target_os = "android")]
mod android_entry;
mod controller_core;
#[cfg(all(target_os = "android", debug_assertions))]
mod debug_state;
pub mod engine;
pub mod events;
pub mod media_util;
pub mod platform;
pub mod session;
pub mod settings;

slint::include_modules!();

use std::cell::RefCell;
use std::collections::HashMap;
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use slint::{Image, Model, ModelRc, Rgba8Pixel, SharedPixelBuffer, SharedString, VecModel};
use tokio::sync::mpsc;

use trainchat_core::chat::needs_chunks;
use trainchat_core::crypto::identity::{DeviceSigner, validate_public_key};
use trainchat_core::crypto::pairing::{PSK_SIZE, PairingPayload, validate_manual_host};
use trainchat_core::crypto::room_id::room_id_of_psk;
use trainchat_core::crypto::signing;
use trainchat_core::diagnostics::{
    DiagnosticsLog, LogEntry, LogLevel, sanitize_diagnostic_message,
};
use trainchat_core::model::{ChatMessage, MessageStatus, Movie, Role, RoomSummary};
use trainchat_core::proto::{
    Bytes, MediaInfo, Message, PROTOCOL_VERSION, Participant, PlaybackAction,
};
use trainchat_core::storage::{CleanupOutcome, Store};

use controller_core::{EventScope, SessionLifecycle};
use engine::{GuestConfig, HOST_ID, HostConfig, SessionHandle, build_anchor_message};
use events::{AppEvent, ConnectionStatus, HostReady, now_millis};
use media_util::{
    compress_image_for_chat, format_clock, format_duration, format_relative, make_qr_image,
    make_small_preview, media_info_of_movie,
};
use platform::{
    MediaAccess, MediaCommand, MediaScanFailure, PickedVideo, Platform, PlatformEvent,
    WifiCredentials,
};

trait SafeDiagnosticError {
    fn safe_diagnostic_code(&self) -> &'static str;
}

impl SafeDiagnosticError for trainchat_core::Error {
    fn safe_diagnostic_code(&self) -> &'static str {
        match self {
            trainchat_core::Error::Io(error) => match error.kind() {
                std::io::ErrorKind::NotFound => "not_found",
                std::io::ErrorKind::PermissionDenied => "permission_denied",
                std::io::ErrorKind::TimedOut => "timed_out",
                std::io::ErrorKind::ConnectionRefused => "connection_refused",
                std::io::ErrorKind::ConnectionReset => "connection_reset",
                _ => "io_error",
            },
            trainchat_core::Error::Storage(_) => "storage_error",
            trainchat_core::Error::FrameTooLarge(_, _) => "frame_too_large",
            trainchat_core::Error::MalformedFrame(_) => "malformed_frame",
            trainchat_core::Error::Codec(_) => "serialization_error",
            trainchat_core::Error::Crypto(_) => "crypto_error",
            trainchat_core::Error::Invalid(_) => "invalid_input",
            trainchat_core::Error::NotFound(_) => "not_found",
            trainchat_core::Error::Protocol(_) => "protocol_error",
            trainchat_core::Error::Closed(_) => "closed",
            trainchat_core::Error::Timeout(_) => "timeout",
        }
    }
}

impl SafeDiagnosticError for std::io::Error {
    fn safe_diagnostic_code(&self) -> &'static str {
        match self.kind() {
            std::io::ErrorKind::NotFound => "not_found",
            std::io::ErrorKind::PermissionDenied => "permission_denied",
            std::io::ErrorKind::TimedOut => "timed_out",
            std::io::ErrorKind::ConnectionRefused => "connection_refused",
            std::io::ErrorKind::ConnectionReset => "connection_reset",
            _ => "io_error",
        }
    }
}

impl SafeDiagnosticError for String {
    fn safe_diagnostic_code(&self) -> &'static str {
        "operation_failed"
    }
}

/// Do not put Display text from storage/platform errors in diagnostics: those
/// values can contain paths, room identifiers, or provider details.
fn safe_error_code(error: &impl SafeDiagnosticError) -> &'static str {
    error.safe_diagnostic_code()
}
use session::{PendingReply, SavedSession};
use settings::AppSettings;

thread_local! {
    static APP: RefCell<Option<Rc<AppController>>> = const { RefCell::new(None) };
}

fn with_app<R>(f: impl FnOnce(&AppController) -> R) -> Option<R> {
    APP.with(|cell| {
        let app = cell.borrow().clone();
        app.map(|app| f(&app))
    })
}

fn apply_dark(ui: &AppWindow, dark: bool) {
    use slint::Global;
    ui.set_dark(dark);
    Theme::get(ui).set_dark(dark);
}

/// Текущий язык интерфейса для строк, формируемых в Rust.
static UI_ENGLISH: AtomicBool = AtomicBool::new(false);

fn is_english() -> bool {
    UI_ENGLISH.load(Ordering::SeqCst)
}

/// Возвращает русскую или английскую строку в зависимости от текущего языка.
macro_rules! tr {
    ($ru:literal, $en:literal) => {
        if is_english() { $en } else { $ru }
    };
    ($ru:literal, $en:literal, $($args:tt)*) => {
        if is_english() {
            format!($en, $($args)*)
        } else {
            format!($ru, $($args)*)
        }
    };
}

/// Выбор языка интерфейса (хранится в таблице settings отдельно от AppSettings).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum LanguagePreference {
    System,
    Russian,
    English,
}

impl LanguagePreference {
    fn as_str(self) -> &'static str {
        match self {
            Self::System => "system",
            Self::Russian => "ru",
            Self::English => "en",
        }
    }

    fn parse(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "ru" | "russian" => Self::Russian,
            "en" | "english" => Self::English,
            _ => Self::System,
        }
    }

    fn from_index(index: i32) -> Self {
        match index {
            1 => Self::Russian,
            2 => Self::English,
            _ => Self::System,
        }
    }

    fn index(self) -> i32 {
        match self {
            Self::System => 0,
            Self::Russian => 1,
            Self::English => 2,
        }
    }

    fn is_english(self) -> bool {
        match self {
            Self::English => true,
            Self::Russian => false,
            Self::System => system_language_is_english(),
        }
    }
}

const SETTING_LANGUAGE: &str = "ui_language_v1";

#[cfg(windows)]
fn platform_locale_name() -> Option<String> {
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn GetUserDefaultLocaleName(locale_name: *mut u16, locale_name_length: i32) -> i32;
    }
    let mut buffer = [0u16; 85];
    // SAFETY: buffer is writable and its length is passed to the API.
    let length = unsafe { GetUserDefaultLocaleName(buffer.as_mut_ptr(), buffer.len() as i32) };
    if length <= 1 {
        return None;
    }
    Some(String::from_utf16_lossy(&buffer[..(length as usize - 1)]))
}

#[cfg(target_os = "android")]
fn platform_locale_name() -> Option<String> {
    use std::ffi::{CStr, CString, c_char};
    unsafe extern "C" {
        fn __system_property_get(name: *const c_char, value: *mut c_char) -> i32;
    }
    for name in ["persist.sys.locale", "ro.product.locale"] {
        let Ok(key) = CString::new(name) else {
            continue;
        };
        let mut buffer: [c_char; 128] = [0; 128];
        // SAFETY: key is NUL-terminated and buffer is writable for its full size.
        let length = unsafe { __system_property_get(key.as_ptr(), buffer.as_mut_ptr()) };
        if length > 0 {
            // SAFETY: the property value is NUL-terminated within the buffer.
            let value = unsafe { CStr::from_ptr(buffer.as_ptr()) };
            if let Ok(text) = value.to_str()
                && !text.trim().is_empty()
            {
                return Some(text.trim().to_string());
            }
        }
    }
    None
}

#[cfg(not(any(windows, target_os = "android")))]
fn platform_locale_name() -> Option<String> {
    for key in ["LC_ALL", "LC_MESSAGES", "LANG", "LANGUAGE"] {
        if let Ok(value) = std::env::var(key)
            && !value.is_empty()
        {
            return Some(value);
        }
    }
    None
}

fn system_language_is_english() -> bool {
    if let Ok(value) = std::env::var("TRAINCHAT_LANG") {
        let lower = value.trim().to_ascii_lowercase();
        if lower.starts_with("en") {
            return true;
        }
        if lower.starts_with("ru") {
            return false;
        }
    }
    platform_locale_name()
        .map(|locale| locale.trim().to_ascii_lowercase().starts_with("en"))
        .unwrap_or(false)
}

fn apply_language(ui: &AppWindow, preference: LanguagePreference) {
    let english = preference.is_english();
    UI_ENGLISH.store(english, Ordering::SeqCst);
    let language = if english { "en" } else { "" };
    let _ = slint::select_bundled_translation(language);
    ui.set_language(preference.index());
}

fn localized_status_view(status: &ConnectionStatus) -> (String, String, i32) {
    match status {
        ConnectionStatus::Idle => (
            tr!("Не подключено", "Not connected").into(),
            tr!(
                "Создайте комнату или присоединитесь",
                "Create a room or join one"
            )
            .into(),
            0,
        ),
        ConnectionStatus::Starting => (
            tr!("Открываем комнату", "Opening room").into(),
            tr!("Готовим локальное соединение", "Preparing local connection").into(),
            1,
        ),
        ConnectionStatus::Waiting => (
            tr!("Комната открыта", "Room is open").into(),
            tr!(
                "Ждём гостя — покажите QR-код",
                "Waiting for a guest — show the QR code"
            )
            .into(),
            2,
        ),
        ConnectionStatus::Connecting => (
            tr!("Подключаемся", "Connecting").into(),
            tr!("Открываем локальное соединение", "Opening local connection").into(),
            1,
        ),
        ConnectionStatus::AwaitingApproval => (
            tr!("Ожидаем подтверждение", "Waiting for approval").into(),
            tr!(
                "Хост должен разрешить вход в комнату",
                "The host must approve joining the room"
            )
            .into(),
            1,
        ),
        ConnectionStatus::Connected => (
            tr!("Подключено", "Connected").into(),
            tr!("Можно смотреть фильм", "Ready to watch").into(),
            3,
        ),
        ConnectionStatus::Reconnecting => (
            tr!("Восстанавливаем связь", "Reconnecting").into(),
            tr!(
                "Соединение пропало, пытаемся вернуться",
                "Connection lost, trying to restore it"
            )
            .into(),
            2,
        ),
        ConnectionStatus::Error(message) => (
            tr!("Ошибка подключения", "Connection error").into(),
            if message.trim().is_empty() {
                tr!(
                    "Проверьте QR-код и повторите",
                    "Check the QR code and try again"
                )
                .into()
            } else {
                message.clone()
            },
            4,
        ),
    }
}

fn local_ms_label(value: i64) -> String {
    tr!("{} мс", "{} ms", value)
}

fn local_format_size(bytes: i64) -> String {
    if bytes <= 0 {
        return tr!("размер неизвестен", "size unknown").into();
    }
    let value = bytes as f64;
    if value >= 1024.0 * 1024.0 * 1024.0 {
        tr!("{:.2} ГБ", "{:.2} GB", value / (1024.0 * 1024.0 * 1024.0))
    } else if value >= 1024.0 * 1024.0 {
        tr!("{:.1} МБ", "{:.1} MB", value / (1024.0 * 1024.0))
    } else {
        tr!("{:.0} КБ", "{:.0} KB", value / 1024.0)
    }
}

fn local_format_relative(millis: i64) -> String {
    if millis <= 0 {
        tr!("ещё не подключались", "never connected").into()
    } else {
        format_relative(millis)
    }
}

fn local_media_error(error: String) -> String {
    if !is_english() {
        return error;
    }
    if error == "фото слишком большое по размерам" {
        "Photo is too large".into()
    } else if error == "фото слишком большое даже после сжатия" {
        "Photo is too large even after compression".into()
    } else if let Some(detail) = error.strip_prefix("не удалось открыть фото: ")
    {
        format!("Could not open photo: {detail}")
    } else {
        error
    }
}

fn translate_system_text(text: &str) -> String {
    if let Some(actor) = text.strip_suffix(" присоединился") {
        format!("{actor} joined")
    } else if let Some(actor) = text.strip_suffix(" вышел") {
        format!("{actor} left")
    } else {
        text.to_string()
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum MediaWarning {
    FilesDiffer,
    HostMovieMissing,
}

fn media_warning_text(warning: MediaWarning) -> &'static str {
    match warning {
        MediaWarning::FilesDiffer => tr!(
            "Файл отличается от файла хоста — синхронизация может не совпасть",
            "The file differs from the host's file — sync may not match"
        ),
        MediaWarning::HostMovieMissing => tr!(
            "Фильм хоста не найден в медиатеке — выберите файл вручную (возможно, он отличается)",
            "The host's movie was not found in the library — choose the file manually (it may differ)"
        ),
    }
}

/// Максимальная длина текста сообщения/правки (как в приёмнике движка).
const MAX_MESSAGE_CHARS: usize = 4000;

/// Версия продукта передаётся build.rs из Android Gradle `versionName`.
/// Версии этого crate (0.1.0) и приложения (3.0.0) намеренно независимы.
const APP_VERSION: &str = env!("TRAINCHAT_APP_VERSION");
/// PLAT-05: страница релизов — показывается/открывается, когда доступно
/// обновление или проверку выполнить не удалось (нет сети/HTTPS).
const GITHUB_RELEASES_URL: &str = "https://github.com/LastBan-D/TrainChat/releases/latest";
// PLAT-05: URL releases/latest задан в Java-мосте (NativeBridge.fetchLatestRelease);
// транспорт HTTPS на Android выполняет платформа (см. fetch_latest_release).

/// PLAT-05: причина неудачи ручной проверки обновлений (как
/// `VersionCheckResult.Reason` в старом Kotlin `GithubReleaseChecker`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum UpdateCheckError {
    /// Нет сети/DNS/таймаут или прочие не-2xx ответы.
    Network,
    /// Ответ пришёл, но тело не является валидным релизом (нет tag/URL).
    InvalidResponse,
    /// GitHub отказал: HTTP 403/429/5xx.
    ServiceUnavailable,
}

/// PLAT-05: исход успешной ручной проверки обновлений.
#[derive(Clone, Debug, PartialEq, Eq)]
enum UpdateCheckOutcome {
    UpdateAvailable { version: String, url: String },
    UpToDate { version: String },
}

/// PLAT-05: разбирает `v3.0.0`/`3.0.0`/`3.0.0-rc1` в `(major, minor, patch)`
/// (паттерн Kotlin `^v?(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$`).
fn parse_app_version(value: &str) -> Option<(u32, u32, u32)> {
    let value = value.trim().strip_prefix('v').unwrap_or(value.trim());
    let core = value
        .split(['-', '+'])
        .next()
        .filter(|part| !part.is_empty())?;
    let mut parts = core.split('.');
    let major: u32 = parts.next()?.parse().ok()?;
    let minor: u32 = parts.next()?.parse().ok()?;
    let patch: u32 = parts.next()?.parse().ok()?;
    if parts.next().is_some() {
        return None;
    }
    Some((major, minor, patch))
}

#[derive(serde::Deserialize)]
struct GithubReleaseResponse {
    tag_name: String,
    html_url: String,
    #[serde(default)]
    prerelease: bool,
    #[serde(default)]
    draft: bool,
}

/// `(версия без «v», URL страницы этого же релиза)` из верхнего уровня GitHub API.
/// Десериализация структуры не принимает одноимённые поля из вложенных объектов.
fn parse_latest_release(body: &str) -> Option<(String, String)> {
    let release: GithubReleaseResponse = serde_json::from_str(body).ok()?;
    if release.prerelease || release.draft {
        return None;
    }
    let version = release
        .tag_name
        .strip_prefix('v')
        .unwrap_or(&release.tag_name);
    parse_app_version(version)?;
    let expected_url = format!(
        "https://github.com/LastBan-D/TrainChat/releases/tag/{}",
        release.tag_name
    );
    if release.html_url != expected_url {
        return None;
    }
    Some((version.to_string(), release.html_url))
}

/// PLAT-05: сравнивает последнюю версию с установленной.
fn classify_latest_release(
    current_version: &str,
    latest: (String, String),
) -> std::result::Result<UpdateCheckOutcome, UpdateCheckError> {
    let current = parse_app_version(current_version).ok_or(UpdateCheckError::InvalidResponse)?;
    let available = parse_app_version(&latest.0).ok_or(UpdateCheckError::InvalidResponse)?;
    Ok(if available > current {
        UpdateCheckOutcome::UpdateAvailable {
            version: latest.0,
            url: latest.1,
        }
    } else {
        UpdateCheckOutcome::UpToDate { version: latest.0 }
    })
}

/// PLAT-05: разбирает HTTP-ответ GitHub API: статус → причина, тело → релиз.
/// 403/429/5xx — `SERVICE_UNAVAILABLE`, прочие не-2xx — `NETWORK` (как Kotlin),
/// битое, усечённое или превышающее лимит тело на 2xx — `INVALID_RESPONSE`.
fn parse_release_http_response(
    response: &str,
) -> std::result::Result<(String, String), UpdateCheckError> {
    let status: u16 = response
        .split_whitespace()
        .nth(1)
        .and_then(|token| token.parse().ok())
        .ok_or(UpdateCheckError::InvalidResponse)?;
    match status {
        403 | 429 | 500..=599 => Err(UpdateCheckError::ServiceUnavailable),
        200..=299 => {
            let body = response
                .split_once("\r\n\r\n")
                .map(|(_, body)| body)
                .ok_or(UpdateCheckError::InvalidResponse)?;
            parse_latest_release(body).ok_or(UpdateCheckError::InvalidResponse)
        }
        _ => Err(UpdateCheckError::Network),
    }
}

fn parse_release_fetch_result(
    raw: std::result::Result<String, String>,
) -> std::result::Result<(String, String), UpdateCheckError> {
    let raw = raw.map_err(|_| UpdateCheckError::Network)?;
    let Some((code, body)) = raw.split_once('\n') else {
        return Err(UpdateCheckError::Network);
    };
    let code: u32 = code.trim().parse().map_err(|_| UpdateCheckError::Network)?;
    parse_release_http_response(&format!("HTTP/1.1 {code} X\r\n\r\n{body}"))
}

/// PLAT-05: HTTPS GET к GitHub API выполняет платформа (на Android —
/// `HttpsURLConnection` в Java-мостe; `std` без TLS к api.github.com не
/// подключится). Платформа возвращает `"<код>\n<тело>"`; разбираем тем же
/// классифицирующим парсером, что и сырые HTTP-ответы, поэтому маппинг
/// статусов и парсинг `tag_name`/`html_url` покрыты общими юнит-тестами.
fn fetch_latest_release(
    platform: &dyn Platform,
) -> std::result::Result<(String, String), UpdateCheckError> {
    parse_release_fetch_result(platform.fetch_latest_release())
}

/// PLAT-05: полная ручная проверка: fetch + сравнение с `APP_VERSION`.
fn check_latest_release(
    platform: &dyn Platform,
) -> std::result::Result<UpdateCheckOutcome, UpdateCheckError> {
    classify_latest_release(APP_VERSION, fetch_latest_release(platform)?)
}

fn begin_update_check(in_flight: &AtomicBool) -> bool {
    !in_flight.swap(true, Ordering::SeqCst)
}

/// PLAT-05: локализованный тост по причине неудачи проверки (со ссылкой на релизы).
fn update_check_error_text(error: UpdateCheckError) -> String {
    match error {
        UpdateCheckError::Network => tr!(
            "Нет сети или HTTPS недоступен. Релизы: {}",
            "No network or HTTPS is unavailable. Releases: {}",
            GITHUB_RELEASES_URL
        ),
        UpdateCheckError::ServiceUnavailable => tr!(
            "Сервис GitHub временно недоступен. Релизы: {}",
            "GitHub service is temporarily unavailable. Releases: {}",
            GITHUB_RELEASES_URL
        ),
        UpdateCheckError::InvalidResponse => tr!(
            "Некорректный ответ GitHub. Релизы: {}",
            "Invalid response from GitHub. Releases: {}",
            GITHUB_RELEASES_URL
        ),
    }
}

/// CHAT-03: LRU-кэш декодированных превью фото истории (как LRU 4 МБ в Kotlin).
/// Полноразмерные картинки здесь не хранятся: декодирование выполняется в
/// фоновом потоке и даёт только thumbnail-превью для пузыря чата.
const MAX_PREVIEW_CACHE_BYTES: usize = 4 * 1024 * 1024;
const MAX_PREVIEW_CACHE_ENTRIES: usize = 64;

/// CHAT-03: фоновое декодирование превью в сырые RGBA-байты. `slint::Image`
/// не `Send`, поэтому картинка собирается уже в UI-потоке из этих байт
/// (копирование thumbnail — не декодирование). Лимиты размеров повторяют
/// `media_util::decode_limited` (image-bomb защита не ослабляется):
/// сторона ≤ 12 000, пикселей ≤ 40 млн, проверка — до полного декодирования.
fn decode_preview_rgba(raw: &[u8]) -> Option<(u32, u32, Vec<u8>)> {
    use image::GenericImageView;
    let reader = image::ImageReader::new(std::io::Cursor::new(raw))
        .with_guessed_format()
        .ok()?;
    let (width, height) = reader.into_dimensions().ok()?;
    const MAX_DECODE_SIDE: u32 = 12_000;
    const MAX_DECODE_PIXELS: u64 = 40_000_000;
    if width == 0
        || height == 0
        || width > MAX_DECODE_SIDE
        || height > MAX_DECODE_SIDE
        || u64::from(width) * u64::from(height) > MAX_DECODE_PIXELS
    {
        return None;
    }
    let decoded = image::load_from_memory(raw).ok()?;
    let thumb = decoded.thumbnail(160, 160);
    let (thumb_w, thumb_h) = thumb.dimensions();
    Some((thumb_w, thumb_h, thumb.to_rgba8().into_raw()))
}

/// LRU-кэш превью: доступ/вставка делает запись самой свежей, вытеснение —
/// с наименее давно использованной. Ограничения — и по числу записей, и по
/// суммарному объёму RGBA-пикселей.
#[derive(Default)]
struct PreviewCache {
    entries: HashMap<String, (Image, usize)>,
    /// Порядок от самой старой записи к самой свежей.
    order: Vec<String>,
    total_bytes: usize,
}

impl PreviewCache {
    fn contains(&self, id: &str) -> bool {
        self.entries.contains_key(id)
    }

    fn get(&mut self, id: &str) -> Option<Image> {
        let image = self.entries.get(id).map(|(image, _)| image.clone())?;
        if let Some(position) = self.order.iter().position(|entry| entry == id) {
            let id = self.order.remove(position);
            self.order.push(id);
        }
        Some(image)
    }

    fn insert(&mut self, id: String, image: Image, bytes: usize) {
        if bytes > MAX_PREVIEW_CACHE_BYTES {
            return;
        }
        if let Some((_, old_bytes)) = self.entries.insert(id.clone(), (image, bytes)) {
            self.total_bytes = self.total_bytes.saturating_sub(old_bytes);
        }
        self.total_bytes = self.total_bytes.saturating_add(bytes);
        if let Some(position) = self.order.iter().position(|entry| entry == &id) {
            self.order.remove(position);
        }
        self.order.push(id);
        while (self.entries.len() > MAX_PREVIEW_CACHE_ENTRIES
            || self.total_bytes > MAX_PREVIEW_CACHE_BYTES)
            && self.order.len() > 1
        {
            let oldest = self.order.remove(0);
            if let Some((_, evicted_bytes)) = self.entries.remove(&oldest) {
                self.total_bytes = self.total_bytes.saturating_sub(evicted_bytes);
            }
        }
    }

    fn remove(&mut self, id: &str) {
        if let Some((_, bytes)) = self.entries.remove(id) {
            self.total_bytes = self.total_bytes.saturating_sub(bytes);
        }
        self.order.retain(|entry| entry != id);
    }

    fn clear(&mut self) {
        self.entries.clear();
        self.order.clear();
        self.total_bytes = 0;
    }
}

fn local_day(millis: i64) -> Option<chrono::NaiveDate> {
    use chrono::TimeZone;
    chrono::Local
        .timestamp_millis_opt(millis)
        .single()
        .map(|value| value.date_naive())
}

/// CHAT-05: один и тот же локальный календарный день?
fn same_local_day(first: i64, second: i64) -> bool {
    match (local_day(first), local_day(second)) {
        (Some(a), Some(b)) => a == b,
        _ => false,
    }
}

/// CHAT-05: подпись-разделитель даты, как `chatDateLabel` в Kotlin:
/// «Сегодня»/«Вчера», иначе дата. `now` передаётся явно — для юнит-тестов.
fn chat_date_label(millis: i64, now_millis: i64, english: bool) -> String {
    use chrono::TimeZone;
    let today = if english { "Today" } else { "Сегодня" };
    let yesterday = if english { "Yesterday" } else { "Вчера" };
    if same_local_day(millis, now_millis) {
        return today.into();
    }
    if let (Some(day), Some(today_date)) = (local_day(millis), local_day(now_millis))
        && today_date.pred_opt() == Some(day)
    {
        return yesterday.into();
    }
    chrono::Local
        .timestamp_millis_opt(millis)
        .single()
        .map(|value| value.format("%d.%m.%Y").to_string())
        .unwrap_or_else(|| "--.--.----".into())
}

/// CHAT-05: видна ли подпись даты перед сообщением. Первый день в списке и
/// каждый новый локальный день получают разделитель.
fn chat_show_date_label(previous_millis: Option<i64>, millis: i64) -> bool {
    match previous_millis {
        None => true,
        Some(previous) => !same_local_day(previous, millis),
    }
}

/// CHAT-05: «у низа» ли лента. Slint `content-y` у `ScrollView` неположителен:
/// 0 — верх, `-(content − viewport)` — низ.
fn chat_at_bottom(scroll_y: f32, content_height: f32, visible_height: f32) -> bool {
    if content_height <= visible_height {
        return true;
    }
    let bottom = -(content_height - visible_height);
    scroll_y <= bottom + 64.0
}

/// CHAT-05: автоскролл следует за новыми только в режиме следования (Kotlin
/// `ChatAutoscrollPolicy`): пользователь, отлиставший вверх, список не уводим.
fn should_autoscroll(follow_bottom: bool, scroll_pending: bool) -> bool {
    follow_bottom && scroll_pending
}

/// CHAT-04: граница текущей чат-сессии (порт Kotlin `ChatSessionBoundary`).
/// Сообщения, оставшиеся `Failed` раньше границы, не досылаются новому
/// собеседнику: конец прошлой сессии и «комната без собеседника» сдвигают
/// границу, `Connected` — только если она ещё не выставлена, промежуточные
/// состояния (подключение/реконнект) границу не трогают.
fn next_session_boundary(current: i64, status: &ConnectionStatus, now: i64) -> i64 {
    match status {
        ConnectionStatus::Idle | ConnectionStatus::Error(_) | ConnectionStatus::Waiting => now,
        // Начало сессии с ещё не выставленной границей (гость идёт в
        // Connecting без предшествующего Idle; сообщения, набранные во
        // время подключения, должны дослаться в этой же сессии).
        ConnectionStatus::Connected | ConnectionStatus::Starting | ConnectionStatus::Connecting => {
            if current == 0 {
                now
            } else {
                current
            }
        }
        ConnectionStatus::AwaitingApproval | ConnectionStatus::Reconnecting => current,
    }
}

/// CHAT-04: можно ли дослать `Failed`-сообщение в текущей сессии.
fn failed_resend_allowed(sent_at_millis: i64, session_boundary: i64) -> bool {
    sent_at_millis >= session_boundary
}

/// MEDIA-07: что сделать при получении `host_media` (порт `autoMatchMovie`).
#[derive(Clone, Debug, PartialEq, Eq)]
enum HostMediaPlan {
    /// Автоподбор: загрузить этот фильм из медиатеки (по id).
    AutoSelect(String),
    /// Текущий локальный фильм уже совпадает с хостовым — ничего не трогать.
    AlreadyMatched,
    /// Пользователь вручную выбрал другой фильм в этой сессии — не перебивать.
    ManualDifferent,
    /// Совпадающего фильма в медиатеке нет.
    NoMatch,
}

fn plan_host_media(
    movies: &[Movie],
    host_media: &MediaInfo,
    manual_selected: bool,
    current_info: Option<&MediaInfo>,
) -> HostMediaPlan {
    if current_info.is_some_and(|info| host_media.same_as(info)) {
        return HostMediaPlan::AlreadyMatched;
    }
    match movies
        .iter()
        .find(|movie| media_info_of_movie(movie).same_as(host_media))
    {
        Some(_) if manual_selected => HostMediaPlan::ManualDifferent,
        Some(movie) => HostMediaPlan::AutoSelect(movie.id.clone()),
        None => HostMediaPlan::NoMatch,
    }
}

/// Ограничивает фоновые задачи сжатия фото: одновременно декодируется не
/// более одного выбранного изображения, чтобы серия выборов не привела к OOM.
struct ImageJobGuard(Arc<AtomicUsize>);

impl Drop for ImageJobGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::SeqCst);
    }
}

const SCREEN_HOME: i32 = 0;
const SCREEN_CREATE: i32 = 1;
const SCREEN_JOIN: i32 = 2;
const SCREEN_CHAT: i32 = 3;
const SCREEN_PLAYER: i32 = 4;
const SCREEN_LIBRARY: i32 = 5;
const SCREEN_SETTINGS: i32 = 6;
const SCREEN_DIAGNOSTICS: i32 = 7;
const SCREEN_ROOMS: i32 = 8;

fn is_root_tab(screen: i32) -> bool {
    matches!(
        screen,
        SCREEN_HOME | SCREEN_LIBRARY | SCREEN_ROOMS | SCREEN_SETTINGS
    )
}

/// QR-коды старых Kotlin-версий (v3/v4/v5) несовместимы с протоколом v1.
fn is_legacy_pairing_code(code: &str) -> bool {
    ["3|", "4|", "5|"]
        .iter()
        .any(|prefix| code.starts_with(prefix))
}

fn initial_of(name: &str) -> String {
    name.trim()
        .chars()
        .next()
        .map(|c| c.to_uppercase().collect::<String>())
        .unwrap_or_else(|| "?".into())
}

/// Ключ resume-позиции фильма в таблице settings (MEDIA-05): как в Kotlin —
/// `resume_` + SHA-256 hex от сохранённого URI/пути. Если у фильма известен
/// SHA-256 содержимого, ключ строится по нему: стабилен между копиями файла.
fn resume_setting_key(movie: &Movie) -> String {
    // SHA-256 содержимого используем только в нормальном виде (64 hex-символа,
    // регистр/пробелы не должны менять ключ и «осиротевать» сохранённые позиции).
    let normalized_sha = movie
        .sha256
        .as_deref()
        .map(str::trim)
        .filter(|sha| sha.len() == 64 && sha.bytes().all(|b| b.is_ascii_hexdigit()))
        .map(|sha| sha.to_ascii_lowercase());
    if let Some(sha256) = normalized_sha {
        return format!("resume_{sha256}");
    }
    let digest = trainchat_core::crypto::sha256(movie.path.as_bytes());
    let hex: String = digest.iter().map(|byte| format!("{byte:02x}")).collect();
    format!("resume_{hex}")
}

/// Значение resume-позиции для сохранения: позиция вплотную к концу фильма
/// превращается в 0 (возобновлять там нечего) — как `onDispose` в Kotlin.
fn resume_value_to_store(position_ms: i64, duration_ms: i64) -> i64 {
    let position = position_ms.max(0);
    if duration_ms > 0 && position >= duration_ms - 5_000 {
        0
    } else {
        position
    }
}

/// Стоит ли восстанавливать сохранённую позицию (Kotlin `PlayerScreen`):
/// заметно дальше начала и не у самого конца фильма.
fn resume_position_restorable(saved_ms: i64, duration_ms: i64) -> bool {
    saved_ms > 5_000 && (duration_ms <= 0 || saved_ms < duration_ms - 5_000)
}

struct UiState {
    screen: i32,
    nav_stack: Vec<i32>,
    session: Option<SessionHandle>,
    room_id: String,
    role: Role,
    local_id: String,
    device_name: String,
    peer_id: Option<String>,
    peer_name: Option<String>,
    /// Актуальный состав комнаты: хост и все подключённые гости.
    participants: Vec<Participant>,
    messages: HashMap<String, ChatMessage>,
    /// Эмодзи, которые поставил локальный пользователь (для снятия реакции).
    my_reactions: HashMap<String, Vec<String>>,
    message_rows: HashMap<String, usize>,
    /// CHAT-03: LRU-кэш превью фото (декодирование — в фоне, см.
    /// `pending_image_decodes`); полноразмер сюда не попадает.
    images: PreviewCache,
    /// CHAT-03: очередь фонового декодирования превью:
    /// (sent_at, id сообщения, байты фото). Декодирует отдельный поток.
    pending_image_decodes: Vec<(i64, String, Vec<u8>)>,
    /// CHAT-03: сообщения, декодирование которых уже поставлено в очередь
    /// или выполняется фоновым потоком (защита от дублей).
    images_in_flight: Vec<String>,
    /// CHAT-03: поколение очереди декодирования; сменой комнаты/очисткой
    /// чата инкрементируется, запоздавшие результаты отбрасываются.
    image_decode_seq: u64,
    /// CHAT-04: начало текущей сессии — `Failed` раньше него не досылаем.
    chat_session_boundary: i64,
    /// CHAT-05: следует ли лента за новыми сообщениями.
    follow_bottom: bool,
    /// CHAT-05: высота контента/вьюпорта ленты с прошлого тика — по ней
    /// тик отличает ручной скролл пользователя от роста контента.
    last_chat_content_height: f32,
    rooms: Vec<RoomSummary>,
    movies: Vec<Movie>,
    selected_id: Option<String>,
    reply_to: Option<String>,
    editing_id: Option<String>,
    pending_image: Option<Vec<u8>>,
    last_typing_sent: Option<Instant>,
    host_media: Option<MediaInfo>,
    /// MEDIA-07: пользователь сам выбрал фильм в этой сессии — автоподбор
    /// фильма хоста его не перебивает (как `localSelection` в Kotlin).
    movie_manually_selected: bool,
    local_movie_id: Option<String>,
    current_movie: Option<Movie>,
    player_loaded: bool,
    /// Полноэкранный режим плеера (MEDIA-03): системные бары скрыты, видео
    /// занимает всё окно.
    player_fullscreen: bool,
    /// Момент последнего показа контролов плеера: автоскрытие через 3,5 с
    /// при воспроизведении (MEDIA-06), как `LaunchedEffect` в Kotlin.
    controls_shown_at: Option<Instant>,
    /// Воспроизведение в предыдущем тике — переход play запускает отсчёт
    /// автоскрытия заново (как `LaunchedEffect(isPlaying, ...)` в Kotlin).
    controls_was_playing: bool,
    /// Позиция resume (MEDIA-05), ожидающая известной длительности: на
    /// Android `durationMs` становится известен только после READY.
    pending_resume_ms: Option<i64>,
    /// Автоповтор конца фильма уже выполнен для текущего `ended` (MEDIA-05).
    ended_restart_handled: bool,
    /// Последнее периодическое сохранение resume-позиции в тике.
    last_resume_save_at: Option<Instant>,
    bounds_visible: bool,
    sync_offset_ms: Option<i64>,
    sync_playing: Option<bool>,
    typing_clear_at: Option<Instant>,
    scroll_pending: bool,
    connected: bool,
    movie_query: String,
    sync_samples: usize,
    keep_screen_on_active: bool,
    player_bounds: (f32, f32, f32, f32),
    applied_bounds: (f32, f32, f32, f32),
    current_psk: Option<Vec<u8>>,
    current_host_key: Option<Vec<u8>>,
    image_request_seq: u64,
    secure_screen_active: bool,
    /// Ответ из уведомления, ожидающий подключения (R07: с привязкой к
    /// комнате, действию уведомления и исходным ID сообщения).
    pending_reply: Option<PendingReply>,
    /// Открыть чат после восстановления соединения (переход из уведомления).
    pending_open_chat: bool,
    /// Ключ подписи гостя из текущего JoinRequest (для запоминания после approve).
    pending_join_key: Option<Vec<u8>>,
    /// Последний статус соединения для повторной локализации при смене языка.
    connection_status: ConnectionStatus,
    /// Вид предупреждения о несовпадении медиа для повторной локализации.
    media_warning: Option<MediaWarning>,
    /// Имя печатающего участника для повторной локализации строки «печатает…».
    typing_name: Option<String>,
}

impl UiState {
    fn new() -> Self {
        Self {
            screen: SCREEN_HOME,
            nav_stack: Vec::new(),
            session: None,
            room_id: String::new(),
            role: Role::Guest,
            local_id: String::new(),
            device_name: String::new(),
            peer_id: None,
            peer_name: None,
            participants: Vec::new(),
            messages: HashMap::new(),
            my_reactions: HashMap::new(),
            message_rows: HashMap::new(),
            images: PreviewCache::default(),
            pending_image_decodes: Vec::new(),
            images_in_flight: Vec::new(),
            image_decode_seq: 0,
            chat_session_boundary: 0,
            follow_bottom: true,
            last_chat_content_height: 0.0,
            rooms: Vec::new(),
            movies: Vec::new(),
            selected_id: None,
            reply_to: None,
            editing_id: None,
            pending_image: None,
            last_typing_sent: None,
            host_media: None,
            movie_manually_selected: false,
            local_movie_id: None,
            current_movie: None,
            player_loaded: false,
            player_fullscreen: false,
            controls_shown_at: None,
            controls_was_playing: false,
            pending_resume_ms: None,
            ended_restart_handled: false,
            last_resume_save_at: None,
            bounds_visible: false,
            sync_offset_ms: None,
            sync_playing: None,
            typing_clear_at: None,
            scroll_pending: false,
            connected: false,
            movie_query: String::new(),
            sync_samples: 0,
            keep_screen_on_active: false,
            player_bounds: (0.0, 0.0, 0.0, 0.0),
            applied_bounds: (0.0, 0.0, 0.0, 0.0),
            current_psk: None,
            current_host_key: None,
            image_request_seq: 0,
            secure_screen_active: false,
            pending_reply: None,
            pending_open_chat: false,
            pending_join_key: None,
            connection_status: ConnectionStatus::Idle,
            media_warning: None,
            typing_name: None,
        }
    }
}

/// R07: детерминированный ID сообщения для быстрого ответа из уведомления,
/// привязанный к комнате и действию уведомления. Повторный Intent с тем же
/// `action_id` даёт тот же ID: Store обновляет ту же строку, а получатель
/// дедуплицирует кадр по ID, поэтому дубль не создаётся.
pub(crate) fn pending_reply_message_id(room_id: &str, action_id: &str) -> String {
    let mut input = Vec::with_capacity(room_id.len() + action_id.len() + 40);
    input.extend_from_slice(b"trainchat:notification-reply:v2\0");
    input.extend_from_slice(room_id.as_bytes());
    input.push(0);
    input.extend_from_slice(action_id.as_bytes());
    let digest = trainchat_core::crypto::sha256(&input);
    let hex: String = digest
        .iter()
        .take(10)
        .map(|byte| format!("{byte:02x}"))
        .collect();
    format!("m-{hex}")
}

/// R07: решение об отправке ожидающего ответа в текущей комнате.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) enum PendingReplyDecision {
    /// Пригодного ответа нет (пусто, просрочен, без привязки или старая запись v1).
    None,
    /// Ответ привязан к другой комнате: в текущую комнату не отправлять.
    OtherRoom,
    /// Ответ привязан к текущей комнате и не просрочен — отправлять.
    Send(PendingReply),
}

/// R07: единое условие выбора ожидающего ответа с учётом RAM и диска.
///
/// Четыре сочетания: RAM+диск — приоритет у RAM (действие текущего процесса);
/// только RAM — проверяем TTL/комнату/привязку; только диск — загружаем
/// `PendingReply::load` (запись v1 без привязки отклоняется и удаляется);
/// ничего нет — `None`.
pub(crate) fn decide_pending_reply(
    memory: Option<PendingReply>,
    store: &Store,
    room_id: &str,
    now_millis: i64,
) -> PendingReplyDecision {
    if room_id.trim().is_empty() {
        return PendingReplyDecision::None;
    }
    if let Some(reply) = memory {
        if reply.room_id != room_id {
            return PendingReplyDecision::OtherRoom;
        }
        if reply.is_usable(now_millis) {
            return PendingReplyDecision::Send(reply);
        }
        // Просроченная/невалидная RAM-копия не отправляется; ниже проверяем
        // диск (вдруг там более свежая запись того же действия).
    }
    match PendingReply::load(store, now_millis) {
        Some(reply) if reply.room_id == room_id => PendingReplyDecision::Send(reply),
        Some(_) => PendingReplyDecision::OtherRoom,
        None => PendingReplyDecision::None,
    }
}

/// R09: единый набор данных, построенный из HostReady для UI/QR/SavedSession.
pub(crate) struct HostReadyArtifacts {
    pub code: String,
    pub room: RoomSummary,
    pub session: SavedSession,
}

/// R09: строит код приглашения, запись комнаты и SavedSession из одного
/// результата готовности хоста (адрес/фактический порт/AP).
#[allow(clippy::too_many_arguments)]
pub(crate) fn host_ready_artifacts(
    ready: &HostReady,
    room_id: &str,
    room_name: &str,
    psk: [u8; PSK_SIZE],
    device_name: &str,
    host_signing_key: Option<Vec<u8>>,
    now_millis: i64,
) -> std::result::Result<HostReadyArtifacts, String> {
    let address = ready.address.trim();
    let host_address = (!address.is_empty()).then(|| address.to_string());
    let mut payload = PairingPayload::new(ready.port, psk, device_name.to_string())
        .map_err(|error| error.to_string())?;
    payload.host_address = host_address.clone();
    if let Some(wifi) = &ready.wifi {
        payload.wifi_ssid = Some(wifi.ssid.clone());
        payload.wifi_password = Some(wifi.passphrase.clone());
    }
    payload.host_signing_key = host_signing_key;
    let code = payload.encode().map_err(|error| error.to_string())?;
    let room = RoomSummary {
        id: room_id.to_string(),
        name: room_name.to_string(),
        role: Role::Host,
        psk: Some(psk.to_vec()),
        last_connected_at_millis: now_millis,
        host_address: host_address.clone(),
        port: ready.port,
        host_signing_key: None,
    };
    let session = SavedSession::new(
        Role::Host,
        room_id.to_string(),
        room_name.to_string(),
        psk.to_vec(),
        ready.port,
        host_address,
        None,
        now_millis,
    );
    Ok(HostReadyArtifacts {
        code,
        room,
        session,
    })
}

/// R10: адрес/порт для записи комнаты при обновлении метки подключения.
/// У гостя приоритет у подтверждённой `SavedSession` этой комнаты (движок
/// обновляет её только после проверки ключа хоста), а не у полей UI, которые
/// могли остаться со старым портом; у хоста и без сохранённой сессии — UI.
fn room_endpoint_for_history_update(
    role: Role,
    room_id: &str,
    ui_host_address: &str,
    ui_port: u16,
    saved: Option<&SavedSession>,
) -> (Option<String>, u16) {
    if role == Role::Guest
        && let Some(saved) = saved
        && saved.role == Role::Guest
        && saved.room_id == room_id
        && let Some(host_address) = saved.host_address.as_deref()
    {
        return (Some(host_address.to_string()), saved.port);
    }
    (
        (!ui_host_address.is_empty()).then(|| ui_host_address.to_string()),
        ui_port,
    )
}

struct AppController {
    ui: slint::Weak<AppWindow>,
    platform: Arc<dyn Platform>,
    identity: Arc<dyn DeviceSigner>,
    store: Arc<Mutex<Store>>,
    engine: engine::NetworkEngine,
    events_tx: mpsc::UnboundedSender<AppEvent>,
    /// B04: поколение и фаза активной сессии. События движка проходят через
    /// отдельный канал и пересылаются в UI, только пока их поколение
    /// актуально: так запоздавшие события остановленной сессии не ломают
    /// новую комнату, а после закрытия окна события отбрасываются все.
    lifecycle: RefCell<SessionLifecycle>,
    /// B04: источник времени для контроллера (в тестах подменяется).
    clock: Arc<dyn Fn() -> i64 + Send + Sync>,
    image_jobs: Arc<AtomicUsize>,
    /// CHAT-03: занят ли единственный фоновый поток декодирования превью
    /// истории — новые задачи копятся в очереди состояния и подхватываются
    /// им по завершении.
    preview_decode_active: Arc<AtomicBool>,
    /// Идёт ли фоновое сканирование MediaStore (MEDIA-01): повторный запуск
    /// (открытие библиотеки + кнопка) не должен плодить параллельные сканы.
    /// R19.2: удерживается от старта до принятия результата UI, а не только
    /// до конца фонового потока.
    media_scan_in_flight: Arc<AtomicBool>,
    /// R19.2: монотонный номер запроса сканирования; результат применяется
    /// только при совпадении с активным номером.
    media_scan_sequence: AtomicU64,
    /// R19.2: номер запроса, результат которого ждёт UI; 0 — ожидания нет.
    media_scan_active: AtomicU64,
    /// PLAT-05: идёт ли ручная проверка обновлений — повторное нажатие не
    /// должно плодить параллельные запросы к GitHub.
    update_check_in_flight: Arc<AtomicBool>,
    /// R06: очистка после удаления зафиксирована, но WAL/VACUUM не завершился
    /// (`CleanupOutcome::CleanupPending`); повторяем в `tick()`.
    cleanup_retry_pending: AtomicBool,
    settings: Arc<Mutex<AppSettings>>,
    diagnostics: Arc<DiagnosticsLog>,
    app_backgrounded: Arc<AtomicBool>,
    messages_model: Rc<VecModel<MessageItem>>,
    participants_model: Rc<VecModel<ParticipantItem>>,
    rooms_model: Rc<VecModel<RoomItem>>,
    movies_model: Rc<VecModel<MovieItem>>,
    logs_model: Rc<VecModel<LogItem>>,
    state: RefCell<UiState>,
}

fn build_item(state: &mut UiState, message: &ChatMessage, now_millis: i64) -> MessageItem {
    let (reply_author, reply_text) = match message
        .reply_to
        .as_ref()
        .and_then(|id| state.messages.get(id))
    {
        Some(target) => {
            let author: String = if target.is_mine {
                tr!("Вы", "You").into()
            } else {
                target
                    .sender_name
                    .clone()
                    .unwrap_or_else(|| tr!("Собеседник", "Peer").into())
            };
            let preview: String = if target.deleted {
                tr!("Сообщение удалено", "Message deleted").into()
            } else if target.text.is_empty() {
                tr!("Фото", "Photo").into()
            } else {
                target.text.chars().take(120).collect()
            };
            (author, preview)
        }
        None => (String::new(), String::new()),
    };
    let reactions = message
        .reactions
        .iter()
        .filter(|(_, count)| **count > 0)
        .map(|(emoji, count)| format!("{emoji} {count}"))
        .collect::<Vec<_>>()
        .join("  ");
    let has_cached = message.image.is_some() && state.images.contains(&message.id);
    let (has_image, image) = if has_cached {
        (true, state.images.get(&message.id).unwrap_or_default())
    } else {
        (false, Image::default())
    };
    // CHAT-05: подпись даты — перед первым сообщением нового локального дня.
    // Предшественник — ближайшее по времени сообщение раньше текущего.
    let previous_millis = state
        .messages
        .values()
        .filter(|other| other.id != message.id && other.sent_at_millis < message.sent_at_millis)
        .map(|other| other.sent_at_millis)
        .max();
    let date_label = if chat_show_date_label(previous_millis, message.sent_at_millis) {
        chat_date_label(message.sent_at_millis, now_millis, is_english())
    } else {
        String::new()
    };
    let status = match message.status {
        MessageStatus::Sending => "…",
        MessageStatus::Sent => "✓",
        MessageStatus::Delivered => "✓✓",
        MessageStatus::Read => tr!("✓✓ прочитано", "✓✓ read"),
        MessageStatus::Failed => tr!("не отправлено", "not sent"),
    };
    let text: String = if message.is_system && is_english() {
        translate_system_text(&message.text)
    } else {
        message.text.clone()
    };
    MessageItem {
        id: message.id.clone().into(),
        text: text.into(),
        time: format_clock(message.sent_at_millis).into(),
        date_label: date_label.into(),
        mine: message.is_mine,
        status: status.into(),
        sender: if message.is_mine || message.is_system {
            SharedString::default()
        } else {
            message.sender_name.clone().unwrap_or_default().into()
        },
        has_image: has_image && !message.deleted,
        image,
        system: message.is_system,
        deleted: message.deleted,
        reactions: reactions.into(),
        edited: message.edited_at_millis.is_some(),
        reply_author: reply_author.into(),
        reply_text: reply_text.into(),
    }
}

fn room_item(room: &RoomSummary) -> RoomItem {
    RoomItem {
        id: room.id.clone().into(),
        name: room.name.clone().into(),
        role: if room.role == Role::Host {
            tr!("Вы были ведущим", "You were the host").into()
        } else {
            tr!("Вы были гостем", "You were a guest").into()
        },
        last: local_format_relative(room.last_connected_at_millis).into(),
        is_host: room.role == Role::Host,
    }
}

fn participant_item(participant: &Participant, local_id: &str) -> ParticipantItem {
    let ready_text = if participant.is_host {
        tr!("ведущий", "host")
    } else if participant.ready {
        tr!("готов", "ready")
    } else {
        tr!("не готов", "not ready")
    };
    ParticipantItem {
        id: participant.id.clone().into(),
        name: participant.name.clone().into(),
        initial: initial_of(&participant.name).into(),
        host: participant.is_host,
        ready: participant.ready,
        ready_text: ready_text.into(),
        is_me: participant.id == local_id,
    }
}

fn movie_item(movie: &Movie, selected: bool, recent: bool) -> MovieItem {
    let mut parts = Vec::new();
    if let Some(duration) = movie.duration_ms
        && duration > 0
    {
        parts.push(format_duration(duration));
    }
    if let Some(size) = movie.size_bytes {
        parts.push(local_format_size(size));
    }
    if recent {
        parts.push(tr!("Недавно", "Recently").into());
    }
    if parts.is_empty() {
        parts.push(tr!("видео", "video").into());
    }
    MovieItem {
        id: movie.id.clone().into(),
        name: movie.name.clone().into(),
        details: parts.join(" · ").into(),
        selected,
    }
}

/// Что применить к медиатеке по результату одного сканирования (MEDIA-01).
struct MediaScanPlan {
    /// Фильмы, которых в медиатеке ещё нет (дедуп — см. `plan_media_scan`).
    add: Vec<PickedVideo>,
    /// Записи исчезнувших файлов (только при полном и полном списке доступе).
    remove_ids: Vec<String>,
}

/// Планирует применение скана MediaStore к существующей медиатеке.
///
/// Дедуп повторяет SAF-выбор (`handle_video_picked`, MEDIA-02): сначала по
/// пути, затем при `size = Some` — по имени+размеру+длительности. Дубли
/// внутри самой выдачи скана также отсекаются.
///
/// Удаление исчезнувших записей — только при полном доступе (`Full`) и
/// полном (не обрезанном лимитом 200) списке: при частичном доступе Android
/// скрывает не выбранные пользователем файлы, и их записи нельзя считать
/// удалёнными. Записи с URI (`content://…`, SAF-выбор) скан по пути не
/// представляет, поэтому не удаляются никогда — их отсутствие в выдаче
/// не доказывает исчезновение файла.
fn plan_media_scan(
    existing: &[Movie],
    found: &[PickedVideo],
    access: MediaAccess,
    complete: bool,
) -> MediaScanPlan {
    let mut paths: Vec<String> = existing.iter().map(|movie| movie.path.clone()).collect();
    let mut keys: Vec<(String, i64, Option<i64>)> = existing
        .iter()
        .filter_map(|movie| {
            movie
                .size_bytes
                .map(|size| (movie.name.clone(), size, movie.duration_ms))
        })
        .collect();
    let mut add = Vec::new();
    for candidate in found {
        if candidate.path.trim().is_empty() || paths.contains(&candidate.path) {
            continue;
        }
        let fuzzy = candidate.size_bytes.is_some_and(|size| {
            keys.iter().any(|(name, known_size, duration)| {
                *name == candidate.name && *known_size == size && *duration == candidate.duration_ms
            })
        });
        if fuzzy {
            continue;
        }
        if let Some(size) = candidate.size_bytes {
            keys.push((candidate.name.clone(), size, candidate.duration_ms));
        }
        paths.push(candidate.path.clone());
        add.push(candidate.clone());
    }
    let remove_ids = if access == MediaAccess::Full && complete {
        existing
            .iter()
            .filter(|movie| {
                !movie.path.contains("://") && !found.iter().any(|video| video.path == movie.path)
            })
            .map(|movie| movie.id.clone())
            .collect()
    } else {
        Vec::new()
    };
    MediaScanPlan { add, remove_ids }
}

fn log_item(entry: &LogEntry) -> LogItem {
    LogItem {
        time: format_clock(entry.timestamp_millis).into(),
        level: entry.level.as_str().into(),
        text: entry.message.clone().into(),
    }
}

impl AppController {
    fn ui(&self) -> Option<AppWindow> {
        self.ui.upgrade()
    }

    /// B04: время контроллера. В проде — системные часы, в тестах — подставные.
    fn now_millis(&self) -> i64 {
        (self.clock)()
    }

    /// B04: событие комнаты применяется только к активной сессии и только
    /// к её текущей комнате.
    fn accepts_room_event(&self, event_room: &str) -> bool {
        let current_room = self.state.borrow().room_id.clone();
        self.lifecycle
            .borrow()
            .decide(EventScope::Room {
                event_room,
                current_room: &current_room,
            })
            .apply
    }

    fn toast(&self, text: impl Into<String>) {
        let text: String = text.into();
        if let Some(ui) = self.ui() {
            ui.set_toast_text(text.into());
        }
    }

    fn log(&self, level: LogLevel, message: &str) {
        self.handle_log(level, message);
    }

    fn apply_status(&self, status: ConnectionStatus) {
        let (text, mut detail, kind) = localized_status_view(&status);
        if matches!(status, ConnectionStatus::Connected) {
            let state = self.state.borrow();
            if let Some(name) = &state.peer_name {
                detail = tr!("Собеседник: {}", "Peer: {}", name);
            }
        }
        {
            let mut state = self.state.borrow_mut();
            // CHAT-04: граница сессии для досылки `Failed` (см. `next_session_boundary`).
            let now = self.now_millis();
            state.chat_session_boundary =
                next_session_boundary(state.chat_session_boundary, &status, now);
            state.connection_status = status;
        }
        if let Some(ui) = self.ui() {
            ui.set_status_text(text.into());
            ui.set_status_detail(detail.into());
            ui.set_status_kind(kind);
        }
    }

    fn set_language(&self, mode: i32) {
        let preference = LanguagePreference::from_index(mode);
        if let Ok(store) = self.store.lock() {
            let _ = store.set_setting(SETTING_LANGUAGE, preference.as_str());
        }
        if let Some(ui) = self.ui() {
            apply_language(&ui, preference);
            self.refresh_localized_texts();
        }
    }

    /// Пересобирает строки, которые Rust формирует для UI, после смены языка.
    fn refresh_localized_texts(&self) {
        let status = self.state.borrow().connection_status.clone();
        self.apply_status(status);
        let settings = self.settings_snapshot();
        let media_warning = self.state.borrow().media_warning;
        if let Some(ui) = self.ui() {
            ui.set_audio_offset_label(local_ms_label(settings.audio_offset_ms).into());
            ui.set_media_warning(
                media_warning
                    .map(media_warning_text)
                    .unwrap_or_default()
                    .into(),
            );
            let addresses = {
                let state = self.state.borrow();
                if state.role == Role::Host && !ui.get_host_address().is_empty() {
                    1
                } else {
                    0
                }
            };
            ui.set_diag_addresses_text(
                tr!(
                    "Сетевых интерфейсов: {}",
                    "Network interfaces: {}",
                    addresses
                )
                .into(),
            );
            let offset_text = {
                let state = self.state.borrow();
                match state.sync_offset_ms {
                    Some(ms) if state.connected => local_ms_label(ms),
                    _ => tr!("нет замеров", "no samples yet").into(),
                }
            };
            ui.set_diag_offset_text(offset_text.into());
            let typing_text = self
                .state
                .borrow()
                .typing_name
                .clone()
                .map(|who| tr!("{} печатает…", "{} is typing…", who))
                .unwrap_or_default();
            ui.set_typing_text(typing_text.into());
        }
        self.refresh_participants();
        self.refresh_rooms();
        self.refresh_movies();
        self.update_current_movie_ui();
        self.update_chat_counters();
        self.refresh_sync_label();
        let rows: Vec<(usize, MessageItem)> = {
            let mut state = self.state.borrow_mut();
            let now_millis = self.now_millis();
            let ids: Vec<(String, usize)> = state
                .message_rows
                .iter()
                .map(|(id, row)| (id.clone(), *row))
                .collect();
            let mut rows = Vec::with_capacity(ids.len());
            for (id, row) in ids {
                if let Some(message) = state.messages.get(&id).cloned() {
                    // build_item читает превью из кэша и предшественников из
                    // state.messages: клон сообщения нужен, чтобы не держать
                    // вложенное заимствование на время сборки строки.
                    let item = build_item(&mut state, &message, now_millis);
                    rows.push((row, item));
                }
            }
            rows
        };
        for (row, item) in rows {
            self.messages_model.set_row_data(row, item);
        }
    }

    fn settings_snapshot(&self) -> AppSettings {
        self.settings
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone()
    }

    fn update_settings(&self, mutate: impl FnOnce(&mut AppSettings)) {
        let mut guard = self
            .settings
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        mutate(&mut guard);
        guard.save(&self.store.lock().unwrap_or_else(|p| p.into_inner()));
    }

    fn refresh_rooms(&self) {
        let rooms = self
            .store
            .lock()
            .map(|store| store.rooms().unwrap_or_default())
            .unwrap_or_default();
        let items: Vec<RoomItem> = rooms.iter().map(room_item).collect();
        self.rooms_model.set_vec(items);
        self.state.borrow_mut().rooms = rooms;
    }

    /// Синхронизирует Slint-модель списка участников с составом из движка.
    fn refresh_participants(&self) {
        let state = self.state.borrow();
        let items: Vec<ParticipantItem> = state
            .participants
            .iter()
            .map(|participant| participant_item(participant, &state.local_id))
            .collect();
        let my_ready = state
            .participants
            .iter()
            .find(|participant| participant.id == state.local_id)
            .is_some_and(|participant| participant.ready);
        drop(state);
        self.participants_model.set_vec(items);
        if let Some(ui) = self.ui() {
            ui.set_i_ready(my_ready);
        }
    }

    /// Переключает готовность локального участника и сообщает о ней хосту
    /// (или, если это хост, рассылает обновлённый состав всем гостям).
    fn toggle_ready(&self) {
        let ready = {
            let mut state = self.state.borrow_mut();
            if !state.connected {
                return;
            }
            let local_id = state.local_id.clone();
            let Some(me) = state
                .participants
                .iter_mut()
                .find(|participant| participant.id == local_id)
            else {
                return;
            };
            me.ready = !me.ready;
            me.ready
        };
        self.refresh_participants();
        let session = self.state.borrow().session.clone();
        if let Some(session) = session
            && !session.send(Message::Ready { ready })
        {
            self.log(
                LogLevel::Warn,
                tr!(
                    "не удалось отправить статус готовности участникам",
                    "failed to send participant ready status"
                ),
            );
        }
    }

    fn refresh_movies(&self) {
        let all = self
            .store
            .lock()
            .map(|store| store.movies().unwrap_or_default())
            .unwrap_or_default();
        let selected_id = self.state.borrow().local_movie_id.clone();
        let query = self.state.borrow().movie_query.trim().to_lowercase();
        let filtered: Vec<&Movie> = all
            .iter()
            .filter(|movie| query.is_empty() || movie.name.to_lowercase().contains(&query))
            .collect();
        let items: Vec<MovieItem> = filtered
            .iter()
            .map(|movie| {
                movie_item(
                    movie,
                    selected_id.as_deref() == Some(movie.id.as_str()),
                    movie.last_played_at_millis.is_some(),
                )
            })
            .collect();
        let count_text = if filtered.is_empty() {
            tr!("Нет видео", "No videos").to_string()
        } else if filtered.len() == 1 {
            tr!("1 видео", "1 video").to_string()
        } else {
            tr!("{} видео", "{} videos", filtered.len())
        };
        self.movies_model.set_vec(items);
        if let Some(ui) = self.ui() {
            ui.set_library_count_text(count_text.into());
        }
        self.state.borrow_mut().movies = all;
    }

    fn refresh_logs(&self) {
        let entries = self.diagnostics.entries();
        let skip = entries.len().saturating_sub(40);
        let items: Vec<LogItem> = entries.iter().skip(skip).map(log_item).collect();
        self.logs_model.set_vec(items);
    }

    fn update_chat_counters(&self) {
        let (count, unread, preview) = {
            let state = self.state.borrow();
            let count = state.messages.len();
            let unread = state
                .messages
                .values()
                .filter(|message| {
                    !message.is_mine
                        && !message.is_system
                        && !message.deleted
                        && message.status != MessageStatus::Read
                })
                .count();
            let preview = state
                .messages
                .values()
                .filter(|message| !message.is_system)
                .max_by_key(|message| message.sent_at_millis)
                .map(|message| {
                    if message.deleted {
                        tr!("Сообщение удалено", "Message deleted").to_string()
                    } else if message.text.trim().is_empty() {
                        if message.image.is_some() {
                            tr!("Фото", "Photo").into()
                        } else {
                            tr!("Пока нет сообщений", "No messages yet").into()
                        }
                    } else {
                        message.text.chars().take(120).collect::<String>()
                    }
                })
                .unwrap_or_else(|| tr!("Пока нет сообщений", "No messages yet").into());
            (count, unread, preview)
        };
        if let Some(ui) = self.ui() {
            ui.set_unread(unread as i32);
            ui.set_unread_text(
                if unread > 0 {
                    unread.to_string()
                } else {
                    String::new()
                }
                .into(),
            );
            ui.set_last_chat_preview(preview.into());
            ui.set_diag_messages_text(count.to_string().into());
            ui.set_diag_unread_text(unread.to_string().into());
        }
    }

    fn update_current_movie_ui(&self) {
        let movie = self.state.borrow().current_movie.clone();
        if let Some(ui) = self.ui() {
            match movie {
                Some(movie) => {
                    let mut parts = Vec::new();
                    if let Some(duration) = movie.duration_ms
                        && duration > 0
                    {
                        parts.push(format_duration(duration));
                    }
                    if let Some(size) = movie.size_bytes {
                        parts.push(local_format_size(size));
                    }
                    ui.set_has_current_movie(true);
                    ui.set_current_movie_title(movie.name.into());
                    ui.set_current_movie_meta(parts.join(" · ").into());
                }
                None => {
                    ui.set_has_current_movie(false);
                    ui.set_current_movie_title("".into());
                    ui.set_current_movie_meta("".into());
                }
            }
        }
    }

    fn refresh_sync_label(&self) {
        let state = self.state.borrow();
        let Some(ui) = self.ui() else { return };
        let kind = ui.get_status_kind();
        let warning = ui.get_media_warning().to_string();
        let label = if !state.connected {
            if kind == 1 || kind == 2 {
                tr!("Догоняем", "Catching up").to_string()
            } else {
                tr!("Нет связи", "No connection").to_string()
            }
        } else if !warning.trim().is_empty() {
            tr!("Разные файлы", "Different files").to_string()
        } else if state.role == Role::Guest && state.sync_offset_ms.is_none() {
            tr!("Синхронизация…", "Syncing…").to_string()
        } else {
            tr!("Синхронно", "In sync").to_string()
        };
        drop(state);
        ui.set_sync_label(label.into());
    }

    // ── Навигация ────────────────────────────────────────────────────────

    fn set_screen(&self, screen: i32) {
        if screen != SCREEN_PLAYER {
            self.exit_player_fullscreen();
        }
        let secure = matches!(screen, SCREEN_CREATE | SCREEN_JOIN);
        let secure_changed = {
            let mut state = self.state.borrow_mut();
            state.screen = screen;
            if state.secure_screen_active != secure {
                state.secure_screen_active = secure;
                true
            } else {
                false
            }
        };
        if secure_changed {
            self.platform.set_secure_screen(secure);
        }
        if let Some(ui) = self.ui() {
            ui.set_screen(screen);
            ui.set_start_sheet(false);
            ui.set_player_menu(false);
        }
        if screen == SCREEN_CHAT {
            // CHAT-05: открытие чата всегда ведёт на последнее сообщение.
            {
                let mut state = self.state.borrow_mut();
                state.follow_bottom = true;
                state.scroll_pending = true;
            }
            self.mark_read();
        }
    }

    fn navigate(&self, screen: i32) {
        let current = self.state.borrow().screen;
        if current != screen {
            self.state.borrow_mut().nav_stack.push(current);
            self.set_screen(screen);
        }
    }

    fn navigate_root(&self, screen: i32) {
        self.state.borrow_mut().nav_stack.clear();
        self.set_screen(screen);
    }

    fn go_back(&self) {
        let previous = self.state.borrow_mut().nav_stack.pop();
        let target = previous.unwrap_or(SCREEN_HOME);
        self.set_screen(target);
    }

    fn go_home(&self) {
        self.navigate_root(SCREEN_HOME);
    }

    fn go_create(&self) {
        let has_room = self.state.borrow().session.is_some();
        if let Some(ui) = self.ui()
            && !has_room
        {
            let settings = self.settings_snapshot();
            let name: String = settings.device_name.chars().take(24).collect();
            ui.set_new_room_name(tr!("Комната · {}", "Room · {}", name).into());
            ui.set_new_room_port("8988".into());
            ui.set_room_code("".into());
            ui.set_show_code(false);
        }
        self.navigate(SCREEN_CREATE);
    }

    fn go_join(&self) {
        self.navigate(SCREEN_JOIN);
    }

    fn go_chat(&self) {
        self.navigate(SCREEN_CHAT);
    }

    fn go_player(&self) {
        self.navigate(SCREEN_PLAYER);
    }

    fn go_library(&self) {
        self.refresh_movies();
        // MEDIA-01: открытие медиатеки запускает фоновое сканирование
        // MediaStore; результат применится в handle_media_scan_completed.
        self.start_media_scan(false);
        self.navigate_root(SCREEN_LIBRARY);
    }

    fn go_rooms(&self) {
        self.refresh_rooms();
        self.navigate_root(SCREEN_ROOMS);
    }

    fn go_settings(&self) {
        let settings = self.settings_snapshot();
        if let Some(ui) = self.ui() {
            ui.set_pause_in_background(settings.pause_in_background);
            ui.set_show_text_notifications(settings.show_text_in_notifications);
            ui.set_keep_awake(settings.keep_screen_on_in_player);
            ui.set_power_saving(settings.power_saving);
            ui.set_audio_offset_ms(settings.audio_offset_ms.clamp(-500, 500) as i32);
            ui.set_audio_offset_label(local_ms_label(settings.audio_offset_ms).into());
            apply_dark(&ui, settings.dark_theme);
        }
        self.navigate_root(SCREEN_SETTINGS);
    }

    fn go_diagnostics(&self) {
        self.refresh_logs();
        self.navigate(SCREEN_DIAGNOSTICS);
    }

    // ── Сессия: создание и подключение ──────────────────────────────────

    fn reset_room_ui(&self) {
        self.state.borrow_mut().participants.clear();
        self.participants_model.clear();
        if let Some(ui) = self.ui() {
            ui.set_i_ready(false);
            ui.set_room_code("".into());
            ui.set_qr_image(Image::default());
            ui.set_room_fingerprint("".into());
            ui.set_host_address("".into());
            ui.set_connected(false);
            ui.set_has_room(false);
            ui.set_peer_name("".into());
            ui.set_peer_initial("?".into());
            ui.set_local_initial("?".into());
            ui.set_room_name("".into());
            ui.set_media_title("".into());
            ui.set_media_warning("".into());
            ui.set_has_media(false);
            ui.set_sync_label("".into());
            ui.set_composer_text("".into());
            ui.set_reply_preview("".into());
            ui.set_editing(false);
            ui.set_selected_id("".into());
            ui.set_selected_mine(false);
            ui.set_selected_deleted(false);
            ui.set_selected_has_image(false);
            ui.set_selected_failed(false);
            ui.set_selected_preview("".into());
            ui.set_has_pending_image(false);
            ui.set_pending_image(Image::default());
            ui.set_typing_text("".into());
            ui.set_show_code(false);
            ui.set_player_menu(false);
            ui.set_start_sheet(false);
            ui.set_join_advanced(false);
            ui.set_join_code("".into());
            ui.set_join_host("".into());
            ui.set_join_port("8988".into());
            ui.set_last_chat_preview(tr!("Пока нет сообщений", "No messages yet").into());
            ui.set_unread(0);
            ui.set_unread_text("".into());
            ui.set_diag_offset_text(tr!("нет замеров", "no samples yet").into());
            ui.set_diag_samples_text("0".into());
            ui.set_diag_messages_text("0".into());
            ui.set_diag_unread_text("0".into());
            ui.set_diag_addresses_text(
                tr!("Сетевых интерфейсов: 0", "Network interfaces: 0").into(),
            );
            ui.set_join_request_visible(false);
            ui.set_join_request_name("".into());
            ui.set_join_request_initial("?".into());
        }
    }

    fn clear_chat_state(&self) {
        let mut state = self.state.borrow_mut();
        state.messages.clear();
        state.my_reactions.clear();
        state.message_rows.clear();
        state.images.clear();
        // CHAT-03: инвалидируем очередь фонового декодирования превью.
        state.pending_image_decodes.clear();
        state.images_in_flight.clear();
        state.image_decode_seq = state.image_decode_seq.wrapping_add(1);
        state.last_chat_content_height = 0.0;
        state.selected_id = None;
        state.reply_to = None;
        state.editing_id = None;
        state.pending_image = None;
        // Инвалидируем фоновое сжатие фото, начатое до смены комнаты/чата.
        state.image_request_seq = state.image_request_seq.wrapping_add(1);
        state.last_typing_sent = None;
        state.typing_clear_at = None;
        state.scroll_pending = false;
        // CHAT-05: открываемый чат всегда ведёт на последнее сообщение.
        state.follow_bottom = true;
        drop(state);
        self.messages_model.clear();
        if let Some(ui) = self.ui() {
            ui.set_has_pending_image(false);
            ui.set_pending_image(Image::default());
        }
        self.update_chat_counters();
    }

    fn load_room_messages(&self, room_id: &str) {
        self.clear_chat_state();
        let loaded = match self.store.lock() {
            Ok(store) => match store.load_messages(room_id) {
                Ok(messages) => messages,
                Err(error) => {
                    drop(store);
                    self.log(
                        LogLevel::Warn,
                        &tr!(
                            "не удалось загрузить историю сообщений ({})",
                            "failed to load message history ({})",
                            safe_error_code(&error)
                        ),
                    );
                    Vec::new()
                }
            },
            Err(_) => Vec::new(),
        };
        for message in loaded {
            self.upsert_ui_message(message);
        }
    }

    /// Создаёт канал событий для новой сессии. Поколение уже выделено
    /// `SessionLifecycle::start_host/start_join`; события старого поколения
    /// после этого отбрасываются, даже если его задача ещё не завершилась.
    fn new_session_events(&self) -> mpsc::UnboundedSender<AppEvent> {
        let (epoch, gate) = {
            let lifecycle = self.lifecycle.borrow();
            (lifecycle.epoch(), lifecycle.epoch_handle())
        };
        let (tx, mut rx) = mpsc::unbounded_channel::<AppEvent>();
        let forward = self.events_tx.clone();
        self.engine.runtime().spawn(async move {
            while let Some(event) = rx.recv().await {
                if gate.load(Ordering::SeqCst) != epoch {
                    break;
                }
                if forward
                    .send(AppEvent::Session {
                        epoch,
                        event: Box::new(event),
                    })
                    .is_err()
                {
                    break;
                }
            }
        });
        tx
    }

    #[allow(clippy::too_many_arguments)]
    fn save_last_session(
        &self,
        role: Role,
        room_id: &str,
        name: &str,
        psk: &[u8; PSK_SIZE],
        port: u16,
        host_address: Option<String>,
        host_signing_key: Option<Vec<u8>>,
    ) {
        if let Ok(store) = self.store.lock() {
            SavedSession::new(
                role,
                room_id.to_string(),
                name.to_string(),
                psk.to_vec(),
                port,
                host_address,
                host_signing_key,
                self.now_millis(),
            )
            .save(&store);
        }
    }

    fn clear_saved_session(&self) {
        if let Ok(store) = self.store.lock() {
            SavedSession::clear(&store);
        }
    }

    fn trusted_guests_key(room_id: &str) -> String {
        format!("trusted_guests_v1:{room_id}")
    }

    fn trusted_guest_keys(&self, room_id: &str) -> Vec<Vec<u8>> {
        let Ok(store) = self.store.lock() else {
            return Vec::new();
        };
        let raw = store
            .setting(&Self::trusted_guests_key(room_id))
            .ok()
            .flatten()
            .unwrap_or_default();
        let Ok(encoded) = serde_json::from_str::<Vec<String>>(&raw) else {
            return Vec::new();
        };
        encoded
            .into_iter()
            .filter_map(|value| URL_SAFE_NO_PAD.decode(value.as_bytes()).ok())
            .filter(|key| validate_public_key(key))
            .collect()
    }

    fn is_trusted_guest(&self, room_id: &str, key: &[u8]) -> bool {
        self.trusted_guest_keys(room_id)
            .iter()
            .any(|trusted| trusted.as_slice() == key)
    }

    fn trust_guest(&self, room_id: &str, key: &[u8]) {
        if !validate_public_key(key) {
            return;
        }
        let mut keys = self.trusted_guest_keys(room_id);
        if keys.iter().any(|trusted| trusted.as_slice() == key) {
            return;
        }
        if keys.len() >= 32 {
            keys.remove(0);
        }
        keys.push(key.to_vec());
        let encoded: Vec<String> = keys.iter().map(|key| URL_SAFE_NO_PAD.encode(key)).collect();
        if let (Ok(raw), Ok(store)) = (serde_json::to_string(&encoded), self.store.lock()) {
            let _ = store.set_setting(&Self::trusted_guests_key(room_id), &raw);
        }
    }

    /// R08: явный выход/отключение очищает незавершённый быстрый ответ
    /// (RAM и `pending_reply_v1` на диске) и уведомления/действия уведомлений,
    /// но сохраняет историю комнат, недавние комнаты и доверие гостей
    /// (в отличие от сброса комнат).
    fn clear_transient_session_state(&self) {
        if let Ok(store) = self.store.lock() {
            PendingReply::clear(&store);
        }
        self.platform.cancel_chat_notification();
        let mut state = self.state.borrow_mut();
        state.pending_reply = None;
        state.pending_open_chat = false;
    }

    /// Восстанавливает последнюю активную комнату (в пределах TTL). Для
    /// гостя заново подключается к сохранённому адресу, для хоста — открывает
    /// тот же порт и ждёт гостя. Возвращает true, если сессия запущена.
    fn restore_last_session(&self) -> bool {
        // B04: закрытое окно терминально — восстановление невозможно.
        if self.lifecycle.borrow().is_closed() {
            return false;
        }
        if self.state.borrow().session.is_some() {
            return true;
        }
        let saved = match self.store.lock() {
            Ok(store) => SavedSession::load(&store, self.now_millis()),
            Err(_) => None,
        };
        let Some(saved) = saved else {
            return false;
        };
        // B04.1: явная фаза восстановления; запуск сессии ниже переведёт её
        // в Hosting/Joining, а при отказе вернём Idle.
        self.lifecycle.borrow_mut().begin_restore();
        self.log(
            LogLevel::Info,
            tr!("восстановление комнаты", "restoring room"),
        );
        let started = match saved.role {
            Role::Host => self.restore_host_session(saved),
            Role::Guest => self.restore_guest_session(saved),
        };
        if !started {
            self.lifecycle.borrow_mut().finish_restore();
        }
        started
    }

    fn restore_host_session(&self, saved: SavedSession) -> bool {
        let psk = saved.to_psk();
        // R09: без ранней привязки — движок поднимет AP/выберет адрес/порт
        // и опубликует HostReady; QR и SavedSession обновятся от него.
        self.start_host_room(saved.room_id, saved.name, psk, saved.port);
        let started = self.state.borrow().session.is_some();
        if started {
            self.log(
                LogLevel::Info,
                tr!(
                    "хост: комната восстановлена после перезапуска",
                    "host: room restored after restart"
                ),
            );
            self.set_screen(SCREEN_CREATE);
        }
        started
    }

    fn restore_guest_session(&self, saved: SavedSession) -> bool {
        let Some(host) = saved.host_address.clone() else {
            self.clear_saved_session();
            return false;
        };
        let psk = saved.to_psk();
        let Ok(mut payload) = PairingPayload::new(saved.port, psk, tr!("Хост", "Host")) else {
            self.clear_saved_session();
            return false;
        };
        payload.host_address = Some(host.clone());
        payload.host_signing_key = saved.host_signing_key.clone();
        let Ok(code) = payload.encode() else {
            self.clear_saved_session();
            return false;
        };
        if let Some(ui) = self.ui() {
            ui.set_join_code(code.into());
            ui.set_join_host("".into());
            ui.set_join_port(saved.port.to_string().into());
        }
        let started = self.start_guest_room(
            host,
            saved.port,
            psk,
            payload.display_name.clone(),
            saved.host_signing_key.clone(),
            None,
        );
        if started {
            self.log(
                LogLevel::Info,
                tr!(
                    "гость: подключение восстановлено после перезапуска",
                    "guest: connection restored after restart"
                ),
            );
        }
        started
    }

    /// R07: сохраняет быстрый ответ в хранилище (SEC-05b): переживёт kill
    /// процесса. `false` — запись не удалась; RAM-копия всё равно остаётся.
    fn persist_pending_reply(&self, reply: &PendingReply) -> bool {
        match self.store.lock() {
            Ok(store) => reply.save(&store),
            Err(_) => false,
        }
    }

    /// Отправляет ответ из уведомления, дождавшийся подключения.
    ///
    /// R07: проверяет и RAM, и диск (после смерти процесса RAM пуста), TTL,
    /// привязку к комнате/действию. Возвращает `true`, если ответ относился к
    /// текущей комнате (нужно открыть чат). Запись на диске удаляется только
    /// после подтверждённой отправки и только для этого `action_id`.
    fn try_send_pending_reply(&self) -> bool {
        let (connected, room_id) = {
            let state = self.state.borrow();
            (state.connected, state.room_id.clone())
        };
        if !connected || room_id.is_empty() {
            return false;
        }
        let memory = self.state.borrow_mut().pending_reply.take();
        let decision = match self.store.lock() {
            Ok(store) => decide_pending_reply(memory.clone(), &store, &room_id, self.now_millis()),
            Err(_) => match memory.clone() {
                Some(reply) if reply.room_id != room_id => PendingReplyDecision::OtherRoom,
                Some(reply) if reply.is_usable(self.now_millis()) => {
                    PendingReplyDecision::Send(reply)
                }
                _ => PendingReplyDecision::None,
            },
        };
        match decision {
            PendingReplyDecision::None => false,
            PendingReplyDecision::OtherRoom => {
                // Ответ привязан к другой комнате: в текущую не отправляем.
                if let Some(reply) = memory {
                    self.state.borrow_mut().pending_reply = Some(reply);
                }
                false
            }
            PendingReplyDecision::Send(reply) => {
                if self.send_new_message_with_id(
                    reply.message_id.clone(),
                    reply.text.clone(),
                    None,
                    None,
                ) {
                    // Подтверждено: удаляем только запись этого действия.
                    if let Ok(store) = self.store.lock() {
                        PendingReply::clear_if_action(
                            &store,
                            &reply.room_id,
                            &reply.action_id,
                            self.now_millis(),
                        );
                    }
                    self.platform.cancel_chat_notification();
                    self.log(
                        LogLevel::Info,
                        tr!(
                            "ответ из уведомления отправлен",
                            "reply from notification sent"
                        ),
                    );
                    self.toast(tr!("Ответ отправлен", "Reply sent"));
                } else {
                    // Отправка не подтверждена: запись сохраняем для повтора.
                    self.persist_pending_reply(&reply);
                    self.state.borrow_mut().pending_reply = Some(reply);
                    self.log(
                        LogLevel::Warn,
                        tr!(
                            "ответ из уведомления не удалось поставить в очередь",
                            "failed to queue reply from notification"
                        ),
                    );
                }
                true
            }
        }
    }

    fn stop_session(&self) {
        // Позицию для resume сохраняем только вне комнаты (MEDIA-05).
        let (solo_movie, had_session) = {
            let state = self.state.borrow();
            (state.current_movie.clone(), state.session.is_some())
        };
        if !had_session
            && let Some(movie) = &solo_movie
            && self.state.borrow().player_loaded
        {
            self.save_resume_position(
                movie,
                self.platform.player_position_ms(),
                self.platform.player_duration_ms(),
            );
        }
        // Инвалидируем события сессии до её остановки: задача движка может
        // завершаться асинхронно (например, посреди рукопожатия).
        self.lifecycle.borrow_mut().leave();
        let session = self.state.borrow_mut().session.take();
        if let Some(session) = session {
            session.stop();
        }
        self.platform.set_foreground_service(false, "", "");
        // Плеер не должен продолжать играть после закрытия комнаты/выхода.
        self.platform.player_pause();
        self.platform.player_set_speed(1.0);
        self.platform.player_release();
        if self.state.borrow().keep_screen_on_active {
            self.platform.set_keep_screen_on(false);
            self.state.borrow_mut().keep_screen_on_active = false;
        }
        if self.state.borrow().bounds_visible {
            self.platform.player_set_bounds(0.0, 0.0, 0.0, 0.0);
            self.state.borrow_mut().bounds_visible = false;
        }
        {
            let mut state = self.state.borrow_mut();
            state.host_media = None;
            state.movie_manually_selected = false;
            state.peer_id = None;
            state.peer_name = None;
            state.participants.clear();
            state.sync_offset_ms = None;
            state.sync_playing = None;
            state.sync_samples = 0;
            state.connected = false;
            state.player_loaded = false;
            state.player_fullscreen = false;
            state.pending_resume_ms = None;
            state.bounds_visible = false;
            state.applied_bounds = (0.0, 0.0, 0.0, 0.0);
            state.current_psk = None;
            state.current_host_key = None;
            state.pending_image = None;
            state.image_request_seq = state.image_request_seq.wrapping_add(1);
            state.pending_join_key = None;
        }
        if let Some(ui) = self.ui() {
            ui.set_connected(false);
            ui.set_has_room(false);
            ui.set_peer_initial("?".into());
            ui.set_peer_name("".into());
            ui.set_i_ready(false);
            ui.set_has_media(false);
            ui.set_media_title("".into());
            ui.set_media_warning("".into());
            ui.set_has_player_media(false);
            ui.set_player_fullscreen(false);
            ui.set_playing(false);
            ui.set_position_s(0.0);
            ui.set_duration_s(0.0);
            ui.set_position_text("0:00".into());
            ui.set_duration_text("0:00".into());
            ui.set_join_request_visible(false);
            ui.set_join_request_name("".into());
            ui.set_join_request_initial("?".into());
        }
        self.state.borrow_mut().typing_name = None;
        self.participants_model.clear();
        self.refresh_sync_label();
    }

    fn disconnect(&self) {
        self.log(
            LogLevel::Info,
            tr!(
                "сессия остановлена пользователем",
                "session stopped by user"
            ),
        );
        self.stop_session();
        self.clear_saved_session();
        self.clear_transient_session_state();
        self.clear_chat_state();
        self.reset_room_ui();
        let was_secure = {
            let mut state = self.state.borrow_mut();
            state.role = Role::Guest;
            state.room_id.clear();
            state.nav_stack.clear();
            state.screen = SCREEN_HOME;
            let was_secure = state.secure_screen_active;
            state.secure_screen_active = false;
            was_secure
        };
        if was_secure {
            self.platform.set_secure_screen(false);
        }
        self.apply_status(ConnectionStatus::Idle);
        if let Some(ui) = self.ui() {
            ui.set_screen(SCREEN_HOME);
        }
    }

    fn create_room(&self) {
        let Some(ui) = self.ui() else { return };
        let name: String = ui.get_new_room_name().trim().chars().take(32).collect();
        if name.is_empty() {
            self.toast(tr!("Введите название комнаты", "Enter a room name"));
            return;
        }
        let port: u16 = match ui.get_new_room_port().trim().parse::<u16>() {
            Ok(port) if (1024..=65535).contains(&port) => port,
            _ => {
                self.toast(tr!(
                    "Порт должен быть числом от 1024 до 65535",
                    "Port must be a number from 1024 to 65535"
                ));
                return;
            }
        };
        self.stop_session();
        self.clear_saved_session();
        self.clear_transient_session_state();
        let psk_vec = platform::random_bytes(PSK_SIZE);
        let mut psk = [0u8; PSK_SIZE];
        psk.copy_from_slice(&psk_vec);
        let room_id = room_id_of_psk(&psk);
        // R09: привязка, адрес и QR публикуются только после HostReady.
        self.start_host_room(room_id, name, psk, port);
    }

    /// R09: запускает хост через единый цикл движка (AP → выбор адреса →
    /// bind с fallback порта → HostReady). До готовности не публикуем QR,
    /// адрес, порт и SavedSession — их построит обработчик HostReady.
    fn start_host_room(
        &self,
        room_id: String,
        name: String,
        psk: [u8; PSK_SIZE],
        preferred_port: u16,
    ) {
        if self.lifecycle.borrow().is_closed() {
            return;
        }
        let settings = self.settings_snapshot();
        let display_name: String = settings.device_name.chars().take(32).collect();
        let display_name = if display_name.trim().is_empty() {
            tr!("Хост", "Host").to_string()
        } else {
            display_name
        };
        self.clear_chat_state();
        self.load_room_messages(&room_id);
        let fingerprint: String = psk[..4].iter().map(|byte| format!("{byte:02x}")).collect();
        let local_initial = initial_of(&display_name);
        let adopted_movie = self.state.borrow().current_movie.clone();
        let adopted_media = adopted_movie.as_ref().map(media_info_of_movie);
        {
            let mut state = self.state.borrow_mut();
            state.room_id = room_id.clone();
            state.role = Role::Host;
            state.local_id = HOST_ID.to_string();
            state.device_name = display_name.clone();
            state.peer_id = None;
            state.peer_name = None;
            state.host_media = adopted_media.clone();
            state.sync_offset_ms = None;
            state.sync_playing = None;
            state.sync_samples = 0;
            state.connected = false;
            state.current_psk = Some(psk.to_vec());
            state.current_host_key = None;
        }
        if let Some(ui) = self.ui() {
            ui.set_room_name(name.into());
            ui.set_room_code("".into());
            ui.set_qr_image(Image::default());
            ui.set_room_fingerprint(fingerprint.into());
            ui.set_host_address("".into());
            ui.set_port(0);
            ui.set_is_host(true);
            ui.set_local_initial(local_initial.into());
            ui.set_peer_initial("?".into());
            ui.set_connected(false);
            ui.set_has_room(false);
            ui.set_peer_name("".into());
            ui.set_media_warning("".into());
            ui.set_show_code(false);
            if let Some(movie) = &adopted_movie {
                ui.set_has_media(true);
                ui.set_media_title(movie.name.clone().into());
                ui.set_local_media_title(movie.name.clone().into());
            } else {
                ui.set_has_media(false);
                ui.set_media_title("".into());
                ui.set_local_media_title("".into());
            }
            ui.set_diag_addresses_text(
                tr!("Сетевых интерфейсов: {}", "Network interfaces: {}", 0).into(),
            );
            ui.set_diag_offset_text(tr!("нет замеров", "no samples yet").into());
            ui.set_diag_samples_text("0".into());
        }
        // До HostReady показываем ожидание сети/привязки, а не готовую комнату.
        self.apply_status(ConnectionStatus::Connecting);
        // stop_session освободил плеер; если фильм уже выбран, загружаем его
        // заново, чтобы хост мог сразу запускать синхронизацию.
        if let Some(movie) = &adopted_movie {
            self.platform.player_load(&movie.path);
            self.state.borrow_mut().player_loaded = true;
            if let Some(ui) = self.ui() {
                ui.set_has_player_media(true);
                ui.set_local_media_title(movie.name.clone().into());
                ui.set_playing(false);
                ui.set_position_text("0:00".into());
                ui.set_duration_text("0:00".into());
            }
        }
        self.update_current_movie_ui();
        self.refresh_sync_label();
        let Some(_session) = self.lifecycle.borrow_mut().start_host(&room_id) else {
            return;
        };
        let cfg = HostConfig {
            room_id,
            psk,
            device_name: display_name,
            identity: self.identity.clone(),
            platform: self.platform.clone(),
            store: self.store.clone(),
            settings: self.settings.clone(),
            events: self.new_session_events(),
        };
        let handle = self.engine.start_host_auto(cfg, preferred_port);
        if let Some(media) = adopted_media {
            handle.set_media(Some(media));
        }
        self.state.borrow_mut().session = Some(handle);
    }

    fn join_room(&self) {
        let Some(ui) = self.ui() else { return };
        let raw_code = ui.get_join_code().trim().to_string();
        let host_override = ui.get_join_host().trim().to_string();
        let join_port_text = ui.get_join_port().trim().to_string();
        if raw_code.is_empty() {
            self.toast(tr!(
                "Вставьте код приглашения или отсканируйте QR-код",
                "Paste the invitation code or scan the QR code"
            ));
            return;
        }
        // Старые QR-коды Kotlin-приложения (v3/v4/v5) используют несовместимый
        // протокол и формат ключей. Сообщаем об этом явно, вместо ошибки/base64.
        if is_legacy_pairing_code(&raw_code) {
            self.toast(tr!(
                "Старый QR 2.4.x несовместим с 3.0: создайте комнату заново и отсканируйте новый код",
                "The old 2.4.x QR is incompatible with 3.0: create the room again and scan the new code"
            ));
            return;
        }
        let payload = if raw_code.starts_with("tc2|") {
            // Код приглашения уже содержит адрес и порт хоста: поля ручного
            // ввода (оставшиеся от прошлых попыток) на него не влияют.
            match PairingPayload::decode(&raw_code) {
                Ok(payload) => payload,
                Err(error) => {
                    self.toast(tr!("Некорректный код: {}", "Invalid code: {}", error));
                    return;
                }
            }
        } else {
            // Ручной ввод: PSK в hex (64 символа) или base64url + адрес/порт из полей.
            let psk_bytes = if raw_code.len() == 64
                && raw_code.chars().all(|c| c.is_ascii_hexdigit())
            {
                (0..64)
                    .step_by(2)
                    .filter_map(|index| u8::from_str_radix(&raw_code[index..index + 2], 16).ok())
                    .collect::<Vec<u8>>()
            } else if let Ok(bytes) = URL_SAFE_NO_PAD.decode(raw_code.as_bytes()) {
                bytes
            } else {
                self.toast(tr!(
                    "Код не распознан: ожидается tc2|…, PSK (hex) или base64url",
                    "Code not recognized: expected tc2|…, PSK (hex) or base64url"
                ));
                return;
            };
            let Ok(psk) = <[u8; PSK_SIZE]>::try_from(psk_bytes) else {
                self.toast(tr!(
                    "PSK должен быть длиной 32 байта",
                    "PSK must be 32 bytes long"
                ));
                return;
            };
            let join_port: u16 = match join_port_text.parse::<u16>() {
                Ok(port) if (1024..=65535).contains(&port) => port,
                _ => {
                    self.toast(tr!(
                        "Порт должен быть числом от 1024 до 65535",
                        "Port must be a number from 1024 to 65535"
                    ));
                    return;
                }
            };
            if !validate_manual_host(&host_override) {
                self.toast(tr!(
                    "Укажите корректный адрес хоста (IP или имя)",
                    "Enter a valid host address (IP or name)"
                ));
                return;
            }
            let mut payload = match PairingPayload::new(join_port, psk, tr!("Хост", "Host")) {
                Ok(payload) => payload,
                Err(error) => {
                    self.toast(tr!("Ошибка параметров: {}", "Parameters error: {}", error));
                    return;
                }
            };
            payload.host_address = Some(host_override.clone());
            payload
        };
        // Явно введённый адрес имеет приоритет: он позволяет подключиться,
        // если в QR-коде адреса нет или он устарел (например, хост сменил
        // сеть). При сканировании/сбросе поле адреса очищается, поэтому
        // старое значение не перебивает адрес из нового QR-кода.
        let host = if !host_override.is_empty() {
            if !validate_manual_host(&host_override) {
                self.toast(tr!("Некорректный адрес хоста", "Invalid host address"));
                return;
            }
            host_override
        } else {
            match payload.host_address.clone() {
                Some(address) if validate_manual_host(&address) => address,
                _ => {
                    self.toast(tr!(
                        "В коде нет адреса хоста — укажите его вручную",
                        "The code has no host address — enter it manually"
                    ));
                    return;
                }
            }
        };
        // NET-02: если в QR есть SSID/пароль точки хоста, гость сначала
        // подключается к этой Wi-Fi сети (движок), затем — обычный TCP.
        let wifi_credentials = match (&payload.wifi_ssid, &payload.wifi_password) {
            (Some(ssid), Some(passphrase)) => Some(WifiCredentials {
                ssid: ssid.clone(),
                passphrase: passphrase.clone(),
            }),
            _ => None,
        };
        self.start_guest_room(
            host,
            payload.port,
            payload.psk,
            payload.display_name.clone(),
            payload.host_signing_key.clone(),
            wifi_credentials,
        );
    }

    /// Запуск гостевой сессии из уже разобранных параметров приглашения
    /// (B04: отделено от чтения UI, чтобы контроллер тестировался без Slint).
    fn start_guest_room(
        &self,
        host: String,
        port: u16,
        psk: [u8; PSK_SIZE],
        host_name: String,
        host_signing_key: Option<Vec<u8>>,
        wifi_credentials: Option<WifiCredentials>,
    ) -> bool {
        if self.lifecycle.borrow().is_closed() {
            return false;
        }
        self.stop_session();
        self.clear_chat_state();
        self.reset_room_ui();
        let room_id = room_id_of_psk(&psk);
        {
            let mut state = self.state.borrow_mut();
            if state
                .pending_reply
                .as_ref()
                .is_some_and(|reply| reply.room_id != room_id)
            {
                state.pending_reply = None;
                state.pending_open_chat = false;
            }
        }
        // При повторном входе из недавних сохраняем прежнее название и
        // закреплённый ключ хоста, если новый код/ручной ввод его не содержит.
        let existing = self
            .state
            .borrow()
            .rooms
            .iter()
            .find(|room| room.id == room_id)
            .cloned();
        let existing_name = existing.as_ref().map(|room| room.name.clone());
        let pinned_host_key = host_signing_key.or_else(|| {
            existing
                .as_ref()
                .and_then(|room| room.host_signing_key.clone())
                .filter(|key| validate_public_key(key))
        });
        let now = self.now_millis();
        let room_name = existing_name.unwrap_or_else(|| tr!("Комната {}", "Room {}", host_name));
        let room = RoomSummary {
            id: room_id.clone(),
            name: room_name.clone(),
            role: Role::Guest,
            psk: Some(psk.to_vec()),
            last_connected_at_millis: now,
            host_address: Some(host.clone()),
            port,
            host_signing_key: pinned_host_key.clone(),
        };
        if let Ok(store) = self.store.lock() {
            let _ = store.upsert_room(&room);
        }
        self.refresh_rooms();
        self.load_room_messages(&room_id);
        let settings = self.settings_snapshot();
        let device_id = self.platform.device_id();
        let local_initial = initial_of(&settings.device_name);
        let saved_name = room_name.clone();
        let saved_host = host.clone();
        let saved_host_key = pinned_host_key.clone();
        {
            let mut state = self.state.borrow_mut();
            state.room_id = room_id.clone();
            state.role = Role::Guest;
            state.local_id = device_id.clone();
            state.device_name = settings.device_name.clone();
            state.peer_id = None;
            state.peer_name = None;
            state.host_media = None;
            state.sync_offset_ms = None;
            state.sync_playing = None;
            state.sync_samples = 0;
            state.connected = false;
            state.current_psk = Some(psk.to_vec());
            state.current_host_key = pinned_host_key.clone();
        }
        if let Some(ui) = self.ui() {
            ui.set_room_name(room_name.into());
            ui.set_room_code("".into());
            ui.set_room_fingerprint("".into());
            ui.set_host_address(host.clone().into());
            ui.set_port(port as i32);
            ui.set_qr_image(Image::default());
            ui.set_is_host(false);
            ui.set_local_initial(local_initial.into());
            ui.set_peer_initial("?".into());
            ui.set_connected(false);
            ui.set_has_room(true);
            ui.set_peer_name("".into());
            ui.set_media_title("".into());
            ui.set_media_warning("".into());
            ui.set_has_media(false);
            ui.set_show_code(false);
            ui.set_diag_addresses_text(
                tr!("Сетевых интерфейсов: 0", "Network interfaces: 0").into(),
            );
            ui.set_diag_offset_text(tr!("нет замеров", "no samples yet").into());
            ui.set_diag_samples_text("0".into());
        }
        self.apply_status(ConnectionStatus::Connecting);
        self.refresh_sync_label();
        let Some(_session) = self.lifecycle.borrow_mut().start_join(&room_id) else {
            return false;
        };
        let cfg = GuestConfig {
            room_id: room_id.clone(),
            psk,
            host_address: host,
            port,
            device_name: settings.device_name.clone(),
            device_id,
            identity: self.identity.clone(),
            pinned_host_key,
            platform: self.platform.clone(),
            store: self.store.clone(),
            settings: self.settings.clone(),
            events: self.new_session_events(),
            app_backgrounded: self.app_backgrounded.clone(),
        };
        let handle = self.engine.start_guest_with_wifi(cfg, wifi_credentials);
        self.state.borrow_mut().session = Some(handle);
        self.save_last_session(
            Role::Guest,
            &room_id,
            &saved_name,
            &psk,
            port,
            Some(saved_host),
            saved_host_key,
        );
        self.platform.set_foreground_service(
            true,
            tr!("TrainChat: подключение", "TrainChat: connecting"),
            &format!("{}:{}", host_name, port),
        );
        self.log(
            LogLevel::Info,
            &tr!(
                "гость: подключение к комнате через порт {}",
                "guest: connecting to room through port {}",
                port
            ),
        );
        if self.state.borrow().screen != SCREEN_JOIN {
            self.navigate(SCREEN_JOIN);
        }
        true
    }

    fn open_room(&self, id: &str) {
        let room = self
            .state
            .borrow()
            .rooms
            .iter()
            .find(|room| room.id == id)
            .cloned();
        let Some(room) = room else {
            self.toast(tr!("Комната не найдена", "Room not found"));
            return;
        };
        let Some(psk_vec) = room.psk.clone() else {
            self.toast(tr!("В комнате нет ключа", "The room has no key"));
            return;
        };
        let Ok(psk) = <[u8; PSK_SIZE]>::try_from(psk_vec) else {
            self.toast(tr!("Повреждённый ключ комнаты", "Corrupted room key"));
            return;
        };
        if room.role == Role::Host {
            self.stop_session();
            self.clear_chat_state();
            // R09: адрес/порт/QR появятся после HostReady (AP → bind).
            self.start_host_room(room.id.clone(), room.name.clone(), psk, room.port);
            self.navigate(SCREEN_CREATE);
        } else {
            let Some(host_address) = room.host_address.clone() else {
                self.toast(tr!(
                    "Неизвестен адрес хоста — подключитесь заново по коду",
                    "Host address is unknown — reconnect using the code"
                ));
                return;
            };
            if let Some(ui) = self.ui() {
                let psk_b64 = URL_SAFE_NO_PAD.encode(psk);
                let mut code = String::new();
                if let Ok(mut payload) = PairingPayload::new(room.port, psk, tr!("Хост", "Host"))
                {
                    payload.host_address = Some(host_address.clone());
                    payload.host_signing_key = room.host_signing_key.clone();
                    if let Ok(encoded) = payload.encode() {
                        code = encoded;
                    }
                }
                if code.is_empty() {
                    code = psk_b64;
                }
                ui.set_join_code(code.into());
                ui.set_join_host(host_address.into());
                ui.set_join_port(room.port.to_string().into());
            }
            self.join_room();
        }
    }

    // ── Сообщения ───────────────────────────────────────────────────────

    fn upsert_ui_message(&self, message: ChatMessage) {
        // CHAT-03: декодирование фото НИКОГДА не выполняется здесь (UI-поток):
        // отсутствующее превью ставит сообщение в очередь фонового потока.
        let needs_image = message.image.is_some() && !message.deleted;
        let mut state = self.state.borrow_mut();
        if needs_image
            && !state.images.contains(&message.id)
            && !state.images_in_flight.contains(&message.id)
            && !state
                .pending_image_decodes
                .iter()
                .any(|(_, id, _)| id == &message.id)
            && let Some(bytes) = &message.image
        {
            state.images_in_flight.push(message.id.clone());
            state.pending_image_decodes.push((
                message.sent_at_millis,
                message.id.clone(),
                bytes.clone(),
            ));
        }
        state.messages.insert(message.id.clone(), message.clone());
        let item = build_item(&mut state, &message, self.now_millis());
        let row = state.message_rows.get(&message.id).copied();
        let is_new = row.is_none();
        match row {
            Some(row) => self.messages_model.set_row_data(row, item),
            None => {
                let new_row = self.messages_model.row_count();
                self.messages_model.push(item);
                state.message_rows.insert(message.id.clone(), new_row);
            }
        }
        if is_new {
            state.scroll_pending = true;
            // CHAT-05: своё сообщение всегда возвращает ленту вниз.
            if message.is_mine {
                state.follow_bottom = true;
            }
        }
        // CHAT-05: у следующего сообщения дата-разделитель мог измениться.
        let successor_id = if is_new {
            state
                .messages
                .values()
                .filter(|other| {
                    other.id != message.id && other.sent_at_millis > message.sent_at_millis
                })
                .min_by_key(|other| other.sent_at_millis)
                .map(|other| other.id.clone())
        } else {
            None
        };
        drop(state);
        if let Some(successor_id) = successor_id {
            self.refresh_ui_message(&successor_id);
        }
        self.pump_image_decodes();
        self.update_chat_counters();
    }

    /// CHAT-03: запускает фоновый поток декодирования, если он свободен и
    /// очередь непуста. Один поток декодирует всё по порядку (новые — раньше,
    /// чтобы видимый низ истории заполнялся первым); UI-поток не участвует.
    /// Защита от image-bomb — внутри `make_small_preview` (`decode_limited`).
    fn pump_image_decodes(&self) {
        if self.preview_decode_active.swap(true, Ordering::SeqCst) {
            return;
        }
        let (seq, room_id, mut batch) = {
            let mut state = self.state.borrow_mut();
            if state.pending_image_decodes.is_empty() {
                self.preview_decode_active.store(false, Ordering::SeqCst);
                return;
            }
            let batch = std::mem::take(&mut state.pending_image_decodes);
            (state.image_decode_seq, state.room_id.clone(), batch)
        };
        batch.sort_by_key(|entry| std::cmp::Reverse(entry.0));
        let active = self.preview_decode_active.clone();
        std::thread::spawn(move || {
            for (_, id, bytes) in batch {
                // Декодирование — вне UI-потока; только превью (thumbnail).
                // `slint::Image` не `Send`, поэтому поток возвращает сырые
                // RGBA-байты, а картинку собирает UI-поток в apply.
                let decoded = decode_preview_rgba(&bytes);
                let result_id = id.clone();
                let result_room = room_id.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    with_app(|app| app.apply_image_preview(seq, &result_room, &result_id, decoded));
                });
            }
            active.store(false, Ordering::SeqCst);
            // Подхватить очередь, накопленную во время декодирования.
            let _ = slint::invoke_from_event_loop(|| {
                with_app(|app| app.pump_image_decodes());
            });
        });
    }

    /// CHAT-03: результат фонового декодирования одного превью.
    fn apply_image_preview(
        &self,
        seq: u64,
        room_id: &str,
        id: &str,
        decoded: Option<(u32, u32, Vec<u8>)>,
    ) {
        {
            let mut state = self.state.borrow_mut();
            if state.image_decode_seq != seq || state.room_id != room_id {
                return;
            }
            state.images_in_flight.retain(|entry| entry != id);
            if !state
                .messages
                .get(id)
                .is_some_and(|m| !m.deleted && m.image.is_some())
            {
                return;
            }
            if let Some((width, height, rgba)) = decoded {
                let bytes = rgba.len();
                let buffer =
                    SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(&rgba, width, height);
                state
                    .images
                    .insert(id.to_string(), Image::from_rgba8(buffer), bytes);
            }
        }
        self.refresh_ui_message(id);
    }

    fn refresh_ui_message(&self, id: &str) {
        let mut state = self.state.borrow_mut();
        let Some(message) = state.messages.get(id).cloned() else {
            return;
        };
        let item = build_item(&mut state, &message, self.now_millis());
        let Some(row) = state.message_rows.get(id).copied() else {
            return;
        };
        drop(state);
        self.messages_model.set_row_data(row, item);
        self.update_chat_counters();
    }

    fn set_local_message_status(&self, id: &str, status: MessageStatus) {
        let mut state = self.state.borrow_mut();
        let Some(message) = state.messages.get_mut(id) else {
            return;
        };
        if message.status == status {
            return;
        }
        message.status = status;
        let updated = message.clone();
        drop(state);
        if let Ok(store) = self.store.lock() {
            let _ = store.set_message_status(&updated.room_id, id, status);
        }
        self.upsert_ui_message(updated);
    }

    fn clear_composer(&self) {
        let mut state = self.state.borrow_mut();
        state.reply_to = None;
        state.editing_id = None;
        state.pending_image = None;
        state.last_typing_sent = None;
        state.selected_id = None;
        // Отправка/очистка композера отменяет ещё не завершившееся сжатие:
        // поздний результат не должен прикрепиться к следующему сообщению.
        state.image_request_seq = state.image_request_seq.wrapping_add(1);
        drop(state);
        if let Some(ui) = self.ui() {
            ui.set_composer_text("".into());
            ui.set_reply_preview("".into());
            ui.set_editing(false);
            ui.set_has_pending_image(false);
            ui.set_pending_image(Image::default());
            ui.set_selected_id("".into());
            ui.set_selected_mine(false);
            ui.set_selected_deleted(false);
            ui.set_selected_preview("".into());
        }
    }

    fn send_message_callback(&self) {
        let Some(ui) = self.ui() else { return };
        let text = ui.get_composer_text().trim().to_string();
        if text.chars().count() > MAX_MESSAGE_CHARS {
            self.toast(tr!(
                "Сообщение слишком длинное (максимум 4000 символов)",
                "Message is too long (maximum 4000 characters)"
            ));
            return;
        }
        let editing = self.state.borrow().editing_id.clone();
        if let Some(id) = editing {
            if text.is_empty() {
                self.toast(tr!("Текст сообщения пуст", "Message text is empty"));
                return;
            }
            self.edit_message(&id, &text);
            self.clear_composer();
            return;
        }
        let image = self.state.borrow_mut().pending_image.clone();
        if text.is_empty() && image.is_none() {
            return;
        }
        let reply_to = self.state.borrow().reply_to.clone();
        self.send_new_message(text, image, reply_to);
        self.clear_composer();
    }

    /// CHAT-04: повторная отправка уже существующего сообщения с сохранением
    /// его id и времени (как Kotlin `retryInSession`). Вызывающие обязаны
    /// проверить `failed_resend_allowed` по границе сессии.
    fn send_existing_message(&self, message: &ChatMessage) -> std::result::Result<bool, String> {
        let public_key = self.identity.public_key();
        // Актуальный local_id, а не сохранённый в сообщении: у гостя он
        // может смениться при reconnect, а подпись обязана идти от нас.
        let local_id = self.state.borrow().local_id.clone();
        let (chat, chunks) = engine::build_image_messages(
            &*self.identity,
            &local_id,
            &public_key,
            &message.id,
            &message.text,
            message.sent_at_millis,
            message.reply_to.as_deref(),
            message.image.as_deref(),
        )
        .map_err(|error| error.to_string())?;
        let mut ok = false;
        {
            let state = self.state.borrow();
            if state.connected
                && let Some(session) = &state.session
            {
                ok = session.send(chat);
                if ok {
                    for chunk in chunks {
                        if !session.send(chunk) {
                            ok = false;
                            break;
                        }
                    }
                }
            }
        }
        self.set_local_message_status(
            &message.id,
            if ok {
                MessageStatus::Sent
            } else {
                MessageStatus::Failed
            },
        );
        Ok(ok)
    }

    /// CHAT-04: ручная повторная отправка `Failed`-сообщения по тапу.
    /// Сообщения прошлой сессии (раньше границы) не досылаются.
    fn retry_message(&self, id: &str) {
        let (message, boundary, connected) = {
            let state = self.state.borrow();
            (
                state.messages.get(id).cloned(),
                state.chat_session_boundary,
                state.connected,
            )
        };
        let Some(message) = message else { return };
        if !message.is_mine || message.deleted || message.status != MessageStatus::Failed {
            return;
        }
        if !failed_resend_allowed(message.sent_at_millis, boundary) {
            self.toast(tr!(
                "Сообщение из прошлой сессии не будет отправлено новому собеседнику",
                "A message from a previous session will not be sent to a new peer"
            ));
            return;
        }
        if !connected {
            self.toast(tr!(
                "Нет соединения — сообщение не отправлено",
                "No connection — message not sent"
            ));
            return;
        }
        match self.send_existing_message(&message) {
            Ok(true) => {}
            Ok(false) => self.toast(tr!(
                "Нет соединения — сообщение не отправлено",
                "No connection — message not sent"
            )),
            Err(error) => self.toast(tr!(
                "Не удалось подписать сообщение: {}",
                "Could not sign the message: {}",
                error
            )),
        }
    }

    /// CHAT-04: после (пере)подключения досылаем только `Failed` текущей
    /// сессии — раньше границы не уходят новому собеседнику (Kotlin
    /// `retryFailed(sinceMillis)`).
    fn retry_failed_messages(&self) {
        let candidates: Vec<ChatMessage> = {
            let state = self.state.borrow();
            if !state.connected {
                return;
            }
            let mut candidates: Vec<ChatMessage> = state
                .messages
                .values()
                .filter(|message| {
                    message.is_mine
                        && !message.deleted
                        && message.status == MessageStatus::Failed
                        && failed_resend_allowed(
                            message.sent_at_millis,
                            state.chat_session_boundary,
                        )
                })
                .cloned()
                .collect();
            candidates.sort_by_key(|message| message.sent_at_millis);
            candidates
        };
        for message in candidates {
            if !self.state.borrow().connected {
                return;
            }
            let _ = self.send_existing_message(&message);
        }
    }

    /// Возвращает true, если сообщение удалось поставить в очередь отправки.
    fn send_new_message(
        &self,
        text: String,
        image: Option<Vec<u8>>,
        reply_to: Option<String>,
    ) -> bool {
        let id = format!("m-{}", platform::random_hex(10));
        self.send_new_message_with_id(id, text, image, reply_to)
    }

    /// R07: отправка сообщения с заданным ID. Ответ из уведомления использует
    /// исходный (детерминированный от действия) ID, чтобы повтор после сбоя
    /// между постановкой в очередь, отправкой и подтверждением не создавал дубль.
    fn send_new_message_with_id(
        &self,
        id: String,
        text: String,
        image: Option<Vec<u8>>,
        reply_to: Option<String>,
    ) -> bool {
        if text.chars().count() > MAX_MESSAGE_CHARS {
            self.toast(tr!(
                "Сообщение слишком длинное (максимум 4000 символов)",
                "Message is too long (maximum 4000 characters)"
            ));
            return false;
        }
        let (room_id, local_id, device_name, role) = {
            let state = self.state.borrow();
            (
                state.room_id.clone(),
                state.local_id.clone(),
                state.device_name.clone(),
                state.role,
            )
        };
        if room_id.is_empty() || local_id.is_empty() {
            self.toast(tr!(
                "Сначала создайте комнату или подключитесь",
                "Create a room or connect first"
            ));
            return false;
        }
        let now = self.now_millis();
        let public_key = self.identity.public_key();
        let mut message = ChatMessage::new_text(&id, &room_id, text.clone(), now, true);
        message.status = MessageStatus::Sending;
        message.reply_to = reply_to.clone();
        message.image = image.clone();
        message.sender_id = Some(local_id.clone());
        message.sender_name = Some(device_name.clone());
        message.sender_key = Some(public_key.clone());
        // R06: сохраняем сообщение (текст + вложение) до UI и отправки.
        // При ошибке записи/COMMIT не показываем сообщение и не отправляем:
        // иначе UI обещал бы сохранение, которого нет в БД.
        let save_error = match self.store.lock() {
            Ok(store) => store.upsert_message(&message).err(),
            Err(_) => Some(trainchat_core::Error::invalid("хранилище недоступно")),
        };
        if let Some(error) = save_error {
            self.log(
                LogLevel::Warn,
                &tr!(
                    "чат: не удалось сохранить сообщение ({})",
                    "chat: failed to save message ({})",
                    safe_error_code(&error)
                ),
            );
            self.toast(tr!(
                "Не удалось сохранить сообщение: {}",
                "Could not save the message: {}",
                error
            ));
            return false;
        }
        self.upsert_ui_message(message.clone());

        let ok = match self.send_existing_message(&message) {
            Ok(ok) => ok,
            Err(error) => {
                self.set_local_message_status(&id, MessageStatus::Failed);
                self.toast(tr!(
                    "Не удалось подписать сообщение: {}",
                    "Could not sign the message: {}",
                    error
                ));
                return false;
            }
        };
        if !ok {
            self.toast(tr!(
                "Нет соединения — сообщение не отправлено",
                "No connection — message not sent"
            ));
        }
        let _ = role;
        self.log(
            if ok { LogLevel::Info } else { LogLevel::Warn },
            &tr!(
                "чат: сообщение {} ({} символов{})",
                "chat: message {} ({} chars{})",
                if ok {
                    tr!("отправлено", "sent")
                } else {
                    tr!("не отправлено", "not sent")
                },
                text.chars().count(),
                if image.is_some() {
                    tr!(", с фото", ", with photo")
                } else {
                    ""
                }
            ),
        );
        ok
    }

    fn edit_message(&self, id: &str, text: &str) {
        if text.chars().count() > MAX_MESSAGE_CHARS {
            self.toast(tr!(
                "Сообщение слишком длинное (максимум 4000 символов)",
                "Message is too long (maximum 4000 characters)"
            ));
            return;
        }
        let (local_id, room_id) = {
            let state = self.state.borrow();
            (state.local_id.clone(), state.room_id.clone())
        };
        let target = self.state.borrow().messages.get(id).cloned();
        let Some(target) = target else { return };
        if !target.is_mine || target.deleted || target.is_system {
            self.toast(tr!(
                "Можно изменить только своё сообщение",
                "You can only edit your own message"
            ));
            return;
        }
        let public_key = self.identity.public_key();
        let payload = signing::edit_payload(id, text, Some(&local_id));
        let signature = match signing::sign(&*self.identity, &payload) {
            Ok(signature) => signature,
            Err(error) => {
                self.toast(tr!("Ошибка подписи: {}", "Signature error: {}", error));
                return;
            }
        };
        let message = Message::ChatEdit {
            id: id.to_string(),
            text: text.to_string(),
            sender_id: Some(local_id.clone()),
            sender_key: Some(Bytes(public_key)),
            signature: Some(signature),
        };
        let sent = self
            .state
            .borrow()
            .session
            .as_ref()
            .map(|session| session.send(message))
            .unwrap_or(false);
        if !sent {
            self.toast(tr!(
                "Нет соединения — правка не отправлена",
                "No connection — edit not sent"
            ));
            return;
        }
        let at = self.now_millis();
        if let Ok(store) = self.store.lock() {
            let _ = store.edit_message(&self.state.borrow().room_id, id, text, at);
        }
        {
            let mut state = self.state.borrow_mut();
            if let Some(target) = state.messages.get_mut(id) {
                target.text = text.to_string();
                target.edited_at_millis = Some(at);
            }
            let _ = &state.room_id;
            let _ = &room_id;
        }
        self.refresh_ui_message(id);
        self.log(
            LogLevel::Info,
            tr!("чат: сообщение изменено", "chat: message edited"),
        );
    }

    fn delete_message(&self, id: &str) {
        let local_id = self.state.borrow().local_id.clone();
        let target = self.state.borrow().messages.get(id).cloned();
        let Some(target) = target else { return };
        if !target.is_mine || target.is_system {
            self.toast(tr!(
                "Можно удалить только своё сообщение",
                "You can only delete your own message"
            ));
            return;
        }
        let public_key = self.identity.public_key();
        let payload = signing::delete_payload(id, Some(&local_id));
        let signature = match signing::sign(&*self.identity, &payload) {
            Ok(signature) => signature,
            Err(error) => {
                self.toast(tr!("Ошибка подписи: {}", "Signature error: {}", error));
                return;
            }
        };
        let message = Message::ChatDelete {
            id: id.to_string(),
            sender_id: Some(local_id),
            sender_key: Some(Bytes(public_key)),
            signature: Some(signature),
        };
        let sent = self
            .state
            .borrow()
            .session
            .as_ref()
            .map(|session| session.send(message))
            .unwrap_or(false);
        if let Ok(store) = self.store.lock() {
            let _ = store.delete_message(&self.state.borrow().room_id, id);
        }
        {
            let mut state = self.state.borrow_mut();
            state.images.remove(id);
            if let Some(target) = state.messages.get_mut(id) {
                target.deleted = true;
                target.text.clear();
                target.image = None;
                target.reactions.clear();
            }
            if state.selected_id.as_deref() == Some(id) {
                state.selected_id = None;
            }
        }
        self.refresh_ui_message(id);
        if let Some(ui) = self.ui() {
            ui.set_selected_id("".into());
            ui.set_selected_mine(false);
            ui.set_selected_deleted(false);
            ui.set_selected_preview("".into());
        }
        if !sent {
            self.toast(tr!(
                "Сообщение удалено локально (нет соединения)",
                "Message deleted locally (no connection)"
            ));
        }
        self.log(
            LogLevel::Info,
            tr!("чат: сообщение удалено", "chat: message deleted"),
        );
    }

    fn react(&self, id: &str, emoji: &str) {
        let local_id = self.state.borrow().local_id.clone();
        let already_reacted = self
            .state
            .borrow()
            .my_reactions
            .get(id)
            .is_some_and(|emojis| emojis.iter().any(|value| value == emoji));
        if already_reacted {
            self.unreact(id, emoji);
            return;
        }
        let target = self.state.borrow().messages.get(id).cloned();
        let Some(target) = target else { return };
        if target.deleted || target.is_system {
            return;
        }
        let public_key = self.identity.public_key();
        let payload = signing::reaction_payload(id, emoji, Some(&local_id));
        let signature = match signing::sign(&*self.identity, &payload) {
            Ok(signature) => signature,
            Err(error) => {
                self.toast(tr!("Ошибка подписи: {}", "Signature error: {}", error));
                return;
            }
        };
        let message = Message::Reaction {
            message_id: id.to_string(),
            emoji: emoji.to_string(),
            sender_id: Some(local_id.clone()),
            sender_name: None,
            sender_key: Some(Bytes(public_key)),
            signature: Some(signature),
        };
        let sent = self
            .state
            .borrow()
            .session
            .as_ref()
            .map(|session| session.send(message))
            .unwrap_or(false);
        if !sent {
            self.toast(tr!(
                "Нет соединения — реакция не отправлена",
                "No connection — reaction not sent"
            ));
            return;
        }
        if let Ok(store) = self.store.lock() {
            let _ = store.set_reaction(&self.state.borrow().room_id, id, emoji, &local_id, true);
        }
        {
            let mut state = self.state.borrow_mut();
            if let Some(target) = state.messages.get_mut(id) {
                *target.reactions.entry(emoji.to_string()).or_insert(0) += 1;
            }
            state
                .my_reactions
                .entry(id.to_string())
                .or_default()
                .push(emoji.to_string());
        }
        self.refresh_ui_message(id);
    }

    /// Снимает только свою реакцию (повторный тап по тому же эмодзи в UI).
    fn unreact(&self, id: &str, emoji: &str) {
        let local_id = self.state.borrow().local_id.clone();
        let payload = signing::reaction_remove_payload(id, emoji);
        let signature = match signing::sign(&*self.identity, &payload) {
            Ok(signature) => signature,
            Err(error) => {
                self.toast(tr!("Ошибка подписи: {}", "Signature error: {}", error));
                return;
            }
        };
        let message = Message::ReactionRemove {
            message_id: id.to_string(),
            emoji: emoji.to_string(),
            sender_id: Some(local_id.clone()),
            sender_name: None,
            sender_key: Some(Bytes(self.identity.public_key())),
            signature: Some(signature),
        };
        let sent = self
            .state
            .borrow()
            .session
            .as_ref()
            .map(|session| session.send(message))
            .unwrap_or(false);
        if !sent {
            self.toast(tr!(
                "Нет соединения — реакция не снята",
                "No connection — reaction not removed"
            ));
            return;
        }
        if let Ok(store) = self.store.lock() {
            let _ = store.set_reaction(&self.state.borrow().room_id, id, emoji, &local_id, false);
        }
        {
            let mut state = self.state.borrow_mut();
            let mut clear = false;
            if let Some(target) = state.messages.get_mut(id)
                && let Some(count) = target.reactions.get_mut(emoji)
            {
                *count = count.saturating_sub(1);
                clear = *count == 0;
            }
            if clear && let Some(target) = state.messages.get_mut(id) {
                target.reactions.remove(emoji);
            }
            if let Some(emojis) = state.my_reactions.get_mut(id) {
                emojis.retain(|value| value != emoji);
            }
        }
        self.refresh_ui_message(id);
    }

    fn mark_read(&self) {
        let (screen, local_id, peer_id, role) = {
            let state = self.state.borrow();
            (
                state.screen,
                state.local_id.clone(),
                state.peer_id.clone(),
                state.role,
            )
        };
        if screen != SCREEN_CHAT {
            return;
        }
        let ids: Vec<String> = {
            let state = self.state.borrow();
            state
                .messages
                .values()
                .filter(|message| {
                    !message.is_mine
                        && !message.is_system
                        && !message.deleted
                        && message.status != MessageStatus::Read
                })
                .map(|message| message.id.clone())
                .collect()
        };
        if ids.is_empty() {
            return;
        }
        let _ = role;
        let mut changed = Vec::new();
        {
            let mut state = self.state.borrow_mut();
            for id in &ids {
                if let Some(message) = state.messages.get_mut(id)
                    && message.status != MessageStatus::Read
                {
                    message.status = MessageStatus::Read;
                    changed.push(id.clone());
                }
            }
        }
        for id in &changed {
            self.refresh_ui_message(id);
        }
        if let Ok(store) = self.store.lock() {
            let _ = store.set_messages_status(
                &self.state.borrow().room_id,
                &changed,
                MessageStatus::Read,
            );
        }
        if let Some(peer_id) = peer_id {
            let public_key = self.identity.public_key();
            let payload = signing::ack_payload(&changed, true, Some(&local_id), Some(&peer_id));
            if let Ok(signature) = signing::sign(&*self.identity, &payload) {
                let message = Message::ChatAck {
                    ids: changed,
                    read: true,
                    sender_id: Some(local_id),
                    sender_key: Some(Bytes(public_key)),
                    to: Some(peer_id),
                    signature: Some(signature),
                };
                if let Some(session) = &self.state.borrow().session {
                    session.send(message);
                }
            }
        }
    }

    fn composer_changed(&self, text: &str) {
        let now = Instant::now();
        let should_send = {
            let mut state = self.state.borrow_mut();
            let due = state
                .last_typing_sent
                .map(|last| now.duration_since(last) > Duration::from_millis(1800))
                .unwrap_or(true);
            if !text.trim().is_empty() && due {
                state.last_typing_sent = Some(now);
                true
            } else {
                false
            }
        };
        if should_send {
            self.send_typing(true);
        }
        if text.trim().is_empty() {
            self.send_typing(false);
        }
    }

    fn send_typing(&self, active: bool) {
        let (local_id, device_name, peer_id) = {
            let state = self.state.borrow();
            (
                state.local_id.clone(),
                state.device_name.clone(),
                state.peer_id.clone(),
            )
        };
        if peer_id.is_none() {
            return;
        }
        let message = Message::Typing {
            active,
            sender_id: Some(local_id),
            sender_name: Some(device_name),
        };
        if let Some(session) = &self.state.borrow().session {
            session.send(message);
        }
    }

    fn select_message(&self, id: &str) {
        let message = self.state.borrow().messages.get(id).cloned();
        let Some(message) = message else { return };
        if message.is_system {
            return;
        }
        let preview: String = if message.deleted || message.text.trim().is_empty() {
            String::new()
        } else {
            message.text.chars().take(90).collect()
        };
        self.state.borrow_mut().selected_id = Some(id.to_string());
        if let Some(ui) = self.ui() {
            ui.set_selected_id(id.into());
            ui.set_selected_mine(message.is_mine);
            ui.set_selected_deleted(message.deleted);
            ui.set_selected_has_image(message.image.is_some());
            ui.set_selected_failed(message.status == MessageStatus::Failed);
            ui.set_selected_preview(preview.into());
        }
    }

    fn clear_selection(&self) {
        self.state.borrow_mut().selected_id = None;
        if let Some(ui) = self.ui() {
            ui.set_selected_id("".into());
            ui.set_selected_mine(false);
            ui.set_selected_deleted(false);
            ui.set_selected_has_image(false);
            ui.set_selected_failed(false);
            ui.set_selected_preview("".into());
        }
    }

    fn copy_selected(&self) {
        let id = self.state.borrow().selected_id.clone();
        let Some(id) = id else { return };
        let text = self
            .state
            .borrow()
            .messages
            .get(&id)
            .map(|message| message.text.clone())
            .unwrap_or_default();
        if text.is_empty() {
            return;
        }
        self.platform.copy_sensitive_text(&text);
        self.toast(tr!("Текст скопирован", "Text copied"));
    }

    fn send_greeting(&self) {
        self.send_new_message(tr!("Привет!", "Hello!").into(), None, None);
    }

    fn retry_selected(&self) {
        let selected = self.state.borrow().selected_id.clone();
        let Some(id) = selected else { return };
        self.retry_message(&id);
    }

    fn reply_selected(&self) {
        let selected = self.state.borrow().selected_id.clone();
        let Some(id) = selected else { return };
        let message = self.state.borrow().messages.get(&id).cloned();
        let Some(message) = message else { return };
        let preview: String = if message.deleted {
            tr!("Сообщение удалено", "Message deleted").into()
        } else if message.text.is_empty() {
            tr!("Фото", "Photo").into()
        } else {
            message.text.chars().take(80).collect()
        };
        {
            let mut state = self.state.borrow_mut();
            state.reply_to = Some(id.clone());
            state.editing_id = None;
            state.selected_id = None;
        }
        if let Some(ui) = self.ui() {
            ui.set_reply_preview(preview.into());
            ui.set_editing(false);
            ui.set_composer_text("".into());
            ui.set_selected_id("".into());
            ui.set_selected_mine(false);
            ui.set_selected_deleted(false);
            ui.set_selected_preview("".into());
        }
    }

    fn edit_selected(&self) {
        let selected = self.state.borrow().selected_id.clone();
        let Some(id) = selected else { return };
        let message = self.state.borrow().messages.get(&id).cloned();
        let Some(message) = message else { return };
        if !message.is_mine || message.deleted || message.is_system {
            self.toast(tr!(
                "Можно изменить только своё сообщение",
                "You can only edit your own message"
            ));
            return;
        }
        let preview: String = message.text.chars().take(80).collect();
        {
            let mut state = self.state.borrow_mut();
            state.editing_id = Some(id.clone());
            state.reply_to = None;
            state.selected_id = None;
        }
        if let Some(ui) = self.ui() {
            ui.set_reply_preview(preview.into());
            ui.set_editing(true);
            ui.set_composer_text(message.text.clone().into());
            ui.set_selected_id("".into());
            ui.set_selected_mine(false);
            ui.set_selected_deleted(false);
            ui.set_selected_preview("".into());
        }
    }

    fn delete_selected(&self) {
        let selected = self.state.borrow().selected_id.clone();
        if let Some(id) = selected {
            self.delete_message(&id);
        }
    }

    fn react_selected(&self, emoji: &str) {
        let selected = self.state.borrow().selected_id.clone();
        if let Some(id) = selected {
            self.react(&id, emoji);
        }
    }

    fn cancel_composer_mode(&self) {
        {
            let mut state = self.state.borrow_mut();
            state.reply_to = None;
            state.editing_id = None;
        }
        if let Some(ui) = self.ui() {
            ui.set_reply_preview("".into());
            ui.set_editing(false);
            ui.set_composer_text("".into());
        }
    }

    // ── Медиатека и плеер ───────────────────────────────────────────────

    fn pick_movie(&self) {
        if !self.platform.pick_video() {
            self.log(
                LogLevel::Info,
                tr!("выбор видео отменён", "video selection cancelled"),
            );
        }
    }

    fn handle_video_picked(&self, picked: PickedVideo) {
        let movie = {
            let Ok(store) = self.store.lock() else {
                return;
            };
            // Повторный SAF-выбор того же файла не должен создавать дубликат
            // (MEDIA-02): сначала ищем запись по пути, затем по имени+размеру+длительности.
            let existing = store.movies().ok().and_then(|movies| {
                movies.into_iter().find(|movie| {
                    movie.path == picked.path
                        || (picked.size_bytes.is_some()
                            && movie.name == picked.name
                            && movie.size_bytes == picked.size_bytes
                            && movie.duration_ms == picked.duration_ms)
                })
            });
            if let Some(movie) = existing {
                self.log(
                    LogLevel::Info,
                    tr!(
                        "медиатека: фильм уже добавлен",
                        "library: movie already added"
                    ),
                );
                movie
            } else {
                let movie = Movie {
                    id: format!("mv-{}", platform::random_hex(6)),
                    name: picked.name,
                    path: picked.path,
                    size_bytes: picked.size_bytes,
                    duration_ms: picked.duration_ms,
                    sha256: None,
                    added_at_millis: self.now_millis(),
                    last_played_at_millis: None,
                    played: false,
                };
                if let Err(error) = store.upsert_movie(&movie) {
                    self.toast(tr!(
                        "Не удалось сохранить фильм: {}",
                        "Could not save the movie: {}",
                        error
                    ));
                    return;
                }
                self.log(
                    LogLevel::Info,
                    tr!("медиатека: фильм добавлен", "library: movie added"),
                );
                movie
            }
            // Mutex должен быть освобождён: select_movie_internal тоже блокирует store.
        };
        self.select_movie_internal(&movie, true);
    }

    /// Запускает фоновое сканирование медиатеки (MEDIA-01). Блокирующий
    /// JNI-запрос выполняется в отдельном потоке (как hotspot в движке),
    /// результат возвращается в UI через очередь платформенных событий —
    /// Slint-цикл не блокируется. Повторный запуск во время скана игнорируется.
    fn start_media_scan(&self, manual: bool) {
        if self.media_scan_in_flight.swap(true, Ordering::SeqCst) {
            if manual {
                self.toast(tr!(
                    "Сканирование уже выполняется",
                    "A scan is already running"
                ));
            }
            return;
        }
        let request_id = self.media_scan_sequence.fetch_add(1, Ordering::SeqCst) + 1;
        self.media_scan_active.store(request_id, Ordering::SeqCst);
        if let Some(ui) = self.ui() {
            ui.set_library_scanning(true);
        }
        let platform = self.platform.clone();
        let spawned = std::thread::Builder::new()
            .name("media-scan".into())
            .spawn(move || {
                let result = platform.scan_media_store();
                // R19.2: состояние сканирования снимает UI при принятии
                // результата (handle_media_scan_completed), а не фоновый поток:
                // иначе новый скан мог стартовать до обработки старого события.
                platform.push_event(PlatformEvent::MediaScanCompleted {
                    request_id,
                    manual,
                    result,
                });
            });
        if let Err(error) = spawned {
            self.media_scan_active.store(0, Ordering::SeqCst);
            self.media_scan_in_flight.store(false, Ordering::SeqCst);
            if let Some(ui) = self.ui() {
                ui.set_library_scanning(false);
            }
            self.log(
                LogLevel::Warn,
                &tr!(
                    "медиатека: не удалось запустить сканирование ({})",
                    "library: could not start media scan ({})",
                    safe_error_code(&error)
                ),
            );
            if manual {
                self.toast(tr!(
                    "Не удалось запустить сканирование медиатеки",
                    "Could not start the media library scan"
                ));
            }
        }
    }

    fn handle_media_scan_completed(
        &self,
        request_id: u64,
        manual: bool,
        result: std::result::Result<platform::MediaScanResult, MediaScanFailure>,
    ) {
        // R19.2: запоздалый результат прежнего запуска не применяется и не
        // снимает состояние более нового скана.
        if request_id == 0 || self.media_scan_active.load(Ordering::SeqCst) != request_id {
            self.log(
                LogLevel::Info,
                tr!(
                    "медиатека: устаревший результат сканирования проигнорирован",
                    "library: stale scan result ignored"
                ),
            );
            return;
        }
        self.media_scan_active.store(0, Ordering::SeqCst);
        self.media_scan_in_flight.store(false, Ordering::SeqCst);
        if let Some(ui) = self.ui() {
            ui.set_library_scanning(false);
        }
        let scan = match result {
            Ok(scan) => scan,
            Err(MediaScanFailure::AccessDenied) => {
                // Java-мост уже показал системный запрос разрешения: этот
                // скан пуст, следующий (открытие библиотеки/кнопка) подхватит.
                self.log(
                    LogLevel::Warn,
                    tr!(
                        "медиатека: нет доступа к видео (разрешение запрошено)",
                        "library: no access to videos (permission requested)"
                    ),
                );
                self.toast(tr!(
                    "Нет доступа к видео на устройстве. Разрешите доступ к фото и видео — сканирование повторится при следующем открытии библиотеки.",
                    "No access to videos on this device. Allow access to photos and videos — the scan will run again when you reopen the library."
                ));
                return;
            }
            Err(MediaScanFailure::Unsupported) => {
                self.log(
                    LogLevel::Info,
                    tr!(
                        "медиатека: автосканирование недоступно на этой платформе",
                        "library: automatic scanning is not available on this platform"
                    ),
                );
                if manual {
                    self.toast(tr!(
                        "Автопоиск видео недоступен на этой платформе — добавляйте фильмы вручную кнопкой «плюс».",
                        "Automatic video search is not available on this platform — add movies manually with the plus button."
                    ));
                }
                return;
            }
            Err(MediaScanFailure::Failed(error)) => {
                self.log(
                    LogLevel::Warn,
                    &tr!(
                        "медиатека: сканирование не удалось ({})",
                        "library: scan failed ({})",
                        safe_error_code(&error)
                    ),
                );
                self.toast(tr!(
                    "Не удалось просканировать медиатеку: {}",
                    "Could not scan the media library: {}",
                    error
                ));
                return;
            }
        };
        let (added, removed) = {
            let Ok(store) = self.store.lock() else {
                return;
            };
            let existing = store.movies().unwrap_or_default();
            let plan = plan_media_scan(&existing, &scan.videos, scan.access, scan.complete);
            let mut added = 0usize;
            let mut removed = 0usize;
            for picked in &plan.add {
                let movie = Movie {
                    id: format!("mv-{}", platform::random_hex(6)),
                    name: picked.name.clone(),
                    path: picked.path.clone(),
                    size_bytes: picked.size_bytes,
                    duration_ms: picked.duration_ms,
                    sha256: None,
                    added_at_millis: self.now_millis(),
                    last_played_at_millis: None,
                    played: false,
                };
                match store.upsert_movie(&movie) {
                    Ok(()) => added += 1,
                    Err(error) => self.log(
                        LogLevel::Warn,
                        &tr!(
                            "медиатека: не удалось сохранить фильм ({})",
                            "library: could not save movie ({})",
                            safe_error_code(&error)
                        ),
                    ),
                }
            }
            for id in &plan.remove_ids {
                match store.delete_movie(id) {
                    Ok(()) => removed += 1,
                    Err(error) => self.log(
                        LogLevel::Warn,
                        &tr!(
                            "медиатека: не удалось удалить исчезнувший фильм ({})",
                            "library: could not remove missing movie ({})",
                            safe_error_code(&error)
                        ),
                    ),
                }
            }
            (added, removed)
        };
        self.refresh_movies();
        // MEDIA-07: медиатека могла пополниться уже после получения
        // host_media — повторяем автоподбор/сверку по свежему списку.
        {
            let (is_guest, host_media) = {
                let state = self.state.borrow();
                (state.role == Role::Guest, state.host_media.clone())
            };
            if is_guest && let Some(host_media) = host_media {
                self.handle_media_changed(Some(host_media), true);
            }
        }
        self.log(
            LogLevel::Info,
            &tr!(
                "медиатека: скан готов — найдено {}, добавлено {}, удалено {}",
                "library: scan complete — found {}, added {}, removed {}",
                scan.videos.len(),
                added,
                removed
            ),
        );
        match scan.access {
            // Частичный доступ (Android 14) — предупреждаем всегда, иначе
            // пользователь не поймёт, почему видны не все видео.
            MediaAccess::Partial => self.toast(tr!(
                "Доступ к медиа частичный: в библиотеку попали только выбранные видео. Чтобы видеть все файлы, разрешите доступ ко всем фото и видео в настройках Android.",
                "Media access is partial: only the selected videos were added to the library. To see all files, allow access to all photos and videos in the Android settings."
            )),
            _ if manual => self.toast(tr!(
                "Сканирование завершено: найдено {} видео",
                "Scan complete: {} videos found",
                scan.videos.len()
            )),
            _ => {}
        }
    }

    fn select_movie_by_id(&self, id: &str) {
        let movie = self
            .state
            .borrow()
            .movies
            .iter()
            .find(|movie| movie.id == id)
            .cloned();
        let Some(movie) = movie else {
            self.toast(tr!("Фильм не найден", "Movie not found"));
            return;
        };
        self.select_movie_internal(&movie, true);
        if self.state.borrow().player_loaded {
            self.navigate(SCREEN_PLAYER);
        }
    }

    fn select_movie_internal(&self, movie: &Movie, manual: bool) {
        let info = media_info_of_movie(movie);
        let (role, has_session) = {
            let state = self.state.borrow();
            (state.role, state.session.is_some())
        };
        let is_host = role == Role::Host;
        self.state.borrow_mut().media_warning = None;
        // Уходящий фильм вне комнаты сохраняем для resume (MEDIA-05).
        let previous_movie = self.state.borrow().current_movie.clone();
        if !has_session
            && let Some(previous) = &previous_movie
            && previous.id != movie.id
            && self.state.borrow().player_loaded
        {
            self.save_resume_position(
                previous,
                self.platform.player_position_ms(),
                self.platform.player_duration_ms(),
            );
        }
        // Вне комнаты новый фильм стартует с сохранённой позиции: применяет
        // tick, когда станет известна длительность (Android READY).
        let pending_resume_ms = if !has_session {
            let saved = self.saved_resume_position(movie);
            resume_position_restorable(saved, movie.duration_ms.unwrap_or(0)).then_some(saved)
        } else {
            None
        };
        self.platform.player_load(&movie.path);
        {
            let mut state = self.state.borrow_mut();
            state.player_loaded = true;
            // Новый ExoPlayer создаётся асинхронно и скрывает PlayerView.
            // Заставляем tick заново применить границы, иначе при смене
            // фильма прямо на экране плеера остаётся чёрный экран.
            state.bounds_visible = false;
            state.applied_bounds = (0.0, 0.0, 0.0, 0.0);
            state.pending_resume_ms = pending_resume_ms;
            state.ended_restart_handled = false;
            state.controls_shown_at = Some(Instant::now());
            state.last_resume_save_at = None;
            state.current_movie = Some(movie.clone());
            state.local_movie_id = Some(movie.id.clone());
            if manual {
                state.movie_manually_selected = true;
            }
            if is_host && has_session {
                state.host_media = Some(info.clone());
            }
        }
        if let Some(ui) = self.ui() {
            ui.set_has_player_media(true);
            ui.set_local_media_title(movie.name.clone().into());
            ui.set_playing(false);
            ui.set_position_s(0.0);
            ui.set_duration_s(0.0);
            ui.set_position_text("0:00".into());
            ui.set_duration_text("0:00".into());
            ui.set_player_controls_visible(true);
        }
        let mut updated = movie.clone();
        updated.last_played_at_millis = Some(self.now_millis());
        updated.played = true;
        if let Ok(store) = self.store.lock() {
            let _ = store.upsert_movie(&updated);
        }
        if is_host {
            if has_session {
                if let Some(ui) = self.ui() {
                    ui.set_has_media(true);
                    ui.set_media_title(movie.name.clone().into());
                    ui.set_media_warning("".into());
                }
                let state = self.state.borrow();
                if let Some(session) = &state.session {
                    session.set_media(Some(info.clone()));
                    if session.connected() {
                        session.send(Message::MediaUpdate {
                            media: Some(info.clone()),
                        });
                        session.send(build_anchor_message(&self.platform));
                    }
                }
            } else if let Some(ui) = self.ui() {
                ui.set_media_warning("".into());
            }
        } else {
            let host_media = self.state.borrow().host_media.clone();
            let warning = if has_session {
                match host_media {
                    Some(host_media) => {
                        if host_media.same_as(&info) {
                            None
                        } else {
                            self.state.borrow_mut().media_warning = Some(MediaWarning::FilesDiffer);
                            Some(media_warning_text(MediaWarning::FilesDiffer).to_string())
                        }
                    }
                    None => None,
                }
            } else {
                None
            };
            if let Some(ui) = self.ui() {
                ui.set_media_warning(warning.unwrap_or_default().into());
            }
        }
        self.update_current_movie_ui();
        self.refresh_movies();
        self.refresh_sync_label();
        self.log(
            LogLevel::Info,
            if is_host {
                tr!("хост: выбран фильм", "host: movie selected")
            } else {
                tr!("гость: выбран фильм", "guest: movie selected")
            },
        );
    }

    fn host_send_anchor(&self) {
        let state = self.state.borrow();
        if state.role == Role::Host
            && let Some(session) = &state.session
            && session.connected()
        {
            session.send(build_anchor_message(&self.platform));
        }
    }

    fn send_playback_command(&self, action: PlaybackAction, position_ms: i64) -> bool {
        let (local_id, peer_id) = {
            let state = self.state.borrow();
            (state.local_id.clone(), state.peer_id.clone())
        };
        let position_ms = position_ms.clamp(0, trainchat_core::sync::MAX_POSITION_MS);
        let public_key = self.identity.public_key();
        let payload = signing::playback_command_payload(action, position_ms, Some(&local_id));
        let Ok(signature) = signing::sign(&*self.identity, &payload) else {
            return false;
        };
        let message = Message::PlaybackCommand {
            action,
            position_ms,
            sender_id: Some(local_id),
            sender_key: Some(Bytes(public_key)),
            signature: Some(signature),
        };
        let sent = self
            .state
            .borrow()
            .session
            .as_ref()
            .map(|session| session.send(message))
            .unwrap_or(false);
        if !sent {
            self.toast(tr!("Нет соединения с хостом", "No connection to the host"));
        }
        let _ = peer_id;
        sent
    }

    /// Показывает контролы плеера и перезапускает отсчёт автоскрытия (3,5 с).
    fn show_player_controls(&self) {
        self.state.borrow_mut().controls_shown_at = Some(Instant::now());
        if let Some(ui) = self.ui() {
            ui.set_player_controls_visible(true);
        }
    }

    fn saved_resume_position(&self, movie: &Movie) -> i64 {
        match self.store.lock() {
            Ok(store) => store
                .setting(&resume_setting_key(movie))
                .ok()
                .flatten()
                .and_then(|value| value.trim().parse::<i64>().ok())
                .unwrap_or(0),
            Err(_) => 0,
        }
    }

    /// Сохраняет позицию для resume вне комнаты (MEDIA-05). Вызывать только
    /// без активной сессии: в комнате позицию диктует синхронизация.
    fn save_resume_position(&self, movie: &Movie, position_ms: i64, duration_ms: i64) {
        let value = resume_value_to_store(position_ms, duration_ms);
        if let Ok(store) = self.store.lock() {
            let _ = store.set_setting(&resume_setting_key(movie), &value.to_string());
        }
    }

    fn set_player_fullscreen(&self, on: bool) {
        {
            let mut state = self.state.borrow_mut();
            state.player_fullscreen = on;
            // Размеры видео в fullscreen другие — заставим tick применить
            // актуальные границы на следующем обновлении.
            state.bounds_visible = false;
        }
        self.platform.player_set_fullscreen(on);
        if let Some(ui) = self.ui() {
            ui.set_player_fullscreen(on);
        }
        self.show_player_controls();
    }

    fn toggle_player_fullscreen(&self) {
        let on = !self.state.borrow().player_fullscreen;
        self.set_player_fullscreen(on);
    }

    /// Тап по видео (десктоп): тот же ToggleControls, что шлёт Android-жест.
    fn player_video_tap(&self) {
        if self.state.borrow().player_loaded {
            self.platform_event(PlatformEvent::MediaCommand(MediaCommand::ToggleControls));
        }
    }

    /// Выходит из fullscreen, если он активен; возвращает, выходили ли.
    fn exit_player_fullscreen(&self) -> bool {
        if self.state.borrow().player_fullscreen {
            self.set_player_fullscreen(false);
            true
        } else {
            false
        }
    }

    fn player_play(&self) {
        if !self.state.borrow().player_loaded {
            self.toast(tr!("Сначала выберите фильм", "Choose a movie first"));
            return;
        }
        self.show_player_controls();
        let (role, has_session) = {
            let state = self.state.borrow();
            (state.role, state.session.is_some())
        };
        if role == Role::Host || !has_session {
            self.platform.player_play();
            if has_session {
                self.host_send_anchor();
            }
        } else {
            let position = self.platform.player_position_ms();
            self.send_playback_command(PlaybackAction::Play, position);
        }
    }

    fn player_pause(&self) {
        if !self.state.borrow().player_loaded {
            return;
        }
        self.show_player_controls();
        let (role, has_session) = {
            let state = self.state.borrow();
            (state.role, state.session.is_some())
        };
        if role == Role::Host || !has_session {
            self.platform.player_pause();
            if has_session {
                self.host_send_anchor();
            }
        } else {
            let position = self.platform.player_position_ms();
            self.send_playback_command(PlaybackAction::Pause, position);
        }
    }

    fn player_seek(&self, position_ms: i64) {
        if !self.state.borrow().player_loaded {
            return;
        }
        self.show_player_controls();
        let duration = self.platform.player_duration_ms();
        let max = if duration > 0 {
            duration
        } else {
            trainchat_core::sync::MAX_POSITION_MS
        };
        let target = position_ms.clamp(0, max);
        let (role, has_session) = {
            let state = self.state.borrow();
            (state.role, state.session.is_some())
        };
        if role == Role::Host || !has_session {
            self.platform.player_seek(target);
            if has_session {
                self.host_send_anchor();
            }
            if let Some(ui) = self.ui() {
                ui.set_position_s((target as f32) / 1000.0);
                ui.set_position_text(format_duration(target).into());
            }
        } else {
            self.send_playback_command(PlaybackAction::Seek, target);
        }
    }

    fn player_skip(&self, delta_ms: i64) {
        let current = self.platform.player_position_ms();
        self.player_seek(current + delta_ms);
    }

    // ── Настройки и диагностика ─────────────────────────────────────────

    fn set_dark(&self, dark: bool) {
        self.update_settings(|settings| settings.dark_theme = dark);
        if let Some(ui) = self.ui() {
            apply_dark(&ui, dark);
        }
    }

    fn set_pause_background(&self, pause: bool) {
        self.update_settings(|settings| settings.pause_in_background = pause);
        if let Some(ui) = self.ui() {
            ui.set_pause_in_background(pause);
        }
    }

    fn set_show_notification_text(&self, on: bool) {
        self.update_settings(|settings| settings.show_text_in_notifications = on);
        if let Some(ui) = self.ui() {
            ui.set_show_text_notifications(on);
        }
    }

    fn set_keep_awake(&self, on: bool) {
        self.update_settings(|settings| settings.keep_screen_on_in_player = on);
        if let Some(ui) = self.ui() {
            ui.set_keep_awake(on);
        }
    }

    fn set_power_saving(&self, on: bool) {
        self.update_settings(|settings| settings.power_saving = on);
        if let Some(ui) = self.ui() {
            ui.set_power_saving(on);
        }
    }

    fn set_audio_offset(&self, value: i32) {
        let value = value.clamp(-500, 500);
        self.update_settings(|settings| settings.audio_offset_ms = i64::from(value));
        if let Some(ui) = self.ui() {
            ui.set_audio_offset_ms(value);
            ui.set_audio_offset_label(local_ms_label(i64::from(value)).into());
        }
        self.log(
            LogLevel::Info,
            &tr!(
                "настройки: сдвиг звука {} мс",
                "settings: audio offset {} ms",
                value
            ),
        );
    }

    /// PLAT-04: текст журнала одной строкой на запись. Адреса уже замаскированы
    /// `DiagnosticsLog` (`redact_addresses` при записи).
    fn diagnostics_text(&self) -> String {
        format_diagnostics_text(&self.diagnostics.entries())
    }

    /// PLAT-04: «Поделиться журналом» — Android ACTION_SEND chooser; на
    /// десктопе (dev-only) платформа возвращает `false`, показываем тост.
    fn share_logs(&self) {
        let title = tr!("Журнал TrainChat", "TrainChat log").to_string();
        let text = self.diagnostics_text();
        if self.platform.share_text(&title, &text) {
            self.log(
                LogLevel::Info,
                tr!(
                    "журнал передан в системный выбор приложения",
                    "log handed to the system app chooser"
                ),
            );
        } else {
            self.toast(tr!(
                "Шаринг не поддерживается на десктопе",
                "Sharing is not supported on desktop"
            ));
        }
    }

    /// PLAT-05: ручная проверка GitHub Releases — один запрос по явному
    /// нажатию, без фоновых проверок. Сеть — в отдельном потоке; результат
    /// возвращается в UI через `AppEvent::Toast` (как сжатие фото).
    fn check_for_updates(&self) {
        if !begin_update_check(&self.update_check_in_flight) {
            self.toast(tr!(
                "Проверка обновлений уже выполняется",
                "An update check is already running"
            ));
            return;
        }
        if let Some(ui) = self.ui() {
            ui.set_update_checking(true);
        }
        self.toast(tr!("Проверяем обновления…", "Checking for updates…"));
        let platform = self.platform.clone();
        let events = self.events_tx.clone();
        let in_flight = self.update_check_in_flight.clone();
        let spawned = std::thread::Builder::new()
            .name("update-check".into())
            .spawn(move || {
                let text = match check_latest_release(&*platform) {
                    Ok(UpdateCheckOutcome::UpdateAvailable { version, url }) => {
                        // PLAT-05: браузер на страницу релиза + тост с версией.
                        if platform.open_url(&url) {
                            tr!(
                                "Доступна версия {} — открываем страницу релиза",
                                "Version {} is available — opening the release page",
                                version
                            )
                        } else {
                            tr!(
                                "Доступна версия {}: {}",
                                "Version {} is available: {}",
                                version,
                                url
                            )
                        }
                    }
                    Ok(UpdateCheckOutcome::UpToDate { .. }) => tr!(
                        "Установлена последняя версия",
                        "You have the latest version"
                    )
                    .to_string(),
                    Err(error) => update_check_error_text(error),
                };
                let _ = events.send(AppEvent::Toast(text));
                in_flight.store(false, Ordering::SeqCst);
            });
        if let Err(error) = spawned {
            self.update_check_in_flight.store(false, Ordering::SeqCst);
            if let Some(ui) = self.ui() {
                ui.set_update_checking(false);
            }
            self.log(
                LogLevel::Warn,
                &tr!(
                    "обновления: не удалось запустить проверку ({})",
                    "updates: could not start the check ({})",
                    safe_error_code(&error)
                ),
            );
            self.toast(update_check_error_text(UpdateCheckError::Network));
        }
    }

    fn copy_code(&self) {
        let Some(ui) = self.ui() else { return };
        let code = ui.get_room_code().to_string();
        if code.is_empty() {
            return;
        }
        self.platform.copy_sensitive_text(&code);
        self.toast(tr!("Код приглашения скопирован", "Invitation code copied"));
    }

    fn scan_qr(&self) {
        if !self.platform.start_qr_scan() {
            self.toast(tr!(
                "Сканирование QR доступно в Android-версии; вставьте код вручную",
                "QR scanning is available in the Android version; paste the code manually"
            ));
        }
    }

    fn attach_image(&self) {
        if !self.platform.pick_image() {
            self.log(
                LogLevel::Info,
                tr!("выбор фото отменён", "photo selection cancelled"),
            );
        }
    }

    fn cancel_image(&self) {
        {
            let mut state = self.state.borrow_mut();
            state.pending_image = None;
            // Отменяем также ещё не завершившееся фоновое сжатие.
            state.image_request_seq = state.image_request_seq.wrapping_add(1);
        }
        if let Some(ui) = self.ui() {
            ui.set_has_pending_image(false);
            ui.set_pending_image(Image::default());
        }
    }

    fn handle_image_picked(&self, bytes: Vec<u8>) {
        // Декодирование и сжатие фото — тяжёлая операция: выполняем её в фоне,
        // чтобы не подвешивать UI-поток (риск ANR на Android).
        if self
            .image_jobs
            .compare_exchange(0, 1, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            self.toast(tr!(
                "Предыдущее фото ещё обрабатывается — подождите",
                "The previous photo is still being processed — please wait"
            ));
            return;
        }
        let (request_id, room_id) = {
            let mut state = self.state.borrow_mut();
            if state.room_id.is_empty() {
                self.image_jobs.store(0, Ordering::SeqCst);
                drop(state);
                self.toast(tr!(
                    "Сначала создайте комнату или подключитесь",
                    "Create a room or connect first"
                ));
                return;
            }
            state.image_request_seq = state.image_request_seq.wrapping_add(1);
            // Пока новое фото готовится, нельзя отправить предыдущее.
            state.pending_image = None;
            (state.image_request_seq, state.room_id.clone())
        };
        if let Some(ui) = self.ui() {
            ui.set_has_pending_image(false);
            ui.set_pending_image(Image::default());
        }
        let events = self.events_tx.clone();
        let jobs = self.image_jobs.clone();
        std::thread::spawn(move || {
            let _guard = ImageJobGuard(jobs);
            let result = compress_image_for_chat(&bytes);
            let _ = events.send(AppEvent::ImagePrepared {
                request_id,
                room_id,
                result,
            });
        });
    }

    fn handle_image_prepared(
        &self,
        request_id: u64,
        room_id: &str,
        result: std::result::Result<Vec<u8>, String>,
    ) {
        {
            let state = self.state.borrow();
            if state.image_request_seq != request_id || state.room_id != room_id {
                return;
            }
        }
        match result {
            Ok(compressed) => {
                let preview = make_small_preview(&compressed).unwrap_or_default();
                let size = compressed.len();
                let needs_chunk = needs_chunks(&compressed);
                self.state.borrow_mut().pending_image = Some(compressed);
                if let Some(ui) = self.ui() {
                    ui.set_pending_image(preview);
                    ui.set_has_pending_image(true);
                }
                self.log(
                    LogLevel::Info,
                    &tr!(
                        "фото подготовлено: {} байт{}",
                        "photo prepared: {} bytes{}",
                        size,
                        if needs_chunk {
                            tr!(" (частями)", " (chunked)")
                        } else {
                            ""
                        }
                    ),
                );
            }
            Err(error) => self.toast(local_media_error(error)),
        }
    }

    // ── События движка и платформы ──────────────────────────────────────

    fn handle_log(&self, level: LogLevel, message: &str) {
        self.diagnostics.add(level, message);
        let entry = LogEntry {
            timestamp_millis: self.now_millis(),
            level,
            message: sanitize_diagnostic_message(message),
        };
        self.logs_model.push(log_item(&entry));
        if self.logs_model.row_count() > 500 {
            self.logs_model.remove(0);
        }
    }

    fn handle_event(&self, event: AppEvent) {
        // B04: решения о применимости события принимает SessionLifecycle.
        // Лог/тост — глобальные события (только не после закрытия окна);
        // события без обёртки Session — только для активной сессии.
        if matches!(event, AppEvent::Log { .. } | AppEvent::Toast(_)) {
            if !self.lifecycle.borrow().decide(EventScope::Global).apply {
                return;
            }
        } else if !matches!(event, AppEvent::Session { .. })
            && !self.lifecycle.borrow().phase().is_active()
        {
            return;
        }
        match event {
            AppEvent::Session { epoch, event } => {
                let decision = self
                    .lifecycle
                    .borrow()
                    .decide(EventScope::Session { epoch });
                if decision.apply {
                    self.handle_event(*event);
                }
            }
            AppEvent::Log { level, message } => self.handle_log(level, &message),
            AppEvent::Toast(text) => {
                // PLAT-05: тост проверки обновлений завершает кнопку «в процессе».
                if let Some(ui) = self.ui() {
                    ui.set_update_checking(false);
                }
                self.toast(text);
            }
            // R09: единый результат готовности хоста (адрес/фактический порт/AP).
            AppEvent::HostReady(ready) => self.handle_host_ready(ready),
            AppEvent::HostStartFailed { generation, error } => {
                let current = self
                    .state
                    .borrow()
                    .session
                    .as_ref()
                    .map(SessionHandle::generation);
                if current != Some(generation) {
                    return;
                }
                self.log(
                    LogLevel::Warn,
                    &tr!(
                        "хост: не удалось запустить комнату ({})",
                        "host: failed to start room ({})",
                        safe_error_code(&error)
                    ),
                );
                self.toast(tr!(
                    "Не удалось запустить комнату: {}",
                    "Could not start the room: {}",
                    error
                ));
                self.stop_session();
                self.reset_room_ui();
                let was_secure = {
                    let mut state = self.state.borrow_mut();
                    state.room_id.clear();
                    state.role = Role::Guest;
                    state.pending_reply = None;
                    state.pending_open_chat = false;
                    let was_secure = state.secure_screen_active;
                    state.secure_screen_active = false;
                    was_secure
                };
                if was_secure {
                    self.platform.set_secure_screen(false);
                }
                self.apply_status(ConnectionStatus::Idle);
            }
            AppEvent::Status(status) => {
                // Статусы завершённой сессии (после stop_session) игнорируем.
                if self.state.borrow().session.is_none()
                    && !matches!(status, ConnectionStatus::Idle)
                {
                    return;
                }
                self.apply_status(status.clone());
                if matches!(
                    status,
                    ConnectionStatus::Waiting
                        | ConnectionStatus::Connecting
                        | ConnectionStatus::AwaitingApproval
                        | ConnectionStatus::Reconnecting
                        | ConnectionStatus::Error(_)
                ) {
                    self.state.borrow_mut().connected = false;
                    if let Some(ui) = self.ui() {
                        ui.set_connected(false);
                        ui.set_typing_text("".into());
                    }
                }
                self.refresh_sync_label();
            }
            AppEvent::PeerJoined {
                id,
                name,
                room_id,
                host_key,
                host_address,
                host_port,
            } => {
                let current_room = self.state.borrow().room_id.clone();
                let decision = self
                    .lifecycle
                    .borrow_mut()
                    .on_peer_joined(EventScope::Room {
                        event_room: &room_id,
                        current_room: &current_room,
                    });
                if !decision.apply {
                    return;
                }
                {
                    let mut state = self.state.borrow_mut();
                    state.peer_id = Some(id.clone());
                    state.peer_name = Some(name.clone());
                    state.connected = true;
                    state.sync_offset_ms = None;
                    state.sync_samples = 0;
                    state.pending_join_key = None;
                    // TOFU: при первом ручном подключении запоминаем ключ
                    // хоста из проверенного Welcome, чтобы следующие
                    // подключения уже проверяли pinning.
                    if state.role == Role::Guest
                        && let Some(key) = host_key
                    {
                        state.current_host_key = Some(key);
                    }
                }
                self.state.borrow_mut().typing_name = None;
                if let Some(ui) = self.ui() {
                    ui.set_connected(true);
                    ui.set_peer_name(name.clone().into());
                    ui.set_peer_initial(initial_of(&name).into());
                    ui.set_typing_text("".into());
                    ui.set_join_request_visible(false);
                    ui.set_join_request_name("".into());
                    ui.set_join_request_initial("?".into());
                }
                self.apply_status(ConnectionStatus::Connected);
                self.refresh_sync_label();
                // R10: подтверждённый движком endpoint хоста обновляет поля
                // формы до записи комнаты, чтобы UI не остался на старом порту.
                if self.state.borrow().role == Role::Guest
                    && let (Some(address), Some(port)) = (host_address.as_deref(), host_port)
                    && let Some(ui) = self.ui()
                {
                    ui.set_host_address(address.into());
                    ui.set_port(i32::from(port));
                }
                self.update_current_room_timestamp();
                self.log(
                    LogLevel::Info,
                    tr!("участник подключён", "participant connected"),
                );
                // CHAT-04: досылаем только Failed текущей сессии.
                self.retry_failed_messages();
                // R07: проверяем ожидающий ответ и в RAM, и на диске (после
                // смерти процесса RAM пуста) — до решения об открытии чата.
                let pending_matched = self.try_send_pending_reply();
                let should_open_chat =
                    std::mem::take(&mut self.state.borrow_mut().pending_open_chat);
                if should_open_chat || pending_matched {
                    self.set_screen(SCREEN_CHAT);
                }
            }
            AppEvent::PeerLeft { name: _, room_id } => {
                let current_room = self.state.borrow().room_id.clone();
                let decision = self.lifecycle.borrow_mut().on_peer_left(EventScope::Room {
                    event_room: &room_id,
                    current_room: &current_room,
                });
                if !decision.apply {
                    return;
                }
                {
                    let mut state = self.state.borrow_mut();
                    state.peer_id = None;
                    state.peer_name = None;
                    state.connected = false;
                    state.sync_offset_ms = None;
                    state.sync_playing = None;
                    state.sync_samples = 0;
                }
                self.state.borrow_mut().typing_name = None;
                if let Some(ui) = self.ui() {
                    ui.set_connected(false);
                    ui.set_peer_name("".into());
                    ui.set_peer_initial("?".into());
                    ui.set_typing_text("".into());
                    ui.set_diag_offset_text(tr!("нет замеров", "no samples yet").into());
                    ui.set_diag_samples_text("0".into());
                }
                self.refresh_sync_label();
                self.log(
                    LogLevel::Info,
                    tr!("участник отключился", "participant disconnected"),
                );
            }
            AppEvent::JoinRequest {
                name, room_id, key, ..
            } => {
                {
                    let state = self.state.borrow();
                    if state.role != Role::Host || state.room_id != room_id {
                        return;
                    }
                }
                if !self.accepts_room_event(&room_id) {
                    return;
                }
                // Ранее подтверждённый гость с тем же ключом подписи
                // подключается без повторного вопроса. Ключ пришёл только
                // после проверки подписи Hello.
                if validate_public_key(&key) && self.is_trusted_guest(&room_id, &key) {
                    let approved = self
                        .state
                        .borrow()
                        .session
                        .as_ref()
                        .is_some_and(|session| session.resolve_join(true));
                    if approved {
                        self.log(
                            LogLevel::Info,
                            tr!(
                                "хост: доверенный гость подключён автоматически",
                                "host: trusted guest connected automatically"
                            ),
                        );
                    }
                    return;
                }
                self.state.borrow_mut().pending_join_key = Some(key);
                if let Some(ui) = self.ui() {
                    ui.set_join_request_name(name.clone().into());
                    ui.set_join_request_initial(initial_of(&name).into());
                    ui.set_join_request_visible(true);
                }
                self.log(
                    LogLevel::Info,
                    tr!(
                        "хост: получен запрос на подключение",
                        "host: join request received"
                    ),
                );
            }
            AppEvent::JoinRequestClosed { room_id } => {
                if !self.accepts_room_event(&room_id) {
                    return;
                }
                if let Some(ui) = self.ui() {
                    ui.set_join_request_visible(false);
                    ui.set_join_request_name("".into());
                    ui.set_join_request_initial("?".into());
                }
                self.state.borrow_mut().pending_join_key = None;
            }
            AppEvent::Participants(participants) => {
                // Источник состава — хост: список обновляется при входе,
                // выходе и смене готовности любого гостя (до 8 участников).
                self.state.borrow_mut().participants = participants;
                self.refresh_participants();
            }
            AppEvent::MessageUpsert { message } => self.handle_incoming_message(message),
            AppEvent::MessageEdited {
                id,
                text,
                edited_at_millis,
            } => {
                {
                    let mut state = self.state.borrow_mut();
                    if let Some(message) = state.messages.get_mut(&id) {
                        message.text = text;
                        message.edited_at_millis = Some(edited_at_millis);
                    }
                }
                self.refresh_ui_message(&id);
            }
            AppEvent::MessageDeleted { id } => {
                let was_selected = {
                    let mut state = self.state.borrow_mut();
                    state.images.remove(&id);
                    if let Some(message) = state.messages.get_mut(&id) {
                        message.deleted = true;
                        message.text.clear();
                        message.image = None;
                        message.reactions.clear();
                    }
                    if state.selected_id.as_deref() == Some(id.as_str()) {
                        state.selected_id = None;
                        true
                    } else {
                        false
                    }
                };
                self.refresh_ui_message(&id);
                if was_selected && let Some(ui) = self.ui() {
                    ui.set_selected_id("".into());
                    ui.set_selected_mine(false);
                    ui.set_selected_deleted(false);
                    ui.set_selected_has_image(false);
                    ui.set_selected_preview("".into());
                }
            }
            AppEvent::ReactionAdded { id, emoji } => {
                {
                    let mut state = self.state.borrow_mut();
                    if let Some(message) = state.messages.get_mut(&id) {
                        *message.reactions.entry(emoji).or_insert(0) += 1;
                    }
                }
                self.refresh_ui_message(&id);
            }
            AppEvent::ReactionRemoved(message_id, emoji, _sender_id) => {
                {
                    let mut state = self.state.borrow_mut();
                    let mut clear = false;
                    if let Some(message) = state.messages.get_mut(&message_id) {
                        if let Some(count) = message.reactions.get_mut(&emoji) {
                            *count = count.saturating_sub(1);
                            clear = *count == 0;
                        }
                        if clear {
                            message.reactions.remove(&emoji);
                        }
                    }
                }
                self.refresh_ui_message(&message_id);
            }
            AppEvent::Ack { ids, read } => self.handle_ack(ids, read),
            AppEvent::Typing { active, name } => {
                if active && !self.state.borrow().connected {
                    return;
                }
                if let Some(ui) = self.ui() {
                    if active {
                        let who = name.unwrap_or_else(|| tr!("Собеседник", "Peer").into());
                        ui.set_typing_text(tr!("{} печатает…", "{} is typing…", who).into());
                        {
                            let mut state = self.state.borrow_mut();
                            state.typing_clear_at = Some(Instant::now() + Duration::from_secs(4));
                            state.typing_name = Some(who);
                        }
                    } else {
                        ui.set_typing_text("".into());
                        let mut state = self.state.borrow_mut();
                        state.typing_clear_at = None;
                        state.typing_name = None;
                    }
                }
            }
            AppEvent::MediaChanged { media, from_host } => {
                if self.state.borrow().connected {
                    self.handle_media_changed(media, from_host);
                }
            }
            AppEvent::SyncInfo {
                offset_ms,
                playing,
                samples,
            } => {
                if !self.state.borrow().connected {
                    return;
                }
                let mut state = self.state.borrow_mut();
                if offset_ms.is_some() {
                    state.sync_offset_ms = offset_ms;
                }
                if playing.is_some() {
                    state.sync_playing = playing;
                }
                state.sync_samples = samples;
                let offset = state.sync_offset_ms;
                drop(state);
                if let Some(ui) = self.ui() {
                    ui.set_diag_offset_text(
                        offset
                            .map(local_ms_label)
                            .unwrap_or_else(|| tr!("нет замеров", "no samples yet").into())
                            .into(),
                    );
                    ui.set_diag_samples_text(samples.to_string().into());
                }
                self.refresh_sync_label();
            }
            AppEvent::ImagePrepared {
                request_id,
                room_id,
                result,
            } => self.handle_image_prepared(request_id, &room_id, result),
        }
    }

    fn update_current_room_timestamp(&self) {
        let (room_id, role, ui_host_address, ui_port) = {
            let state = self.state.borrow();
            let port = self
                .ui()
                .map(|ui| ui.get_port().max(0) as u16)
                .unwrap_or(8988);
            let host_address = self
                .ui()
                .map(|ui| ui.get_host_address().to_string())
                .unwrap_or_default();
            (state.room_id.clone(), state.role, host_address, port)
        };
        if room_id.is_empty() {
            return;
        }
        let saved = if role == Role::Guest {
            self.store
                .lock()
                .ok()
                .and_then(|store| SavedSession::load(&store, self.now_millis()))
        } else {
            None
        };
        let (host_address, port) = room_endpoint_for_history_update(
            role,
            &room_id,
            &ui_host_address,
            ui_port,
            saved.as_ref(),
        );
        let name = self
            .ui()
            .map(|ui| ui.get_room_name().to_string())
            .unwrap_or_default();
        let (psk, host_signing_key) = {
            let state = self.state.borrow();
            let existing = state.rooms.iter().find(|room| room.id == room_id);
            (
                state
                    .current_psk
                    .clone()
                    .or_else(|| existing.and_then(|room| room.psk.clone())),
                state
                    .current_host_key
                    .clone()
                    .or_else(|| existing.and_then(|room| room.host_signing_key.clone())),
            )
        };
        let room = RoomSummary {
            id: room_id,
            name,
            role,
            psk,
            last_connected_at_millis: self.now_millis(),
            host_address,
            port,
            host_signing_key,
        };
        if let Ok(store) = self.store.lock() {
            let _ = store.upsert_room(&room);
        }
        self.refresh_rooms();
    }

    fn handle_incoming_message(&self, message: ChatMessage) {
        // Запоздавшие события старой сессии не должны попадать в новую комнату.
        if !self.accepts_room_event(&message.room_id) {
            return;
        }
        let is_new = {
            let state = self.state.borrow();
            !state.messages.contains_key(&message.id)
        };
        self.upsert_ui_message(message.clone());
        if !is_new || message.is_system || message.is_mine {
            return;
        }
        let (screen, backgrounded) = {
            let state = self.state.borrow();
            (state.screen, self.app_backgrounded.load(Ordering::Relaxed))
        };
        if screen == SCREEN_CHAT && !backgrounded {
            self.mark_read();
        } else {
            let sender = message
                .sender_name
                .clone()
                .unwrap_or_else(|| tr!("Собеседник", "Peer").into());
            let show_text = self.settings_snapshot().show_text_in_notifications;
            let preview: String = if !show_text {
                tr!("Новое сообщение", "New message").into()
            } else if message.deleted {
                tr!("Сообщение удалено", "Message deleted").into()
            } else if message.text.trim().is_empty() {
                tr!("Фото", "Photo").into()
            } else {
                message.text.chars().take(140).collect()
            };
            if !preview.is_empty() {
                // R07: уведомление несёт привязку к комнате и уникальное
                // действие, чтобы быстрый ответ вернулся именно в эту комнату.
                let action_id = format!("n-{}", platform::random_hex(8));
                self.platform
                    .notify_message(&message.room_id, &action_id, &sender, &preview);
            }
        }
    }

    fn handle_ack(&self, ids: Vec<String>, read: bool) {
        let mut changed = Vec::new();
        {
            let mut state = self.state.borrow_mut();
            for id in &ids {
                let Some(message) = state.messages.get_mut(id) else {
                    continue;
                };
                if !message.is_mine {
                    continue;
                }
                let target = if read || message.status == MessageStatus::Read {
                    MessageStatus::Read
                } else {
                    MessageStatus::Delivered
                };
                if message.status != target {
                    message.status = target;
                    changed.push(id.clone());
                }
            }
        }
        if changed.is_empty() {
            return;
        }
        if let Ok(store) = self.store.lock() {
            let _ = store.set_messages_status(
                &self.state.borrow().room_id,
                &changed,
                if read {
                    MessageStatus::Read
                } else {
                    MessageStatus::Delivered
                },
            );
        }
        for id in &changed {
            self.refresh_ui_message(id);
        }
    }

    fn handle_media_changed(&self, media: Option<MediaInfo>, from_host: bool) {
        if !from_host {
            return;
        }
        let is_guest = self.state.borrow().role == Role::Guest;
        self.state.borrow_mut().host_media = media.clone();
        let title = media
            .as_ref()
            .and_then(|info| info.name.clone())
            .unwrap_or_default();
        if let Some(ui) = self.ui() {
            ui.set_has_media(media.is_some());
            ui.set_media_title(title.into());
        }
        if !is_guest {
            self.refresh_sync_label();
            return;
        }
        match media {
            Some(host_media) => {
                // MEDIA-07: автоподбор только если пользователь ещё не выбрал
                // другой фильм вручную в этой сессии; уже совпадающий фильм
                // не перезагружаем (иначе каждый MediaUpdate сбрасывал плеер).
                let (plan, has_current) = {
                    let state = self.state.borrow();
                    let current_info = state.current_movie.as_ref().map(media_info_of_movie);
                    (
                        plan_host_media(
                            &state.movies,
                            &host_media,
                            state.movie_manually_selected,
                            current_info.as_ref(),
                        ),
                        state.current_movie.is_some(),
                    )
                };
                match plan {
                    HostMediaPlan::AutoSelect(id) => {
                        let movie = self
                            .state
                            .borrow()
                            .movies
                            .iter()
                            .find(|movie| movie.id == id)
                            .cloned();
                        if let Some(movie) = movie {
                            self.select_movie_internal(&movie, false);
                        }
                    }
                    HostMediaPlan::AlreadyMatched => {
                        self.state.borrow_mut().media_warning = None;
                        if let Some(ui) = self.ui() {
                            ui.set_media_warning("".into());
                        }
                    }
                    HostMediaPlan::ManualDifferent => {
                        self.state.borrow_mut().media_warning = Some(MediaWarning::FilesDiffer);
                        if let Some(ui) = self.ui() {
                            ui.set_media_warning(
                                media_warning_text(MediaWarning::FilesDiffer).into(),
                            );
                        }
                    }
                    HostMediaPlan::NoMatch => {
                        let warning = if has_current {
                            MediaWarning::FilesDiffer
                        } else {
                            MediaWarning::HostMovieMissing
                        };
                        self.state.borrow_mut().media_warning = Some(warning);
                        if let Some(ui) = self.ui() {
                            ui.set_media_warning(media_warning_text(warning).into());
                        }
                    }
                }
            }
            None => {
                self.state.borrow_mut().media_warning = None;
                if let Some(ui) = self.ui() {
                    ui.set_media_warning("".into());
                }
            }
        }
        self.refresh_sync_label();
    }

    /// R09: применяет единый результат готовности хоста. QR, запись комнаты,
    /// SavedSession и уведомление строятся из одних `address`/`port`/`wifi`;
    /// запоздалое поколение (старая сессия) игнорируется.
    fn handle_host_ready(&self, ready: HostReady) {
        let (is_current_host, psk_bytes, device_name) = {
            let state = self.state.borrow();
            let is_current_host = state.role == Role::Host
                && state.session.as_ref().is_some_and(|session| {
                    session.generation() == ready.generation && ready.generation != 0
                });
            (
                is_current_host,
                state.current_psk.clone(),
                state.device_name.clone(),
            )
        };
        if !is_current_host {
            return;
        }
        let Some(psk_vec) = psk_bytes else { return };
        let Ok(psk) = <[u8; PSK_SIZE]>::try_from(psk_vec.as_slice()) else {
            return;
        };
        let room_name = self
            .ui()
            .map(|ui| ui.get_room_name().to_string())
            .unwrap_or_default();
        let room_id = self.state.borrow().room_id.clone();
        if room_id.is_empty() {
            return;
        }
        let artifacts = match host_ready_artifacts(
            &ready,
            &room_id,
            &room_name,
            psk,
            &device_name,
            Some(self.identity.public_key()),
            self.now_millis(),
        ) {
            Ok(artifacts) => artifacts,
            Err(error) => {
                self.log(
                    LogLevel::Warn,
                    &tr!(
                        "хост: ошибка приглашения после привязки ({})",
                        "host: invitation error after binding ({})",
                        safe_error_code(&error)
                    ),
                );
                self.toast(tr!("Ошибка приглашения: {}", "Invitation error: {}", error));
                return;
            }
        };
        if let Ok(store) = self.store.lock() {
            let _ = store.upsert_room(&artifacts.room);
            artifacts.session.save(&store);
        }
        self.refresh_rooms();
        let qr = make_qr_image(&artifacts.code).unwrap_or_default();
        let host_address = ready.address.trim().to_string();
        if let Some(ui) = self.ui() {
            ui.set_host_address(host_address.clone().into());
            ui.set_port(ready.port as i32);
            ui.set_room_code(artifacts.code.into());
            ui.set_qr_image(qr);
            ui.set_has_room(true);
            ui.set_diag_addresses_text(
                tr!(
                    "Сетевых интерфейсов: {}",
                    "Network interfaces: {}",
                    if host_address.is_empty() { 0 } else { 1 }
                )
                .into(),
            );
        }
        self.platform.set_foreground_service(
            true,
            tr!("TrainChat: комната открыта", "TrainChat: room is open"),
            &tr!(
                "«{}» · порт {} · ожидание гостя",
                "«{}» · port {} · waiting for a guest",
                room_name,
                ready.port
            ),
        );
        if ready.wifi.is_some() {
            self.log(
                LogLevel::Info,
                tr!(
                    "хост: точка доступа Wi-Fi запущена",
                    "host: Wi-Fi hotspot started"
                ),
            );
            self.log(
                LogLevel::Info,
                tr!(
                    "хост: QR обновлён с сетью Wi-Fi",
                    "host: QR updated with Wi-Fi network"
                ),
            );
        }
        self.log(
            LogLevel::Info,
            &tr!(
                "хост: комната готова (порт {})",
                "host: room ready (port {})",
                ready.port
            ),
        );
        self.apply_status(ConnectionStatus::Waiting);
    }

    fn platform_event(&self, event: PlatformEvent) {
        match event {
            PlatformEvent::QrScanned(code) => {
                if let Some(ui) = self.ui() {
                    // Адрес и порт берутся из самого QR-кода, а не из полей
                    // ручного ввода, оставшихся от прошлых попыток.
                    ui.set_join_code(code.clone().into());
                    ui.set_join_host("".into());
                    ui.set_join_port("8988".into());
                }
                self.log(LogLevel::Info, tr!("QR-код считан", "QR code scanned"));
                if self.state.borrow().screen == SCREEN_JOIN {
                    self.join_room();
                } else {
                    self.navigate(SCREEN_JOIN);
                }
            }
            PlatformEvent::ImagePicked(bytes) => self.handle_image_picked(bytes),
            PlatformEvent::VideoPicked(picked) => self.handle_video_picked(picked),
            PlatformEvent::MediaScanCompleted {
                request_id,
                manual,
                result,
            } => {
                self.handle_media_scan_completed(request_id, manual, result);
            }
            PlatformEvent::NotificationReply {
                text,
                room_id: reply_room,
                action_id,
            } => {
                let text = text.trim().to_string();
                if reply_room.trim().is_empty() || action_id.trim().is_empty() {
                    // R07: Intent/уведомление старой версии без привязки к
                    // комнате и действию — явный отказ от автоотправки.
                    self.log(
                        LogLevel::Warn,
                        tr!(
                            "ответ из уведомления отклонён: нет привязки к комнате",
                            "notification reply rejected: missing room binding"
                        ),
                    );
                    self.toast(tr!(
                        "Уведомление устарело — ответ не отправлен",
                        "Notification is outdated — reply not sent"
                    ));
                    return;
                }
                if text.is_empty() {
                    return;
                }
                let message_id = pending_reply_message_id(&reply_room, &action_id);
                let Some(reply) = PendingReply::new(
                    message_id,
                    reply_room.clone(),
                    action_id.clone(),
                    text,
                    self.now_millis(),
                ) else {
                    return;
                };
                let (has_session, connected, room_id) = {
                    let state = self.state.borrow();
                    (
                        state.session.is_some(),
                        state.connected,
                        state.room_id.clone(),
                    )
                };
                if has_session {
                    if room_id != reply.room_id {
                        // A → B: ответ из уведомления комнаты A не уходит в B.
                        self.log(
                            LogLevel::Warn,
                            tr!(
                                "ответ из уведомления отклонён: комната сменилась",
                                "notification reply rejected: room changed"
                            ),
                        );
                        self.toast(tr!(
                            "Ответ относится к другой комнате — не отправлен",
                            "The reply belongs to another room — not sent"
                        ));
                    } else if connected {
                        if self.send_new_message_with_id(
                            reply.message_id.clone(),
                            reply.text.clone(),
                            None,
                            None,
                        ) {
                            self.platform.cancel_chat_notification();
                            if let Ok(store) = self.store.lock() {
                                PendingReply::clear_if_action(
                                    &store,
                                    &reply.room_id,
                                    &reply.action_id,
                                    self.now_millis(),
                                );
                            }
                        } else {
                            // Отправка не подтверждена — сохраняем для повтора.
                            self.persist_pending_reply(&reply);
                            self.state.borrow_mut().pending_reply = Some(reply);
                        }
                    } else {
                        // Комната есть, но соединение ещё восстанавливается:
                        // отправим ответ сразу после PeerJoined.
                        self.persist_pending_reply(&reply);
                        self.state.borrow_mut().pending_reply = Some(reply);
                        self.log(
                            LogLevel::Info,
                            tr!(
                                "ответ из уведомления ждёт восстановления соединения",
                                "reply from notification is waiting for connection restore"
                            ),
                        );
                        self.toast(tr!(
                            "Ответ отправится после подключения",
                            "The reply will be sent after connecting"
                        ));
                    }
                } else if self.restore_last_session() {
                    let pending_room = self.state.borrow().room_id.clone();
                    if pending_room != reply.room_id {
                        // Восстановилась другая комната — не отправляем в неё.
                        self.log(
                            LogLevel::Warn,
                            tr!(
                                "ответ из уведомления отклонён: комната сменилась",
                                "notification reply rejected: room changed"
                            ),
                        );
                        self.toast(tr!(
                            "Ответ относится к другой комнате — не отправлен",
                            "The reply belongs to another room — not sent"
                        ));
                        return;
                    }
                    self.persist_pending_reply(&reply);
                    self.state.borrow_mut().pending_reply = Some(reply);
                    self.toast(tr!(
                        "Восстанавливаем комнату — ответ отправится после подключения",
                        "Restoring the room — the reply will be sent after connecting"
                    ));
                } else {
                    self.toast(tr!(
                        "Нет активной комнаты — ответ не отправлен",
                        "No active room — reply not sent"
                    ));
                }
            }
            PlatformEvent::OpenChat => {
                if self.state.borrow().session.is_some() {
                    if !self.state.borrow().connected {
                        self.state.borrow_mut().pending_open_chat = true;
                    }
                    self.set_screen(SCREEN_CHAT);
                } else if self.restore_last_session() {
                    self.state.borrow_mut().pending_open_chat = true;
                } else {
                    self.toast(tr!("Нет активной комнаты", "No active room"));
                }
            }
            PlatformEvent::Foreground(foreground) => {
                self.app_backgrounded.store(!foreground, Ordering::Relaxed);
                if !foreground {
                    let settings = self.settings_snapshot();
                    if settings.pause_in_background {
                        let role = self.state.borrow().role;
                        self.platform.player_pause();
                        if role == Role::Host {
                            self.host_send_anchor();
                        }
                        self.log(
                            LogLevel::Info,
                            tr!(
                                "приложение свёрнуто: пауза в фоне",
                                "app backgrounded: paused in background"
                            ),
                        );
                    }
                } else if self.state.borrow().screen == SCREEN_CHAT {
                    self.mark_read();
                }
            }
            PlatformEvent::MediaCommand(command) => match command {
                // Команды шторки/жестов идут тем же путём, что кнопки UI:
                // гость шлёт PlaybackCommand хосту, хост/соло играют локально.
                MediaCommand::Play => self.player_play(),
                MediaCommand::Pause | MediaCommand::Stop => self.player_pause(),
                MediaCommand::Seek(position_ms) => self.player_seek(position_ms),
                MediaCommand::Skip(delta_ms) => self.player_skip(delta_ms),
                MediaCommand::ToggleControls => {
                    let (on_player_screen, loaded) = {
                        let state = self.state.borrow();
                        (state.screen == SCREEN_PLAYER, state.player_loaded)
                    };
                    if !on_player_screen || !loaded {
                        return;
                    }
                    let visible = self.ui().is_some_and(|ui| ui.get_player_controls_visible());
                    if visible {
                        if let Some(ui) = self.ui() {
                            ui.set_player_controls_visible(false);
                        }
                        self.state.borrow_mut().controls_shown_at = Some(Instant::now());
                    } else {
                        self.show_player_controls();
                    }
                }
            },
            PlatformEvent::BackPressed => {
                if self.exit_player_fullscreen() {
                    // В fullscreen Back сначала выходит из него (MEDIA-03).
                    return;
                }
                if self.ui().is_some_and(|ui| ui.get_join_request_visible()) {
                    self.resolve_join_request(false);
                    return;
                }
                let screen = self.state.borrow().screen;
                if is_root_tab(screen) {
                    // Перед выходом останавливаем сессию и освобождаем плеер,
                    // чтобы звук не продолжал играть в фоне. R08: явный выход
                    // также очищает незавершённый ответ и уведомления.
                    self.stop_session();
                    self.clear_saved_session();
                    self.clear_transient_session_state();
                    self.platform.exit_app();
                } else {
                    self.go_back();
                }
            }
        }
    }

    /// R06: повтор отложенной очистки WAL/VACUUM после CleanupPending.
    fn retry_pending_cleanup(&self) {
        if !self.cleanup_retry_pending.load(Ordering::Relaxed) {
            return;
        }
        let retried = match self.store.lock() {
            Ok(store) => store.retry_purge_removed_data(),
            Err(_) => return,
        };
        if retried.is_ok() {
            self.cleanup_retry_pending.store(false, Ordering::Relaxed);
            self.log(
                LogLevel::Info,
                tr!(
                    "очистка файла БД завершена после повтора",
                    "database file cleanup completed after retry"
                ),
            );
        }
    }

    fn tick(&self) {
        self.retry_pending_cleanup();
        for event in self.platform.take_events() {
            self.platform_event(event);
        }
        let Some(ui) = self.ui() else { return };
        // Позиция и состояние плеера.
        let duration = self.platform.player_duration_ms();
        let position = self.platform.player_position_ms();
        let playing = self.platform.player_is_playing();
        ui.set_playing(playing);
        ui.set_duration_s((duration.max(0) as f32) / 1000.0);
        if !ui.get_player_scrubbing() {
            ui.set_position_s((position.max(0) as f32) / 1000.0);
        }
        ui.set_position_text(format_duration(position).into());
        ui.set_duration_text(format_duration(duration).into());

        // MEDIA-05/06: resume-позиция, автоповтор конца фильма, автоскрытие
        // контролов и периодическое сохранение позиции вне комнаты.
        let ended = self.platform.player_is_ended();
        let (pending_resume, ended_handled, has_session, is_host, connected, solo_movie) = {
            let state = self.state.borrow();
            (
                state.pending_resume_ms,
                state.ended_restart_handled,
                state.session.is_some(),
                state.role == Role::Host,
                state.connected,
                if state.session.is_none() {
                    state.current_movie.clone()
                } else {
                    None
                },
            )
        };
        let player_is_loaded = self.state.borrow().player_loaded;
        if let Some(saved) = pending_resume {
            if has_session || position >= 2_000 {
                self.state.borrow_mut().pending_resume_ms = None;
            } else if duration > 0 {
                if resume_position_restorable(saved, duration) {
                    self.platform.player_seek(saved);
                    ui.set_position_s((saved as f32) / 1000.0);
                    ui.set_position_text(format_duration(saved).into());
                    // Периодическое сохранение ниже в этом же тике ещё видит
                    // до-seek позицию: откладываем его, чтобы не затереть
                    // только что восстановленную позицию нулём.
                    self.state.borrow_mut().last_resume_save_at = Some(Instant::now());
                }
                self.state.borrow_mut().pending_resume_ms = None;
            }
            // duration ещё неизвестна (Android до READY) — ждём след. тиков.
        }
        if ended && !ended_handled {
            self.state.borrow_mut().ended_restart_handled = true;
            // Политика Kotlin PlaybackSyncPolicy: локальный рестарт — хосту
            // всегда, без комнаты — всегда; подключённый гость ждёт хоста.
            let restart_local = !has_session || !connected || is_host;
            if restart_local {
                self.platform.player_seek(0);
                self.platform.player_play();
                if has_session && is_host && connected {
                    self.host_send_anchor();
                }
                if let Some(movie) = &solo_movie {
                    self.save_resume_position(movie, 0, duration);
                }
            }
        } else if !ended && ended_handled {
            self.state.borrow_mut().ended_restart_handled = false;
        }
        {
            let mut state = self.state.borrow_mut();
            if playing && !state.controls_was_playing {
                state.controls_shown_at = Some(Instant::now());
            }
            state.controls_was_playing = playing;
        }
        // В fullscreen контролы дополнительно скрываются и на паузе: иначе
        // видео никогда не занимает всё окно (панели — часть лэйаута, а не
        // оверлей, как в Kotlin). В обычном режиме на паузе они остаются.
        let controls_hide_due = {
            let state = self.state.borrow();
            (playing || ui.get_player_fullscreen())
                && !ui.get_player_menu()
                && !ui.get_player_scrubbing()
                && state
                    .controls_shown_at
                    .is_some_and(|at| at.elapsed() >= Duration::from_millis(3_500))
        };
        if controls_hide_due {
            ui.set_player_controls_visible(false);
        }
        if player_is_loaded && playing && solo_movie.is_some() {
            let save_due = {
                let state = self.state.borrow();
                state
                    .last_resume_save_at
                    .is_none_or(|at| at.elapsed() >= Duration::from_secs(5))
            };
            if save_due {
                if let Some(movie) = &solo_movie {
                    self.save_resume_position(movie, position, duration);
                }
                self.state.borrow_mut().last_resume_save_at = Some(Instant::now());
            }
        }

        let (screen, player_loaded, mut bounds_visible, bounds, applied) = {
            let state = self.state.borrow();
            (
                state.screen,
                state.player_loaded,
                state.bounds_visible,
                state.player_bounds,
                state.applied_bounds,
            )
        };
        let want_bounds = screen == SCREEN_PLAYER && player_loaded;
        if want_bounds {
            // Применяем границы только когда они появились или изменились
            // (поворот экрана, появление дока чата, новый размер окна).
            if !bounds_visible || applied != bounds {
                self.platform
                    .player_set_bounds(bounds.0, bounds.1, bounds.2, bounds.3);
                self.state.borrow_mut().applied_bounds = bounds;
                bounds_visible = true;
            }
        } else if bounds_visible || applied != (0.0, 0.0, 0.0, 0.0) {
            // `applied` проверяем дополнительно: выход из fullscreen при
            // навигации сбрасывает bounds_visible, но PlayerView обязан
            // спрятаться и в этом случае, а не висеть поверх следующего экрана.
            self.platform.player_set_bounds(0.0, 0.0, 0.0, 0.0);
            self.state.borrow_mut().applied_bounds = (0.0, 0.0, 0.0, 0.0);
            bounds_visible = false;
        }
        self.state.borrow_mut().bounds_visible = bounds_visible;

        let keep_awake = {
            let settings = self.settings_snapshot();
            screen == SCREEN_PLAYER && playing && settings.keep_screen_on_in_player
        };
        {
            let mut state = self.state.borrow_mut();
            if state.keep_screen_on_active != keep_awake {
                state.keep_screen_on_active = keep_awake;
                self.platform.set_keep_screen_on(keep_awake);
            }
        }

        if screen == SCREEN_CHAT {
            // CHAT-05: автоскролл следует за низом, пока пользователь сам не
            // отлистал вверх. Рост контента (новое сообщение) не считается
            // ручным скроллом: в этот тик режим следования не пересчитываем.
            let content_height = ui.get_chat_content_height();
            let visible_height = ui.get_chat_visible_height();
            let scroll_y = ui.get_chat_scroll_y();
            let do_scroll = {
                let mut state = self.state.borrow_mut();
                let content_changed = (content_height - state.last_chat_content_height).abs() > 1.0;
                if !state.scroll_pending && !content_changed && visible_height > 0.0 {
                    state.follow_bottom = chat_at_bottom(scroll_y, content_height, visible_height);
                }
                if content_height > 0.0 {
                    state.last_chat_content_height = content_height;
                }
                let do_scroll = should_autoscroll(state.follow_bottom, state.scroll_pending);
                // Пока лента не измерена (высота 0), запрос на прокрутку не
                // теряем: применим в ближайшем тике после layout.
                if content_height > 0.0 {
                    state.scroll_pending = false;
                }
                do_scroll
            };
            if do_scroll {
                // `content-y` неположителен: большой минус — кламп к низу.
                ui.set_chat_scroll_y(-1_000_000.0);
            }
        }
        let clear_typing = {
            let state = self.state.borrow();
            state
                .typing_clear_at
                .map(|at| Instant::now() >= at)
                .unwrap_or(false)
        };
        if clear_typing {
            ui.set_typing_text("".into());
            let mut state = self.state.borrow_mut();
            state.typing_clear_at = None;
            state.typing_name = None;
        }
    }

    fn set_player_bounds(&self, x: i32, y: i32, width: i32, height: i32) {
        self.state.borrow_mut().player_bounds = (
            x as f32,
            y as f32,
            width.max(0) as f32,
            height.max(0) as f32,
        );
    }

    fn dialog_confirm(&self) {
        let Some(ui) = self.ui() else { return };
        let action = ui.get_dialog_action().to_string();
        ui.set_dialog_visible(false);
        match action.as_str() {
            "disconnect" | "close_room" => self.disconnect(),
            "delete_message" => {
                let id = self.state.borrow().selected_id.clone();
                if let Some(id) = id {
                    self.delete_message(&id);
                }
                self.clear_selection();
            }
            "clear_messages" => {
                // R06: Err — транзакция откачена, ничего не удалено: UI и
                // сообщения не трогаем, показываем ошибку. CleanupPending —
                // удаление зафиксировано, но WAL/VACUUM повторим в tick().
                let outcome = match self.store.lock() {
                    Ok(store) => store.clear_messages(),
                    Err(_) => Err(trainchat_core::Error::invalid("хранилище недоступно")),
                };
                match outcome {
                    Err(error) => {
                        self.log(
                            LogLevel::Warn,
                            &tr!(
                                "не удалось очистить историю сообщений: {}",
                                "failed to clear message history ({})",
                                safe_error_code(&error)
                            ),
                        );
                        self.toast(tr!(
                            "Не удалось очистить историю сообщений: {}",
                            "Could not clear message history: {}",
                            error
                        ));
                    }
                    Ok(outcome) => {
                        self.clear_chat_state();
                        if let CleanupOutcome::CleanupPending(error) = outcome {
                            self.cleanup_retry_pending.store(true, Ordering::Relaxed);
                            self.log(
                                LogLevel::Warn,
                                &tr!(
                                    "история сообщений очищена, но очистка файла БД требует повтора ({})",
                                    "message history cleared, but database file cleanup needs a retry ({})",
                                    safe_error_code(&error)
                                ),
                            );
                            self.toast(tr!(
                                "История очищена; очистка файла БД будет повторена",
                                "History cleared; database file cleanup will be retried"
                            ));
                        } else {
                            self.log(
                                LogLevel::Info,
                                tr!("история сообщений очищена", "message history cleared"),
                            );
                            self.toast(tr!("История сообщений очищена", "Message history cleared"));
                        }
                    }
                }
            }
            "clear_rooms" => {
                let outcome = match self.store.lock() {
                    Ok(store) => store.clear_rooms(),
                    Err(_) => Err(trainchat_core::Error::invalid("хранилище недоступно")),
                };
                match outcome {
                    Err(error) => {
                        self.log(
                            LogLevel::Warn,
                            &tr!(
                                "не удалось очистить историю комнат ({})",
                                "failed to clear room history ({})",
                                safe_error_code(&error)
                            ),
                        );
                        self.toast(tr!(
                            "Не удалось очистить историю комнат: {}",
                            "Could not clear room history: {}",
                            error
                        ));
                    }
                    Ok(outcome) => {
                        // R08: сброс всех комнат. Сначала инвалидируем активные
                        // операции (сессия/декодирование/уведомления), затем
                        // обновляем UI. Транзакция R06 уже удалила комнаты,
                        // историю, доверие, SavedSession и pending_reply_v1;
                        // при ошибке (Err) сюда не попадаем и тост не врём.
                        let had_session = self.state.borrow().session.is_some();
                        if had_session {
                            self.stop_session();
                        } else {
                            self.lifecycle.borrow_mut().invalidate();
                        }
                        self.clear_chat_state();
                        self.platform.cancel_chat_notification();
                        self.reset_room_ui();
                        let (was_secure, go_home) = {
                            let mut state = self.state.borrow_mut();
                            let room_screen = matches!(
                                state.screen,
                                SCREEN_CREATE | SCREEN_JOIN | SCREEN_CHAT | SCREEN_PLAYER
                            );
                            state.role = Role::Guest;
                            state.room_id.clear();
                            state.pending_reply = None;
                            state.pending_open_chat = false;
                            state.nav_stack.clear();
                            let go_home = had_session || room_screen;
                            if go_home {
                                state.screen = SCREEN_HOME;
                            }
                            let was_secure = state.secure_screen_active;
                            state.secure_screen_active = false;
                            (was_secure, go_home)
                        };
                        if was_secure {
                            self.platform.set_secure_screen(false);
                        }
                        self.apply_status(ConnectionStatus::Idle);
                        if let Some(ui) = self.ui()
                            && go_home
                        {
                            ui.set_screen(SCREEN_HOME);
                        }
                        self.refresh_rooms();
                        if let CleanupOutcome::CleanupPending(error) = outcome {
                            self.cleanup_retry_pending.store(true, Ordering::Relaxed);
                            self.log(
                                LogLevel::Warn,
                                &tr!(
                                    "история комнат очищена, но очистка файла БД требует повтора ({})",
                                    "room history cleared, but database file cleanup needs a retry ({})",
                                    safe_error_code(&error)
                                ),
                            );
                            self.toast(tr!(
                                "История комнат очищена; очистка файла БД будет повторена",
                                "Room history cleared; database file cleanup will be retried"
                            ));
                        } else {
                            self.log(
                                LogLevel::Info,
                                tr!("история комнат очищена", "room history cleared"),
                            );
                            self.toast(tr!("История комнат очищена", "Room history cleared"));
                        }
                    }
                }
            }
            _ => {}
        }
    }

    /// Хост подтверждает или отклоняет ожидающего гостя.
    fn resolve_join_request(&self, approved: bool) {
        let (resolved, room_id, pending_key) = {
            let mut state = self.state.borrow_mut();
            let pending_key = state.pending_join_key.take();
            let resolved = state.role == Role::Host
                && state
                    .session
                    .as_ref()
                    .is_some_and(|session| session.resolve_join(approved));
            (resolved, state.room_id.clone(), pending_key)
        };
        if let Some(ui) = self.ui() {
            ui.set_join_request_visible(false);
            ui.set_join_request_name("".into());
            ui.set_join_request_initial("?".into());
        }
        if resolved {
            if approved && let Some(key) = pending_key {
                self.trust_guest(&room_id, &key);
            }
            self.log(
                LogLevel::Info,
                if approved {
                    tr!(
                        "хост: подключение гостя подтверждено",
                        "host: guest connection approved"
                    )
                } else {
                    tr!(
                        "хост: подключение гостя отклонено",
                        "host: guest connection declined"
                    )
                },
            );
            if !approved {
                self.toast(tr!("Гость не подключён", "Guest not connected"));
            }
        } else {
            self.toast(tr!(
                "Запрос на подключение уже неактуален",
                "The join request is no longer active"
            ));
        }
    }

    fn set_library_query(&self, query: &str) {
        self.state.borrow_mut().movie_query = query.to_string();
        self.refresh_movies();
    }

    fn shutdown(&self) {
        // B04: закрытие окна навсегда закрывает приём событий контроллером.
        self.lifecycle.borrow_mut().close_window();
        self.stop_session();
    }
}

fn format_diagnostics_text(entries: &[trainchat_core::diagnostics::LogEntry]) -> String {
    entries
        .iter()
        .map(|entry| {
            format!(
                "[{}] {} {}",
                format_clock(entry.timestamp_millis),
                entry.level.as_str(),
                entry.message
            )
        })
        .collect::<Vec<_>>()
        .join("\n")
}

fn register_callbacks(ui: &AppWindow) {
    ui.on_tick(|| {
        with_app(|app| app.tick());
    });
    ui.on_toast_dismissed(|| {
        with_app(|app| {
            if let Some(ui) = app.ui() {
                ui.set_toast_text("".into());
            }
        });
    });
    ui.on_go_home(|| {
        with_app(|app| app.go_home());
    });
    ui.on_go_create(|| {
        with_app(|app| app.go_create());
    });
    ui.on_go_join(|| {
        with_app(|app| app.go_join());
    });
    ui.on_go_chat(|| {
        with_app(|app| app.go_chat());
    });
    ui.on_go_player(|| {
        with_app(|app| app.go_player());
    });
    ui.on_go_library(|| {
        with_app(|app| app.go_library());
    });
    ui.on_go_rooms(|| {
        with_app(|app| app.go_rooms());
    });
    ui.on_go_settings(|| {
        with_app(|app| app.go_settings());
    });
    ui.on_go_diagnostics(|| {
        with_app(|app| app.go_diagnostics());
    });
    ui.on_go_back(|| {
        with_app(|app| app.go_back());
    });
    ui.on_open_room(|id| {
        with_app(|app| app.open_room(id.as_str()));
    });
    ui.on_create_room(|| {
        with_app(|app| app.create_room());
    });
    ui.on_copy_code(|| {
        with_app(|app| app.copy_code());
    });
    ui.on_scan_qr(|| {
        with_app(|app| app.scan_qr());
    });
    ui.on_join_room(|| {
        with_app(|app| app.join_room());
    });
    ui.on_cancel_join(|| {
        with_app(|app| app.disconnect());
    });
    ui.on_composer_edited(|text| {
        let text = text.to_string();
        with_app(|app| app.composer_changed(&text));
    });
    ui.on_send_message(|| {
        with_app(|app| app.send_message_callback());
    });
    ui.on_send_greeting(|| {
        with_app(|app| app.send_greeting());
    });
    ui.on_attach_image(|| {
        with_app(|app| app.attach_image());
    });
    ui.on_cancel_image(|| {
        with_app(|app| app.cancel_image());
    });
    ui.on_cancel_composer_mode(|| {
        with_app(|app| app.cancel_composer_mode());
    });
    ui.on_select_message(|id| {
        with_app(|app| app.select_message(id.as_str()));
    });
    ui.on_clear_selection(|| {
        with_app(|app| app.clear_selection());
    });
    ui.on_reply_selected(|| {
        with_app(|app| app.reply_selected());
    });
    ui.on_edit_selected(|| {
        with_app(|app| app.edit_selected());
    });
    ui.on_delete_selected(|| {
        with_app(|app| app.delete_selected());
    });
    ui.on_react_selected(|emoji| {
        let emoji = emoji.to_string();
        with_app(|app| app.react_selected(&emoji));
    });
    ui.on_copy_selected(|| {
        with_app(|app| app.copy_selected());
    });
    ui.on_retry_selected(|| {
        with_app(|app| app.retry_selected());
    });
    ui.on_pick_movie(|| {
        with_app(|app| app.pick_movie());
    });
    ui.on_scan_library(|| {
        with_app(|app| app.start_media_scan(true));
    });
    ui.on_select_movie(|id| {
        with_app(|app| app.select_movie_by_id(id.as_str()));
    });
    ui.on_player_play(|| {
        with_app(|app| app.player_play());
    });
    ui.on_player_pause(|| {
        with_app(|app| app.player_pause());
    });
    ui.on_player_seek(|position_ms| {
        with_app(|app| app.player_seek(position_ms as i64));
    });
    ui.on_player_skip(|delta_ms| {
        with_app(|app| app.player_skip(delta_ms as i64));
    });
    ui.on_player_bounds(|x, y, width, height| {
        with_app(|app| app.set_player_bounds(x, y, width, height));
    });
    ui.on_player_toggle_fullscreen(|| {
        with_app(|app| app.toggle_player_fullscreen());
    });
    ui.on_player_video_tap(|| {
        with_app(|app| app.player_video_tap());
    });
    ui.on_set_audio_offset(|value| {
        with_app(|app| app.set_audio_offset(value));
    });
    ui.on_set_show_notification_text(|on| {
        with_app(|app| app.set_show_notification_text(on));
    });
    ui.on_set_keep_awake(|on| {
        with_app(|app| app.set_keep_awake(on));
    });
    ui.on_set_power_saving(|on| {
        with_app(|app| app.set_power_saving(on));
    });
    ui.on_set_pause_background(|pause| {
        with_app(|app| app.set_pause_background(pause));
    });
    ui.on_set_dark(|dark| {
        with_app(|app| app.set_dark(dark));
    });
    ui.on_set_language(|mode| {
        with_app(|app| app.set_language(mode));
    });
    ui.on_share_logs(|| {
        with_app(|app| app.share_logs());
    });
    ui.on_check_updates(|| {
        with_app(|app| app.check_for_updates());
    });
    ui.on_library_query_edited(|query| {
        let query = query.to_string();
        with_app(|app| app.set_library_query(&query));
    });
    ui.on_dialog_confirm(|| {
        with_app(|app| app.dialog_confirm());
    });
    ui.on_approve_join(|| {
        with_app(|app| app.resolve_join_request(true));
    });
    ui.on_reject_join(|| {
        with_app(|app| app.resolve_join_request(false));
    });
    ui.on_toggle_ready(|| {
        with_app(|app| app.toggle_ready());
    });
}

/// Демо-состояния для визуальной проверки экранов (только debug на десктопе).
/// Включается переменной окружения `TRAINCHAT_UI_PREVIEW`, тёмная тема — `TRAINCHAT_UI_DARK=1`.
#[cfg(all(debug_assertions, not(target_os = "android")))]
impl AppController {
    fn apply_dev_preview(&self) {
        let Ok(name) = std::env::var("TRAINCHAT_UI_PREVIEW") else {
            return;
        };
        let dark = std::env::var("TRAINCHAT_UI_DARK")
            .map(|v| v == "1")
            .unwrap_or(false);
        let Some(ui) = self.ui() else { return };
        let connected_demo = |ui: &AppWindow| {
            ui.set_has_room(true);
            ui.set_connected(true);
            ui.set_is_host(true);
            ui.set_peer_name(tr!("Аня", "Anna").into());
            ui.set_peer_initial(tr!("А", "A").into());
            ui.set_local_initial(tr!("Р", "R").into());
            ui.set_status_text(tr!("Подключено", "Connected").into());
            ui.set_status_kind(3);
            ui.set_status_detail(tr!("Соединение защищено", "Connection is secure").into());
            ui.set_participants(ModelRc::from(Rc::new(VecModel::from(vec![
                ParticipantItem {
                    id: HOST_ID.into(),
                    name: tr!("Роман", "Roman").into(),
                    initial: tr!("Р", "R").into(),
                    host: true,
                    ready: true,
                    ready_text: tr!("ведущий", "host").into(),
                    is_me: true,
                },
                ParticipantItem {
                    id: "demo-guest".into(),
                    name: tr!("Аня", "Anna").into(),
                    initial: tr!("А", "A").into(),
                    host: false,
                    ready: true,
                    ready_text: tr!("готов", "ready").into(),
                    is_me: false,
                },
            ]))));
            ui.set_i_ready(true);
        };
        match name.as_str() {
            "home-movie" => {
                ui.set_has_current_movie(true);
                ui.set_current_movie_title(
                    tr!("Интерстеллар (2014)", "Interstellar (2014)").into(),
                );
                ui.set_current_movie_meta(
                    tr!("2:49:00 · 4.2 ГБ · недавно", "2:49:00 · 4.2 GB · recently").into(),
                );
            }
            "home-connected" => {
                connected_demo(&ui);
                ui.set_unread(2);
                ui.set_unread_text("2".into());
            }
            "rooms" => {
                self.rooms_model.set_vec(vec![
                    RoomItem {
                        id: "r1".into(),
                        name: tr!("Комната · Гостиная", "Room · Living room").into(),
                        role: tr!("Вы были ведущим", "You were the host").into(),
                        last: tr!("вчера", "yesterday").into(),
                        is_host: true,
                    },
                    RoomItem {
                        id: "r2".into(),
                        name: tr!("Комната · Дача", "Room · Country house").into(),
                        role: tr!("Вы были гостем", "You were a guest").into(),
                        last: tr!("3 дня назад", "3 days ago").into(),
                        is_host: false,
                    },
                ]);
                self.navigate_root(SCREEN_ROOMS);
            }
            "rooms-active" => {
                connected_demo(&ui);
                self.navigate_root(SCREEN_ROOMS);
            }
            "rooms-failed" => {
                ui.set_status_text(tr!("Ошибка", "Error").into());
                ui.set_status_kind(4);
                ui.set_status_detail(
                    tr!(
                        "Не удалось подключиться к 192.168.43.1:8988: соединение отклонено",
                        "Could not connect to 192.168.43.1:8988: connection refused"
                    )
                    .into(),
                );
                self.navigate_root(SCREEN_ROOMS);
            }
            "create" => {
                ui.set_new_room_name(tr!("Комната · Гостиная", "Room · Living room").into());
                ui.set_new_room_port("8988".into());
                self.go_create();
            }
            "create-qr" => {
                self.go_create();
                let code = format!(
                    "tc2|1|8988|dGhpcy1pcy1hLWRlbW8tcHNrLWZvci1zY3JlZW5zaG90cy1vbmx5|{}|TrainChat-Guest|trainchat1234|192.168.43.1|AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                    tr!("Комната · Гостиная", "Room · Living room")
                );
                ui.set_room_code(code.clone().into());
                ui.set_room_fingerprint("A7C2 9F10 3B4D 55E8".into());
                ui.set_host_address("192.168.43.1".into());
                ui.set_port(8988);
                if let Some(qr) = make_qr_image(&code) {
                    ui.set_qr_image(qr);
                }
            }
            "create-qr-show" => {
                self.go_create();
                let code = format!(
                    "tc2|1|8988|dGhpcy1pcy1hLWRlbW8tcHNrLWZvci1zY3JlZW5zaG90cy1vbmx5|{}|TrainChat-Guest|trainchat1234|192.168.43.1|AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                    tr!("Комната · Гостиная", "Room · Living room")
                );
                ui.set_room_code(code.clone().into());
                ui.set_room_fingerprint("A7C2 9F10 3B4D 55E8".into());
                ui.set_host_address("192.168.43.1".into());
                ui.set_port(8988);
                ui.set_show_code(true);
                if let Some(qr) = make_qr_image(&code) {
                    ui.set_qr_image(qr);
                }
            }
            "join" => {
                self.go_join();
            }
            "join-advanced" => {
                self.go_join();
                ui.set_join_advanced(true);
                ui.set_join_code("tc2|1|8988|demo".into());
                ui.set_join_host("192.168.43.1".into());
            }
            "join-error" => {
                self.go_join();
                ui.set_status_kind(4);
                ui.set_status_text(tr!("Ошибка", "Error").into());
                ui.set_status_detail(
                    tr!(
                        "Не удалось подключиться к комнате: устройство не отвечает",
                        "Could not connect to the room: the device is not responding"
                    )
                    .into(),
                );
            }
            "join-connected" => {
                connected_demo(&ui);
                self.go_join();
                ui.set_connected(true);
                ui.set_has_room(true);
                ui.set_peer_name(tr!("Аня", "Anna").into());
            }
            "chat" | "chat-menu" => {
                connected_demo(&ui);
                ui.set_messages(ModelRc::from(Rc::new(VecModel::from(vec![
                    MessageItem {
                        id: "m0".into(),
                        text: tr!(
                            "Комната открыта · ключ проверен",
                            "Room is open · key verified"
                        )
                        .into(),
                        time: "21:03".into(),
                        date_label: tr!("Сегодня", "Today").into(),
                        mine: false,
                        status: "".into(),
                        sender: "".into(),
                        has_image: false,
                        image: Image::default(),
                        system: true,
                        deleted: false,
                        reactions: "".into(),
                        edited: false,
                        reply_author: "".into(),
                        reply_text: "".into(),
                    },
                    MessageItem {
                        id: "m1".into(),
                        text: tr!("Привет! Готов смотреть?", "Hi! Ready to watch?").into(),
                        time: "21:04".into(),
                        date_label: "".into(),
                        mine: false,
                        status: "".into(),
                        sender: tr!("Аня", "Anna").into(),
                        has_image: false,
                        image: Image::default(),
                        system: false,
                        deleted: false,
                        reactions: "❤️ 1".into(),
                        edited: false,
                        reply_author: "".into(),
                        reply_text: "".into(),
                    },
                    MessageItem {
                        id: "m2".into(),
                        text: tr!(
                            "Да, начинаем. Я поставил фильм на паузу.",
                            "Yes, let's start. I paused the movie."
                        )
                        .into(),
                        time: "21:05".into(),
                        date_label: "".into(),
                        mine: true,
                        status: tr!("доставлено", "delivered").into(),
                        sender: "".into(),
                        has_image: false,
                        image: Image::default(),
                        system: false,
                        deleted: false,
                        reactions: "".into(),
                        edited: true,
                        reply_author: "".into(),
                        reply_text: "".into(),
                    },
                    MessageItem {
                        id: "m3".into(),
                        text: tr!("Принято, синхронизация идёт.", "Got it, syncing.").into(),
                        time: "21:06".into(),
                        date_label: "".into(),
                        mine: false,
                        status: "".into(),
                        sender: tr!("Аня", "Anna").into(),
                        has_image: false,
                        image: Image::default(),
                        system: false,
                        deleted: false,
                        reactions: "".into(),
                        edited: false,
                        reply_author: tr!("Вы", "You").into(),
                        reply_text: tr!(
                            "Да, начинаем. Я поставил фильм на паузу.",
                            "Yes, let's start. I paused the movie."
                        )
                        .into(),
                    },
                ]))));
                self.set_screen(SCREEN_CHAT);
                if name == "chat-menu" {
                    ui.set_selected_id("m2".into());
                    ui.set_selected_mine(true);
                    ui.set_selected_deleted(false);
                    ui.set_selected_has_image(false);
                    ui.set_selected_preview(
                        tr!(
                            "Да, начинаем. Я поставил фильм на паузу.",
                            "Yes, let's start. I paused the movie."
                        )
                        .into(),
                    );
                }
            }
            "player" => {
                connected_demo(&ui);
                ui.set_has_player_media(true);
                ui.set_has_media(true);
                ui.set_media_title(tr!("Интерстеллар (2014)", "Interstellar (2014)").into());
                ui.set_sync_label(tr!("±2 мс", "±2 ms").into());
                ui.set_playing(true);
                ui.set_position_s(1820.0);
                ui.set_duration_s(10140.0);
                ui.set_position_text("30:20".into());
                ui.set_duration_text("2:49:00".into());
                ui.set_unread(1);
                ui.set_unread_text("1".into());
                ui.set_last_chat_preview(
                    tr!(
                        "Аня: Принято, синхронизация идёт.",
                        "Anna: Got it, syncing."
                    )
                    .into(),
                );
                self.set_screen(SCREEN_PLAYER);
            }
            "player-menu" => {
                self.set_screen(SCREEN_PLAYER);
                ui.set_player_menu(true);
            }
            "library" => {
                self.navigate_root(SCREEN_LIBRARY);
                ui.set_library_count_text(tr!("Нет видео", "No videos").into());
            }
            "library-filled" => {
                self.movies_model.set_vec(vec![
                    MovieItem {
                        id: "f1".into(),
                        name: tr!("Интерстеллар (2014)", "Interstellar (2014)").into(),
                        details: tr!("2:49:00 · 4.2 ГБ · недавно", "2:49:00 · 4.2 GB · recently")
                            .into(),
                        selected: true,
                    },
                    MovieItem {
                        id: "f2".into(),
                        name: tr!("Начало (2010)", "Inception (2010)").into(),
                        details: tr!("2:28:00 · 2.1 ГБ", "2:28:00 · 2.1 GB").into(),
                        selected: false,
                    },
                    MovieItem {
                        id: "f3".into(),
                        name: tr!("Дюна: Часть вторая (2024)", "Dune: Part Two (2024)").into(),
                        details: tr!("2:46:00 · 5.8 ГБ", "2:46:00 · 5.8 GB").into(),
                        selected: false,
                    },
                ]);
                self.navigate_root(SCREEN_LIBRARY);
                ui.set_library_count_text(tr!("3 видео", "3 videos").into());
            }
            "settings" => {
                self.go_settings();
            }
            "settings-crypto" => {
                self.go_settings();
                ui.set_crypto_expanded(true);
            }
            "diagnostics" => {
                ui.set_diag_offset_text(tr!("+12 мс", "+12 ms").into());
                ui.set_diag_samples_text("14".into());
                ui.set_diag_messages_text("126".into());
                ui.set_diag_unread_text("2".into());
                ui.set_diag_addresses_text("192.168.43.1, 10.0.0.5".into());
                ui.set_logs(ModelRc::from(Rc::new(VecModel::from(vec![
                    LogItem {
                        time: "21:03:11".into(),
                        level: "INFO".into(),
                        text: tr!(
                            "TrainChat запущен: устройство «Гостиная», протокол v1",
                            "TrainChat started: device «Living room», protocol v1"
                        )
                        .into(),
                    },
                    LogItem {
                        time: "21:03:19".into(),
                        level: "INFO".into(),
                        text: tr!(
                            "Комната создана, ожидание гостя на 192.168.43.1:8988",
                            "Room created, waiting for a guest on 192.168.43.1:8988"
                        )
                        .into(),
                    },
                    LogItem {
                        time: "21:03:42".into(),
                        level: "INFO".into(),
                        text: tr!(
                            "Гость подключён: Аня (ключ проверен по QR)",
                            "Guest connected: Anna (key verified via QR)"
                        )
                        .into(),
                    },
                ]))));
                self.go_diagnostics();
            }
            "sheet" => {
                ui.set_start_sheet(true);
            }
            "dialog" => {
                ui.set_dialog_title(tr!("Закрыть комнату?", "Close the room?").into());
                ui.set_dialog_body(
                    tr!(
                        "Участники потеряют соединение с вами.",
                        "Participants will lose connection with you."
                    )
                    .into(),
                );
                ui.set_dialog_confirm_text(tr!("Закрыть", "Close").into());
                ui.set_dialog_action("close_room".into());
                ui.set_dialog_danger(true);
                ui.set_dialog_visible(true);
            }
            _ => {}
        }
        if dark {
            apply_dark(&ui, true);
        }
    }
}

#[cfg(any(test, all(target_os = "android", debug_assertions)))]
fn debug_screen_name(screen: i32) -> &'static str {
    match screen {
        SCREEN_HOME => "home",
        SCREEN_CREATE => "create",
        SCREEN_JOIN => "join",
        SCREEN_CHAT => "chat",
        SCREEN_PLAYER => "player",
        SCREEN_LIBRARY => "library",
        SCREEN_SETTINGS => "settings",
        SCREEN_DIAGNOSTICS => "diagnostics",
        SCREEN_ROOMS => "rooms",
        _ => "unknown",
    }
}

#[cfg(any(test, all(target_os = "android", debug_assertions)))]
impl AppController {
    /// B02.2: снимок тестового состояния (только чтение). Без текстов
    /// сообщений, ключей и персональных данных — только идентификаторы
    /// навигации/сессии, нужные для проверок.
    fn debug_state_json(&self) -> String {
        let state = self.state.borrow();
        let phase = self.lifecycle.borrow().phase();
        serde_json::json!({
            "screen": debug_screen_name(state.screen),
            "phase": format!("{phase:?}"),
            "role": state.role.as_str(),
            "room_id": state.room_id,
            "connected": state.connected,
            "has_session": state.session.is_some(),
            "messages": state.messages.len(),
            "english": is_english(),
        })
        .to_string()
    }
}

fn run_with_platform(
    platform: Arc<dyn Platform>,
) -> std::result::Result<(), Box<dyn std::error::Error>> {
    let data_dir = platform.data_dir();
    std::fs::create_dir_all(&data_dir)?;
    let mut store = Store::open(data_dir.join("trainchat.sqlite"))?;
    let attachment_key = platform.attachment_key();
    // Миграция at-rest ключа обязательна: при ошибке не запускаем сессию,
    // иначе история окажется нечитаемой или частично зашифрованной.
    store.set_at_rest_key(attachment_key)?;
    let store = Arc::new(Mutex::new(store));
    let default_name = platform.device_name();
    let settings_value = {
        let store_guard = store.lock().unwrap_or_else(|p| p.into_inner());
        AppSettings::load(&store_guard, &default_name)
    };
    let settings = Arc::new(Mutex::new(settings_value.clone()));
    let identity = platform.identity();
    let diagnostics = Arc::new(DiagnosticsLog::new(500));
    let app_backgrounded = Arc::new(AtomicBool::new(false));
    let engine = engine::NetworkEngine::new()?;
    let (events_tx, mut events_rx) = mpsc::unbounded_channel::<AppEvent>();
    engine.runtime().spawn(async move {
        while let Some(event) = events_rx.recv().await {
            let _ = slint::invoke_from_event_loop(move || {
                with_app(|app| app.handle_event(event));
            });
        }
    });

    let language_preference = store
        .lock()
        .ok()
        .and_then(|guard| guard.setting(SETTING_LANGUAGE).ok().flatten())
        .map(|raw| LanguagePreference::parse(&raw))
        .unwrap_or(LanguagePreference::System);
    let ui = AppWindow::new()?;
    apply_language(&ui, language_preference);
    #[cfg(not(target_os = "android"))]
    ui.window().set_size(slint::LogicalSize::new(412.0, 892.0));
    let messages_model = Rc::new(VecModel::<MessageItem>::from(Vec::<MessageItem>::new()));
    let participants_model = Rc::new(VecModel::<ParticipantItem>::from(
        Vec::<ParticipantItem>::new(),
    ));
    let rooms_model = Rc::new(VecModel::<RoomItem>::from(Vec::<RoomItem>::new()));
    let movies_model = Rc::new(VecModel::<MovieItem>::from(Vec::<MovieItem>::new()));
    let logs_model = Rc::new(VecModel::<LogItem>::from(Vec::<LogItem>::new()));

    ui.set_messages(ModelRc::from(messages_model.clone()));
    ui.set_participants(ModelRc::from(participants_model.clone()));
    ui.set_rooms(ModelRc::from(rooms_model.clone()));
    ui.set_movies(ModelRc::from(movies_model.clone()));
    ui.set_logs(ModelRc::from(logs_model.clone()));
    apply_dark(&ui, settings_value.dark_theme);
    ui.set_local_initial(initial_of(&settings_value.device_name).into());
    ui.set_peer_initial("?".into());
    ui.set_pause_in_background(settings_value.pause_in_background);
    ui.set_show_text_notifications(settings_value.show_text_in_notifications);
    ui.set_keep_awake(settings_value.keep_screen_on_in_player);
    ui.set_power_saving(settings_value.power_saving);
    ui.set_audio_offset_ms(settings_value.audio_offset_ms.clamp(-500, 500) as i32);
    ui.set_audio_offset_label(local_ms_label(settings_value.audio_offset_ms).into());
    let (status_text, status_detail, status_kind) = localized_status_view(&ConnectionStatus::Idle);
    ui.set_status_text(status_text.into());
    ui.set_status_detail(status_detail.into());
    ui.set_status_kind(status_kind);
    ui.set_screen(SCREEN_HOME);

    let controller = Rc::new(AppController {
        ui: ui.as_weak(),
        platform: platform.clone(),
        identity,
        store: store.clone(),
        engine,
        events_tx: events_tx.clone(),
        lifecycle: RefCell::new(SessionLifecycle::new()),
        clock: Arc::new(now_millis),
        image_jobs: Arc::new(AtomicUsize::new(0)),
        preview_decode_active: Arc::new(AtomicBool::new(false)),
        media_scan_in_flight: Arc::new(AtomicBool::new(false)),
        media_scan_sequence: AtomicU64::new(0),
        media_scan_active: AtomicU64::new(0),
        update_check_in_flight: Arc::new(AtomicBool::new(false)),
        cleanup_retry_pending: AtomicBool::new(false),
        settings: settings.clone(),
        diagnostics: diagnostics.clone(),
        app_backgrounded: app_backgrounded.clone(),
        messages_model,
        participants_model,
        rooms_model,
        movies_model,
        logs_model,
        state: RefCell::new(UiState::new()),
    });
    APP.with(|cell| {
        *cell.borrow_mut() = Some(controller.clone());
    });
    register_callbacks(&ui);
    #[cfg(target_os = "android")]
    android_a11y::install(&ui);
    #[cfg(all(target_os = "android", debug_assertions))]
    debug_state::start(&data_dir, ui.as_weak());
    controller.refresh_rooms();
    controller.refresh_movies();
    controller.refresh_logs();
    controller.update_chat_counters();
    #[cfg(all(debug_assertions, not(target_os = "android")))]
    controller.apply_dev_preview();
    controller.log(
        LogLevel::Info,
        &tr!(
            "TrainChat запущен: устройство «{}», протокол v{}",
            "TrainChat started: device «{}», protocol v{}",
            settings_value.device_name,
            PROTOCOL_VERSION
        ),
    );
    #[cfg(all(debug_assertions, not(target_os = "android")))]
    let skip_restore = std::env::var("TRAINCHAT_UI_PREVIEW").is_ok();
    #[cfg(not(all(debug_assertions, not(target_os = "android"))))]
    let skip_restore = false;
    if !skip_restore {
        controller.restore_last_session();
    }

    let result = ui.run();
    controller.shutdown();
    APP.with(|cell| {
        cell.borrow_mut().take();
    });
    result?;
    Ok(())
}

/// Точка входа десктопной сборки (и автотестов).
#[cfg(not(target_os = "android"))]
pub fn run_desktop() -> std::result::Result<(), Box<dyn std::error::Error>> {
    let platform = platform::desktop::DesktopPlatform::new();
    run_with_platform(platform)
}

#[cfg(test)]
mod tests {
    use super::events::ConnectionStatus;
    use super::platform::{MediaAccess, MediaScanFailure, PickedVideo, parse_media_scan};
    use super::{
        APP_VERSION, ChatMessage, CleanupOutcome, HOST_ID, HostMediaPlan, MessageStatus,
        PendingReply, PreviewCache, Role, SavedSession, Store, UpdateCheckError,
        UpdateCheckOutcome, begin_update_check, chat_at_bottom, chat_date_label,
        chat_show_date_label, classify_latest_release, failed_resend_allowed,
        format_diagnostics_text, is_legacy_pairing_code, media_info_of_movie,
        next_session_boundary, parse_app_version, parse_latest_release, parse_release_fetch_result,
        parse_release_http_response, plan_host_media, plan_media_scan, resume_position_restorable,
        resume_setting_key, resume_value_to_store, room_endpoint_for_history_update,
        safe_error_code, should_autoscroll,
    };
    use trainchat_core::model::Movie;
    use trainchat_core::proto::MediaInfo;

    #[test]
    fn diagnostics_error_labels_are_static_and_keep_only_safe_categories() {
        let marker = "QR_SYNTHETIC_PSK_PRIVATE_74\nparticipant-name".to_string();
        assert_eq!(safe_error_code(&marker), "operation_failed");
        let protocol_error = trainchat_core::Error::protocol(marker);
        assert_eq!(safe_error_code(&protocol_error), "protocol_error");
    }

    #[test]
    fn diagnostics_export_redacts_synthetic_private_markers_before_sharing() {
        let log = trainchat_core::diagnostics::DiagnosticsLog::new(16);
        for marker in [
            "NAME_SYNTHETIC_9f7d",
            "NETWORK_SYNTHETIC_9f7d",
            "MESSAGE_SYNTHETIC_9f7d",
            "192.0.2.41:8988",
            "QR_SYNTHETIC_9f7d",
            "PSK_SYNTHETIC_9f7d",
            "PASSWORD_SYNTHETIC_9f7d",
            "JAVA_EXCEPTION_SYNTHETIC_9f7d",
        ] {
            let safe = safe_error_code(&marker.to_string());
            log.add(
                trainchat_core::diagnostics::LogLevel::Warn,
                &format!("operation: {safe}"),
            );
        }
        log.add(
            trainchat_core::diagnostics::LogLevel::Info,
            "peer 192.0.2.41:8988",
        );

        let entries = log.entries();
        let export = format_diagnostics_text(&entries);
        assert_eq!(entries.len(), 9);
        assert_eq!(export.lines().count(), 9);
        assert!(export.contains("[redacted]:8988"));
        assert_eq!(export.matches("operation: operation_failed").count(), 8);
        for marker in [
            "NAME_SYNTHETIC_9f7d",
            "NETWORK_SYNTHETIC_9f7d",
            "MESSAGE_SYNTHETIC_9f7d",
            "192.0.2.41",
            "QR_SYNTHETIC_9f7d",
            "PSK_SYNTHETIC_9f7d",
            "PASSWORD_SYNTHETIC_9f7d",
            "JAVA_EXCEPTION_SYNTHETIC_9f7d",
        ] {
            assert!(!export.contains(marker), "private marker leaked: {marker}");
        }
    }

    fn picked(name: &str, path: &str, size: Option<i64>, duration: Option<i64>) -> PickedVideo {
        PickedVideo {
            name: name.into(),
            path: path.into(),
            size_bytes: size,
            duration_ms: duration,
        }
    }

    #[test]
    fn media_scan_plan_dedups_by_path_then_name_size_duration() {
        let mut existing = movie("/storage/Movies/a.mp4", None);
        existing.name = "a.mp4".into();
        existing.size_bytes = Some(100);
        existing.duration_ms = Some(10);
        let found = vec![
            // тот же путь — дубль
            picked("renamed.mp4", "/storage/Movies/a.mp4", Some(100), Some(10)),
            // другое имя файла на диске, но SAF-запись совпала по метаданным
            picked("a.mp4", "/storage/DCIM/a.mp4", Some(100), Some(10)),
            // новый фильм
            picked("b.mp4", "/storage/Movies/b.mp4", Some(200), Some(20)),
            // дубль внутри самой выдачи скана
            picked("b.mp4", "/storage/Movies/b.mp4", Some(200), Some(20)),
        ];
        let plan = plan_media_scan(&[existing], &found, MediaAccess::Full, true);
        assert_eq!(plan.add.len(), 1);
        assert_eq!(plan.add[0].path, "/storage/Movies/b.mp4");
        assert!(plan.remove_ids.is_empty());
    }

    #[test]
    fn media_scan_plan_requires_size_for_fuzzy_dedup() {
        let mut existing = movie("/storage/Movies/a.mp4", None);
        existing.name = "a.mp4".into();
        let found = vec![picked("a.mp4", "/storage/other/a.mp4", None, None)];
        let plan = plan_media_scan(&[existing], &found, MediaAccess::Full, true);
        // Без размера совпадение имени недостаточно: это другой файл.
        assert_eq!(plan.add.len(), 1);
    }

    #[test]
    fn media_scan_plan_removes_missing_only_on_complete_full_access() {
        let mut gone = movie("/storage/Movies/gone.mp4", None);
        gone.id = "gone".into();
        let mut saf = movie("content://media/external/video/media/7", None);
        saf.id = "saf".into();
        let existing = vec![gone, saf];
        // Partial: система скрывает не выбранные файлы — ничего не удаляем.
        let plan = plan_media_scan(&existing, &[], MediaAccess::Partial, true);
        assert!(plan.remove_ids.is_empty());
        // Full, но список обрезан лимитом: отсутствующие могут быть за обрезкой.
        let plan = plan_media_scan(&existing, &[], MediaAccess::Full, false);
        assert!(plan.remove_ids.is_empty());
        // Полный доступ и полный список: файловую запись удаляем, SAF (URI)
        // скан по пути не представляет — её не трогаем.
        let plan = plan_media_scan(&existing, &[], MediaAccess::Full, true);
        assert_eq!(plan.remove_ids, vec!["gone"]);
    }

    #[test]
    fn media_scan_wire_outcomes_match_java_contract_and_preserve_or_remove_safely() {
        let mut existing = movie("/storage/Movies/a.mp4", None);
        existing.id = "a".into();
        let existing = vec![existing];

        // R19: успешный пустой скан (full + complete=1) — подтверждённое
        // отсутствие файла, запись удаляется.
        let empty = parse_media_scan("v1\tfull\t1\n").expect("complete empty scan");
        assert_eq!(empty.access, MediaAccess::Full);
        assert!(empty.complete);
        assert!(empty.videos.is_empty());
        let plan = plan_media_scan(&existing, &empty.videos, empty.access, empty.complete);
        assert_eq!(plan.remove_ids, vec!["a"]);

        // Неполный скан (лимит 200 / прерванный обход) и частичный доступ —
        // удалять ничего нельзя.
        let incomplete = parse_media_scan("v1\tfull\t0\n").expect("incomplete scan");
        assert!(!incomplete.complete);
        assert!(
            plan_media_scan(
                &existing,
                &incomplete.videos,
                incomplete.access,
                incomplete.complete
            )
            .remove_ids
            .is_empty()
        );
        let partial = parse_media_scan("v1\tpartial\t1\n").expect("partial scan");
        assert!(
            plan_media_scan(&existing, &partial.videos, partial.access, partial.complete)
                .remove_ids
                .is_empty()
        );

        // Отказ провайдера MediaStore и отзыв доступа — ошибки, а не пустой
        // успешный скан: Store не меняется.
        assert_eq!(
            parse_media_scan("v1\tnone\t0\n"),
            Err(MediaScanFailure::AccessDenied)
        );
        assert!(matches!(
            parse_media_scan("v1\terror\t0\nошибка чтения MediaStore\n"),
            Err(MediaScanFailure::Failed(detail)) if detail == "ошибка чтения MediaStore"
        ));
    }

    fn movie(path: &str, sha256: Option<&str>) -> Movie {
        Movie {
            id: "1".into(),
            name: "m".into(),
            path: path.into(),
            size_bytes: None,
            duration_ms: None,
            sha256: sha256.map(str::to_string),
            added_at_millis: 0,
            last_played_at_millis: None,
            played: false,
        }
    }

    #[test]
    fn legacy_qr_prefixes_are_detected_without_touching_new_format() {
        assert!(is_legacy_pairing_code("5|8988|psk|name|ssid|pass|addr|key"));
        assert!(is_legacy_pairing_code("4|8988|psk"));
        assert!(is_legacy_pairing_code("3|8988|psk"));
        assert!(!is_legacy_pairing_code("tc2|1|8988|psk|name"));
        assert!(!is_legacy_pairing_code("  tc2|1|8988|psk|name  "));
    }

    #[test]
    fn resume_key_uses_file_sha256_then_path_hash() {
        let sha = "ab".repeat(32);
        assert_eq!(
            resume_setting_key(&movie("/a/b.mkv", Some(&sha))),
            format!("resume_{sha}")
        );
        // Верхний регистр и пробелы нормализуются; невалидный хэш — fallback на путь.
        assert_eq!(
            resume_setting_key(&movie(
                "/a/b.mkv",
                Some(&format!(" {} ", sha.to_uppercase()))
            )),
            format!("resume_{sha}")
        );
        assert_eq!(
            resume_setting_key(&movie("/a/b.mkv", Some("ab12"))),
            resume_setting_key(&movie("/a/b.mkv", None))
        );
        let by_path = resume_setting_key(&movie("/a/b.mkv", None));
        assert_eq!(by_path, resume_setting_key(&movie("/a/b.mkv", None)));
        assert_ne!(by_path, resume_setting_key(&movie("/a/c.mkv", None)));
        assert!(by_path.starts_with("resume_") && by_path.len() == 7 + 64);
    }

    #[test]
    fn resume_values_are_clamped_near_start_and_end() {
        assert_eq!(resume_value_to_store(60_000, 3_600_000), 60_000);
        assert_eq!(resume_value_to_store(3_599_000, 3_600_000), 0);
        assert_eq!(resume_value_to_store(-5, 3_600_000), 0);
        assert_eq!(resume_value_to_store(60_000, 0), 60_000);
        assert!(!resume_position_restorable(5_000, 3_600_000));
        assert!(resume_position_restorable(5_001, 3_600_000));
        assert!(!resume_position_restorable(3_597_000, 3_600_000));
        assert!(resume_position_restorable(60_000, 0));
    }

    fn local_millis(year: i32, month: u32, day: u32, hour: u32) -> i64 {
        use chrono::TimeZone;
        chrono::Local
            .with_ymd_and_hms(year, month, day, hour, 0, 0)
            .single()
            .expect("valid local date")
            .timestamp_millis()
    }

    #[test]
    fn chat_date_labels_today_yesterday_and_older() {
        let now = local_millis(2026, 12, 17, 12);
        let today = local_millis(2026, 12, 17, 9);
        let yesterday = local_millis(2026, 12, 16, 23);
        let older = local_millis(2026, 12, 10, 9);
        assert_eq!(chat_date_label(today, now, false), "Сегодня");
        assert_eq!(chat_date_label(today, now, true), "Today");
        assert_eq!(chat_date_label(yesterday, now, false), "Вчера");
        assert_eq!(chat_date_label(yesterday, now, true), "Yesterday");
        assert_eq!(chat_date_label(older, now, false), "10.12.2026");
        // Разделитель — только перед первым сообщением дня.
        assert!(chat_show_date_label(None, today));
        assert!(!chat_show_date_label(Some(today), today + 3_600_000));
        assert!(chat_show_date_label(Some(yesterday), today));
    }

    #[test]
    fn chat_autoscroll_follows_bottom_until_user_scrolls_up() {
        // content-y у ScrollView неположителен: низ — -(content − viewport).
        assert!(chat_at_bottom(-900.0, 1000.0, 100.0));
        assert!(chat_at_bottom(-850.0, 1000.0, 100.0)); // в пределах порога
        assert!(!chat_at_bottom(-100.0, 1000.0, 100.0));
        assert!(chat_at_bottom(0.0, 100.0, 100.0)); // всё помещается
        assert!(should_autoscroll(true, true));
        assert!(!should_autoscroll(true, false));
        assert!(!should_autoscroll(false, true));
        assert!(!should_autoscroll(false, false));
    }

    #[test]
    fn session_boundary_moves_only_on_session_end_and_hosting() {
        // Конец прошлой сессии и «комната без собеседника» сдвигают границу.
        assert_eq!(
            next_session_boundary(100, &ConnectionStatus::Idle, 500),
            500
        );
        assert_eq!(
            next_session_boundary(100, &ConnectionStatus::Error("x".into()), 500),
            500
        );
        assert_eq!(
            next_session_boundary(100, &ConnectionStatus::Waiting, 500),
            500
        );
        // Connected не сдвигает уже выставленную границу: сообщения,
        // набранные во время подключения, досылаются в этой сессии.
        assert_eq!(
            next_session_boundary(100, &ConnectionStatus::Connected, 700),
            100
        );
        assert_eq!(
            next_session_boundary(0, &ConnectionStatus::Connected, 700),
            700
        );
        // Промежуточные состояния границу не трогают…
        for status in [
            ConnectionStatus::Starting,
            ConnectionStatus::Connecting,
            ConnectionStatus::AwaitingApproval,
            ConnectionStatus::Reconnecting,
        ] {
            assert_eq!(next_session_boundary(100, &status, 900), 100);
        }
        // …но старт сессии при границе 0 её выставляет (гость без Idle).
        assert_eq!(
            next_session_boundary(0, &ConnectionStatus::Connecting, 900),
            900
        );
        // Failed раньше границы не досылается новому собеседнику.
        assert!(!failed_resend_allowed(499, 500));
        assert!(failed_resend_allowed(500, 500));
        assert!(failed_resend_allowed(501, 500));
    }

    fn media_info(name: &str, size: Option<i64>, duration: Option<i64>) -> MediaInfo {
        MediaInfo {
            name: Some(name.into()),
            size_bytes: size,
            duration_ms: duration,
            sha256: None,
        }
    }

    #[test]
    fn host_media_plan_never_overrides_manual_selection() {
        let mut matching = movie("/m/film.mkv", None);
        matching.id = "match".into();
        matching.size_bytes = Some(100);
        matching.duration_ms = Some(10);
        let mut other = movie("/m/other.mkv", None);
        other.id = "other".into();
        other.size_bytes = Some(200);
        other.duration_ms = Some(20);
        let movies = vec![matching.clone(), other.clone()];
        let host = media_info("film.mkv", Some(100), Some(10));
        let other_info = media_info_of_movie(&other);

        // Автоподбор: совпадающий фильм, ручного выбора ещё не было.
        assert_eq!(
            plan_host_media(&movies, &host, false, None),
            HostMediaPlan::AutoSelect("match".into())
        );
        // Уже загружен совпадающий — не перезагружать (MediaUpdate мог
        // прийти повторно, сбрасывать позицию плеера нельзя).
        let match_info = media_info_of_movie(&matching);
        assert_eq!(
            plan_host_media(&movies, &host, false, Some(&match_info)),
            HostMediaPlan::AlreadyMatched
        );
        // Пользователь выбрал другое вручную — автоподбор его не перебивает.
        assert_eq!(
            plan_host_media(&movies, &host, true, Some(&other_info)),
            HostMediaPlan::ManualDifferent
        );
        // Совпадений в медиатеке нет.
        let unknown = media_info("missing.mkv", Some(999), Some(99));
        assert_eq!(
            plan_host_media(&movies, &unknown, false, None),
            HostMediaPlan::NoMatch
        );
    }

    #[test]
    fn plat05_app_version_matches_android_version_name() {
        assert_eq!(APP_VERSION, "3.0.0");
        assert_eq!(env!("CARGO_PKG_VERSION"), "0.1.0");
        assert_eq!(parse_app_version(APP_VERSION), Some((3, 0, 0)));
    }

    #[test]
    fn plat05_versions_parse_like_kotlin_checker() {
        assert_eq!(parse_app_version("2.4.1"), Some((2, 4, 1)));
        assert_eq!(parse_app_version("3.0.0"), Some((3, 0, 0)));
        assert_eq!(parse_app_version("v3.0.1"), Some((3, 0, 1)));
        assert_eq!(parse_app_version("3.1.0"), Some((3, 1, 0)));
        assert_eq!(parse_app_version("3.0.0-rc2"), Some((3, 0, 0)));
        assert_eq!(parse_app_version("3.0"), None);
        assert_eq!(parse_app_version("v3.0.0.1"), None);
        assert_eq!(parse_app_version("latest"), None);
    }

    #[test]
    fn plat05_latest_release_extracts_tag_and_url_and_validates_host() {
        let body = r#"{"tag_name":"v3.1.0","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v3.1.0","prerelease":false}"#;
        assert_eq!(
            parse_latest_release(body),
            Some((
                "3.1.0".to_string(),
                "https://github.com/LastBan-D/TrainChat/releases/tag/v3.1.0".to_string()
            ))
        );
        let foreign =
            r#"{"tag_name":"v3.1.0","html_url":"https://example.com/x","prerelease":false}"#;
        assert_eq!(parse_latest_release(foreign), None);
        let nested_only = r#"{"tag_name":"v3.1.0","assets":[{"html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v3.1.0"}],"prerelease":false}"#;
        assert_eq!(parse_latest_release(nested_only), None);
        let mismatched = r#"{"tag_name":"v3.1.0","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v3.2.0","prerelease":false}"#;
        assert_eq!(parse_latest_release(mismatched), None);
        let candidate = r#"{"tag_name":"v3.1.0-rc1","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v3.1.0-rc1","prerelease":true}"#;
        assert_eq!(parse_latest_release(candidate), None);
        assert_eq!(parse_latest_release("{\"tag_name\":\"v3.1.0\""), None);
    }

    #[test]
    fn plat05_classifies_newer_equal_and_older_releases() {
        let url = "https://github.com/LastBan-D/TrainChat/releases/tag/v3.1.0".to_string();
        assert_eq!(
            classify_latest_release("3.0.0", ("3.1.0".into(), url.clone())),
            Ok(UpdateCheckOutcome::UpdateAvailable {
                version: "3.1.0".into(),
                url
            })
        );
        assert_eq!(
            classify_latest_release("3.0.0", ("3.0.0".into(), "u".into())),
            Ok(UpdateCheckOutcome::UpToDate {
                version: "3.0.0".into()
            })
        );
        assert_eq!(
            classify_latest_release("garbage", ("3.0.0".into(), "u".into())),
            Err(UpdateCheckError::InvalidResponse)
        );
        assert_eq!(
            classify_latest_release("3.0.0", ("2.4.1".into(), "u".into())),
            Ok(UpdateCheckOutcome::UpToDate {
                version: "2.4.1".into()
            })
        );
    }

    #[test]
    fn plat05_update_check_rejects_duplicate_tap_while_request_is_in_flight() {
        use std::sync::atomic::{AtomicBool, Ordering};

        let in_flight = AtomicBool::new(false);
        assert!(begin_update_check(&in_flight));
        assert!(!begin_update_check(&in_flight));
        in_flight.store(false, Ordering::SeqCst);
        assert!(begin_update_check(&in_flight));
    }

    #[test]
    fn plat05_http_statuses_map_to_kotlin_reasons() {
        let ok = "HTTP/1.1 200 OK\r\n\r\n{\"tag_name\":\"v9.9.9\",\"html_url\":\"https://github.com/LastBan-D/TrainChat/releases/tag/v9.9.9\"}";
        assert!(parse_release_http_response(ok).is_ok());
        for status in [403, 429, 500, 503] {
            let response = format!("HTTP/1.1 {status} X\r\n\r\nnope");
            assert_eq!(
                parse_release_http_response(&response),
                Err(UpdateCheckError::ServiceUnavailable),
                "{status}"
            );
        }
        assert_eq!(
            parse_release_http_response("HTTP/1.1 404 Not Found\r\n\r\nnope"),
            Err(UpdateCheckError::Network)
        );
        assert_eq!(
            parse_release_http_response("HTTP/1.1 200 OK\r\n\r\n{}"),
            Err(UpdateCheckError::InvalidResponse)
        );
        assert_eq!(
            parse_release_http_response("HTTP/1.1 200 OK\r\n\r\n!BODY_TOO_LARGE"),
            Err(UpdateCheckError::InvalidResponse)
        );
        assert_eq!(
            parse_release_http_response("garbage"),
            Err(UpdateCheckError::InvalidResponse)
        );
        assert_eq!(
            parse_release_fetch_result(Err("network unavailable".into())),
            Err(UpdateCheckError::Network)
        );
        assert_eq!(
            parse_release_fetch_result(Ok(String::new())),
            Err(UpdateCheckError::Network)
        );
    }

    #[test]
    fn preview_cache_evicts_least_recently_used() {
        use slint::Image;
        let mut cache = PreviewCache::default();
        cache.insert("a".into(), Image::default(), 0);
        cache.insert("b".into(), Image::default(), 0);
        // Доступ к «a» делает её свежей.
        assert!(cache.get("a").is_some());
        // Ещё MAX-1 записей: всего MAX+1 — вытеснится только «b».
        for index in 0..(super::MAX_PREVIEW_CACHE_ENTRIES - 1) {
            cache.insert(format!("m{index}"), Image::default(), 0);
        }
        assert_eq!(cache.entries.len(), super::MAX_PREVIEW_CACHE_ENTRIES);
        assert!(cache.contains("a"), "свежая запись должна выжить");
        assert!(!cache.contains("b"), "least-recently-used вытеснен первой");
    }

    // ── R07: привязка быстрого ответа к комнате/действию ───────────────

    fn r07_reply(room: &str, action: &str, text: &str, now: i64) -> PendingReply {
        PendingReply::new(
            super::pending_reply_message_id(room, action),
            room.into(),
            action.into(),
            text.into(),
            now,
        )
        .unwrap()
    }

    #[test]
    fn r07_pending_reply_decision_covers_memory_disk_ttl_and_room() {
        use super::{PendingReplyDecision, decide_pending_reply, pending_reply_message_id};
        use crate::session::{PENDING_REPLY_TTL_MS, PendingReplyLoad};

        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        let room = "room-a";
        let memory = r07_reply(room, "act-ram", "из памяти", now);
        let disk = r07_reply(room, "act-disk", "с диска", now);

        // ни RAM, ни диска
        assert_eq!(
            decide_pending_reply(None, &store, room, now + 1),
            PendingReplyDecision::None
        );
        // только RAM (диск не сохранился)
        assert_eq!(
            decide_pending_reply(Some(memory.clone()), &store, room, now + 1),
            PendingReplyDecision::Send(memory.clone())
        );
        // только диск (RAM пуста после смерти процесса)
        assert!(disk.save(&store));
        assert_eq!(
            decide_pending_reply(None, &store, room, now + 2),
            PendingReplyDecision::Send(disk.clone())
        );
        // и RAM, и диск: приоритет у RAM (действие текущего процесса)
        assert_eq!(
            decide_pending_reply(Some(memory.clone()), &store, room, now + 3),
            PendingReplyDecision::Send(memory.clone())
        );
        // RAM от другой комнаты, хотя на диске запись текущей
        let other_room = r07_reply("room-b", "act-other", "чужая комната", now);
        assert_eq!(
            decide_pending_reply(Some(other_room), &store, room, now + 4),
            PendingReplyDecision::OtherRoom
        );
        // диск от другой комнаты
        let store_b = Store::open_in_memory().unwrap();
        assert!(r07_reply("room-b", "act-b", "для b", now).save(&store_b));
        assert_eq!(
            decide_pending_reply(None, &store_b, room, now + 5),
            PendingReplyDecision::OtherRoom
        );
        // TTL: RAM-копия истекла (в т.ч. при пустом диске) — не отправлять
        let store_empty = Store::open_in_memory().unwrap();
        assert_eq!(
            decide_pending_reply(
                Some(memory.clone()),
                &store_empty,
                room,
                now + PENDING_REPLY_TTL_MS + 1
            ),
            PendingReplyDecision::None
        );
        // пустая комната — никогда не отправлять
        assert_eq!(
            decide_pending_reply(Some(memory.clone()), &store, "  ", now + 1),
            PendingReplyDecision::None
        );
        // legacy v1 без привязки (в RAM её быть не может) отклоняется и очищается
        let legacy = format!(
            "{{\"version\":1,\"room_id\":\"{room}\",\"text\":\"old\",\"saved_at_millis\":{now}}}"
        );
        store
            .set_setting(crate::session::PENDING_REPLY_KEY, &legacy)
            .unwrap();
        assert_eq!(
            decide_pending_reply(None, &store, room, now + 1),
            PendingReplyDecision::None
        );
        assert_eq!(
            PendingReply::load_checked(&store, now + 1),
            PendingReplyLoad::Missing
        );
        assert_ne!(
            pending_reply_message_id(room, "act-ram"),
            pending_reply_message_id(room, "act-disk")
        );
    }

    #[test]
    fn r07_reply_message_id_is_deterministic_and_retry_does_not_duplicate() {
        use super::pending_reply_message_id;
        use trainchat_core::model::RoomSummary;

        let first = pending_reply_message_id("room-a", "n-1");
        let repeat = pending_reply_message_id("room-a", "n-1");
        let other_action = pending_reply_message_id("room-a", "n-2");
        let other_room = pending_reply_message_id("room-b", "n-1");
        assert_eq!(
            first, repeat,
            "повтор Intent с тем же действием даёт тот же ID"
        );
        assert_ne!(first, other_action);
        assert_ne!(first, other_room);
        assert!(first.starts_with("m-") && first.len() == 22, "{first}");

        // Повторная отправка с исходным ID обновляет ту же строку Store,
        // а не создаёт дубль (дедупликация получателя по тому же ID).
        let store = Store::open_in_memory().unwrap();
        store
            .upsert_room(&RoomSummary {
                id: "room-a".into(),
                name: "Комната".into(),
                role: Role::Host,
                psk: Some(vec![5u8; 32]),
                last_connected_at_millis: 0,
                host_address: None,
                port: 8988,
                host_signing_key: None,
            })
            .unwrap();
        let mut message = ChatMessage::new_text(&first, "room-a", "ответ", 10, true);
        message.status = MessageStatus::Sending;
        message.sender_id = Some(HOST_ID.into());
        message.sender_key = Some(vec![1, 2, 3]);
        store.upsert_message(&message).unwrap();
        message.status = MessageStatus::Sent;
        store.upsert_message(&message).unwrap();
        assert_eq!(store.load_messages("room-a").unwrap().len(), 1);
    }

    #[test]
    fn r07_clear_after_confirmation_only_clears_confirmed_action() {
        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        let reply = r07_reply("room-a", "n-1", "ответ", now);
        assert!(reply.save(&store));

        // Сбой между отправкой и подтверждением: запись остаётся для повтора.
        assert_eq!(PendingReply::load(&store, now + 1), Some(reply.clone()));
        // Подтверждение другого действия не удаляет запись.
        PendingReply::clear_if_action(&store, "room-a", "n-other", now + 2);
        assert_eq!(PendingReply::load(&store, now + 3), Some(reply.clone()));
        // Подтверждение исходного действия удаляет только её.
        PendingReply::clear_if_action(&store, "room-a", "n-1", now + 4);
        assert!(PendingReply::load(&store, now + 5).is_none());
    }

    // ── R08: сброс комнат, явный выход и поздние события ────────────────

    #[test]
    fn r08_reset_clears_saved_session_pending_reply_and_trust_before_old_action() {
        use super::{PendingReplyDecision, decide_pending_reply};
        use crate::session::{PendingReplyLoad, SAVED_SESSION_KEY};
        use trainchat_core::crypto::pairing::PSK_SIZE;
        use trainchat_core::crypto::room_id::room_id_of_psk;
        use trainchat_core::model::RoomSummary;

        let store = Store::open_in_memory().unwrap();
        let psk = [9u8; PSK_SIZE];
        let room_id = room_id_of_psk(&psk);
        let now = 1_700_000_000_000;
        store
            .upsert_room(&RoomSummary {
                id: room_id.clone(),
                name: "Комната".into(),
                role: Role::Host,
                psk: Some(psk.to_vec()),
                last_connected_at_millis: 1,
                host_address: None,
                port: 8988,
                host_signing_key: None,
            })
            .unwrap();
        let reply = r07_reply(&room_id, "n-old", "старый ответ", now);
        assert!(reply.save(&store));
        SavedSession::new(
            Role::Host,
            room_id.clone(),
            "Комната".into(),
            psk.to_vec(),
            8988,
            None,
            None,
            now,
        )
        .save(&store);
        store
            .set_setting(&format!("trusted_guests_v1:{room_id}"), "[\"guest\"]")
            .unwrap();
        store.set_setting("unrelated_setting", "keep").unwrap();

        assert!(matches!(
            store.clear_rooms().unwrap(),
            CleanupOutcome::Clean
        ));

        // После сброса и «перезапуска»: ни сессии, ни ответа, ни доверия.
        assert!(SavedSession::load(&store, now + 1).is_none());
        assert!(PendingReply::load(&store, now + 1).is_none());
        assert_eq!(
            PendingReply::load_checked(&store, now + 1),
            PendingReplyLoad::Missing
        );
        assert_eq!(store.setting(SAVED_SESSION_KEY).unwrap().as_deref(), None);
        assert_eq!(
            store
                .setting(&format!("trusted_guests_v1:{room_id}"))
                .unwrap(),
            None
        );
        // Старый Intent после сброса не находит привязанного ответа.
        assert_eq!(
            decide_pending_reply(None, &store, &room_id, now + 2),
            PendingReplyDecision::None
        );
        // Несвязанная настройка сохранена.
        assert_eq!(
            store.setting("unrelated_setting").unwrap().as_deref(),
            Some("keep")
        );
    }

    #[test]
    fn r10_room_endpoint_prefers_confirmed_guest_session_over_stale_ui_port() {
        let now = 1_700_000_000_000;
        let saved = SavedSession::new(
            Role::Guest,
            "room-g".into(),
            "Комната".into(),
            vec![6u8; 32],
            51_234,
            Some("127.0.0.1".into()),
            None,
            now,
        );
        // R10: комната гостя получает подтверждённый порт из SavedSession,
        // даже если поля UI всё ещё показывают старый порт.
        assert_eq!(
            room_endpoint_for_history_update(
                Role::Guest,
                "room-g",
                "127.0.0.1",
                47_632,
                Some(&saved)
            ),
            (Some("127.0.0.1".into()), 51_234)
        );
        // Другая комната — используются поля UI.
        assert_eq!(
            room_endpoint_for_history_update(
                Role::Guest,
                "room-other",
                "10.0.0.2",
                47_632,
                Some(&saved)
            ),
            (Some("10.0.0.2".into()), 47_632)
        );
        // Хост и отсутствие сессии — поля UI (пустой адрес → None).
        assert_eq!(
            room_endpoint_for_history_update(Role::Host, "room-g", "", 8988, Some(&saved)),
            (None, 8988)
        );
        assert_eq!(
            room_endpoint_for_history_update(Role::Guest, "room-g", "10.0.0.2", 47_632, None),
            (Some("10.0.0.2".into()), 47_632)
        );
    }

    #[test]
    fn r08_explicit_exit_keeps_history_and_trust_but_clears_pending_reply() {
        let store = Store::open_in_memory().unwrap();
        let now = 1_700_000_000_000;
        let room_id = "room-exit";
        store
            .upsert_room(&trainchat_core::model::RoomSummary {
                id: room_id.into(),
                name: "Комната".into(),
                role: Role::Host,
                psk: Some(vec![4u8; 32]),
                last_connected_at_millis: 1,
                host_address: None,
                port: 8988,
                host_signing_key: None,
            })
            .unwrap();
        let message = ChatMessage::new_text("m1", room_id, "история", 1, true);
        store.upsert_message(&message).unwrap();
        let reply = r07_reply(room_id, "n-exit", "неотправленный", now);
        assert!(reply.save(&store));
        store
            .set_setting(&format!("trusted_guests_v1:{room_id}"), "[\"trusted\"]")
            .unwrap();
        SavedSession::new(
            Role::Host,
            room_id.into(),
            "Комната".into(),
            vec![4u8; 32],
            8988,
            None,
            None,
            now,
        )
        .save(&store);

        // R08: явный выход делает clear_transient_session_state() —
        // PendingReply::clear + SavedSession::clear, но НЕ clear_rooms.
        PendingReply::clear(&store);
        SavedSession::clear(&store);

        assert!(PendingReply::load(&store, now + 1).is_none());
        assert!(SavedSession::load(&store, now + 1).is_none());
        // История сообщений, комнаты и доверие сохранены.
        assert_eq!(store.load_messages(room_id).unwrap(), vec![message]);
        assert_eq!(store.rooms().unwrap().len(), 1);
        assert_eq!(
            store
                .setting(&format!("trusted_guests_v1:{room_id}"))
                .unwrap()
                .as_deref(),
            Some("[\"trusted\"]")
        );
    }
}

/// B04: тесты `AppController` без Slint-окна (мёртвый `Weak`), с подставными
/// `Platform`, in-memory `Store` и часами.
#[cfg(test)]
mod b04 {
    use std::cell::{Cell, RefCell};
    use std::collections::VecDeque;
    use std::path::PathBuf;
    use std::rc::Rc;
    use std::sync::atomic::{AtomicBool, AtomicI64, AtomicUsize, Ordering};
    use std::sync::{Arc, Mutex};

    use slint::{Model, VecModel};
    use tokio::sync::mpsc;

    use trainchat_core::crypto::identity::{DeviceSigner, SoftwareIdentity};
    use trainchat_core::crypto::room_id::room_id_of_psk;
    use trainchat_core::diagnostics::{DiagnosticsLog, LogLevel};
    use trainchat_core::model::{ChatMessage, Movie, Role};
    use trainchat_core::storage::Store;

    use crate::controller_core::{SessionLifecycle, SessionPhase};
    use crate::engine::NetworkEngine;
    use crate::events::{AppEvent, ConnectionStatus};
    use crate::platform::{
        EventQueue, MediaAccess, MediaScanFailure, MediaScanResult, PickedVideo, Platform,
        PlatformEvent,
    };
    use crate::session::{PendingReply, SAVED_SESSION_TTL_MS, SavedSession};
    use crate::settings::AppSettings;
    use crate::{
        APP, AppController, LogItem, MessageItem, MovieItem, ParticipantItem, RoomItem,
        SCREEN_HOME, SCREEN_JOIN, UiState, with_app,
    };

    type PlatformHook = Rc<dyn Fn(&str)>;

    thread_local! {
        /// Хук, вызываемый подставной платформой в момент каждого внешнего
        /// вызова: так тест проверяет, что контроллер не держит RefCell.
        static PLATFORM_HOOK: RefCell<Option<PlatformHook>> = const { RefCell::new(None) };
    }

    #[derive(Default)]
    struct RecordingPlatform {
        identity: Option<Arc<dyn DeviceSigner>>,
        events: EventQueue,
        calls: Mutex<Vec<String>>,
        scan_results: Mutex<VecDeque<std::result::Result<MediaScanResult, MediaScanFailure>>>,
        scan_calls: AtomicUsize,
        pushed_events: AtomicUsize,
        scan_gate: Mutex<Option<std::sync::mpsc::Receiver<()>>>,
    }

    impl RecordingPlatform {
        fn new(identity: Arc<dyn DeviceSigner>) -> Self {
            Self {
                identity: Some(identity),
                ..Self::default()
            }
        }

        fn push_scan_result(&self, result: std::result::Result<MediaScanResult, MediaScanFailure>) {
            self.scan_results.lock().unwrap().push_back(result);
        }

        fn arm_scan_gate(&self) -> std::sync::mpsc::Sender<()> {
            let (sender, receiver) = std::sync::mpsc::channel();
            *self.scan_gate.lock().unwrap() = Some(receiver);
            sender
        }

        fn scan_calls(&self) -> usize {
            self.scan_calls.load(Ordering::SeqCst)
        }

        fn pushed_events(&self) -> usize {
            self.pushed_events.load(Ordering::SeqCst)
        }

        fn record(&self, call: impl Into<String>) {
            let call = call.into();
            self.calls.lock().unwrap().push(call.clone());
            PLATFORM_HOOK.with(|hook| {
                let hook = hook.borrow().clone();
                if let Some(hook) = hook {
                    hook(&call);
                }
            });
        }

        fn calls(&self) -> Vec<String> {
            self.calls.lock().unwrap().clone()
        }

        fn clear_calls(&self) {
            self.calls.lock().unwrap().clear();
        }

        fn count(&self, prefix: &str) -> usize {
            self.calls
                .lock()
                .unwrap()
                .iter()
                .filter(|call| call.starts_with(prefix))
                .count()
        }
    }

    impl Platform for RecordingPlatform {
        fn data_dir(&self) -> PathBuf {
            PathBuf::from("unused-b04")
        }

        fn device_name(&self) -> String {
            "Test Device".into()
        }

        fn device_id(&self) -> String {
            "test-device-id".into()
        }

        fn identity(&self) -> Arc<dyn DeviceSigner> {
            self.identity
                .clone()
                .expect("RecordingPlatform создан с identity")
        }

        fn attachment_key(&self) -> [u8; 32] {
            [7; 32]
        }

        fn take_events(&self) -> Vec<PlatformEvent> {
            self.events.drain()
        }

        fn scan_media_store(&self) -> std::result::Result<MediaScanResult, MediaScanFailure> {
            self.scan_calls.fetch_add(1, Ordering::SeqCst);
            let gate = self.scan_gate.lock().unwrap().take();
            if let Some(receiver) = gate {
                let _ = receiver.recv();
            }
            self.scan_results
                .lock()
                .unwrap()
                .pop_front()
                .unwrap_or(Err(MediaScanFailure::Unsupported))
        }

        fn push_event(&self, event: PlatformEvent) {
            self.events.push(event);
            self.pushed_events.fetch_add(1, Ordering::SeqCst);
        }

        fn set_foreground_service(&self, active: bool, _title: &str, text: &str) {
            self.record(format!("foreground:{active}:{text}"));
        }

        fn notify_message(&self, room_id: &str, _action_id: &str, sender: &str, text: &str) {
            self.record(format!("notify:{room_id}:{sender}:{text}"));
        }

        fn cancel_chat_notification(&self) {
            self.record("cancel_notification");
        }

        fn copy_text(&self, _text: &str) {
            self.record("copy_text");
        }

        fn set_secure_screen(&self, secure: bool) {
            self.record(format!("secure:{secure}"));
        }

        fn set_keep_screen_on(&self, on: bool) {
            self.record(format!("keep_screen_on:{on}"));
        }

        fn exit_app(&self) {
            self.record("exit_app");
        }

        fn player_load(&self, path: &str) {
            self.record(format!("player_load:{path}"));
        }

        fn player_pause(&self) {
            self.record("player_pause");
        }

        fn player_release(&self) {
            self.record("player_release");
        }

        fn local_address(&self) -> Option<String> {
            None
        }

        fn local_addresses(&self) -> Vec<crate::platform::LocalIfaceAddress> {
            Vec::new()
        }
    }

    struct Harness {
        controller: Rc<AppController>,
        platform: Arc<RecordingPlatform>,
        clock: Arc<AtomicI64>,
    }

    impl Harness {
        fn new(now: i64) -> Self {
            let mut store = Store::open_in_memory().unwrap();
            store.set_at_rest_key([7u8; 32]).unwrap();
            Self::with_store(now, store)
        }

        fn with_store(now: i64, store: Store) -> Self {
            let identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
            let platform = Arc::new(RecordingPlatform::new(identity.clone()));
            let store = Arc::new(Mutex::new(store));
            let settings = Arc::new(Mutex::new(AppSettings::load(
                &store.lock().unwrap(),
                "Test Device",
            )));
            let clock = Arc::new(AtomicI64::new(now));
            let clock_fn = clock.clone();
            let (events_tx, _events_rx) = mpsc::unbounded_channel::<AppEvent>();
            let controller = Rc::new(AppController {
                ui: Default::default(),
                platform: platform.clone(),
                identity,
                store,
                engine: NetworkEngine::new().unwrap(),
                events_tx,
                lifecycle: RefCell::new(SessionLifecycle::new()),
                clock: Arc::new(move || clock_fn.load(Ordering::SeqCst)),
                image_jobs: Arc::new(AtomicUsize::new(0)),
                preview_decode_active: Arc::new(AtomicBool::new(false)),
                media_scan_in_flight: Arc::new(AtomicBool::new(false)),
                media_scan_sequence: std::sync::atomic::AtomicU64::new(0),
                media_scan_active: std::sync::atomic::AtomicU64::new(0),
                update_check_in_flight: Arc::new(AtomicBool::new(false)),
                cleanup_retry_pending: AtomicBool::new(false),
                settings,
                diagnostics: Arc::new(DiagnosticsLog::new(500)),
                app_backgrounded: Arc::new(AtomicBool::new(false)),
                messages_model: Rc::new(VecModel::<MessageItem>::from(Vec::<MessageItem>::new())),
                participants_model: Rc::new(VecModel::<ParticipantItem>::from(Vec::<
                    ParticipantItem,
                >::new(
                ))),
                rooms_model: Rc::new(VecModel::<RoomItem>::from(Vec::<RoomItem>::new())),
                movies_model: Rc::new(VecModel::<MovieItem>::from(Vec::<MovieItem>::new())),
                logs_model: Rc::new(VecModel::<LogItem>::from(Vec::<LogItem>::new())),
                state: RefCell::new(UiState::new()),
            });
            Self {
                controller,
                platform,
                clock,
            }
        }

        fn now(&self) -> i64 {
            self.clock.load(Ordering::SeqCst)
        }

        fn set_now(&self, now: i64) {
            self.clock.store(now, Ordering::SeqCst);
        }

        fn saved(&self) -> Option<SavedSession> {
            let store = self.controller.store.lock().unwrap();
            SavedSession::load(&store, self.now())
        }

        fn save_session(&self, session: &SavedSession) {
            assert!(session.save(&self.controller.store.lock().unwrap()));
        }

        fn room_ids(&self) -> Vec<String> {
            let mut ids: Vec<String> = self
                .controller
                .store
                .lock()
                .unwrap()
                .rooms()
                .unwrap()
                .into_iter()
                .map(|room| room.id)
                .collect();
            ids.sort();
            ids
        }
    }

    fn peer_joined(room_id: &str) -> AppEvent {
        AppEvent::PeerJoined {
            id: "peer-b".into(),
            name: "Host B".into(),
            room_id: room_id.into(),
            host_key: None,
            host_address: None,
            host_port: None,
        }
    }

    #[test]
    fn b04_connect_a_leave_connect_b_drops_late_a_and_repeats_b_once() {
        let now = 1_700_000_000_000;
        let harness = Harness::new(now);
        let controller = &harness.controller;
        let psk_a = [11u8; 32];
        let psk_b = [22u8; 32];
        let room_a = room_id_of_psk(&psk_a);
        let room_b = room_id_of_psk(&psk_b);

        // Запуск A: новая сессия гостя, Store и Platform получают эффекты A.
        assert!(controller.start_guest_room(
            "127.0.0.1".into(),
            65_534,
            psk_a,
            "Host A".into(),
            None,
            None,
        ));
        let epoch_a = controller.lifecycle.borrow().epoch();
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Joining);
        assert_eq!(controller.state.borrow().room_id, room_a);
        assert!(controller.state.borrow().session.is_some());
        assert_eq!(harness.saved().unwrap().room_id, room_a);
        assert_eq!(harness.room_ids(), vec![room_a.clone()]);
        assert_eq!(harness.platform.count("foreground:true"), 1);

        // Незавершённый быстрый ответ A тоже должен исчезнуть при выходе.
        let reply = PendingReply::new(
            "m-a".into(),
            room_a.clone(),
            "n-a".into(),
            "ответ A".into(),
            now,
        )
        .unwrap();
        assert!(reply.save(&controller.store.lock().unwrap()));

        // Выход: сессия остановлена, Store/Platform/уведомления очищены,
        // история комнаты A сохранена.
        harness.platform.clear_calls();
        controller.disconnect();
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Left);
        assert!(controller.state.borrow().room_id.is_empty());
        assert!(controller.state.borrow().session.is_none());
        assert_eq!(controller.state.borrow().screen, SCREEN_HOME);
        assert_eq!(
            controller.state.borrow().connection_status,
            ConnectionStatus::Idle
        );
        assert!(harness.saved().is_none());
        let store = controller.store.lock().unwrap();
        assert!(PendingReply::load(&store, now).is_none());
        drop(store);
        assert_eq!(harness.room_ids(), vec![room_a.clone()]);
        assert_eq!(harness.platform.count("foreground:false"), 1);
        assert_eq!(harness.platform.count("cancel_notification"), 1);
        assert_eq!(harness.platform.count("player_release"), 1);

        // Подключение B: новое поколение, Store/Platform снова относятся к B.
        harness.platform.clear_calls();
        assert!(controller.start_guest_room(
            "127.0.0.1".into(),
            65_533,
            psk_b,
            "Host B".into(),
            None,
            None,
        ));
        let epoch_b = controller.lifecycle.borrow().epoch();
        assert!(epoch_b > epoch_a + 1);
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Joining);
        assert_eq!(controller.state.borrow().room_id, room_b);
        assert_eq!(harness.saved().unwrap().room_id, room_b);
        assert_eq!(harness.platform.count("foreground:true"), 1);
        let mut expected_rooms = vec![room_a.clone(), room_b.clone()];
        expected_rooms.sort();
        assert_eq!(harness.room_ids(), expected_rooms);

        // Поздние события поколения A (и комната A в них) отбрасываются:
        // выбранная комната B, Store, Platform и уведомления не меняются.
        let calls_before_late = harness.platform.calls();
        let rooms_before_late = harness.room_ids();
        for late in [
            peer_joined(&room_a),
            AppEvent::Status(ConnectionStatus::Connected),
            AppEvent::MessageUpsert {
                message: ChatMessage::new_text("m-late-a", &room_a, "позднее A", now, false),
            },
        ] {
            controller.handle_event(AppEvent::Session {
                epoch: epoch_a,
                event: Box::new(late),
            });
        }
        assert_eq!(controller.state.borrow().room_id, room_b);
        assert!(!controller.state.borrow().connected);
        assert!(controller.state.borrow().messages.is_empty());
        assert_eq!(harness.platform.calls(), calls_before_late);
        assert_eq!(harness.room_ids(), rooms_before_late);

        // Текущее событие B применяется; повтор B не дублирует эффекты.
        controller.handle_event(AppEvent::Session {
            epoch: epoch_b,
            event: Box::new(peer_joined(&room_b)),
        });
        assert!(controller.state.borrow().connected);
        assert_eq!(controller.state.borrow().peer_id.as_deref(), Some("peer-b"));
        assert_eq!(
            controller.lifecycle.borrow().phase(),
            SessionPhase::Connected
        );
        let calls_after_join = harness.platform.calls();
        let rooms_after_join = harness.room_ids();

        controller.handle_event(AppEvent::Session {
            epoch: epoch_b,
            event: Box::new(peer_joined(&room_b)),
        });
        assert_eq!(controller.state.borrow().room_id, room_b);
        assert!(controller.state.borrow().connected);
        assert_eq!(controller.state.borrow().peer_id.as_deref(), Some("peer-b"));
        assert_eq!(harness.platform.calls(), calls_after_join);
        assert_eq!(harness.room_ids(), rooms_after_join);

        // Входящее сообщение B уведомляет один раз; повтор не уведомляет снова.
        let mut message = ChatMessage::new_text("m-b", &room_b, "привет B", now, false);
        message.sender_id = Some("peer-b".into());
        message.sender_name = Some("Host B".into());
        let upsert_b = |epoch: u64| AppEvent::Session {
            epoch,
            event: Box::new(AppEvent::MessageUpsert {
                message: message.clone(),
            }),
        };
        let notifications_before = harness.platform.count("notify:");
        controller.handle_event(upsert_b(epoch_b));
        assert_eq!(harness.platform.count("notify:"), notifications_before + 1);
        controller.handle_event(upsert_b(epoch_b));
        assert_eq!(harness.platform.count("notify:"), notifications_before + 1);
        assert_eq!(controller.state.borrow().room_id, room_b);
        assert_eq!(controller.state.borrow().messages.len(), 1);
        assert!(controller.state.borrow().messages.contains_key("m-b"));

        // Уход собеседника возвращает Joining, повторный PeerJoined снова
        // переводит в Connected (эффект MarkConnected не «залипает»).
        controller.handle_event(AppEvent::Session {
            epoch: epoch_b,
            event: Box::new(AppEvent::PeerLeft {
                name: "Host B".into(),
                room_id: room_b.clone(),
            }),
        });
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Joining);
        assert!(!controller.state.borrow().connected);
        controller.handle_event(AppEvent::Session {
            epoch: epoch_b,
            event: Box::new(peer_joined(&room_b)),
        });
        assert_eq!(
            controller.lifecycle.borrow().phase(),
            SessionPhase::Connected
        );
        assert!(controller.state.borrow().connected);

        // Закрытие окна: после shutdown никакие события не дают эффектов.
        controller.shutdown();
        assert!(controller.lifecycle.borrow().is_closed());
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Left);
        assert!(controller.state.borrow().session.is_none());
        assert!(!controller.state.borrow().connected);
        let calls_after_close = harness.platform.calls();
        let rooms_after_close = harness.room_ids();
        let current_epoch = controller.lifecycle.borrow().epoch();
        controller.handle_event(AppEvent::Session {
            epoch: current_epoch,
            event: Box::new(AppEvent::Status(ConnectionStatus::Connected)),
        });
        controller.handle_event(AppEvent::Session {
            epoch: current_epoch,
            event: Box::new(peer_joined(&room_b)),
        });
        controller.handle_event(upsert_b(current_epoch));
        controller.handle_event(AppEvent::ImagePrepared {
            request_id: 7,
            room_id: room_b.clone(),
            result: Ok(vec![1, 2, 3]),
        });
        assert_eq!(harness.platform.calls(), calls_after_close);
        assert_eq!(harness.room_ids(), rooms_after_close);
        assert_eq!(controller.state.borrow().room_id, room_b);
        assert!(!controller.state.borrow().connected);
        assert!(controller.lifecycle.borrow().is_closed());

        // Закрытие окна терминально: восстановление и новый запуск после
        // shutdown ничего не меняют и не вызывают платформу.
        assert!(!controller.restore_last_session());
        assert!(!controller.start_guest_room(
            "127.0.0.1".into(),
            65_529,
            [77u8; 32],
            "Host C".into(),
            None,
            None,
        ));
        controller.start_host_room("room-c".into(), "C".into(), [78u8; 32], 65_529);
        assert_eq!(harness.platform.calls(), calls_after_close);
        assert_eq!(harness.room_ids(), rooms_after_close);
        assert_eq!(controller.state.borrow().room_id, room_b);
        assert!(controller.state.borrow().session.is_none());
        assert!(controller.lifecycle.borrow().is_closed());
    }

    #[test]
    fn b04_filters_wrong_room_and_global_events_and_uses_fake_clock_for_date_label() {
        let now = 1_700_000_000_000;
        let harness = Harness::new(now);
        let controller = &harness.controller;
        let psk_a = [71u8; 32];
        let room_a = room_id_of_psk(&psk_a);
        let psk_b = [72u8; 32];
        let room_b = room_id_of_psk(&psk_b);

        harness.save_session(&SavedSession::new(
            Role::Host,
            room_a.clone(),
            "A".into(),
            psk_a.to_vec(),
            65_531,
            None,
            None,
            now,
        ));
        assert!(controller.restore_last_session());
        let epoch_a = controller.lifecycle.borrow().epoch();
        controller.disconnect();

        assert_eq!(harness.platform.count("foreground:false"), 1);
        harness.save_session(&SavedSession::new(
            Role::Guest,
            room_b.clone(),
            "B".into(),
            psk_b.to_vec(),
            65_530,
            Some("127.0.0.1".into()),
            None,
            now,
        ));
        assert!(controller.restore_last_session());
        let epoch_b = controller.lifecycle.borrow().epoch();
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Joining);
        assert_eq!(controller.state.borrow().room_id, room_b);

        // Глобальные Log/Toast при активной сессии применяются.
        let logs_before = controller.logs_model.row_count();
        controller.handle_event(AppEvent::Log {
            level: LogLevel::Info,
            message: "b04 global".into(),
        });
        assert_eq!(controller.logs_model.row_count(), logs_before + 1);
        controller.handle_event(AppEvent::Toast("b04 toast".into()));

        // Текущее поколение B, но события чужой комнаты A отбрасываются
        // без эффектов Store/Platform/логов.
        let calls_before = harness.platform.calls();
        let rooms_before = harness.room_ids();
        let logs_before_reject = controller.logs_model.row_count();
        let diagnostics_before = controller.diagnostics.entries().len();
        for wrong in [
            peer_joined(&room_a),
            AppEvent::PeerLeft {
                name: "Host A".into(),
                room_id: room_a.clone(),
            },
            AppEvent::JoinRequest {
                id: "x".into(),
                name: "X".into(),
                room_id: room_a.clone(),
                key: vec![1u8; 65],
            },
            AppEvent::JoinRequestClosed {
                room_id: room_a.clone(),
            },
            AppEvent::MessageUpsert {
                message: ChatMessage::new_text("m-wrong", &room_a, "чужая", now, false),
            },
        ] {
            controller.handle_event(AppEvent::Session {
                epoch: epoch_b,
                event: Box::new(wrong),
            });
        }
        let current_request = controller.state.borrow().image_request_seq;
        controller.handle_event(AppEvent::ImagePrepared {
            request_id: current_request,
            room_id: room_a.clone(),
            result: Ok(vec![1]),
        });
        let wrong_room_calls = harness.platform.calls();
        // Глобальный Toast из цикла выше не вызывает платформу; сравнение
        // фиксирует отсутствие новых вызовов именно после чужих событий.
        assert_eq!(wrong_room_calls, calls_before);
        assert_eq!(harness.room_ids(), rooms_before);
        assert_eq!(controller.state.borrow().room_id, room_b);
        assert!(!controller.state.borrow().connected);
        assert!(controller.state.borrow().messages.is_empty());
        assert_eq!(controller.logs_model.row_count(), logs_before_reject);
        assert_eq!(controller.diagnostics.entries().len(), diagnostics_before);

        // Устаревшее поколение A не подключает комнату B.
        controller.handle_event(AppEvent::Session {
            epoch: epoch_a,
            event: Box::new(peer_joined(&room_b)),
        });
        assert!(!controller.state.borrow().connected);

        // Дата в MessageItem считается по подставным часам, а не системным.
        controller.handle_event(AppEvent::Session {
            epoch: epoch_b,
            event: Box::new(peer_joined(&room_b)),
        });
        let sent_at = now - 3 * 86_400_000;
        let mut message = ChatMessage::new_text("m-date", &room_b, "дата", sent_at, false);
        message.sender_id = Some("peer-b".into());
        controller.handle_event(AppEvent::Session {
            epoch: epoch_b,
            event: Box::new(AppEvent::MessageUpsert { message }),
        });
        let row = controller.messages_model.row_data(0).unwrap();
        let expected = crate::chat_date_label(sent_at, now, crate::is_english());
        assert!(!expected.is_empty());
        assert_eq!(row.date_label.as_str(), expected);

        // После shutdown глобальные Toast/Log тоже отбрасываются.
        controller.shutdown();
        let logs_after_close = controller.logs_model.row_count();
        let calls_after_close = harness.platform.calls();
        controller.handle_event(AppEvent::Toast("after close".into()));
        controller.handle_event(AppEvent::Log {
            level: LogLevel::Warn,
            message: "after close".into(),
        });
        assert_eq!(controller.logs_model.row_count(), logs_after_close);
        assert_eq!(harness.platform.calls(), calls_after_close);
    }

    #[test]
    fn b04_disconnect_blocks_events_even_with_matching_room_and_epoch() {
        let now = 1_700_000_000_000;
        let harness = Harness::new(now);
        let controller = &harness.controller;
        let psk = [44u8; 32];
        let room_id = room_id_of_psk(&psk);

        assert!(controller.start_guest_room(
            "127.0.0.1".into(),
            65_532,
            psk,
            "Host".into(),
            None,
            None,
        ));
        let epoch = controller.lifecycle.borrow().epoch();
        controller.handle_event(AppEvent::Session {
            epoch,
            event: Box::new(peer_joined(&room_id)),
        });
        assert!(controller.state.borrow().connected);

        controller.disconnect();
        let epoch_after_leave = controller.lifecycle.borrow().epoch();
        assert!(epoch_after_leave > epoch);
        harness.platform.clear_calls();

        // Прежнее поколение, «текущее» поколение после выхода и событие без
        // обёртки Session не должны менять состояние или вызывать платформу.
        controller.handle_event(AppEvent::Session {
            epoch,
            event: Box::new(peer_joined(&room_id)),
        });
        controller.handle_event(AppEvent::Session {
            epoch: epoch_after_leave,
            event: Box::new(AppEvent::Status(ConnectionStatus::Connected)),
        });
        controller.handle_event(AppEvent::MessageUpsert {
            message: ChatMessage::new_text("m-after", &room_id, "после выхода", now, false),
        });
        controller.handle_event(AppEvent::ImagePrepared {
            request_id: 1,
            room_id: room_id.clone(),
            result: Ok(vec![1, 2, 3]),
        });

        assert!(harness.platform.calls().is_empty());
        assert!(controller.state.borrow().room_id.is_empty());
        assert!(controller.state.borrow().messages.is_empty());
        assert!(!controller.state.borrow().connected);
        assert!(controller.state.borrow().session.is_none());
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Left);
        assert!(harness.saved().is_none());
        assert!(harness.platform.count("notify:") == 0);
    }

    #[test]
    fn b04_restore_uses_substituted_clock_and_ttl() {
        let now = 1_700_000_000_000;
        let harness = Harness::new(now);
        let controller = &harness.controller;
        let psk = [33u8; 32];
        let room_id = room_id_of_psk(&psk);
        let saved_host = SavedSession::new(
            Role::Host,
            room_id.clone(),
            "Room".into(),
            psk.to_vec(),
            65_531,
            None,
            None,
            now,
        );
        harness.save_session(&saved_host);

        // Просроченная запись по подставным часам не запускает сессию.
        harness.set_now(now + SAVED_SESSION_TTL_MS);
        assert!(!controller.restore_last_session());
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Idle);
        assert!(controller.state.borrow().session.is_none());
        assert!(harness.platform.calls().is_empty());

        // В пределах TTL (по тем же часам) сохранённый хост восстанавливается:
        // Restoring → Hosting, комната выбрана.
        harness.set_now(now + SAVED_SESSION_TTL_MS - 1);
        harness.save_session(&saved_host);
        assert!(controller.restore_last_session());
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Hosting);
        assert_eq!(controller.state.borrow().room_id, room_id);
        assert!(controller.state.borrow().session.is_some());
        controller.disconnect();
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Left);
        assert!(controller.state.borrow().session.is_none());

        // Восстановление гостя идёт тем же путём без Slint-полей: Joining,
        // SavedSession обновляется временем подставных часов.
        let guest_psk = [55u8; 32];
        let guest_room = room_id_of_psk(&guest_psk);
        let restore_time = now + SAVED_SESSION_TTL_MS - 1;
        harness.set_now(restore_time);
        harness.save_session(&SavedSession::new(
            Role::Guest,
            guest_room.clone(),
            "Room G".into(),
            guest_psk.to_vec(),
            65_530,
            Some("127.0.0.1".into()),
            None,
            restore_time,
        ));
        assert!(controller.restore_last_session());
        assert_eq!(controller.lifecycle.borrow().phase(), SessionPhase::Joining);
        assert_eq!(controller.state.borrow().room_id, guest_room);
        assert_eq!(controller.state.borrow().screen, SCREEN_JOIN);
        assert_eq!(harness.saved().unwrap().saved_at_millis, restore_time);
        controller.shutdown();
        assert!(controller.state.borrow().session.is_none());
    }

    #[test]
    fn b04_platform_callbacks_run_without_borrowing_controller_cells() {
        let harness = Harness::new(1_700_000_000_000);
        let controller = &harness.controller;
        let violations: Rc<RefCell<Vec<String>>> = Rc::new(RefCell::new(Vec::new()));
        let hook_calls = Rc::new(Cell::new(0usize));
        let hook_controller = controller.clone();
        let hook_violations = violations.clone();
        let hook_calls_clone = hook_calls.clone();
        PLATFORM_HOOK.with(|slot| {
            *slot.borrow_mut() = Some(Rc::new(move |call: &str| {
                hook_calls_clone.set(hook_calls_clone.get() + 1);
                // Внешний вызов платформы не должен заставать RefCell занятым.
                if hook_controller.state.try_borrow_mut().is_err()
                    || hook_controller.lifecycle.try_borrow_mut().is_err()
                {
                    hook_violations.borrow_mut().push(call.to_string());
                }
            }));
        });

        let psk = [66u8; 32];
        let room_id = room_id_of_psk(&psk);
        assert!(controller.start_guest_room(
            "127.0.0.1".into(),
            65_534,
            psk,
            "Host".into(),
            None,
            None,
        ));
        let epoch = controller.lifecycle.borrow().epoch();
        controller.handle_event(AppEvent::Session {
            epoch,
            event: Box::new(peer_joined(&room_id)),
        });
        let mut message = ChatMessage::new_text("m-hook", &room_id, "текст", 1, false);
        message.sender_id = Some("peer-b".into());
        message.sender_name = Some("Host B".into());
        controller.handle_event(AppEvent::Session {
            epoch,
            event: Box::new(AppEvent::MessageUpsert { message }),
        });
        controller.disconnect();

        PLATFORM_HOOK.with(|slot| {
            slot.borrow_mut().take();
        });
        assert!(hook_calls.get() > 0, "хук платформы должен был сработать");
        assert!(
            violations.borrow().is_empty(),
            "RefCell удерживался во время вызовов платформы: {:?}",
            violations.borrow()
        );
    }

    #[test]
    fn b04_with_app_does_not_hold_app_cell_across_callback() {
        let harness = Harness::new(1_000);
        APP.with(|cell| {
            *cell.borrow_mut() = Some(harness.controller.clone());
        });
        let reentered = Cell::new(false);
        with_app(|app| {
            assert!(app.state.try_borrow_mut().is_ok());
            // Повторный вход через with_app не должен упираться в занятый APP.
            assert_eq!(with_app(|_| true), Some(true));
            reentered.set(true);
        });
        assert!(reentered.get());
        APP.with(|cell| {
            cell.borrow_mut().take();
        });
    }

    #[test]
    fn b04_debug_state_json_reflects_screen_phase_and_session() {
        let harness = Harness::new(1_700_000_000_000);
        let controller = &harness.controller;
        let initial: serde_json::Value =
            serde_json::from_str(&controller.debug_state_json()).unwrap();
        assert_eq!(initial["screen"], "home");
        assert_eq!(initial["phase"], "Idle");
        assert_eq!(initial["connected"], false);
        assert_eq!(initial["has_session"], false);

        let psk = [31u8; 32];
        let room = room_id_of_psk(&psk);
        harness.save_session(&SavedSession::new(
            Role::Host,
            room.clone(),
            "H".into(),
            psk.to_vec(),
            65_340,
            None,
            None,
            harness.now(),
        ));
        assert!(controller.restore_last_session());
        controller.go_chat();
        let running: serde_json::Value =
            serde_json::from_str(&controller.debug_state_json()).unwrap();
        assert_eq!(running["screen"], "chat");
        assert_eq!(running["phase"], "Hosting");
        assert_eq!(running["role"], "host");
        assert_eq!(running["room_id"], room.as_str());
        assert_eq!(running["has_session"], true);
        assert_eq!(running["messages"], 0);

        controller.shutdown();
        let closed: serde_json::Value =
            serde_json::from_str(&controller.debug_state_json()).unwrap();
        assert_eq!(closed["phase"], "Left");
        assert_eq!(closed["has_session"], false);
    }

    fn scan_movie(id: &str, path: &str) -> Movie {
        Movie {
            id: id.into(),
            name: "keep.mp4".into(),
            path: path.into(),
            size_bytes: Some(100),
            duration_ms: Some(10),
            sha256: None,
            added_at_millis: 1,
            last_played_at_millis: None,
            played: false,
        }
    }

    fn scan_result(
        videos: Vec<PickedVideo>,
        access: MediaAccess,
        complete: bool,
    ) -> MediaScanResult {
        MediaScanResult {
            videos,
            access,
            complete,
        }
    }

    fn wait_until(mut condition: impl FnMut() -> bool) {
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
        while !condition() {
            assert!(
                std::time::Instant::now() < deadline,
                "timed out waiting for scan worker"
            );
            std::thread::sleep(std::time::Duration::from_millis(5));
        }
    }

    #[test]
    fn r19_scan_state_is_held_until_ui_accepts_result_and_repeat_start_is_ignored() {
        let harness = Harness::new(1_700_000_000_000);
        let controller = &harness.controller;
        let release = harness.platform.arm_scan_gate();
        harness.platform.push_scan_result(Ok(scan_result(
            vec![PickedVideo {
                name: "a.mp4".into(),
                path: "/storage/Movies/a.mp4".into(),
                size_bytes: Some(100),
                duration_ms: Some(10),
            }],
            MediaAccess::Full,
            true,
        )));
        controller.start_media_scan(true);
        wait_until(|| harness.platform.scan_calls() == 1);

        // Повторный запуск во время фонового скана игнорируется.
        controller.start_media_scan(true);
        assert_eq!(harness.platform.scan_calls(), 1);

        release.send(()).unwrap();
        wait_until(|| harness.platform.pushed_events() == 1);
        // Фоновый поток завершился, но UI ещё не принял результат: состояние
        // сканирования удерживается, результат не применён, повтор запрещён.
        assert!(controller.media_scan_in_flight.load(Ordering::SeqCst));
        assert!(
            controller
                .store
                .lock()
                .unwrap()
                .movies()
                .unwrap()
                .is_empty()
        );
        controller.start_media_scan(true);
        assert_eq!(harness.platform.scan_calls(), 1);

        controller.tick();
        assert!(!controller.media_scan_in_flight.load(Ordering::SeqCst));
        assert_eq!(controller.media_scan_active.load(Ordering::SeqCst), 0);
        let movies = controller.store.lock().unwrap().movies().unwrap();
        assert_eq!(movies.len(), 1);
        assert_eq!(movies[0].path, "/storage/Movies/a.mp4");
        drop(movies);

        // После принятия результата новый скан разрешён; подтверждённый
        // полный пустой скан удаляет запись о файле.
        harness
            .platform
            .push_scan_result(Ok(scan_result(Vec::new(), MediaAccess::Full, true)));
        controller.start_media_scan(true);
        wait_until(|| harness.platform.scan_calls() == 2);
        wait_until(|| harness.platform.pushed_events() == 2);
        controller.tick();
        assert!(
            controller
                .store
                .lock()
                .unwrap()
                .movies()
                .unwrap()
                .is_empty()
        );
    }

    #[test]
    fn r19_stale_scan_result_cannot_delete_after_newer_request_or_access_revocation() {
        let harness = Harness::new(1_700_000_000_000);
        let controller = &harness.controller;
        controller
            .store
            .lock()
            .unwrap()
            .upsert_movie(&scan_movie("keep", "/storage/Movies/keep.mp4"))
            .unwrap();

        // Скан #1: отказ доступа (отзыв разрешения) — библиотека сохраняется.
        let release1 = harness.platform.arm_scan_gate();
        harness
            .platform
            .push_scan_result(Err(MediaScanFailure::AccessDenied));
        controller.start_media_scan(true);
        wait_until(|| harness.platform.scan_calls() == 1);
        release1.send(()).unwrap();
        wait_until(|| harness.platform.pushed_events() == 1);
        controller.tick();
        assert!(!controller.media_scan_in_flight.load(Ordering::SeqCst));
        assert_eq!(controller.store.lock().unwrap().movies().unwrap().len(), 1);

        // Скан #2 активен; в очередь приходит запоздалый успешный пустой
        // результат скана #1 — он не применяется и не снимает состояние #2.
        let release2 = harness.platform.arm_scan_gate();
        harness
            .platform
            .push_scan_result(Err(MediaScanFailure::AccessDenied));
        controller.start_media_scan(true);
        wait_until(|| harness.platform.scan_calls() == 2);
        harness
            .platform
            .push_event(PlatformEvent::MediaScanCompleted {
                request_id: 1,
                manual: true,
                result: Ok(scan_result(Vec::new(), MediaAccess::Full, true)),
            });
        controller.tick();
        assert_eq!(
            controller.store.lock().unwrap().movies().unwrap().len(),
            1,
            "stale complete scan must not delete an indexed movie"
        );
        assert!(
            controller.media_scan_in_flight.load(Ordering::SeqCst),
            "stale result must not clear the newer scan state"
        );
        controller.start_media_scan(true);
        assert_eq!(harness.platform.scan_calls(), 2);

        release2.send(()).unwrap();
        wait_until(|| harness.platform.pushed_events() == 3);
        controller.tick();
        assert!(!controller.media_scan_in_flight.load(Ordering::SeqCst));
        assert_eq!(controller.store.lock().unwrap().movies().unwrap().len(), 1);

        // Повтор уже после завершения скана #2 тоже игнорируется.
        controller.handle_media_scan_completed(
            1,
            true,
            Ok(scan_result(Vec::new(), MediaAccess::Full, true)),
        );
        assert_eq!(controller.store.lock().unwrap().movies().unwrap().len(), 1);
        assert!(!controller.media_scan_in_flight.load(Ordering::SeqCst));
    }

    fn reopen_movies(path: &std::path::Path) -> Vec<Movie> {
        let mut store = Store::open(path).unwrap();
        store.set_at_rest_key([7u8; 32]).unwrap();
        store.movies().unwrap()
    }

    fn run_scan_outcome(
        db_path: &std::path::Path,
        result: std::result::Result<MediaScanResult, MediaScanFailure>,
    ) -> Vec<Movie> {
        {
            let mut store = Store::open(db_path).unwrap();
            store.set_at_rest_key([7u8; 32]).unwrap();
            let harness = Harness::with_store(1_700_000_000_000, store);
            harness.platform.push_scan_result(result);
            harness.controller.start_media_scan(false);
            wait_until(|| harness.platform.pushed_events() == 1);
            harness.controller.tick();
            assert!(
                !harness
                    .controller
                    .media_scan_in_flight
                    .load(Ordering::SeqCst)
            );
            assert_eq!(
                harness.controller.media_scan_active.load(Ordering::SeqCst),
                0
            );
        }
        reopen_movies(db_path)
    }

    #[test]
    fn r19_scan_outcomes_persist_correct_library_after_store_reopen() {
        let dir = tempfile::tempdir().unwrap();
        let db_path = dir.path().join("library.sqlite");
        {
            let mut store = Store::open(&db_path).unwrap();
            store.set_at_rest_key([7u8; 32]).unwrap();
            store
                .upsert_movie(&scan_movie("keep", "/storage/Movies/keep.mp4"))
                .unwrap();
        }
        assert_eq!(reopen_movies(&db_path).len(), 1);
        let preserving_outcomes = [
            Err(MediaScanFailure::Failed("ошибка чтения MediaStore".into())),
            Err(MediaScanFailure::AccessDenied),
            Ok(scan_result(Vec::new(), MediaAccess::Full, false)),
            Ok(scan_result(Vec::new(), MediaAccess::Partial, true)),
        ];
        for result in preserving_outcomes {
            let movies = run_scan_outcome(&db_path, result);
            assert_eq!(
                movies.len(),
                1,
                "failed/incomplete/partial scan must preserve indexed movie"
            );
            assert_eq!(movies[0].path, "/storage/Movies/keep.mp4");
            assert_eq!(movies[0].size_bytes, Some(100));
            assert_eq!(movies[0].duration_ms, Some(10));
        }
        let movies = run_scan_outcome(
            &db_path,
            Ok(scan_result(Vec::new(), MediaAccess::Full, true)),
        );
        assert!(
            movies.is_empty(),
            "confirmed complete full empty scan removes missing file record"
        );
    }
}
