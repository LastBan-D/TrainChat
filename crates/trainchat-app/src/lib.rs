//! TrainChat: приложение на Rust + Slint 1.19.
//!
//! Здесь живёт UI-контроллер: он связывает Slint-окно, сетевой движок
//! (`engine.rs`), SQLite-хранилище и платформенный слой (`platform/`).

#[cfg(target_os = "android")]
mod android_entry;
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
use slint::{Image, Model, ModelRc, SharedString, VecModel};
use tokio::sync::mpsc;

use trainchat_core::chat::needs_chunks;
use trainchat_core::crypto::identity::{DeviceSigner, validate_public_key};
use trainchat_core::crypto::pairing::{PSK_SIZE, PairingPayload, validate_manual_host};
use trainchat_core::crypto::room_id::room_id_of_psk;
use trainchat_core::crypto::signing;
use trainchat_core::diagnostics::{DiagnosticsLog, LogEntry, LogLevel, redact_addresses};
use trainchat_core::model::{ChatMessage, MessageStatus, Movie, Role, RoomSummary};
use trainchat_core::proto::{
    Bytes, MediaInfo, Message, PROTOCOL_VERSION, Participant, PlaybackAction,
};
use trainchat_core::storage::Store;

use engine::{GuestConfig, HOST_ID, HostConfig, SessionHandle, build_anchor_message};
use events::{AppEvent, ConnectionStatus, now_millis};
use media_util::{
    bytes_to_slint_image, compress_image_for_chat, format_clock, format_duration, format_relative,
    format_size, make_qr_image, make_small_preview, media_info_of_movie,
};
use platform::{PickedVideo, Platform, PlatformEvent};
use session::SavedSession;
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

/// Максимальная длина текста сообщения/правки (как в приёмнике движка).
const MAX_MESSAGE_CHARS: usize = 4000;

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
    images: HashMap<String, Image>,
    rooms: Vec<RoomSummary>,
    movies: Vec<Movie>,
    selected_id: Option<String>,
    reply_to: Option<String>,
    editing_id: Option<String>,
    pending_image: Option<Vec<u8>>,
    last_typing_sent: Option<Instant>,
    host_media: Option<MediaInfo>,
    local_movie_id: Option<String>,
    current_movie: Option<Movie>,
    player_loaded: bool,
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
    /// Ответ из уведомления, ожидающий подключения (room_id, текст).
    pending_reply: Option<(String, String)>,
    /// Открыть чат после восстановления соединения (переход из уведомления).
    pending_open_chat: bool,
    /// Ключ подписи гостя из текущего JoinRequest (для запоминания после approve).
    pending_join_key: Option<Vec<u8>>,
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
            images: HashMap::new(),
            rooms: Vec::new(),
            movies: Vec::new(),
            selected_id: None,
            reply_to: None,
            editing_id: None,
            pending_image: None,
            last_typing_sent: None,
            host_media: None,
            local_movie_id: None,
            current_movie: None,
            player_loaded: false,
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
        }
    }
}

struct AppController {
    ui: slint::Weak<AppWindow>,
    platform: Arc<dyn Platform>,
    identity: Arc<dyn DeviceSigner>,
    store: Arc<Mutex<Store>>,
    engine: engine::NetworkEngine,
    events_tx: mpsc::UnboundedSender<AppEvent>,
    /// Поколение активной сессии. События движка проходят через отдельный
    /// канал и пересылаются в UI, только пока их поколение актуально: так
    /// запоздавшие события остановленной сессии не ломают новую комнату.
    session_epoch: Arc<AtomicU64>,
    image_jobs: Arc<AtomicUsize>,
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

fn build_item(state: &UiState, message: &ChatMessage) -> MessageItem {
    let (reply_author, reply_text) = match message
        .reply_to
        .as_ref()
        .and_then(|id| state.messages.get(id))
    {
        Some(target) => {
            let author: String = if target.is_mine {
                "Вы".into()
            } else {
                target
                    .sender_name
                    .clone()
                    .unwrap_or_else(|| "Собеседник".into())
            };
            let preview: String = if target.deleted {
                "Сообщение удалено".into()
            } else if target.text.is_empty() {
                "Фото".into()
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
    let (has_image, image) = match (&message.image, state.images.get(&message.id)) {
        (Some(_), Some(image)) => (true, image.clone()),
        _ => (false, Image::default()),
    };
    let status = match message.status {
        MessageStatus::Sending => "…",
        MessageStatus::Sent => "✓",
        MessageStatus::Delivered => "✓✓",
        MessageStatus::Read => "✓✓ прочитано",
        MessageStatus::Failed => "не отправлено",
    };
    MessageItem {
        id: message.id.clone().into(),
        text: message.text.clone().into(),
        time: format_clock(message.sent_at_millis).into(),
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
            "Вы были ведущим".into()
        } else {
            "Вы были гостем".into()
        },
        last: format_relative(room.last_connected_at_millis).into(),
        is_host: room.role == Role::Host,
    }
}

fn participant_item(participant: &Participant, local_id: &str) -> ParticipantItem {
    let ready_text = if participant.is_host {
        "ведущий"
    } else if participant.ready {
        "готов"
    } else {
        "не готов"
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
        parts.push(format_size(size));
    }
    if recent {
        parts.push("Недавно".into());
    }
    if parts.is_empty() {
        parts.push("видео".into());
    }
    MovieItem {
        id: movie.id.clone().into(),
        name: movie.name.clone().into(),
        details: parts.join(" · ").into(),
        selected,
    }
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

    fn toast(&self, text: impl Into<String>) {
        let text: String = text.into();
        if let Some(ui) = self.ui() {
            ui.set_toast_text(text.into());
        }
    }

    fn log(&self, level: LogLevel, message: &str) {
        self.handle_log(level, message);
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
                "не удалось отправить статус готовности участникам",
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
            "Нет видео".to_string()
        } else {
            format!("{} видео", filtered.len())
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
                        "Сообщение удалено".to_string()
                    } else if message.text.trim().is_empty() {
                        if message.image.is_some() {
                            "Фото".into()
                        } else {
                            "Пока нет сообщений".into()
                        }
                    } else {
                        message.text.chars().take(120).collect::<String>()
                    }
                })
                .unwrap_or_else(|| "Пока нет сообщений".into());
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
                        parts.push(format_size(size));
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
                "Догоняем".to_string()
            } else {
                "Нет связи".to_string()
            }
        } else if !warning.trim().is_empty() {
            "Разные файлы".to_string()
        } else if state.role == Role::Guest && state.sync_offset_ms.is_none() {
            "Синхронизация…".to_string()
        } else {
            "Синхронно".to_string()
        };
        drop(state);
        ui.set_sync_label(label.into());
    }

    // ── Навигация ────────────────────────────────────────────────────────

    fn set_screen(&self, screen: i32) {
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
            ui.set_new_room_name(format!("Комната · {name}").into());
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
            ui.set_audio_offset_label(format!("{} мс", settings.audio_offset_ms).into());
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
            ui.set_last_chat_preview("Пока нет сообщений".into());
            ui.set_unread(0);
            ui.set_unread_text("".into());
            ui.set_diag_offset_text("нет замеров".into());
            ui.set_diag_samples_text("0".into());
            ui.set_diag_messages_text("0".into());
            ui.set_diag_unread_text("0".into());
            ui.set_diag_addresses_text("Сетевых интерфейсов: 0".into());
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
        state.selected_id = None;
        state.reply_to = None;
        state.editing_id = None;
        state.pending_image = None;
        // Инвалидируем фоновое сжатие фото, начатое до смены комнаты/чата.
        state.image_request_seq = state.image_request_seq.wrapping_add(1);
        state.last_typing_sent = None;
        state.typing_clear_at = None;
        state.scroll_pending = false;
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
                        &format!("не удалось загрузить историю сообщений: {error}"),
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

    /// Создаёт канал событий для новой сессии. Все события старого поколения
    /// после этого отбрасываются, даже если его задача ещё не успела завершиться.
    fn new_session_events(&self) -> mpsc::UnboundedSender<AppEvent> {
        let epoch = self.session_epoch.fetch_add(1, Ordering::SeqCst) + 1;
        let (tx, mut rx) = mpsc::unbounded_channel::<AppEvent>();
        let forward = self.events_tx.clone();
        let gate = self.session_epoch.clone();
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
                now_millis(),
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

    fn forget_trusted_guests(&self) {
        let room_ids: Vec<String> = self
            .state
            .borrow()
            .rooms
            .iter()
            .map(|room| room.id.clone())
            .collect();
        if let Ok(store) = self.store.lock() {
            for room_id in room_ids {
                let _ = store.set_setting(&Self::trusted_guests_key(&room_id), "[]");
            }
        }
    }

    /// Восстанавливает последнюю активную комнату (в пределах TTL). Для
    /// гостя заново подключается к сохранённому адресу, для хоста — открывает
    /// тот же порт и ждёт гостя. Возвращает true, если сессия запущена.
    fn restore_last_session(&self) -> bool {
        if self.state.borrow().session.is_some() {
            return true;
        }
        let saved = match self.store.lock() {
            Ok(store) => SavedSession::load(&store, now_millis()),
            Err(_) => None,
        };
        let Some(saved) = saved else {
            return false;
        };
        self.log(
            LogLevel::Info,
            &format!("восстановление комнаты «{}»", saved.name),
        );
        match saved.role {
            Role::Host => self.restore_host_session(saved),
            Role::Guest => self.restore_guest_session(saved),
        }
    }

    fn restore_host_session(&self, saved: SavedSession) -> bool {
        let psk = saved.to_psk();
        let listener = match std::net::TcpListener::bind(("0.0.0.0", saved.port)) {
            Ok(listener) => listener,
            Err(error) => {
                self.log(
                    LogLevel::Warn,
                    &format!(
                        "не удалось восстановить комнату на порту {}: {error}",
                        saved.port
                    ),
                );
                self.clear_saved_session();
                return false;
            }
        };
        let actual_port = listener
            .local_addr()
            .map(|address| address.port())
            .unwrap_or(saved.port);
        let host_address = self
            .platform
            .local_address()
            .or_else(|| saved.host_address.clone());
        self.start_host_room(
            saved.room_id,
            saved.name,
            psk,
            actual_port,
            None,
            host_address,
            listener,
        );
        let started = self.state.borrow().session.is_some();
        if started {
            self.log(
                LogLevel::Info,
                "хост: комната восстановлена после перезапуска",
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
        let Ok(mut payload) = PairingPayload::new(saved.port, psk, "Хост") else {
            self.clear_saved_session();
            return false;
        };
        payload.host_address = Some(host);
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
        self.join_room();
        let started = self.state.borrow().session.is_some();
        if started {
            self.log(
                LogLevel::Info,
                "гость: подключение восстановлено после перезапуска",
            );
        }
        started
    }

    /// Отправляет ответ из уведомления, дождавшийся подключения.
    fn try_send_pending_reply(&self) {
        let pending = self.state.borrow_mut().pending_reply.take();
        let Some((room_id, text)) = pending else {
            return;
        };
        let ready = {
            let state = self.state.borrow();
            state.connected && state.room_id == room_id
        };
        if !ready {
            self.state.borrow_mut().pending_reply = Some((room_id, text));
            return;
        }
        if self.send_new_message(text, None, None) {
            self.platform.cancel_chat_notification();
            self.log(LogLevel::Info, "ответ из уведомления отправлен");
            self.toast("Ответ отправлен");
        } else {
            self.log(
                LogLevel::Warn,
                "ответ из уведомления не удалось поставить в очередь",
            );
        }
    }

    fn stop_session(&self) {
        // Инвалидируем события сессии до её остановки: задача движка может
        // завершаться асинхронно (например, посреди рукопожатия).
        self.session_epoch.fetch_add(1, Ordering::SeqCst);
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
            state.peer_id = None;
            state.peer_name = None;
            state.participants.clear();
            state.sync_offset_ms = None;
            state.sync_playing = None;
            state.sync_samples = 0;
            state.connected = false;
            state.player_loaded = false;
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
            ui.set_playing(false);
            ui.set_position_s(0.0);
            ui.set_duration_s(0.0);
            ui.set_position_text("0:00".into());
            ui.set_duration_text("0:00".into());
            ui.set_join_request_visible(false);
            ui.set_join_request_name("".into());
            ui.set_join_request_initial("?".into());
        }
        self.participants_model.clear();
        self.refresh_sync_label();
    }

    fn disconnect(&self) {
        self.log(LogLevel::Info, "сессия остановлена пользователем");
        self.stop_session();
        self.clear_saved_session();
        self.clear_chat_state();
        self.reset_room_ui();
        let was_secure = {
            let mut state = self.state.borrow_mut();
            state.role = Role::Guest;
            state.room_id.clear();
            state.nav_stack.clear();
            state.screen = SCREEN_HOME;
            state.pending_reply = None;
            state.pending_open_chat = false;
            let was_secure = state.secure_screen_active;
            state.secure_screen_active = false;
            was_secure
        };
        if was_secure {
            self.platform.set_secure_screen(false);
        }
        if let Some(ui) = self.ui() {
            ui.set_status_text("Не подключено".into());
            ui.set_status_detail("Создайте комнату или присоединитесь".into());
            ui.set_status_kind(0);
            ui.set_screen(SCREEN_HOME);
        }
    }

    fn create_room(&self) {
        let settings = self.settings_snapshot();
        let Some(ui) = self.ui() else { return };
        let name: String = ui.get_new_room_name().trim().chars().take(32).collect();
        if name.is_empty() {
            self.toast("Введите название комнаты");
            return;
        }
        let port: u16 = match ui.get_new_room_port().trim().parse::<u16>() {
            Ok(port) if (1024..=65535).contains(&port) => port,
            _ => {
                self.toast("Порт должен быть числом от 1024 до 65535");
                return;
            }
        };
        self.stop_session();
        self.clear_chat_state();
        {
            let mut state = self.state.borrow_mut();
            state.pending_reply = None;
            state.pending_open_chat = false;
        }
        let psk_vec = platform::random_bytes(PSK_SIZE);
        let mut psk = [0u8; PSK_SIZE];
        psk.copy_from_slice(&psk_vec);
        let listener = match std::net::TcpListener::bind(("0.0.0.0", port)) {
            Ok(listener) => listener,
            Err(error) => {
                self.toast(format!("Не удалось занять порт {port}: {error}"));
                return;
            }
        };
        let actual_port = listener
            .local_addr()
            .map(|address| address.port())
            .unwrap_or(port);
        let room_id = room_id_of_psk(&psk);
        let host_address = self.platform.local_address();
        let display_name: String = settings.device_name.trim().chars().take(32).collect();
        let display_name = if display_name.is_empty() {
            "Хост".to_string()
        } else {
            display_name
        };
        let mut payload = match PairingPayload::new(actual_port, psk, display_name.clone()) {
            Ok(payload) => payload,
            Err(error) => {
                self.toast(format!("Ошибка параметров комнаты: {error}"));
                return;
            }
        };
        payload.host_address = host_address.clone();
        payload.host_signing_key = Some(self.identity.public_key());
        let code = match payload.encode() {
            Ok(code) => code,
            Err(error) => {
                self.toast(format!("Ошибка кодирования приглашения: {error}"));
                return;
            }
        };
        self.start_host_room(
            room_id,
            name,
            psk,
            actual_port,
            Some(code),
            host_address,
            listener,
        );
    }

    #[allow(clippy::too_many_arguments)]
    fn start_host_room(
        &self,
        room_id: String,
        name: String,
        psk: [u8; PSK_SIZE],
        port: u16,
        code: Option<String>,
        host_address: Option<String>,
        listener: std::net::TcpListener,
    ) {
        let settings = self.settings_snapshot();
        let display_name: String = settings.device_name.chars().take(32).collect();
        let display_name = if display_name.trim().is_empty() {
            "Хост".to_string()
        } else {
            display_name
        };
        let code = match code {
            Some(code) => code,
            None => {
                let mut payload = match PairingPayload::new(port, psk, display_name.clone()) {
                    Ok(payload) => payload,
                    Err(error) => {
                        self.toast(format!("Ошибка приглашения: {error}"));
                        return;
                    }
                };
                payload.host_address = host_address.clone();
                payload.host_signing_key = Some(self.identity.public_key());
                match payload.encode() {
                    Ok(code) => code,
                    Err(error) => {
                        self.toast(format!("Ошибка приглашения: {error}"));
                        return;
                    }
                }
            }
        };
        let room = RoomSummary {
            id: room_id.clone(),
            name: name.clone(),
            role: Role::Host,
            psk: Some(psk.to_vec()),
            last_connected_at_millis: now_millis(),
            host_address: host_address.clone(),
            port,
            host_signing_key: None,
        };
        if let Ok(store) = self.store.lock() {
            let _ = store.upsert_room(&room);
        }
        self.refresh_rooms();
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
        let qr = make_qr_image(&code).unwrap_or_default();
        if let Some(ui) = self.ui() {
            ui.set_room_name(name.clone().into());
            ui.set_room_code(code.clone().into());
            ui.set_room_fingerprint(fingerprint.into());
            ui.set_host_address(host_address.clone().unwrap_or_default().into());
            ui.set_port(port as i32);
            ui.set_qr_image(qr);
            ui.set_is_host(true);
            ui.set_local_initial(local_initial.into());
            ui.set_peer_initial("?".into());
            ui.set_connected(false);
            ui.set_has_room(true);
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
            ui.set_status_text("Комната открыта".into());
            ui.set_status_detail("Ждём гостя — покажите QR-код".into());
            ui.set_status_kind(2);
            ui.set_diag_addresses_text(
                format!(
                    "Сетевых интерфейсов: {}",
                    if host_address.is_some() { 1 } else { 0 }
                )
                .into(),
            );
            ui.set_diag_offset_text("нет замеров".into());
            ui.set_diag_samples_text("0".into());
        }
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
        let cfg = HostConfig {
            room_id: room_id.clone(),
            psk,
            device_name: display_name.clone(),
            identity: self.identity.clone(),
            platform: self.platform.clone(),
            store: self.store.clone(),
            settings: self.settings.clone(),
            events: self.new_session_events(),
        };
        match self.engine.start_host(cfg, listener) {
            Ok(handle) => {
                if let Some(media) = adopted_media {
                    handle.set_media(Some(media));
                }
                self.state.borrow_mut().session = Some(handle);
                self.save_last_session(
                    Role::Host,
                    &room_id,
                    &name,
                    &psk,
                    port,
                    host_address.clone(),
                    None,
                );
                self.platform.set_foreground_service(
                    true,
                    "TrainChat: комната открыта",
                    &format!("«{name}» · порт {port} · ожидание гостя"),
                );
                self.log(
                    LogLevel::Info,
                    &format!("хост: комната «{name}» создана на порту {port} (ID {room_id})"),
                );
            }
            Err(error) => {
                self.toast(format!("Не удалось запустить сервер: {error}"));
            }
        }
    }

    fn join_room(&self) {
        let Some(ui) = self.ui() else { return };
        let raw_code = ui.get_join_code().trim().to_string();
        let host_override = ui.get_join_host().trim().to_string();
        let join_port_text = ui.get_join_port().trim().to_string();
        if raw_code.is_empty() {
            self.toast("Вставьте код приглашения или отсканируйте QR-код");
            return;
        }
        // Старые QR-коды Kotlin-приложения (v3/v4/v5) используют несовместимый
        // протокол и формат ключей. Сообщаем об этом явно, вместо ошибки/base64.
        if is_legacy_pairing_code(&raw_code) {
            self.toast(
                "Старый QR 2.4.x несовместим с 3.0: создайте комнату заново и отсканируйте новый код",
            );
            return;
        }
        let payload = if raw_code.starts_with("tc2|") {
            // Код приглашения уже содержит адрес и порт хоста: поля ручного
            // ввода (оставшиеся от прошлых попыток) на него не влияют.
            match PairingPayload::decode(&raw_code) {
                Ok(payload) => payload,
                Err(error) => {
                    self.toast(format!("Некорректный код: {error}"));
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
                self.toast("Код не распознан: ожидается tc2|…, PSK (hex) или base64url");
                return;
            };
            let Ok(psk) = <[u8; PSK_SIZE]>::try_from(psk_bytes) else {
                self.toast("PSK должен быть длиной 32 байта");
                return;
            };
            let join_port: u16 = match join_port_text.parse::<u16>() {
                Ok(port) if (1024..=65535).contains(&port) => port,
                _ => {
                    self.toast("Порт должен быть числом от 1024 до 65535");
                    return;
                }
            };
            if !validate_manual_host(&host_override) {
                self.toast("Укажите корректный адрес хоста (IP или имя)");
                return;
            }
            let mut payload = match PairingPayload::new(join_port, psk, "Хост") {
                Ok(payload) => payload,
                Err(error) => {
                    self.toast(format!("Ошибка параметров: {error}"));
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
                self.toast("Некорректный адрес хоста");
                return;
            }
            host_override
        } else {
            match payload.host_address.clone() {
                Some(address) if validate_manual_host(&address) => address,
                _ => {
                    self.toast("В коде нет адреса хоста — укажите его вручную");
                    return;
                }
            }
        };
        let port = payload.port;
        let psk = payload.psk;
        self.stop_session();
        self.clear_chat_state();
        self.reset_room_ui();
        let room_id = room_id_of_psk(&psk);
        {
            let mut state = self.state.borrow_mut();
            if state
                .pending_reply
                .as_ref()
                .is_some_and(|(pending_room, _)| pending_room != &room_id)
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
        let pinned_host_key = payload.host_signing_key.clone().or_else(|| {
            existing
                .as_ref()
                .and_then(|room| room.host_signing_key.clone())
                .filter(|key| validate_public_key(key))
        });
        let now = now_millis();
        let room_name =
            existing_name.unwrap_or_else(|| format!("Комната {}", payload.display_name));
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
            ui.set_status_text("Подключаемся".into());
            ui.set_status_detail("Открываем локальное соединение".into());
            ui.set_status_kind(1);
            ui.set_diag_addresses_text("Сетевых интерфейсов: 0".into());
            ui.set_diag_offset_text("нет замеров".into());
            ui.set_diag_samples_text("0".into());
        }
        self.refresh_sync_label();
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
        let handle = self.engine.start_guest(cfg);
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
            "TrainChat: подключение",
            &format!("{}:{}", payload.display_name, port),
        );
        self.log(
            LogLevel::Info,
            &format!(
                "гость: подключение к {}:{port} (ID {room_id})",
                payload.display_name
            ),
        );
        if self.state.borrow().screen != SCREEN_JOIN {
            self.navigate(SCREEN_JOIN);
        }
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
            self.toast("Комната не найдена");
            return;
        };
        let Some(psk_vec) = room.psk.clone() else {
            self.toast("В комнате нет ключа");
            return;
        };
        let Ok(psk) = <[u8; PSK_SIZE]>::try_from(psk_vec) else {
            self.toast("Повреждённый ключ комнаты");
            return;
        };
        if room.role == Role::Host {
            self.stop_session();
            self.clear_chat_state();
            let listener = match std::net::TcpListener::bind(("0.0.0.0", room.port)) {
                Ok(listener) => listener,
                Err(error) => {
                    self.toast(format!("Не удалось занять порт {}: {error}", room.port));
                    return;
                }
            };
            let actual_port = listener
                .local_addr()
                .map(|address| address.port())
                .unwrap_or(room.port);
            let host_address = self.platform.local_address();
            self.start_host_room(
                room.id.clone(),
                room.name.clone(),
                psk,
                actual_port,
                None,
                host_address,
                listener,
            );
            self.navigate(SCREEN_CREATE);
        } else {
            let Some(host_address) = room.host_address.clone() else {
                self.toast("Неизвестен адрес хоста — подключитесь заново по коду");
                return;
            };
            if let Some(ui) = self.ui() {
                let psk_b64 = URL_SAFE_NO_PAD.encode(psk);
                let mut code = String::new();
                if let Ok(mut payload) = PairingPayload::new(room.port, psk, "Хост") {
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
        let needs_image = message.image.is_some() && !message.deleted;
        let mut state = self.state.borrow_mut();
        if needs_image
            && !state.images.contains_key(&message.id)
            && let Some(bytes) = &message.image
            && let Some(image) = bytes_to_slint_image(bytes)
        {
            state.images.insert(message.id.clone(), image);
        }
        state.messages.insert(message.id.clone(), message.clone());
        let item = build_item(&state, &message);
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
        }
        let in_chat = state.screen == SCREEN_CHAT;
        drop(state);
        if is_new
            && in_chat
            && let Some(ui) = self.ui()
        {
            ui.set_chat_scroll_y(1_000_000.0);
        }
        self.update_chat_counters();
    }

    fn refresh_ui_message(&self, id: &str) {
        let state = self.state.borrow();
        let Some(message) = state.messages.get(id) else {
            return;
        };
        let item = build_item(&state, message);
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
            let _ = store.set_message_status(id, status);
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
            self.toast("Сообщение слишком длинное (максимум 4000 символов)");
            return;
        }
        let editing = self.state.borrow().editing_id.clone();
        if let Some(id) = editing {
            if text.is_empty() {
                self.toast("Текст сообщения пуст");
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

    /// Возвращает true, если сообщение удалось поставить в очередь отправки.
    fn send_new_message(
        &self,
        text: String,
        image: Option<Vec<u8>>,
        reply_to: Option<String>,
    ) -> bool {
        if text.chars().count() > MAX_MESSAGE_CHARS {
            self.toast("Сообщение слишком длинное (максимум 4000 символов)");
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
            self.toast("Сначала создайте комнату или подключитесь");
            return false;
        }
        let id = format!("m-{}", platform::random_hex(10));
        let now = now_millis();
        let public_key = self.identity.public_key();
        let mut message = ChatMessage::new_text(&id, &room_id, text.clone(), now, true);
        message.status = MessageStatus::Sending;
        message.reply_to = reply_to.clone();
        message.image = image.clone();
        message.sender_id = Some(local_id.clone());
        message.sender_name = Some(device_name.clone());
        message.sender_key = Some(public_key.clone());
        if let Ok(store) = self.store.lock() {
            let _ = store.upsert_message(&message);
        }
        self.upsert_ui_message(message.clone());

        let built = engine::build_image_messages(
            &*self.identity,
            &local_id,
            &public_key,
            &id,
            &text,
            now,
            reply_to.as_deref(),
            image.as_deref(),
        );
        let (chat, chunks) = match built {
            Ok(value) => value,
            Err(error) => {
                self.set_local_message_status(&id, MessageStatus::Failed);
                self.toast(format!("Не удалось подписать сообщение: {error}"));
                return false;
            }
        };
        let mut ok = false;
        {
            let state = self.state.borrow();
            if let Some(session) = &state.session {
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
        let status = if ok {
            MessageStatus::Sent
        } else {
            MessageStatus::Failed
        };
        self.set_local_message_status(&id, status);
        if !ok {
            self.toast("Нет соединения — сообщение не отправлено");
        }
        let _ = role;
        self.log(
            if ok { LogLevel::Info } else { LogLevel::Warn },
            &format!(
                "чат: сообщение {} ({} символов{})",
                if ok {
                    "отправлено"
                } else {
                    "не отправлено"
                },
                text.chars().count(),
                if image.is_some() { ", с фото" } else { "" }
            ),
        );
        ok
    }

    fn edit_message(&self, id: &str, text: &str) {
        if text.chars().count() > MAX_MESSAGE_CHARS {
            self.toast("Сообщение слишком длинное (максимум 4000 символов)");
            return;
        }
        let (local_id, room_id) = {
            let state = self.state.borrow();
            (state.local_id.clone(), state.room_id.clone())
        };
        let target = self.state.borrow().messages.get(id).cloned();
        let Some(target) = target else { return };
        if !target.is_mine || target.deleted || target.is_system {
            self.toast("Можно изменить только своё сообщение");
            return;
        }
        let public_key = self.identity.public_key();
        let payload = signing::edit_payload(id, text, Some(&local_id));
        let signature = match signing::sign(&*self.identity, &payload) {
            Ok(signature) => signature,
            Err(error) => {
                self.toast(format!("Ошибка подписи: {error}"));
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
            self.toast("Нет соединения — правка не отправлена");
            return;
        }
        let at = now_millis();
        if let Ok(store) = self.store.lock() {
            let _ = store.edit_message(id, text, at);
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
        self.log(LogLevel::Info, "чат: сообщение изменено");
    }

    fn delete_message(&self, id: &str) {
        let local_id = self.state.borrow().local_id.clone();
        let target = self.state.borrow().messages.get(id).cloned();
        let Some(target) = target else { return };
        if !target.is_mine || target.is_system {
            self.toast("Можно удалить только своё сообщение");
            return;
        }
        let public_key = self.identity.public_key();
        let payload = signing::delete_payload(id, Some(&local_id));
        let signature = match signing::sign(&*self.identity, &payload) {
            Ok(signature) => signature,
            Err(error) => {
                self.toast(format!("Ошибка подписи: {error}"));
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
            let _ = store.delete_message(id);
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
            self.toast("Сообщение удалено локально (нет соединения)");
        }
        self.log(LogLevel::Info, "чат: сообщение удалено");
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
                self.toast(format!("Ошибка подписи: {error}"));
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
            self.toast("Нет соединения — реакция не отправлена");
            return;
        }
        if let Ok(store) = self.store.lock() {
            let _ = store.set_reaction(id, emoji, &local_id, true);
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
                self.toast(format!("Ошибка подписи: {error}"));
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
            self.toast("Нет соединения — реакция не снята");
            return;
        }
        if let Ok(store) = self.store.lock() {
            let _ = store.set_reaction(id, emoji, &local_id, false);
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
            let _ = store.set_messages_status(&changed, MessageStatus::Read);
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
        self.toast("Текст скопирован");
    }

    fn send_greeting(&self) {
        self.send_new_message("Привет!".into(), None, None);
    }

    fn reply_selected(&self) {
        let selected = self.state.borrow().selected_id.clone();
        let Some(id) = selected else { return };
        let message = self.state.borrow().messages.get(&id).cloned();
        let Some(message) = message else { return };
        let preview: String = if message.deleted {
            "Сообщение удалено".into()
        } else if message.text.is_empty() {
            "Фото".into()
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
            self.toast("Можно изменить только своё сообщение");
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
            self.log(LogLevel::Info, "выбор видео отменён");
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
                    &format!("медиатека: фильм «{}» уже добавлен", movie.name),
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
                    added_at_millis: now_millis(),
                    last_played_at_millis: None,
                    played: false,
                };
                if let Err(error) = store.upsert_movie(&movie) {
                    self.toast(format!("Не удалось сохранить фильм: {error}"));
                    return;
                }
                self.log(
                    LogLevel::Info,
                    &format!("медиатека: добавлен фильм «{}»", movie.name),
                );
                movie
            }
            // Mutex должен быть освобождён: select_movie_internal тоже блокирует store.
        };
        self.select_movie_internal(&movie);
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
            self.toast("Фильм не найден");
            return;
        };
        self.select_movie_internal(&movie);
        if self.state.borrow().player_loaded {
            self.navigate(SCREEN_PLAYER);
        }
    }

    fn select_movie_internal(&self, movie: &Movie) {
        let info = media_info_of_movie(movie);
        let (role, has_session) = {
            let state = self.state.borrow();
            (state.role, state.session.is_some())
        };
        let is_host = role == Role::Host;
        self.platform.player_load(&movie.path);
        {
            let mut state = self.state.borrow_mut();
            state.player_loaded = true;
            // Новый ExoPlayer создаётся асинхронно и скрывает PlayerView.
            // Заставляем tick заново применить границы, иначе при смене
            // фильма прямо на экране плеера остаётся чёрный экран.
            state.bounds_visible = false;
            state.applied_bounds = (0.0, 0.0, 0.0, 0.0);
            state.current_movie = Some(movie.clone());
            state.local_movie_id = Some(movie.id.clone());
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
        }
        let mut updated = movie.clone();
        updated.last_played_at_millis = Some(now_millis());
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
                            Some(
                                "Файл отличается от файла хоста — синхронизация может не совпасть"
                                    .to_string(),
                            )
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
            &format!(
                "{}: выбран фильм «{}»",
                if is_host { "хост" } else { "гость" },
                movie.name
            ),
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
            self.toast("Нет соединения с хостом");
        }
        let _ = peer_id;
        sent
    }

    fn player_play(&self) {
        if !self.state.borrow().player_loaded {
            self.toast("Сначала выберите фильм");
            return;
        }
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
            ui.set_audio_offset_label(format!("{value} мс").into());
        }
        self.log(
            LogLevel::Info,
            &format!("настройки: сдвиг звука {value} мс"),
        );
    }

    fn copy_logs(&self) {
        let entries = self.diagnostics.entries();
        let text = entries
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
            .join("\n");
        self.platform.copy_text(&text);
        self.toast("Журнал скопирован");
    }

    fn copy_code(&self) {
        let Some(ui) = self.ui() else { return };
        let code = ui.get_room_code().to_string();
        if code.is_empty() {
            return;
        }
        self.platform.copy_sensitive_text(&code);
        self.toast("Код приглашения скопирован");
    }

    fn scan_qr(&self) {
        if !self.platform.start_qr_scan() {
            self.toast("Сканирование QR доступно в Android-версии; вставьте код вручную");
        }
    }

    fn attach_image(&self) {
        if !self.platform.pick_image() {
            self.log(LogLevel::Info, "выбор фото отменён");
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
            self.toast("Предыдущее фото ещё обрабатывается — подождите");
            return;
        }
        let (request_id, room_id) = {
            let mut state = self.state.borrow_mut();
            if state.room_id.is_empty() {
                self.image_jobs.store(0, Ordering::SeqCst);
                drop(state);
                self.toast("Сначала создайте комнату или подключитесь");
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
                    &format!(
                        "фото подготовлено: {size} байт{}",
                        if needs_chunk { " (частями)" } else { "" }
                    ),
                );
            }
            Err(error) => self.toast(error),
        }
    }

    // ── События движка и платформы ──────────────────────────────────────

    fn handle_log(&self, level: LogLevel, message: &str) {
        self.diagnostics.add(level, message);
        let entry = LogEntry {
            timestamp_millis: now_millis(),
            level,
            message: redact_addresses(message),
        };
        self.logs_model.push(log_item(&entry));
        if self.logs_model.row_count() > 500 {
            self.logs_model.remove(0);
        }
    }

    fn handle_event(&self, event: AppEvent) {
        match event {
            AppEvent::Session { epoch, event } => {
                if epoch == self.session_epoch.load(Ordering::SeqCst) {
                    self.handle_event(*event);
                }
            }
            AppEvent::Log { level, message } => self.handle_log(level, &message),
            AppEvent::Toast(text) => self.toast(text),
            AppEvent::Status(status) => {
                // Статусы завершённой сессии (после stop_session) игнорируем.
                if self.state.borrow().session.is_none()
                    && !matches!(status, ConnectionStatus::Idle)
                {
                    return;
                }
                let (text, detail, kind) = status.view();
                if let Some(ui) = self.ui() {
                    ui.set_status_text(text.into());
                    ui.set_status_detail(detail.into());
                    ui.set_status_kind(kind);
                }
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
            } => {
                if room_id != self.state.borrow().room_id {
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
                if let Some(ui) = self.ui() {
                    ui.set_connected(true);
                    ui.set_peer_name(name.clone().into());
                    ui.set_peer_initial(initial_of(&name).into());
                    ui.set_typing_text("".into());
                    ui.set_status_text("Подключено".into());
                    ui.set_status_detail(format!("Собеседник: {name}").into());
                    ui.set_status_kind(3);
                    ui.set_join_request_visible(false);
                    ui.set_join_request_name("".into());
                    ui.set_join_request_initial("?".into());
                }
                self.refresh_sync_label();
                self.update_current_room_timestamp();
                self.log(LogLevel::Info, &format!("участник подключён: {name}"));
                let had_pending_reply = self.state.borrow().pending_reply.is_some();
                let should_open_chat =
                    std::mem::take(&mut self.state.borrow_mut().pending_open_chat);
                if had_pending_reply {
                    self.try_send_pending_reply();
                }
                if should_open_chat || had_pending_reply {
                    self.set_screen(SCREEN_CHAT);
                }
            }
            AppEvent::PeerLeft { name, room_id } => {
                if room_id != self.state.borrow().room_id {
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
                if let Some(ui) = self.ui() {
                    ui.set_connected(false);
                    ui.set_peer_name("".into());
                    ui.set_peer_initial("?".into());
                    ui.set_typing_text("".into());
                    ui.set_diag_offset_text("нет замеров".into());
                    ui.set_diag_samples_text("0".into());
                }
                self.refresh_sync_label();
                self.log(LogLevel::Info, &format!("участник отключился: {name}"));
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
                            &format!("хост: доверенный гость «{name}» подключён автоматически"),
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
                    &format!("хост: запрос на подключение от «{name}»"),
                );
            }
            AppEvent::JoinRequestClosed { room_id } => {
                if room_id != self.state.borrow().room_id {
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
                        let who = name.unwrap_or_else(|| "Собеседник".into());
                        ui.set_typing_text(format!("{who} печатает…").into());
                        self.state.borrow_mut().typing_clear_at =
                            Some(Instant::now() + Duration::from_secs(4));
                    } else {
                        ui.set_typing_text("".into());
                        self.state.borrow_mut().typing_clear_at = None;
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
                            .map(|ms| format!("{ms} мс"))
                            .unwrap_or_else(|| "нет замеров".into())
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
        let (room_id, role, host_address, port) = {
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
            last_connected_at_millis: now_millis(),
            host_address: if host_address.is_empty() {
                None
            } else {
                Some(host_address)
            },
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
        if message.room_id != self.state.borrow().room_id {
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
                .unwrap_or_else(|| "Собеседник".into());
            let show_text = self.settings_snapshot().show_text_in_notifications;
            let preview: String = if !show_text {
                "Новое сообщение".into()
            } else if message.deleted {
                "Сообщение удалено".into()
            } else if message.text.trim().is_empty() {
                "Фото".into()
            } else {
                message.text.chars().take(140).collect()
            };
            if !preview.is_empty() {
                self.platform.notify_message(&sender, &preview);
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
                let matching = self
                    .state
                    .borrow()
                    .movies
                    .iter()
                    .find(|movie| media_info_of_movie(movie).same_as(&host_media))
                    .cloned();
                match matching {
                    Some(movie) => self.select_movie_internal(&movie),
                    None => {
                        if let Some(ui) = self.ui() {
                            ui.set_media_warning(
                                "Фильм хоста не найден в медиатеке — выберите файл вручную (возможно, он отличается)".into(),
                            );
                        }
                    }
                }
            }
            None => {
                if let Some(ui) = self.ui() {
                    ui.set_media_warning("".into());
                }
            }
        }
        self.refresh_sync_label();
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
                self.log(LogLevel::Info, "QR-код считан");
                if self.state.borrow().screen == SCREEN_JOIN {
                    self.join_room();
                } else {
                    self.navigate(SCREEN_JOIN);
                }
            }
            PlatformEvent::ImagePicked(bytes) => self.handle_image_picked(bytes),
            PlatformEvent::VideoPicked(picked) => self.handle_video_picked(picked),
            PlatformEvent::NotificationReply(text) => {
                let text = text.trim().to_string();
                if text.is_empty() {
                    return;
                }
                let (has_session, connected, room_id) = {
                    let state = self.state.borrow();
                    (
                        state.session.is_some(),
                        state.connected,
                        state.room_id.clone(),
                    )
                };
                if has_session {
                    if connected && !room_id.is_empty() {
                        if self.send_new_message(text, None, None) {
                            self.platform.cancel_chat_notification();
                        }
                    } else {
                        // Комната есть, но соединение ещё восстанавливается:
                        // отправим ответ сразу после PeerJoined.
                        self.state.borrow_mut().pending_reply = Some((room_id, text));
                        self.log(
                            LogLevel::Info,
                            "ответ из уведомления ждёт восстановления соединения",
                        );
                        self.toast("Ответ отправится после подключения");
                    }
                } else if self.restore_last_session() {
                    let pending_room = self.state.borrow().room_id.clone();
                    self.state.borrow_mut().pending_reply = Some((pending_room, text));
                    self.toast("Восстанавливаем комнату — ответ отправится после подключения");
                } else {
                    self.toast("Нет активной комнаты — ответ не отправлен");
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
                    self.toast("Нет активной комнаты");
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
                        self.log(LogLevel::Info, "приложение свёрнуто: пауза в фоне");
                    }
                } else if self.state.borrow().screen == SCREEN_CHAT {
                    self.mark_read();
                }
            }
            PlatformEvent::BackPressed => {
                if self.ui().is_some_and(|ui| ui.get_join_request_visible()) {
                    self.resolve_join_request(false);
                    return;
                }
                let screen = self.state.borrow().screen;
                if is_root_tab(screen) {
                    // Перед выходом останавливаем сессию и освобождаем плеер,
                    // чтобы звук не продолжал играть в фоне.
                    self.stop_session();
                    self.clear_saved_session();
                    self.state.borrow_mut().pending_reply = None;
                    self.state.borrow_mut().pending_open_chat = false;
                    self.platform.exit_app();
                } else {
                    self.go_back();
                }
            }
        }
    }

    fn tick(&self) {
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

        let (screen, player_loaded, mut bounds_visible, scroll_pending, bounds, applied) = {
            let state = self.state.borrow();
            (
                state.screen,
                state.player_loaded,
                state.bounds_visible,
                state.scroll_pending,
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
        } else if bounds_visible {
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

        if scroll_pending && screen == SCREEN_CHAT {
            ui.set_chat_scroll_y(1_000_000.0);
            self.state.borrow_mut().scroll_pending = false;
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
            self.state.borrow_mut().typing_clear_at = None;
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
                if let Ok(store) = self.store.lock() {
                    let _ = store.clear_messages();
                }
                self.clear_chat_state();
                self.log(LogLevel::Info, "история сообщений очищена");
                self.toast("История сообщений очищена");
            }
            "clear_rooms" => {
                if let Ok(store) = self.store.lock() {
                    let _ = store.clear_rooms();
                }
                self.forget_trusted_guests();
                self.clear_saved_session();
                {
                    let mut state = self.state.borrow_mut();
                    state.pending_reply = None;
                    state.pending_open_chat = false;
                }
                self.refresh_rooms();
                self.log(LogLevel::Info, "история комнат очищена");
                self.toast("История комнат очищена");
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
                    "хост: подключение гостя подтверждено"
                } else {
                    "хост: подключение гостя отклонено"
                },
            );
            if !approved {
                self.toast("Гость не подключён");
            }
        } else {
            self.toast("Запрос на подключение уже неактуален");
        }
    }

    fn set_library_query(&self, query: &str) {
        self.state.borrow_mut().movie_query = query.to_string();
        self.refresh_movies();
    }

    fn shutdown(&self) {
        self.stop_session();
    }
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
    ui.on_pick_movie(|| {
        with_app(|app| app.pick_movie());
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
    ui.on_copy_logs(|| {
        with_app(|app| app.copy_logs());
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
            ui.set_peer_name("Аня".into());
            ui.set_peer_initial("А".into());
            ui.set_local_initial("Р".into());
            ui.set_status_text("Подключено".into());
            ui.set_status_kind(3);
            ui.set_status_detail("Соединение защищено".into());
            ui.set_participants(ModelRc::from(Rc::new(VecModel::from(vec![
                ParticipantItem {
                    id: HOST_ID.into(),
                    name: "Роман".into(),
                    initial: "Р".into(),
                    host: true,
                    ready: true,
                    ready_text: "ведущий".into(),
                    is_me: true,
                },
                ParticipantItem {
                    id: "demo-guest".into(),
                    name: "Аня".into(),
                    initial: "А".into(),
                    host: false,
                    ready: true,
                    ready_text: "готов".into(),
                    is_me: false,
                },
            ]))));
            ui.set_i_ready(true);
        };
        match name.as_str() {
            "home-movie" => {
                ui.set_has_current_movie(true);
                ui.set_current_movie_title("Интерстеллар (2014)".into());
                ui.set_current_movie_meta("2:49:00 · 4.2 ГБ · недавно".into());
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
                        name: "Комната · Гостиная".into(),
                        role: "Вы были ведущим".into(),
                        last: "вчера".into(),
                        is_host: true,
                    },
                    RoomItem {
                        id: "r2".into(),
                        name: "Комната · Дача".into(),
                        role: "Вы были гостем".into(),
                        last: "3 дня назад".into(),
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
                ui.set_status_text("Ошибка".into());
                ui.set_status_kind(4);
                ui.set_status_detail(
                    "Не удалось подключиться к 192.168.43.1:8988: соединение отклонено".into(),
                );
                self.navigate_root(SCREEN_ROOMS);
            }
            "create" => {
                ui.set_new_room_name("Комната · Гостиная".into());
                ui.set_new_room_port("8988".into());
                self.go_create();
            }
            "create-qr" => {
                self.go_create();
                let code = "tc2|1|8988|dGhpcy1pcy1hLWRlbW8tcHNrLWZvci1zY3JlZW5zaG90cy1vbmx5|Комната · Гостиная|TrainChat-Guest|trainchat1234|192.168.43.1|AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
                ui.set_room_code(code.into());
                ui.set_room_fingerprint("A7C2 9F10 3B4D 55E8".into());
                ui.set_host_address("192.168.43.1".into());
                ui.set_port(8988);
                if let Some(qr) = make_qr_image(code) {
                    ui.set_qr_image(qr);
                }
            }
            "create-qr-show" => {
                self.go_create();
                let code = "tc2|1|8988|dGhpcy1pcy1hLWRlbW8tcHNrLWZvci1zY3JlZW5zaG90cy1vbmx5|Комната · Гостиная|TrainChat-Guest|trainchat1234|192.168.43.1|AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
                ui.set_room_code(code.into());
                ui.set_room_fingerprint("A7C2 9F10 3B4D 55E8".into());
                ui.set_host_address("192.168.43.1".into());
                ui.set_port(8988);
                ui.set_show_code(true);
                if let Some(qr) = make_qr_image(code) {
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
                ui.set_status_text("Ошибка".into());
                ui.set_status_detail(
                    "Не удалось подключиться к комнате: устройство не отвечает".into(),
                );
            }
            "join-connected" => {
                connected_demo(&ui);
                self.go_join();
                ui.set_connected(true);
                ui.set_has_room(true);
                ui.set_peer_name("Аня".into());
            }
            "chat" | "chat-menu" => {
                connected_demo(&ui);
                ui.set_messages(ModelRc::from(Rc::new(VecModel::from(vec![
                    MessageItem {
                        id: "m0".into(),
                        text: "Комната открыта · ключ проверен".into(),
                        time: "21:03".into(),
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
                        text: "Привет! Готов смотреть?".into(),
                        time: "21:04".into(),
                        mine: false,
                        status: "".into(),
                        sender: "Аня".into(),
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
                        text: "Да, начинаем. Я поставил фильм на паузу.".into(),
                        time: "21:05".into(),
                        mine: true,
                        status: "доставлено".into(),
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
                        text: "Принято, синхронизация идёт.".into(),
                        time: "21:06".into(),
                        mine: false,
                        status: "".into(),
                        sender: "Аня".into(),
                        has_image: false,
                        image: Image::default(),
                        system: false,
                        deleted: false,
                        reactions: "".into(),
                        edited: false,
                        reply_author: "Вы".into(),
                        reply_text: "Да, начинаем. Я поставил фильм на паузу.".into(),
                    },
                ]))));
                self.set_screen(SCREEN_CHAT);
                if name == "chat-menu" {
                    ui.set_selected_id("m2".into());
                    ui.set_selected_mine(true);
                    ui.set_selected_deleted(false);
                    ui.set_selected_has_image(false);
                    ui.set_selected_preview("Да, начинаем. Я поставил фильм на паузу.".into());
                }
            }
            "player" => {
                connected_demo(&ui);
                ui.set_has_player_media(true);
                ui.set_has_media(true);
                ui.set_media_title("Интерстеллар (2014)".into());
                ui.set_sync_label("±2 мс".into());
                ui.set_playing(true);
                ui.set_position_s(1820.0);
                ui.set_duration_s(10140.0);
                ui.set_position_text("30:20".into());
                ui.set_duration_text("2:49:00".into());
                ui.set_unread(1);
                ui.set_unread_text("1".into());
                ui.set_last_chat_preview("Аня: Принято, синхронизация идёт.".into());
                self.set_screen(SCREEN_PLAYER);
            }
            "player-menu" => {
                self.set_screen(SCREEN_PLAYER);
                ui.set_player_menu(true);
            }
            "library" => {
                self.navigate_root(SCREEN_LIBRARY);
                ui.set_library_count_text("Нет видео".into());
            }
            "library-filled" => {
                self.movies_model.set_vec(vec![
                    MovieItem {
                        id: "f1".into(),
                        name: "Интерстеллар (2014)".into(),
                        details: "2:49:00 · 4.2 ГБ · недавно".into(),
                        selected: true,
                    },
                    MovieItem {
                        id: "f2".into(),
                        name: "Начало (2010)".into(),
                        details: "2:28:00 · 2.1 ГБ".into(),
                        selected: false,
                    },
                    MovieItem {
                        id: "f3".into(),
                        name: "Дюна: Часть вторая (2024)".into(),
                        details: "2:46:00 · 5.8 ГБ".into(),
                        selected: false,
                    },
                ]);
                self.navigate_root(SCREEN_LIBRARY);
                ui.set_library_count_text("3 видео".into());
            }
            "settings" => {
                self.go_settings();
            }
            "settings-crypto" => {
                self.go_settings();
                ui.set_crypto_expanded(true);
            }
            "diagnostics" => {
                ui.set_diag_offset_text("+12 мс".into());
                ui.set_diag_samples_text("14".into());
                ui.set_diag_messages_text("126".into());
                ui.set_diag_unread_text("2".into());
                ui.set_diag_addresses_text("192.168.43.1, 10.0.0.5".into());
                ui.set_logs(ModelRc::from(Rc::new(VecModel::from(vec![
                    LogItem {
                        time: "21:03:11".into(),
                        level: "INFO".into(),
                        text: "TrainChat запущен: устройство «Гостиная», протокол v1".into(),
                    },
                    LogItem {
                        time: "21:03:19".into(),
                        level: "INFO".into(),
                        text: "Комната создана, ожидание гостя на 192.168.43.1:8988".into(),
                    },
                    LogItem {
                        time: "21:03:42".into(),
                        level: "INFO".into(),
                        text: "Гость подключён: Аня (ключ проверен по QR)".into(),
                    },
                ]))));
                self.go_diagnostics();
            }
            "sheet" => {
                ui.set_start_sheet(true);
            }
            "dialog" => {
                ui.set_dialog_title("Закрыть комнату?".into());
                ui.set_dialog_body("Участники потеряют соединение с вами.".into());
                ui.set_dialog_confirm_text("Закрыть".into());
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

    let ui = AppWindow::new()?;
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
    ui.set_audio_offset_label(format!("{} мс", settings_value.audio_offset_ms).into());
    ui.set_status_text("Не подключено".into());
    ui.set_status_detail("Создайте комнату или присоединитесь".into());
    ui.set_status_kind(0);
    ui.set_screen(SCREEN_HOME);

    let controller = Rc::new(AppController {
        ui: ui.as_weak(),
        platform: platform.clone(),
        identity,
        store: store.clone(),
        engine,
        events_tx: events_tx.clone(),
        session_epoch: Arc::new(AtomicU64::new(0)),
        image_jobs: Arc::new(AtomicUsize::new(0)),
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
    controller.refresh_rooms();
    controller.refresh_movies();
    controller.refresh_logs();
    controller.update_chat_counters();
    #[cfg(all(debug_assertions, not(target_os = "android")))]
    controller.apply_dev_preview();
    controller.log(
        LogLevel::Info,
        &format!(
            "TrainChat запущен: устройство «{}», протокол v{}",
            settings_value.device_name, PROTOCOL_VERSION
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
    use super::is_legacy_pairing_code;

    #[test]
    fn legacy_qr_prefixes_are_detected_without_touching_new_format() {
        assert!(is_legacy_pairing_code("5|8988|psk|name|ssid|pass|addr|key"));
        assert!(is_legacy_pairing_code("4|8988|psk"));
        assert!(is_legacy_pairing_code("3|8988|psk"));
        assert!(!is_legacy_pairing_code("tc2|1|8988|psk|name"));
        assert!(!is_legacy_pairing_code("  tc2|1|8988|psk|name  "));
    }
}
