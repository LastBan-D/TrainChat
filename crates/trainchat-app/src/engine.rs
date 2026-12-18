//! Сетевой движок: хост-сервер и гость, чат, подписи, синхронизация плеера.
//!
//! Движок ничего не знает про Slint: он общается с UI событиями [`AppEvent`]
//! и принимает сообщения через [`SessionHandle`]. Вся криптография, кадры и
//! хранилище — из `trainchat-core`.

use std::collections::{HashMap, HashSet};
use std::io::ErrorKind;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use tokio::net::{TcpListener, TcpSocket, TcpStream, UdpSocket, lookup_host};
use tokio::sync::{mpsc, oneshot, watch};
use tokio::task::JoinSet;
use tokio::time::{MissedTickBehavior, interval, timeout};

use trainchat_core::chat::{
    BoundedDedupSet, IMAGE_ASSEMBLY_TTL, IMAGE_CHUNK_BYTES, ImageAssembler, MAX_IMAGE_CHUNKS,
    needs_chunks, split_image_chunks, validate_image,
};
use trainchat_core::crypto::hmac_sha256;
use trainchat_core::crypto::identity::{
    DeviceSigner, VerifyingKeyCache, validate_public_key, verify_signature,
};
use trainchat_core::crypto::pairing::validate_manual_host;
use trainchat_core::crypto::signing;
use trainchat_core::diagnostics::{LogLevel, sanitize_diagnostic_message};
use trainchat_core::error::{Error as CoreError, Result as CoreResult};
use trainchat_core::model::{ChatMessage, MessageStatus, Role};
use trainchat_core::net::SecureStream;
use trainchat_core::proto::{
    Bytes, MediaInfo, Message, PROTOCOL_VERSION, Participant, PlaybackAction,
};
use trainchat_core::storage::Store;
use trainchat_core::sync::{
    Anchor, MAX_POSITION_MS, PING_INTERVAL_MS, POWER_SAVE_PING_MS, SyncCore, command_action,
};

use crate::events::{AppEvent, ConnectionStatus, HostReady, now_millis, now_nanos};
use crate::platform::{BindOutcome, Platform, WifiCredentials, random_hex};
use crate::session::PendingReply;
use crate::settings::AppSettings;

/// Стабильный идентификатор хоста в протоколе (у гостя — его device_id).
pub const HOST_ID: &str = "host";
/// Сколько хост ждёт решения пользователя по запросу нового гостя.
/// NET-07: выровнено с Kotlin `APPROVAL_TIMEOUT_MS` (60 с,
/// `ConnectionEstablishment.kt`) — 45 с в ранней Rust-версии не давал
/// человеку у второго устройства спокойно дойти до кнопки подтверждения.
pub const HOST_APPROVAL_TIMEOUT: Duration = Duration::from_secs(60);
/// Гость ждёт заметно дольше хоста (NET-07: Kotlin `GUEST_WELCOME_TIMEOUT_MS`
/// = 90 с), чтобы успеть получить `Error` об отказе или таймауте хоста,
/// а не оборвать ожидание первым и уйти в лишний reconnect-цикл.
pub const GUEST_APPROVAL_TIMEOUT: Duration = Duration::from_secs(90);
/// Сколько хост ждёт завершения TCP-рукопожатия нового клиента.
const HOST_PREAUTH_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(3);
/// Сколько хост ждёт Hello после завершения рукопожатия.
const HOST_PREAUTH_HELLO_TIMEOUT: Duration = Duration::from_secs(4);
/// Максимум одновременных TCP-попыток до подтверждения (pre-auth).
const PREAUTH_MAX_TOTAL: usize = 4;
/// Не больше двух одновременных pre-auth попыток с одного IP.
const PREAUTH_MAX_PER_IP: usize = 2;
/// Сколько нарушений pre-auth с одного IP терпим до временного бана.
const IP_BAN_VIOLATION_THRESHOLD: u32 = 2;
/// Базовый TTL бана: каждое следующее нарушение удваивает срок.
const IP_BAN_BASE_TTL: Duration = Duration::from_secs(10);
/// Верхняя граница экспоненциального бана, чтобы ban не стал вечным.
const IP_BAN_MAX_TTL: Duration = Duration::from_secs(15 * 60);
/// Старые нарушения забываются, легальный гость не блокируется навсегда.
const IP_VIOLATION_WINDOW: Duration = Duration::from_secs(60);
/// Reconnect: 1/2/4/8 с и дальше по 8 — как Kotlin `BackoffPolicy`.
const RECONNECT_BASE_DELAY: Duration = Duration::from_secs(1);
const RECONNECT_MAX_DELAY: Duration = Duration::from_secs(8);
/// Раз в три ошибки гость должен повторить UDP-поиск (DHCP мог выдать новый адрес).
const UDP_REDISCOVERY_EVERY: u32 = 3;
/// Сколько гость ждёт ответа хоста на UDP-запрос поиска (как Kotlin UdpDiscovery).
const DISCOVERY_TIMEOUT: Duration = Duration::from_secs(15);
/// Kotlin `WifiRetryPolicy`: после двух подряд «сеть недоступна» автоповтор
/// прекращается и пользователю показывается ошибка с кнопкой повтора.
const MAX_CONSECUTIVE_UNAVAILABLE: u32 = 2;
/// Хост ведёт до восьми одновременно подключённых гостей (как старый Kotlin-
/// сервер). Pre-auth лимит выше считается отдельно и до аутентификации.
pub const MAX_CONCURRENT_SESSIONS: usize = 8;

/// Результат привязки слушателя хоста (SEC-05a).
#[derive(Debug)]
pub struct HostListenerBind {
    pub listener: std::net::TcpListener,
    /// Фактический порт слушателя (при fallback — эфемерный, не `preferred_port`).
    pub port: u16,
    pub preferred_port: u16,
    /// `true`, если предпочитаемый порт был занят (`AddrInUse`) и слушатель
    /// ушёл на эфемерный `:0`. Вызывающий код обязан в этом случае обновить
    /// QR-код и сохранённую сессию новым портом и оставить запись в журнале;
    /// гость найдёт хоста заново через UDP-discovery (NET-03) на новом порту.
    pub used_fallback: bool,
}

/// Привязывает слушатель хоста на `preferred_port` (SEC-05a): если порт занят
/// (`AddrInUse`), пробует эфемерный `:0` вместо ошибки восстановления сессии.
/// Прочие ошибки (нет прав, сеть недоступна) пробрасываются без fallback —
/// эфемерный порт при недоступной сети всё равно не поможет. Привязка к
/// адресу интерфейса комнаты (NET-04) делегирована существующему
/// [`bind_host_listener`]: он уже пробует адрес интерфейса и откатывается
/// на `0.0.0.0`, а здесь поверх — только fallback на эфемерный порт.
pub fn bind_host_listener_with_fallback(
    platform: &dyn Platform,
    preferred_port: u16,
) -> std::io::Result<HostListenerBind> {
    bind_host_listener_with(preferred_port, |port| bind_host_listener(platform, port))
}

fn bind_host_listener_with<F>(preferred_port: u16, mut bind: F) -> std::io::Result<HostListenerBind>
where
    F: FnMut(u16) -> std::io::Result<std::net::TcpListener>,
{
    match bind(preferred_port) {
        Ok(listener) => {
            let port = listener.local_addr()?.port();
            Ok(HostListenerBind {
                listener,
                port,
                preferred_port,
                used_fallback: false,
            })
        }
        Err(error) if error.kind() == ErrorKind::AddrInUse && preferred_port != 0 => {
            let listener = bind(0)?;
            let port = listener.local_addr()?.port();
            Ok(HostListenerBind {
                listener,
                port,
                preferred_port,
                used_fallback: true,
            })
        }
        Err(error) => Err(error),
    }
}

#[derive(Clone)]
pub struct HostConfig {
    pub room_id: String,
    pub psk: [u8; 32],
    pub device_name: String,
    pub identity: Arc<dyn DeviceSigner>,
    pub platform: Arc<dyn Platform>,
    pub store: Arc<Mutex<Store>>,
    pub settings: Arc<Mutex<AppSettings>>,
    pub events: mpsc::UnboundedSender<AppEvent>,
}

#[derive(Clone)]
pub struct GuestConfig {
    pub room_id: String,
    pub psk: [u8; 32],
    pub host_address: String,
    pub port: u16,
    pub device_name: String,
    pub device_id: String,
    pub identity: Arc<dyn DeviceSigner>,
    pub pinned_host_key: Option<Vec<u8>>,
    pub platform: Arc<dyn Platform>,
    pub store: Arc<Mutex<Store>>,
    pub settings: Arc<Mutex<AppSettings>>,
    pub events: mpsc::UnboundedSender<AppEvent>,
    pub app_backgrounded: Arc<AtomicBool>,
}

/// R09: монотонный номер запуска хоста (общий для всех движков процесса).
static NEXT_HOST_GENERATION: AtomicU64 = AtomicU64::new(1);

/// R11.2: предел надёжной FIFO-очереди исходящих кадров (сообщения, ack,
/// команды завершения). Заменяемые состояния плеера идут отдельным слотом
/// «последнее состояние» и не занимают место в этой очереди.
const OUTBOX_RELIABLE_CAPACITY: usize = 256;
/// R11.2: предел входящей очереди кадров от сокета к циклу соединения
/// (переполнение даёт обратное давление TCP, а не рост памяти).
const INBOUND_QUEUE_CAPACITY: usize = 64;

/// R11.2: заменяемые состояния плеера — актуально только последнее значение,
/// промежуточные можно безопасно вытеснять, не трогая сообщения и команды.
fn is_replaceable_player_state(message: &Message) -> bool {
    matches!(
        message,
        Message::Anchor { .. } | Message::MediaUpdate { .. }
    )
}

/// R11.2: исходящая очередь соединения/рассылки. Владелец — писатель
/// (writer task) или главный цикл хоста для UI→хост. Надёжные кадры ограничены
/// `capacity`: `send` использует `try_send` и возвращает `false` при
/// переполнении/закрытии; заменяемые состояния плеера хранятся в watch-слоте
/// и всегда оставляют только последнее.
#[derive(Clone)]
struct Outbox {
    reliable: mpsc::Sender<Message>,
    state: watch::Sender<Option<(u64, Message)>>,
    next_state_version: Arc<AtomicU64>,
}

struct OutboxReceiver {
    reliable: mpsc::Receiver<Message>,
    state: watch::Receiver<Option<(u64, Message)>>,
    last_state_version: u64,
    state_open: bool,
}

impl Outbox {
    fn channel(capacity: usize) -> (Self, OutboxReceiver) {
        let (reliable_tx, reliable_rx) = mpsc::channel(capacity.max(1));
        let (state_tx, state_rx) = watch::channel(None);
        (
            Self {
                reliable: reliable_tx,
                state: state_tx,
                next_state_version: Arc::new(AtomicU64::new(0)),
            },
            OutboxReceiver {
                reliable: reliable_rx,
                state: state_rx,
                last_state_version: 0,
                state_open: true,
            },
        )
    }

    /// Отправляет кадр по политике очереди: состояние плеера заменяется,
    /// остальное — в ограниченный FIFO (`false` — очередь заполнена/закрыта).
    fn send(&self, message: Message) -> bool {
        if is_replaceable_player_state(&message) {
            self.send_state(message)
        } else {
            self.reliable.try_send(message).is_ok()
        }
    }

    /// Явная надёжная отправка (Ping/Bye/команды завершения): при переполнении
    /// `false`, получатель считается зависшим.
    fn try_send_reliable(&self, message: Message) -> bool {
        self.reliable.try_send(message).is_ok()
    }

    fn send_state(&self, message: Message) -> bool {
        if self.state.receiver_count() == 0 {
            return false;
        }
        let version = self.next_state_version.fetch_add(1, Ordering::Relaxed) + 1;
        self.state.send_replace(Some((version, message)));
        true
    }
}

impl OutboxReceiver {
    fn take_new_state(&mut self) -> Option<Message> {
        let next = self.state.borrow_and_update().clone();
        match next {
            Some((version, message)) if version != self.last_state_version => {
                self.last_state_version = version;
                Some(message)
            }
            _ => None,
        }
    }

    /// Отдаёт следующее сообщение. Надёжный FIFO имеет приоритет порядка
    /// (Welcome/Error/сообщения/команды не обгоняются состоянием плеера);
    /// заменяемое состояние отдаётся, когда FIFO пуст. Cancel-safe: можно
    /// использовать в `tokio::select!`.
    async fn recv(&mut self) -> Option<Message> {
        loop {
            match self.reliable.try_recv() {
                Ok(message) => return Some(message),
                Err(mpsc::error::TryRecvError::Disconnected) => {
                    return self.take_new_state();
                }
                Err(mpsc::error::TryRecvError::Empty) => {}
            }
            if let Some(message) = self.take_new_state() {
                return Some(message);
            }
            if !self.state_open {
                return self.reliable.recv().await;
            }
            tokio::select! {
                biased;
                message = self.reliable.recv() => return message,
                changed = self.state.changed() => {
                    if changed.is_err() {
                        self.state_open = false;
                    }
                }
            }
        }
    }
}

#[derive(Clone)]
pub struct SessionHandle {
    pub room_id: String,
    pub role: Role,
    pub local_id: String,
    outgoing: Arc<RwLock<Option<Outbox>>>,
    pub media: Arc<Mutex<Option<MediaInfo>>>,
    pub peer_id: Arc<RwLock<Option<String>>>,
    /// Фактический порт слушателя хоста (SEC-05a): при fallback на эфемерный
    /// порт именно он нужен вызывающему коду для обновления QR и сохранённой
    /// сессии. У гостя — `None` (слушателя нет, порт — адрес хоста в конфиге).
    /// R09: у авто-хоста `None`, пока слушатель не привязан (AP/сеть/порт).
    pub bound_port: Arc<RwLock<Option<u16>>>,
    /// R09: фактический адрес привязанного TCP-слушателя; `None` до готовности.
    bound_addr: Arc<RwLock<Option<SocketAddr>>>,
    /// R09: номер запуска хоста (0 у гостя).
    generation: u64,
    store: Arc<Mutex<Store>>,
    /// Канал решения хоста по текущему запросу на подключение.
    approval: Arc<Mutex<Option<oneshot::Sender<bool>>>>,
    shutdown: watch::Sender<bool>,
    /// Выставляется в `stop()`: гонка register не должна снова включить канал.
    stopped: Arc<AtomicBool>,
}

impl SessionHandle {
    pub fn send(&self, message: Message) -> bool {
        let sender = self
            .outgoing
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone();
        match sender {
            Some(sender) => sender.send(message),
            None => false,
        }
    }

    pub fn connected(&self) -> bool {
        self.outgoing
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .is_some()
    }

    pub fn set_media(&self, media: Option<MediaInfo>) {
        *self
            .media
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner()) = media;
    }

    pub fn peer_id(&self) -> Option<String> {
        self.peer_id
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone()
    }

    /// Фактический порт слушателя хоста (SEC-05a); `None` у гостя и до
    /// готовности авто-запуска (R09).
    pub fn bound_port(&self) -> Option<u16> {
        *self
            .bound_port
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// R09: фактический локальный адрес привязанного TCP-слушателя.
    pub fn bound_addr(&self) -> Option<SocketAddr> {
        *self
            .bound_addr
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// R09: номер запуска хоста (для сверки события HostReady).
    pub fn generation(&self) -> u64 {
        self.generation
    }

    /// Сохранённый быстрый ответ для этой комнаты (SEC-05b), если он ещё
    /// не просрочен. Контроллер подхватывает его после восстановления и
    /// отправляет при подключении.
    pub fn pending_reply(&self) -> Option<PendingReply> {
        let store = self.store.lock().ok()?;
        PendingReply::load(&store, now_millis()).filter(|reply| reply.room_id == self.room_id)
    }

    /// Точка очистки быстрого ответа после успешной отправки (SEC-05b):
    /// контроллер вызывает после того, как `send_new_message` вернул `true`.
    /// Чистит только запись именно этой комнаты (см. `PendingReply::clear_if_room`).
    pub fn clear_pending_reply(&self) {
        if let Ok(store) = self.store.lock() {
            PendingReply::clear_if_room(&store, &self.room_id, now_millis());
        }
    }

    /// Хост разрешает или отклоняет ожидающего гостя. Возвращает `false`,
    /// если активного запроса уже нет (успел истечь таймаут или гость ушёл).
    pub fn resolve_join(&self, approved: bool) -> bool {
        let sender = self
            .approval
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .take();
        sender.is_some_and(|sender| sender.send(approved).is_ok())
    }

    pub fn stop(&self) {
        let _ = self.shutdown.send(true);
        // Флаг connected() должен сбрасываться сразу: после stop() у хоста
        // больше нет активных каналов рассылки, даже если задачи ещё выходят.
        self.stopped.store(true, Ordering::SeqCst);
        *self
            .outgoing
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner()) = None;
    }
}

pub struct NetworkEngine {
    runtime: tokio::runtime::Runtime,
}

impl NetworkEngine {
    pub fn new() -> CoreResult<Self> {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("trainchat-net")
            .build()?;
        Ok(Self { runtime })
    }

    pub fn runtime(&self) -> &tokio::runtime::Runtime {
        &self.runtime
    }

    /// Запускает хост-сервер на уже привязанном слушателе (явный bind,
    /// интеграционные тесты). R09: для рабочего запуска с AP/выбором сети
    /// используйте [`Self::start_host_auto`], чтобы listener, фильтр, UDP, QR
    /// и SavedSession получили один согласованный адрес и порт.
    pub fn start_host(
        &self,
        cfg: HostConfig,
        listener: std::net::TcpListener,
    ) -> CoreResult<SessionHandle> {
        let _guard = self.runtime.enter();
        listener.set_nonblocking(true)?;
        let listener = TcpListener::from_std(listener)?;
        let listener_addr = listener.local_addr()?;
        let generation = NEXT_HOST_GENERATION.fetch_add(1, Ordering::Relaxed);
        Ok(self.start_host_session(
            cfg,
            generation,
            Some((listener, listener_addr)),
            listener_addr.port(),
            false,
        ))
    }

    /// R09: полный запуск хоста: (опционально) AP → выбор адреса после AP →
    /// TCP bind с fallback порта при занятости → фильтр подсети + UDP-ответчик
    /// на том же адресе/порте → единое событие [`AppEvent::HostReady`] (или
    /// [`AppEvent::HostStartFailed`]). До готовности `bound_port`/`bound_addr`
    /// равны `None`, данные слушателя не публикуются. Отмена закрывает TCP,
    /// UDP и reservation только этого поколения.
    pub fn start_host_auto(&self, cfg: HostConfig, preferred_port: u16) -> SessionHandle {
        let _guard = self.runtime.enter();
        let generation = NEXT_HOST_GENERATION.fetch_add(1, Ordering::Relaxed);
        self.start_host_session(cfg, generation, None, preferred_port, true)
    }

    fn start_host_session(
        &self,
        cfg: HostConfig,
        generation: u64,
        prebound: Option<(TcpListener, SocketAddr)>,
        preferred_port: u16,
        allow_hotspot: bool,
    ) -> SessionHandle {
        let (shutdown_tx, shutdown_rx) = watch::channel(false);
        let outgoing: Arc<RwLock<Option<Outbox>>> = Arc::new(RwLock::new(None));
        let media: Arc<Mutex<Option<MediaInfo>>> = Arc::new(Mutex::new(None));
        let peer_id: Arc<RwLock<Option<String>>> = Arc::new(RwLock::new(None));
        let approval = Arc::new(Mutex::new(None));
        let bound_port = Arc::new(RwLock::new(prebound.as_ref().map(|(_, addr)| addr.port())));
        let bound_addr = Arc::new(RwLock::new(prebound.as_ref().map(|(_, addr)| *addr)));
        let stopped = Arc::new(AtomicBool::new(false));
        // Сообщения от UI (чат, медиа, Anchor, Ready) идут в общую очередь
        // хоста, откуда рассылаются всем подключённым гостям.
        // R11.2: ограниченный FIFO + отдельный слот последнего состояния плеера.
        let (broadcast_tx, mut broadcast_rx) = Outbox::channel(OUTBOX_RELIABLE_CAPACITY);

        let handle = SessionHandle {
            room_id: cfg.room_id.clone(),
            role: Role::Host,
            local_id: HOST_ID.to_string(),
            outgoing: outgoing.clone(),
            media: media.clone(),
            peer_id: peer_id.clone(),
            bound_port: bound_port.clone(),
            bound_addr: bound_addr.clone(),
            generation,
            store: cfg.store.clone(),
            approval: approval.clone(),
            shutdown: shutdown_tx,
            stopped: stopped.clone(),
        };

        let bound_port_task = bound_port.clone();
        let bound_addr_task = bound_addr.clone();
        self.runtime.spawn(async move {
            let events = cfg.events.clone();
            let mut shutdown_rx = shutdown_rx;
            let mut used_fallback_port = false;
            let (listener, listener_addr, wifi): (
                TcpListener,
                SocketAddr,
                Option<WifiCredentials>,
            ) = if let Some((listener, addr)) = prebound {
                (listener, addr, None)
            } else {
                // R09: сначала AP, затем выбор интерфейса и bind. Запуск AP
                // блокирующий (до 15 с), поэтому в отдельном blocking-потоке;
                // при отказе работаем в общей сети.
                let wifi = if allow_hotspot {
                    let hotspot_platform = cfg.platform.clone();
                    let hotspot_result = tokio::task::spawn_blocking(move || {
                        hotspot_platform.start_hotspot_for(generation)
                    })
                    .await;
                    if *shutdown_rx.borrow() {
                        // Отмена во время запуска AP: освобождаем reservation
                        // только этого поколения (чужая новая сеть не тронется).
                        cfg.platform.stop_hotspot_for(generation);
                        return;
                    }
                    match hotspot_result {
                        Ok(Ok(credentials)) => Some(credentials),
                        Ok(Err(_reason)) => {
                            send_log(
                                &events,
                                LogLevel::Info,
                                "хост: локальная точка доступа недоступна — работаем в общей сети",
                            );
                            None
                        }
                        Err(_error) => {
                            send_log(
                                &events,
                                LogLevel::Warn,
                                "хост: ошибка запуска точки доступа — работаем в общей сети",
                            );
                            None
                        }
                    }
                } else {
                    None
                };
                if *shutdown_rx.borrow() {
                    if wifi.is_some() {
                        cfg.platform.stop_hotspot_for(generation);
                    }
                    return;
                }
                // R09: адрес выбираем ПОСЛЕ запуска AP — на Android при
                // активном hotspot host_bind_address возвращает AP-интерфейс,
                // иначе Wi-Fi/Ethernet.
                let bind_address = cfg
                    .platform
                    .host_bind_address()
                    .map(|value| value.trim().to_string())
                    .filter(|value| !value.is_empty());
                let bind = match bind_host_listener_at(bind_address.as_deref(), preferred_port) {
                    Ok(bind) => bind,
                    Err(error) => {
                        if wifi.is_some() {
                            cfg.platform.stop_hotspot_for(generation);
                        }
                        send_log(
                            &events,
                            LogLevel::Warn,
                            &format!(
                                "хост: не удалось занять порт {preferred_port} ({})",
                                safe_io_error_code(&error)
                            ),
                        );
                        send_event(
                            &events,
                            AppEvent::HostStartFailed {
                                generation,
                                error: error.to_string(),
                            },
                        );
                        return;
                    }
                };
                if *shutdown_rx.borrow() {
                    drop(bind.listener);
                    if wifi.is_some() {
                        cfg.platform.stop_hotspot_for(generation);
                    }
                    return;
                }
                // R09/R10: сокет из bind_host_listener_with_fallback создан
                // через std::net::TcpListener и по умолчанию блокирующий.
                // Tokio TcpListener::from_std (как и в start_host) требует
                // nonblocking: иначе первый же accept в select! навсегда
                // занимает worker и останавливает реактор/таймеры всего
                // runtime (гость не получает ответ рукопожатия, JoinSet не
                // будится).
                if let Err(error) = bind.listener.set_nonblocking(true) {
                    if wifi.is_some() {
                        cfg.platform.stop_hotspot_for(generation);
                    }
                    send_log(
                        &events,
                        LogLevel::Warn,
                        &format!("хост: неблокирующий режим недоступен ({})", safe_io_error_code(&error)),
                    );
                    send_event(
                        &events,
                        AppEvent::HostStartFailed {
                            generation,
                            error: error.to_string(),
                        },
                    );
                    return;
                }
                let listener = match TcpListener::from_std(bind.listener) {
                    Ok(listener) => listener,
                    Err(error) => {
                        if wifi.is_some() {
                            cfg.platform.stop_hotspot_for(generation);
                        }
                        send_log(
                            &events,
                            LogLevel::Warn,
                            &format!("хост: не удалось подготовить слушатель ({})", safe_io_error_code(&error)),
                        );
                        send_event(
                            &events,
                            AppEvent::HostStartFailed {
                                generation,
                                error: error.to_string(),
                            },
                        );
                        return;
                    }
                };
                let listener_addr = match listener.local_addr() {
                    Ok(addr) => addr,
                    Err(error) => {
                        if wifi.is_some() {
                            cfg.platform.stop_hotspot_for(generation);
                        }
                        send_event(
                            &events,
                            AppEvent::HostStartFailed {
                                generation,
                                error: error.to_string(),
                            },
                        );
                        return;
                    }
                };
                used_fallback_port = bind.used_fallback;
                *bound_port_task
                    .write()
                    .unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(bind.port);
                *bound_addr_task
                    .write()
                    .unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(listener_addr);
                if bind.used_fallback {
                    send_log(
                        &events,
                        LogLevel::Warn,
                        &format!(
                            "порт {} занят — комната открыта на порту {}",
                            bind.preferred_port, bind.port
                        ),
                    );
                }
                (listener, listener_addr, wifi)
            };
            // NET-04/R09: фильтр подсети, UDP-ответчик и адрес для QR/сессии
            // считаются от одного и того же фактически привязанного адреса.
            let publish_address = publish_address_for(listener_addr.ip(), cfg.platform.as_ref());
            let room_filter = room_filter_for_listener(listener_addr.ip(), cfg.platform.as_ref());
            // R10: основной ответчик — на стабильном предпочитаемом порту
            // (даже если TCP ушёл на fallback и отвечает v2). Дополнительный —
            // на фактическом TCP-порту: его знают гости из обновлённого QR, а
            // на совпадающем UDP-порту отвечает legacy v1 (совместимость со
            // старыми клиентами). Ошибка bind второго сокета не ломает хост.
            let actual_port = listener_addr.port();
            let mut discovery_ports = vec![preferred_port];
            if preferred_port != actual_port {
                discovery_ports.push(actual_port);
            }
            let discovery_tasks: Vec<tokio::task::JoinHandle<()>> = discovery_ports
                .into_iter()
                .map(|udp_port| {
                    spawn_discovery_responder(
                        listener_addr.ip(),
                        udp_port,
                        actual_port,
                        cfg.psk,
                        cfg.device_name.clone(),
                        room_filter,
                        shutdown_rx.clone(),
                        events.clone(),
                    )
                })
                .collect();
            if *shutdown_rx.borrow() {
                for task in &discovery_tasks {
                    task.abort();
                }
                drop(listener);
                if wifi.is_some() {
                    cfg.platform.stop_hotspot_for(generation);
                }
                return;
            }
            if wifi.is_some() {
                send_log(&events, LogLevel::Info, "хост: точка доступа Wi-Fi запущена");
            }
            // R09: единый результат готовности публикуется только после
            // успешной привязки TCP и запуска UDP на том же адресе/порте.
            send_event(
                &events,
                AppEvent::HostReady(HostReady {
                    generation,
                    address: publish_address,
                    port: listener_addr.port(),
                    preferred_port,
                    used_fallback_port,
                    wifi: wifi.clone(),
                }),
            );
            // Авторство реакций переживает переподключения гостей в рамках
            // одной сессии хоста: счётчик в БД, голоса — здесь.
            let reaction_authors: ReactionAuthors = Arc::new(Mutex::new(HashMap::new()));
            let peers = HostPeers::new(
                cfg.device_name.clone(),
                outgoing.clone(),
                broadcast_tx,
                stopped,
                events.clone(),
            );
            send_status(&events, ConnectionStatus::Waiting);
            send_log(
                &events,
                LogLevel::Info,
                &format!(
                    "хост: сервер запущен, ожидание гостей (до {MAX_CONCURRENT_SESSIONS}), порт {}",
                    listener_addr.port()
                ),
            );

            let limiter = Arc::new(PreAuthLimiter::new(
                PREAUTH_MAX_TOTAL,
                PREAUTH_MAX_PER_IP,
            ));
            // Рукопожатие и Hello выполняются в отдельных задачах: молчащий
            // TCP-клиент не должен блокировать accept и мешать легальному гостю.
            let mut preauth: JoinSet<PreAuthResult> = JoinSet::new();
            // Дескрипторы задач, которые ещё не закончили рукопожатие. После
            // первого валидного Hello их отменяем (как и раньше), чтобы
            // молчащие TCP-клиенты не висели, но уже готовые кандидаты
            // остаются в очереди и могут стать следующими гостями.
            let mut preauth_pending: Vec<tokio::task::AbortHandle> = Vec::new();
            let mut connections: JoinSet<()> = JoinSet::new();

            loop {
                if *shutdown_rx.borrow() {
                    break;
                }
                tokio::select! {
                    biased;
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    joined = preauth.join_next(), if !preauth.is_empty() => {
                        preauth_pending.retain(|handle| !handle.is_finished());
                        let Some(joined) = joined else {
                            continue;
                        };
                        match joined {
                            Ok(Ok(candidate)) => {
                                // Отменяем только ещё не завершённые попытки:
                                // молчащие сокеты закрываются, а кандидаты,
                                // уже прошедшие рукопожатие, ждут своей очереди.
                                for handle in &preauth_pending {
                                    if !handle.is_finished() {
                                        handle.abort();
                                    }
                                }
                                if peers.len() >= MAX_CONCURRENT_SESSIONS {
                                    reject_full_candidate(&cfg, candidate).await;
                                    continue;
                                }
                                let current_media = media
                                    .lock()
                                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                                    .clone();
                                match await_host_approval(
                                    &cfg,
                                    candidate,
                                    current_media,
                                    &approval,
                                    &mut shutdown_rx,
                                )
                                .await
                                {
                                    HostApproval::Approved(candidate) => {
                                        let PreAuthCandidate { stream, guest } = *candidate;
                                        if *shutdown_rx.borrow() {
                                            break;
                                        }
                                        *peer_id.write().unwrap_or_else(|p| p.into_inner()) =
                                            Some(guest.id.clone());
                                        let peers_for_guest = peers.clone();
                                        let cfg_for_guest = cfg.clone();
                                        let media_for_guest = media.clone();
                                        let shutdown_for_guest = shutdown_rx.clone();
                                        let authors_for_guest = reaction_authors.clone();
                                        connections.spawn(async move {
                                            run_host_peer(
                                                cfg_for_guest,
                                                stream,
                                                guest,
                                                peers_for_guest,
                                                media_for_guest,
                                                shutdown_for_guest,
                                                authors_for_guest,
                                            )
                                            .await;
                                        });
                                    }
                                    HostApproval::Rejected(_reason) => {
                                        send_log(
                                            &events,
                                            LogLevel::Warn,
                                            &format!(
                                                "хост: гость отклонён ({})",
                                                safe_handshake_failure_code(&_reason)
                                            ),
                                        );
                                        if peers.is_empty() && preauth.is_empty() {
                                            send_status(&events, ConnectionStatus::Waiting);
                                        }
                                    }
                                    HostApproval::Shutdown => break,
                                }
                            }
                            Ok(Err(error)) => {
                                send_log(
                                    &events,
                                    LogLevel::Warn,
                                    &format!(
                                        "хост: гость отклонён ({})",
                                        safe_handshake_failure_code(&error)
                                    ),
                                );
                                if peers.is_empty() && preauth.is_empty() {
                                    send_status(&events, ConnectionStatus::Waiting);
                                }
                            }
                            Err(error) => {
                                if !error.is_cancelled() {
                                    send_log(
                                        &events,
                                        LogLevel::Warn,
                                        "хост: внутренняя ошибка задачи подключения",
                                    );
                                    if peers.is_empty() && preauth.is_empty() {
                                        send_status(&events, ConnectionStatus::Waiting);
                                    }
                                }
                            }
                        }
                    }
                    finished = connections.join_next(), if !connections.is_empty() => {
                        if let Some(Err(error)) = finished
                            && !error.is_cancelled()
                        {
                            send_log(
                                &events,
                                LogLevel::Warn,
                                "хост: задача соединения завершилась ошибкой",
                            );
                        }
                    }
                    outgoing_message = broadcast_rx.recv() => {
                        if let Some(message) = outgoing_message {
                            peers.broadcast(message, None);
                        }
                    }
                    accepted = listener.accept() => {
                        let (stream, addr) = match accepted {
                            Ok(value) => value,
                            Err(error) => {
                                send_log(&events, LogLevel::Warn, &format!("хост: ошибка accept ({})", safe_io_error_code(&error)));
                                tokio::time::sleep(Duration::from_millis(300)).await;
                                continue;
                            }
                        };
                        let ip = addr.ip();
                        if !room_filter.allows(ip) {
                            send_log(
                                &events,
                                LogLevel::Warn,
                                &format!("хост: отклонено подключение из чужой подсети: {ip}"),
                            );
                            drop(stream);
                            continue;
                        }
                        let slot = match limiter.admit(ip) {
                            Admission::Admitted(slot) => slot,
                            Admission::Banned { remaining } => {
                                send_log(
                                    &events,
                                    LogLevel::Warn,
                                    &format!(
                                        "хост: IP {ip} временно забанен за повторяющиеся нарушения pre-auth (осталось {:.1} с)",
                                        remaining.as_secs_f64()
                                    ),
                                );
                                drop(stream);
                                continue;
                            }
                            Admission::Limited { total, per_ip } => {
                                send_log(
                                    &events,
                                    LogLevel::Warn,
                                    &format!(
                                        "хост: отклонено лишнее подключение до аутентификации: лимит pre-auth исчерпан (всего {total}/{PREAUTH_MAX_TOTAL}, {ip}: {per_ip}/{PREAUTH_MAX_PER_IP})"
                                    ),
                                );
                                drop(stream);
                                continue;
                            }
                        };
                        let _ = stream.set_nodelay(true);
                        send_status(&events, ConnectionStatus::Connecting);
                        let psk = cfg.psk;
                        let handle = preauth.spawn(async move {
                            // Слот живёт ровно столько, сколько задача
                            // рукопожатия: при отмене или завершении он
                            // вернётся в лимитер через Drop.
                            let _slot = slot;
                            preauth_host_peer(psk, stream).await
                        });
                        preauth_pending.push(handle);
                    }
                }
            }

            // Остановка хоста должна прерывать незавершённые рукопожатия.
            // Дожидаемся реального завершения задач: после этого сокеты
            // закрыты, слоты возвращены, а события от старых попыток не придут.
            cancel_preauth_attempts(&mut preauth).await;
            // Гости сами реагируют на watch и успевают отправить Bye.
            let drain = async {
                while connections.join_next().await.is_some() {}
            };
            let _ = tokio::time::timeout(Duration::from_secs(2), drain).await;
            connections.abort_all();
            for task in &discovery_tasks {
                task.abort();
            }
            // Точка доступа принадлежит этой сессии хоста: освобождаем
            // reservation только своего поколения (R09), иначе система держит
            // её до закрытия приложения, а запоздалый stop старой сессии не
            // должен гасить новую сеть.
            if wifi.is_some() {
                cfg.platform.stop_hotspot_for(generation);
            }
            *outgoing.write().unwrap_or_else(|p| p.into_inner()) = None;
            let active_preauth = limiter.active_total();
            send_log(
                &events,
                LogLevel::Info,
                &format!(
                    "хост: сервер остановлен (pre-auth {active_preauth}/{PREAUTH_MAX_TOTAL})"
                ),
            );
        });

        handle
    }

    /// Запускает гостя: подключение, автопереподключение, чат и синхронизация.
    pub fn start_guest(&self, cfg: GuestConfig) -> SessionHandle {
        self.start_guest_with_wifi(cfg, None)
    }

    /// То же, что [`Self::start_guest`], но перед TCP-подключением гость
    /// подключается к Wi-Fi сети хоста из QR-кода (NET-02). Если Wi-Fi
    /// недоступен (нет разрешения, десктоп, устройство уже в той же LAN),
    /// гость не останавливается: предупреждение в журнал/тост, а TCP
    /// пробуется обычным маршрутом (fallback на общую сеть).
    pub fn start_guest_with_wifi(
        &self,
        cfg: GuestConfig,
        wifi: Option<WifiCredentials>,
    ) -> SessionHandle {
        let (shutdown_tx, shutdown_rx) = watch::channel(false);
        let outgoing: Arc<RwLock<Option<Outbox>>> = Arc::new(RwLock::new(None));
        let media: Arc<Mutex<Option<MediaInfo>>> = Arc::new(Mutex::new(None));
        let peer_id: Arc<RwLock<Option<String>>> = Arc::new(RwLock::new(None));
        let approval = Arc::new(Mutex::new(None));

        let handle = SessionHandle {
            room_id: cfg.room_id.clone(),
            role: Role::Guest,
            local_id: cfg.device_id.clone(),
            outgoing: outgoing.clone(),
            media,
            peer_id: peer_id.clone(),
            bound_port: Arc::new(RwLock::new(None)),
            bound_addr: Arc::new(RwLock::new(None)),
            generation: 0,
            store: cfg.store.clone(),
            approval,
            shutdown: shutdown_tx,
            stopped: Arc::new(AtomicBool::new(false)),
        };

        self.runtime.spawn(async move {
            let events = cfg.events.clone();
            let mut shutdown_rx = shutdown_rx;
            let has_wifi = wifi.is_some();
            if let Some(wifi) = wifi {
                send_log(
                    &events,
                    LogLevel::Info,
                    "гость: подключение к Wi-Fi сети хоста",
                );
                let platform = cfg.platform.clone();
                let ssid = wifi.ssid;
                let passphrase = wifi.passphrase;
                let connected = tokio::task::spawn_blocking(move || {
                    platform.connect_wifi(&ssid, &passphrase)
                })
                .await
                .unwrap_or_else(|error| Err(format!("ошибка фонового подключения к Wi-Fi: {error}")));
                if let Err(reason) = connected {
                    // Не блокируем fallback: устройство может уже быть в той
                    // же LAN (домашний роутер, десктоп без Wi-Fi API), и TCP
                    // по обычному маршруту тогда подключается успешно.
                    send_log(
                        &events,
                        LogLevel::Warn,
                        "гость: не удалось подключиться к Wi-Fi хоста — пробуем обычную сеть",
                    );
                    send_event(
                        &events,
                        AppEvent::Toast(format!(
                            "Не удалось подключиться к Wi-Fi хоста ({reason}) — пробуем обычную сеть"
                        )),
                    );
                } else {
                    send_log(&events, LogLevel::Info, "гость: Wi-Fi сеть хоста подключена");
                }
            }
            // Голоса по реакциям живут дольше одного TCP-соединения гостя.
            let reaction_authors: ReactionAuthors = Arc::new(Mutex::new(HashMap::new()));
            // Текущий адрес хоста: после UDP-поиска (NET-03/R10) может измениться.
            let mut host_address = cfg.host_address.clone();
            // R10: текущий известный TCP-порт (из QR/SavedSession); после
            // аутентифицированного discovery-ответа v2 может обновиться.
            let mut host_port = cfg.port;
            // Счётчик только для статуса UI: 0 — первое подключение.
            let mut attempt: u32 = 0;
            // Счётчик ошибок для backoff 1/2/4/8 и повтора поиска раз в 3.
            let mut failures: u32 = 0;
            let mut consecutive_unavailable: u32 = 0;
            loop {
                if *shutdown_rx.borrow() {
                    break;
                }
                send_status(
                    &events,
                    if attempt == 0 {
                        ConnectionStatus::Connecting
                    } else {
                        ConnectionStatus::Reconnecting
                    },
                );
                // Не оставляем в фоне попытку подключения после stop():
                // иначе она могла бы завершиться уже в следующей сессии.
                let connected = tokio::select! {
                    biased;
                    _ = shutdown_rx.changed() => None,
                    result = guest_connect_once(&cfg, &host_address, host_port) => Some(result),
                };
                let Some(connected) = connected else {
                    break;
                };
                match connected {
                    Ok((stream, host)) => {
                        // R10: гонка stop() с завершением рукопожатия не должна
                        // писать подтверждённый endpoint в БД и слать события
                        // уже остановленной сессии.
                        if *shutdown_rx.borrow() {
                            drop(stream);
                            break;
                        }
                        let host_name = host.name.clone();
                        // R10: ключ хоста уже проверен (pinned_host_key в
                        // guest_connect_once) — только теперь сохраняем
                        // фактический адрес/порт в SavedSession и комнате.
                        persist_confirmed_guest_endpoint(&cfg, &host_address, host_port);
                        *peer_id.write().unwrap_or_else(|p| p.into_inner()) =
                            Some(HOST_ID.to_string());
                        send_log(
                            &events,
                            LogLevel::Info,
                            "гость: подключение установлено",
                        );
                        send_event(
                            &events,
                            AppEvent::PeerJoined {
                                id: HOST_ID.to_string(),
                                name: host.name.clone(),
                                room_id: cfg.room_id.clone(),
                                host_key: Some(host.key.clone()),
                                host_address: Some(host_address.clone()),
                                host_port: Some(host_port),
                            },
                        );
                        send_event(
                            &events,
                            AppEvent::MediaChanged {
                                media: host.media.clone(),
                                from_host: true,
                            },
                        );
                        run_guest_connection(
                            cfg.clone(),
                            stream,
                            host,
                            &outgoing,
                            shutdown_rx.clone(),
                            reaction_authors.clone(),
                        )
                        .await;
                        *outgoing.write().unwrap_or_else(|p| p.into_inner()) = None;
                        *peer_id.write().unwrap_or_else(|p| p.into_inner()) = None;
                        if *shutdown_rx.borrow() {
                            break;
                        }
                        send_event(
                            &events,
                            AppEvent::PeerLeft {
                                name: host_name,
                                room_id: cfg.room_id.clone(),
                            },
                        );
                        attempt = 1;
                        failures = 0;
                        consecutive_unavailable = 0;
                    }
                    Err(error) => {
                        let message = error.message();
                        send_log(&events, LogLevel::Warn, "гость: соединение не установлено, выполняется повтор");
                        if !error.is_transient() {
                            // Принципиальная ошибка (чужой ключ хоста, неверный PSK,
                            // несовместимый протокол): автоповторы бессмысленны,
                            // показываем ошибку и ждём действий пользователя.
                            send_status(&events, ConnectionStatus::Error(message.to_string()));
                            let _ = shutdown_rx.changed().await;
                            break;
                        }
                        if matches!(error, ConnectFailure::NetworkUnavailable(_)) {
                            consecutive_unavailable = consecutive_unavailable.saturating_add(1);
                        } else {
                            consecutive_unavailable = 0;
                        }
                        if error.should_give_up(consecutive_unavailable) {
                            // Как Kotlin `WifiRetryPolicy`: несколько подряд
                            // «сеть недоступна» — хватит будить радио, показываем
                            // ошибку и ждём явного повтора от пользователя.
                            let detail = format!(
                                "сеть недоступна {consecutive_unavailable} раз(а), автоповтор остановлен: {message}"
                            );
                            send_status(&events, ConnectionStatus::Error(detail.clone()));
                            send_event(&events, AppEvent::Toast(detail));
                            let _ = shutdown_rx.changed().await;
                            break;
                        }
                        failures = failures.saturating_add(1);
                        attempt = attempt.saturating_add(1);
                        send_status(&events, ConnectionStatus::Reconnecting);
                    }
                }
                let mut delay = backoff_delay(failures);
                if should_retry_discovery(failures) {
                    send_log(
                        &events,
                        LogLevel::Info,
                        "гость: повтор поиска хоста через UDP после 3 ошибок подключения",
                    );
                    // R10: UDP-поиск идёт на стабильный известный порт
                    // (cfg.port/последний подтверждённый); ответ v2 может
                    // аутентифицированно сообщить новый TCP-порт fallback.
                    let target = cfg.platform.discovery_target(host_port);
                    let lookup = tokio::select! {
                        biased;
                        _ = shutdown_rx.changed() => None,
                        lookup = find_host_by_udp(
                            cfg.platform.as_ref(),
                            &cfg.psk,
                            target,
                            DISCOVERY_TIMEOUT,
                        ) => Some(lookup),
                    };
                    // R10: выход во время/после UDP-поиска не должен ждать
                    // оставшийся backoff-сон.
                    if *shutdown_rx.borrow() {
                        break;
                    }
                    match lookup {
                        Some(UdpDiscoveryOutcome::Found(found)) => {
                            send_log(
                                &events,
                                LogLevel::Info,
                                &format!(
                                    "гость: хост найден через UDP на TCP-порту {}",
                                    found.port
                                ),
                            );
                            // Локальный кандидат для повторного connect; в
                            // SavedSession попадёт только после успешного
                            // подтверждённого подключения (см. выше).
                            if found.address != host_address || found.port != host_port {
                                host_address = found.address;
                                host_port = found.port;
                            }
                            // Хост ответил — пробуем сразу, не дожидаясь backoff.
                            delay = Duration::from_millis(100);
                        }
                        Some(UdpDiscoveryOutcome::BindFailed) => {
                            send_log(
                                &events,
                                LogLevel::Warn,
                                "гость: UDP-поиск пропущен — не удалось привязать сокет к выбранной Wi-Fi сети",
                            );
                        }
                        Some(UdpDiscoveryOutcome::NotFound) => {
                            send_log(
                                &events,
                                LogLevel::Info,
                                "гость: хост не найден через UDP — адрес и порт не изменены",
                            );
                        }
                        None => {}
                    }
                }
                tokio::select! {
                    biased;
                    _ = shutdown_rx.changed() => {
                        if *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    _ = tokio::time::sleep(delay) => {}
                }
            }
            if has_wifi {
                cfg.platform.disconnect_wifi();
            }
            *outgoing.write().unwrap_or_else(|p| p.into_inner()) = None;
            send_log(&events, LogLevel::Info, "гость: остановлено");
        });

        handle
    }
}

/// R10: фиксирует ПОДТВЕРЖДЁННЫЙ (ключ хоста уже проверен в рукопожатии)
/// адрес/порт гостевой сессии в SavedSession и записи комнаты. Кандидаты из
/// UDP-поиска до успешного подключения сюда не попадают. Адрес/порт один раз
/// проверяются до любой записи; сбой записи не считается успехом.
fn persist_confirmed_guest_endpoint(cfg: &GuestConfig, host_address: &str, host_port: u16) -> bool {
    if !validate_manual_host(host_address) || !(1024..=65535).contains(&host_port) {
        return false;
    }
    let Ok(store) = cfg.store.lock() else {
        return false;
    };
    let now = now_millis();
    let session_saved = crate::session::SavedSession::update_endpoint(
        &store,
        &cfg.room_id,
        host_address,
        host_port,
        now,
    );
    let mut room_saved = true;
    if let Ok(rooms) = store.rooms()
        && let Some(mut room) = rooms
            .into_iter()
            .find(|room| room.id == cfg.room_id && room.role == Role::Guest)
        && (room.host_address.as_deref() != Some(host_address) || room.port != host_port)
    {
        room.host_address = Some(host_address.to_string());
        room.port = host_port;
        room_saved = store.upsert_room(&room).is_ok();
    }
    session_saved && room_saved
}

/// Паритет Kotlin `BackoffPolicy`: 1/2/4/8 с и дальше по 8, без «сдался
/// после трёх попыток». Попыток может быть бесконечно много.
fn backoff_delay(failures: u32) -> Duration {
    if failures == 0 {
        return RECONNECT_BASE_DELAY;
    }
    let shift = (failures - 1).min(16);
    RECONNECT_BASE_DELAY
        .saturating_mul(1u32 << shift)
        .min(RECONNECT_MAX_DELAY)
}

/// Возврат к UDP-поиску раз в три ошибки (как в Kotlin `GuestConnector`):
/// DHCP мог выдать хосту новый адрес, и старый из QR/сессии перестал отвечать.
fn should_retry_discovery(failures: u32) -> bool {
    failures > 0 && (failures / UDP_REDISCOVERY_EVERY) * UDP_REDISCOVERY_EVERY == failures
}

/// Привязывает TCP-слушатель хоста к адресу конкретного Wi-Fi/Ethernet
/// интерфейса (NET-04, аналог Kotlin `LocalAddresses`). Если адрес не
/// определён или занять его не удалось, используется запасной `0.0.0.0`.
pub fn bind_host_listener(
    platform: &dyn Platform,
    port: u16,
) -> std::io::Result<std::net::TcpListener> {
    let address = platform
        .host_bind_address()
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty());
    bind_tcp_at(address.as_deref(), port)
}

/// R09: привязывает TCP к выбранному адресу; при ошибке адреса — `0.0.0.0`
/// на том же порту. Семантика прежней `bind_host_listener`.
fn bind_tcp_at(address: Option<&str>, port: u16) -> std::io::Result<std::net::TcpListener> {
    if let Some(address) = address.filter(|value| !value.trim().is_empty()) {
        match std::net::TcpListener::bind((address, port)) {
            Ok(listener) => return Ok(listener),
            Err(_error) => {
                eprintln!(
                    "[TrainChat] не удалось привязать TCP к интерфейсу, используем резервный адрес"
                );
            }
        }
    }
    std::net::TcpListener::bind(("0.0.0.0", port))
}

/// R09: авто-привязка слушателя хоста к выбранному адресу с fallback порта
/// на эфемерный только при `AddrInUse`.
fn bind_host_listener_at(
    address: Option<&str>,
    preferred_port: u16,
) -> std::io::Result<HostListenerBind> {
    bind_host_listener_with(preferred_port, |port| bind_tcp_at(address, port))
}

/// R09: адрес для QR/SavedSession: конкретный IP привязанного слушателя, либо
/// (если слушатель на `0.0.0.0`) адрес интерфейса комнаты у платформы.
fn publish_address_for(listener_ip: IpAddr, platform: &dyn Platform) -> String {
    if !listener_ip.is_unspecified() {
        return listener_ip.to_string();
    }
    platform
        .host_bind_address()
        .or_else(|| platform.local_address())
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty())
        .unwrap_or_default()
}

/// Подсеть комнаты (аналог Kotlin `RoomSubnet`): хост принимает новых
/// гостей только с адресов той же подсети, что и его Wi-Fi/Ethernet-интерфейс.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RoomSubnet {
    address: Ipv4Addr,
    prefix_length: u8,
}

impl RoomSubnet {
    pub fn new(address: Ipv4Addr, prefix_length: u8) -> Option<Self> {
        (1..=32).contains(&prefix_length).then_some(Self {
            address,
            prefix_length,
        })
    }

    pub fn address(&self) -> Ipv4Addr {
        self.address
    }

    pub fn prefix_length(&self) -> u8 {
        self.prefix_length
    }

    /// Совпадает ли `remote` с подсетью комнаты по маске префикса.
    pub fn accepts(&self, remote: IpAddr) -> bool {
        let IpAddr::V4(remote) = remote else {
            return false;
        };
        let mask = if self.prefix_length == 32 {
            u32::MAX
        } else {
            u32::MAX << (32 - u32::from(self.prefix_length))
        };
        (u32::from(self.address) & mask) == (u32::from(remote) & mask)
    }
}

/// Фильтр новых подключений хоста по подсети комнаты. Loopback-слушатель
/// пускает только loopback (чтобы работали интеграционные тесты на 127.0.0.1);
/// если адрес интерфейса не определён — фильтр выключен.
#[derive(Clone, Copy, Debug)]
enum RoomFilter {
    Any,
    Subnet(RoomSubnet),
    LoopbackOnly,
}

impl RoomFilter {
    fn allows(&self, remote: IpAddr) -> bool {
        match self {
            Self::Any => true,
            Self::Subnet(subnet) => subnet.accepts(remote),
            Self::LoopbackOnly => remote.is_loopback(),
        }
    }
}

fn room_filter_for_listener(listener_ip: IpAddr, platform: &dyn Platform) -> RoomFilter {
    let prefix_for = |address: Ipv4Addr| -> Option<u8> {
        platform
            .local_addresses()
            .into_iter()
            .find(|entry| entry.address == address)
            .map(|entry| entry.prefix_length)
            .filter(|prefix| (1..=32).contains(prefix))
    };
    match listener_ip {
        IpAddr::V4(ip) if ip.is_loopback() => {
            RoomSubnet::new(ip, 8).map_or(RoomFilter::Any, RoomFilter::Subnet)
        }
        IpAddr::V4(ip) if !ip.is_unspecified() => {
            let prefix = prefix_for(ip).unwrap_or(24);
            RoomSubnet::new(ip, prefix).map_or(RoomFilter::Any, RoomFilter::Subnet)
        }
        IpAddr::V4(_) => {
            // После старта hotspot host_bind_address на Android выбирает
            // AP-интерфейс; local_address() может вернуть прежний wlan0.
            let Some(address) = platform
                .host_bind_address()
                .and_then(|value| value.trim().parse::<Ipv4Addr>().ok())
                .or_else(|| {
                    platform
                        .local_address()
                        .and_then(|value| value.trim().parse::<Ipv4Addr>().ok())
                })
            else {
                return RoomFilter::Any;
            };
            let prefix = prefix_for(address).unwrap_or(24);
            RoomSubnet::new(address, prefix).map_or(RoomFilter::Any, RoomFilter::Subnet)
        }
        IpAddr::V6(ip) if ip.is_loopback() => RoomFilter::LoopbackOnly,
        IpAddr::V6(_) => RoomFilter::Any,
    }
}

const DISCOVERY_QUERY_PREFIX: &str = "TC2Q";
const DISCOVERY_ANSWER_PREFIX: &str = "TC2A";
const DISCOVERY_NONCE_BYTES: usize = 8;
const DISCOVERY_MAX_PACKET: usize = 512;
/// Как часто гость повторяет запрос с новым nonce, пока не истёк общий таймаут.
const DISCOVERY_RESEND_INTERVAL: Duration = Duration::from_secs(1);

/// Найденный через UDP хост (адрес, имя и TCP-порт из подписанного HMAC ответа).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DiscoveredHost {
    pub address: String,
    pub name: String,
    /// R10: фактический TCP-порт хоста. Для legacy-ответа v1 без поля порта
    /// равен известному гостю порту запроса.
    pub port: u16,
}

/// Формат UDP-пакетов поиска хоста (NET-03/R10). Пакеты — UTF-8 строки:
///
/// * запрос гостя:  `TC2Q|<nonce>|<hmac>`
///   `nonce` — 8 случайных байт в hex (16 символов),
///   `hmac = HMAC-SHA256(PSK, "TC2Q|<nonce>")` в hex (64 символа);
/// * legacy-ответ v1 (когда TCP-порт совпадает с известным UDP-портом):
///   `TC2A|<nonce>|<name>|<address>|<hmac>`
///   `hmac = HMAC-SHA256(PSK, "TC2A|<nonce>|<name>|<address>")`;
/// * ответ v2 (занятый порт → TCP fallback): `TC2A|2|<nonce>|<name>|<address>|<tcp_port>|<hmac>`
///   `hmac = HMAC-SHA256(PSK, "TC2A|2|<nonce>|<name>|<address>|<tcp_port>")`.
///   `tcp_port` — фактический порт TCP-слушателя, аутентифицированный тем же
///   HMAC(PSK); версии кроме 2 отклоняются.
///
/// UDP-ответчик хоста слушает стабильный предпочитаемый порт (порт из QR/
/// SavedSession), даже если TCP ушёл на эфемерный fallback-порт.
///
/// Гость проверяет nonce, HMAC, диапазон порта и что `<address>` совпадает с
/// IP-адресом источника UDP-ответа: привязать MAC-адрес к сокету на Android
/// нельзя, поэтому привязываемся к IP ответа и дополнительно проверяем HMAC(PSK).
fn discovery_hmac_hex(psk: &[u8], data: &str) -> String {
    hmac_sha256(psk, data.as_bytes())
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

fn discovery_constant_time_eq(left: &str, right: &str) -> bool {
    let left = left.as_bytes();
    let right = right.as_bytes();
    if left.len() != right.len() {
        return false;
    }
    left.iter()
        .zip(right)
        .fold(0u8, |diff, (a, b)| diff | (a ^ b))
        == 0
}

fn new_discovery_nonce() -> String {
    random_hex(DISCOVERY_NONCE_BYTES)
}

pub(crate) fn build_discovery_query(nonce: &str, psk: &[u8]) -> String {
    let mac = discovery_hmac_hex(psk, &format!("{DISCOVERY_QUERY_PREFIX}|{nonce}"));
    format!("{DISCOVERY_QUERY_PREFIX}|{nonce}|{mac}")
}

/// Проверяет HMAC запроса; возвращает nonce, если запрос подлинный.
pub(crate) fn parse_discovery_query(text: &str, psk: &[u8]) -> Option<String> {
    let parts: Vec<&str> = text.split('|').collect();
    if parts.len() != 3 || parts[0] != DISCOVERY_QUERY_PREFIX {
        return None;
    }
    let nonce = parts[1];
    if nonce.is_empty() || nonce.len() > 32 || !nonce.chars().all(|c| c.is_ascii_hexdigit()) {
        return None;
    }
    let expected = discovery_hmac_hex(psk, &format!("{DISCOVERY_QUERY_PREFIX}|{nonce}"));
    discovery_constant_time_eq(&expected, parts[2]).then(|| nonce.to_string())
}

pub(crate) fn build_discovery_answer(psk: &[u8], nonce: &str, name: &str, address: &str) -> String {
    let safe_name: String = name.replace('|', " ").chars().take(32).collect();
    let mac = discovery_hmac_hex(
        psk,
        &format!("{DISCOVERY_ANSWER_PREFIX}|{nonce}|{safe_name}|{address}"),
    );
    format!("{DISCOVERY_ANSWER_PREFIX}|{nonce}|{safe_name}|{address}|{mac}")
}

/// R10: аутентифицированный ответ v2 с фактическим TCP-портом хоста.
pub(crate) fn build_discovery_answer_v2(
    psk: &[u8],
    nonce: &str,
    name: &str,
    address: &str,
    tcp_port: u16,
) -> String {
    let safe_name: String = name.replace('|', " ").chars().take(32).collect();
    let mac = discovery_hmac_hex(
        psk,
        &format!("{DISCOVERY_ANSWER_PREFIX}|2|{nonce}|{safe_name}|{address}|{tcp_port}"),
    );
    format!("{DISCOVERY_ANSWER_PREFIX}|2|{nonce}|{safe_name}|{address}|{tcp_port}|{mac}")
}

/// Проверяет ответ хоста: nonce, HMAC, версию/порт и совпадение `<address>` с
/// IP источника пакета. `known_port` — порт, на который гость отправлял
/// запрос: используется как TCP-порт для legacy-ответа v1 без поля порта.
pub(crate) fn parse_discovery_answer(
    psk: &[u8],
    expected_nonce: Option<&str>,
    text: &str,
    source: IpAddr,
    known_port: u16,
) -> Option<DiscoveredHost> {
    let expected_nonce = expected_nonce?;
    let parts: Vec<&str> = text.split('|').collect();
    if parts.first() != Some(&DISCOVERY_ANSWER_PREFIX) {
        return None;
    }
    let (nonce, name_part, address, port, mac, mac_payload) = match parts.as_slice() {
        [_, nonce, name, address, mac] => (
            *nonce,
            *name,
            *address,
            known_port,
            *mac,
            format!("{DISCOVERY_ANSWER_PREFIX}|{nonce}|{name}|{address}"),
        ),
        [_, version, nonce, name, address, port_text, mac] => {
            if *version != "2" {
                // Неподдерживаемая (будущая) версия ответа отклоняется.
                return None;
            }
            let port = port_text.parse::<u16>().ok()?;
            if !(1024..=65535).contains(&port) {
                return None;
            }
            // HMAC проверяется по исходному тексту поля порта: неканоническая
            // запись («+51234», «051234») не пройдёт проверку подписи хоста.
            (
                *nonce,
                *name,
                *address,
                port,
                *mac,
                format!("{DISCOVERY_ANSWER_PREFIX}|2|{nonce}|{name}|{address}|{port_text}"),
            )
        }
        _ => return None,
    };
    if nonce != expected_nonce {
        return None;
    }
    if address != source.to_string() {
        return None;
    }
    let expected = discovery_hmac_hex(psk, &mac_payload);
    if !discovery_constant_time_eq(&expected, mac) {
        return None;
    }
    Some(DiscoveredHost {
        address: address.to_string(),
        name: name_part.chars().take(32).collect(),
        port,
    })
}

/// Локальный IPv4-адрес интерфейса, через который уходит маршрут к `remote`.
/// `connect` на UDP пакетов не отправляет — только выбирает маршрут.
fn local_ipv4_toward(remote: Ipv4Addr) -> Option<Ipv4Addr> {
    let socket = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect((remote, 9)).ok()?;
    match socket.local_addr().ok()?.ip() {
        IpAddr::V4(ip) if !ip.is_unspecified() => Some(ip),
        _ => None,
    }
}

/// Хост: отвечает на `TC2Q` с валидным HMAC(PSK) подписанным `TC2A`,
/// в котором указан собственный адрес (гость сверит его с источником).
async fn respond_discovery_on_socket(
    socket: UdpSocket,
    psk: [u8; 32],
    host_name: String,
    filter: RoomFilter,
    tcp_port: u16,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let local_addr = socket.local_addr().ok();
    let bound_ip = local_addr.map(|address| address.ip());
    let udp_port = local_addr.map(|address| address.port()).unwrap_or(0);
    let legacy_compatible = tcp_port == udp_port;
    let mut buffer = [0u8; DISCOVERY_MAX_PACKET];
    loop {
        tokio::select! {
            biased;
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
            received = socket.recv_from(&mut buffer) => {
                let Ok((len, source)) = received else {
                    tokio::time::sleep(Duration::from_millis(100)).await;
                    continue;
                };
                if !filter.allows(source.ip()) {
                    continue;
                }
                let Ok(text) = std::str::from_utf8(&buffer[..len]) else {
                    continue;
                };
                let Some(nonce) = parse_discovery_query(text, &psk) else {
                    continue;
                };
                let answer_ip = match bound_ip {
                    Some(IpAddr::V4(ip)) if !ip.is_unspecified() => Some(ip),
                    _ => match source.ip() {
                        IpAddr::V4(remote) => local_ipv4_toward(remote),
                        IpAddr::V6(_) => None,
                    },
                };
                let Some(answer_ip) = answer_ip else {
                    continue;
                };
                let answer = if legacy_compatible {
                    // Порт не менялся: старый формат v1 понимают и прежние
                    // клиенты; новый гость возьмёт известный ему порт запроса.
                    build_discovery_answer(&psk, &nonce, &host_name, &answer_ip.to_string())
                } else {
                    // R10: занятый порт → в подписанный ответ v2 кладём
                    // фактический TCP-порт fallback-слушателя.
                    build_discovery_answer_v2(
                        &psk,
                        &nonce,
                        &host_name,
                        &answer_ip.to_string(),
                        tcp_port,
                    )
                };
                let _ = socket.send_to(answer.as_bytes(), source).await;
            }
        }
    }
}

/// Запускает UDP-ответчик хоста (R10): стабильный UDP-порт `udp_port` (порт
/// из QR/SavedSession, даже если TCP ушёл на fallback `tcp_port`). Ошибка bind
/// не ломает комнату: TCP продолжает работать.
#[allow(clippy::too_many_arguments)]
fn spawn_discovery_responder(
    bind_ip: IpAddr,
    udp_port: u16,
    tcp_port: u16,
    psk: [u8; 32],
    host_name: String,
    filter: RoomFilter,
    shutdown_rx: watch::Receiver<bool>,
    events: mpsc::UnboundedSender<AppEvent>,
) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let bind_ip = if bind_ip.is_ipv4() {
            bind_ip
        } else {
            IpAddr::V4(Ipv4Addr::UNSPECIFIED)
        };
        let bind_addr = SocketAddr::new(bind_ip, udp_port);
        let socket = match UdpSocket::bind(bind_addr).await {
            Ok(socket) => socket,
            Err(_error) => {
                send_log(&events, LogLevel::Warn, "хост: UDP-поиск не запущен");
                return;
            }
        };
        let _ = socket.set_broadcast(true);
        send_log(
            &events,
            LogLevel::Info,
            &format!("хост: UDP-поиск запущен (TCP-порт {tcp_port})"),
        );
        respond_discovery_on_socket(socket, psk, host_name, filter, tcp_port, shutdown_rx).await;
    })
}

/// Гость: шлёт `TC2Q` на `target`, повторяя запрос с новым nonce раз в
/// секунду, пока не получит валидный `TC2A` или не истечёт `timeout`.
async fn find_host_with_socket(
    socket: UdpSocket,
    psk: &[u8; 32],
    target: SocketAddr,
    limit: Duration,
) -> Option<DiscoveredHost> {
    let overall_deadline = Instant::now() + limit;
    let mut buffer = [0u8; DISCOVERY_MAX_PACKET];
    loop {
        if Instant::now() >= overall_deadline {
            return None;
        }
        let nonce = new_discovery_nonce();
        let query = build_discovery_query(&nonce, psk);
        if socket.send_to(query.as_bytes(), target).await.is_err() {
            return None;
        }
        let query_deadline = (Instant::now() + DISCOVERY_RESEND_INTERVAL).min(overall_deadline);
        loop {
            let remaining = query_deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                break;
            }
            match timeout(remaining, socket.recv_from(&mut buffer)).await {
                Ok(Ok((len, source))) => {
                    if let Ok(text) = std::str::from_utf8(&buffer[..len])
                        && let Some(found) = parse_discovery_answer(
                            psk,
                            Some(&nonce),
                            text,
                            source.ip(),
                            target.port(),
                        )
                    {
                        return Some(found);
                    }
                }
                Ok(Err(_)) => return None,
                Err(_) => break,
            }
        }
    }
}

/// Исход UDP-поиска хоста (R13.2): отказ привязки к обязательной сети
/// отличается от обычного «хост не ответил» и не приводит к запросу через
/// другой интерфейс.
enum UdpDiscoveryOutcome {
    Found(DiscoveredHost),
    NotFound,
    BindFailed,
}

/// Гость: UDP-поиск хоста с привязкой сокета к выбранной Wi-Fi-сети (NET-04).
async fn find_host_by_udp(
    platform: &dyn Platform,
    psk: &[u8; 32],
    target: SocketAddr,
    timeout: Duration,
) -> UdpDiscoveryOutcome {
    let Ok(std_socket) = std::net::UdpSocket::bind(("0.0.0.0", 0)) else {
        return UdpDiscoveryOutcome::NotFound;
    };
    if std_socket.set_nonblocking(true).is_err() {
        return UdpDiscoveryOutcome::NotFound;
    }
    let Ok(socket) = UdpSocket::from_std(std_socket) else {
        return UdpDiscoveryOutcome::NotFound;
    };
    // R13.2: если сеть хоста обязательна, а привязка не удалась, не шлём
    // широковещательный запрос через другой интерфейс — поиск пропускается.
    if bind_socket_to_network(&socket, platform) == BindOutcome::Failed {
        return UdpDiscoveryOutcome::BindFailed;
    }
    let _ = socket.set_broadcast(true);
    match find_host_with_socket(socket, psk, target, timeout).await {
        Some(host) => UdpDiscoveryOutcome::Found(host),
        None => UdpDiscoveryOutcome::NotFound,
    }
}

/// Ошибки, которые означают отсутствие сети, а не отсутствие хоста: именно
/// они после нескольких подряд идут в `should_give_up` (как Kotlin
/// `ConnectionFailurePolicy` + `WifiRetryPolicy`). `ConnectionRefused` и
/// таймауты остаются обычными transient — хост может просто включиться позже.
fn is_network_unavailable(error: &ErrorKind) -> bool {
    matches!(
        error,
        ErrorKind::NetworkUnreachable | ErrorKind::NetworkDown | ErrorKind::NotConnected
    )
}

const HOST_ANCHOR_INTERVAL_MS: u64 = 250;
const POWER_SAVE_ANCHOR_INTERVAL_MS: u64 = 2000;
/// NET-07 (liveness). Сверено со старым Kotlin: там отдельный
/// `LivenessLoop` шлёт Ping каждые 5 с и рвёт соединение без Pong дольше
/// 18 с (`LivenessLoop.kt`), а синковый Ping для часов — 2 с / 30 с в экономии
/// (`SyncEngine.kt`, паритет сохранён в `PING_INTERVAL_MS`/`POWER_SAVE_PING_MS`
/// ядра). В Rust Ping/Pong совмещает обе роли, поэтому «5 с» сюда не переносится:
/// гость уже шлёт Ping каждые 2 с (30 с в экономии), а liveness считается по
/// любому входящему кадру (Pong, Anchor, чат), а не только по Pong. Отсюда
/// расхождение с Kotlin 18 с осознанное и задокументировано здесь:
/// обычный таймаут 15 с — полуоткрытое TCP замечается чуть быстрее 18 с
/// (~7 пропущенных циклов Ping по 2 с), а в экономии 75 с обязан пережить
/// хотя бы один 30-секундный цикл Ping/Pong с запасом, иначе здоровое
/// соединение рвалось бы на ровном месте. Уменьшать таймауты ниже этих
/// значений без отдельного liveness-Ping нельзя: начнутся ложные reconnect.
pub const NORMAL_LIVENESS_TIMEOUT: Duration = Duration::from_secs(15);
/// См. комментарий NET-07 у [`NORMAL_LIVENESS_TIMEOUT`].
pub const POWER_SAVE_LIVENESS_TIMEOUT: Duration = Duration::from_secs(75);

/// Таймаут гостя по его собственному режиму экономии: им же определяется
/// период его Ping (2 с / 30 с), поэтому пары «ping-период/таймаут» согласованы.
fn guest_liveness_timeout(power_saving: bool) -> Duration {
    if power_saving {
        POWER_SAVE_LIVENESS_TIMEOUT
    } else {
        NORMAL_LIVENESS_TIMEOUT
    }
}

/// Таймаут хоста (NET-07): всегда [`POWER_SAVE_LIVENESS_TIMEOUT`], а не по
/// собственной настройке экономии хоста. Период Ping гостя определяется
/// локальной настройкой гостя (2 с или 30 с), хост её не знает: применив
/// 15 с к power-save гостю, хост убивал бы здоровое соединение через 15 с
/// без единого Ping. Цена — полуоткрытый гость в обычном режиме замечается
/// хостом за 75 с вместо kotlin-овских 18 с; гость при этом свой таймаут
/// (15 с по своему режиму) отрабатывает сам и переподключается.
fn host_liveness_timeout() -> Duration {
    POWER_SAVE_LIVENESS_TIMEOUT
}

fn anchor_period(power_saving: bool) -> Duration {
    Duration::from_millis(if power_saving {
        POWER_SAVE_ANCHOR_INTERVAL_MS
    } else {
        HOST_ANCHOR_INTERVAL_MS
    })
}

/// Следующий срок по сетке, а не «сейчас + период»: иначе тик интервала,
/// пришедший на доли миллисекунды раньше срока, систематически переносит
/// отправку ещё на один период.
fn advance_deadline(previous: Option<Instant>, now: Instant, period: Duration) -> Instant {
    match previous {
        Some(deadline) if now <= deadline + period => deadline + period,
        _ => now + period,
    }
}

fn send_event(events: &mpsc::UnboundedSender<AppEvent>, event: AppEvent) {
    let _ = events.send(event);
}

fn send_status(events: &mpsc::UnboundedSender<AppEvent>, status: ConnectionStatus) {
    send_event(events, AppEvent::Status(status));
}

fn send_log(events: &mpsc::UnboundedSender<AppEvent>, level: LogLevel, message: &str) {
    send_event(
        events,
        AppEvent::Log {
            level,
            message: sanitize_diagnostic_message(message),
        },
    );
}

fn safe_io_error_code(error: &std::io::Error) -> &'static str {
    match error.kind() {
        ErrorKind::NotFound => "not_found",
        ErrorKind::PermissionDenied => "permission_denied",
        ErrorKind::ConnectionRefused => "connection_refused",
        ErrorKind::ConnectionReset => "connection_reset",
        ErrorKind::ConnectionAborted => "connection_aborted",
        ErrorKind::NotConnected => "not_connected",
        ErrorKind::AddrInUse => "address_in_use",
        ErrorKind::AddrNotAvailable => "address_unavailable",
        ErrorKind::TimedOut => "timed_out",
        ErrorKind::Interrupted => "interrupted",
        ErrorKind::UnexpectedEof => "unexpected_eof",
        ErrorKind::WouldBlock => "would_block",
        _ => "io_error",
    }
}

fn safe_core_error_code(error: &CoreError) -> &'static str {
    match error {
        CoreError::Io(error) => safe_io_error_code(error),
        CoreError::Storage(_) => "storage_error",
        CoreError::FrameTooLarge(_, _) => "frame_too_large",
        CoreError::MalformedFrame(_) => "malformed_frame",
        CoreError::Codec(_) => "serialization_error",
        CoreError::Crypto(_) => "crypto_error",
        CoreError::Invalid(_) => "invalid_input",
        CoreError::NotFound(_) => "not_found",
        CoreError::Protocol(_) => "protocol_error",
        CoreError::Closed(_) => "closed",
        CoreError::Timeout(_) => "timeout",
    }
}

fn safe_core_error_code_from_text(error: &str) -> &'static str {
    match error.split_once(':').map(|(kind, _)| kind.trim()) {
        Some("I/O") => "io_error",
        Some("storage") => "storage_error",
        Some("frame too large") => "frame_too_large",
        Some("malformed frame") => "malformed_frame",
        Some("serialization") => "serialization_error",
        Some("crypto") => "crypto_error",
        Some("invalid input") => "invalid_input",
        Some("protocol") => "protocol_error",
        Some("closed") => "closed",
        Some("timeout") => "timeout",
        _ => "other",
    }
}

/// Allowlist protocol error codes before they enter the diagnostic buffer.
/// A remote peer controls the original string and may put private data there.
fn safe_error_code(code: &str) -> &'static str {
    match code {
        "room_full" => "room_full",
        "invalid_payload" => "invalid_payload",
        "protocol_error" => "protocol_error",
        "unauthorized" => "unauthorized",
        _ => "other",
    }
}

fn safe_handshake_failure_code(reason: &str) -> &'static str {
    if reason.contains("таймаут рукопожатия") {
        "таймаут рукопожатия"
    } else if reason.contains("комната заполнена") {
        "комната заполнена"
    } else if reason.contains("неверный") || reason.contains("недопустим") {
        "некорректный запрос"
    } else {
        "ошибка рукопожатия"
    }
}

pub fn build_anchor_message(platform: &Arc<dyn Platform>) -> Message {
    anchor_message(platform)
}

fn anchor_message(platform: &Arc<dyn Platform>) -> Message {
    Message::Anchor {
        position_ms: platform.player_position_ms().clamp(0, MAX_POSITION_MS),
        host_time_nanos: now_nanos(),
        playing: platform.player_is_playing(),
    }
}

fn system_text(kind: &str, actor: &str) -> Option<String> {
    match kind {
        "join" => Some(format!("{actor} присоединился")),
        "leave" => Some(format!("{actor} вышел")),
        _ => None,
    }
}

fn system_message_id(kind: &str, actor: &str, at_millis: i64) -> String {
    format!("sys-{kind}-{at_millis}-{actor}")
}

fn local_system_message(
    events: &mpsc::UnboundedSender<AppEvent>,
    store: &Arc<Mutex<Store>>,
    room_id: &str,
    kind: &str,
    actor: &str,
    at_millis: i64,
) -> Option<ChatMessage> {
    let text = system_text(kind, actor)?;
    let mut message = ChatMessage::new_text(
        system_message_id(kind, actor, at_millis),
        room_id,
        text,
        at_millis,
        false,
    );
    message.is_system = true;
    message.status = MessageStatus::Sent;
    if let Ok(store) = store.lock() {
        let _ = store.upsert_message(&message);
    }
    send_event(
        events,
        AppEvent::MessageUpsert {
            message: message.clone(),
        },
    );
    Some(message)
}

/// История нарушений одного IP. Хранится вместе со слотами, чтобы решение
/// «пустить / banned» принималось под одной блокировкой.
#[derive(Clone, Copy, Debug)]
struct IpReputation {
    violations: u32,
    first_violation: Instant,
    banned_until: Option<Instant>,
}

#[derive(Default)]
struct PreAuthState {
    total: usize,
    by_ip: HashMap<IpAddr, usize>,
    reputation: HashMap<IpAddr, IpReputation>,
}

/// Результат проверки нового TCP-подключения до аутентификации.
enum Admission {
    Admitted(PreAuthSlot),
    /// IP временно забанен за повторяющиеся нарушения.
    Banned {
        remaining: Duration,
    },
    /// Обычный pre-auth лимит: слишком много одновременных попыток.
    Limited {
        total: usize,
        per_ip: usize,
    },
}

/// Лимит TCP-соединений до аутентификации (аналог старого `PreAuthLimiter`).
///
/// Слот занимается при `accept` и возвращается, как только рукопожатие
/// завершилось — успехом, ошибкой или таймаутом. Установленные гости
/// учитываются отдельно. Повторяющиеся отклонения с одного IP ведут к
/// временному бану с экспоненциальным TTL; записи с истёкшим TTL удаляются,
/// поэтому легальный гость с другого адреса никогда не страдает.
struct PreAuthLimiter {
    max_total: usize,
    max_per_ip: usize,
    state: Mutex<PreAuthState>,
}

impl PreAuthLimiter {
    fn new(max_total: usize, max_per_ip: usize) -> Self {
        Self {
            max_total,
            max_per_ip,
            state: Mutex::new(PreAuthState::default()),
        }
    }

    /// Занимает слот для `ip`; `None`, если исчерпан общий или IP-лимит,
    /// либо IP забанен. Используется юнит-тестами старого API.
    #[cfg(test)]
    fn try_acquire(self: &Arc<Self>, ip: IpAddr) -> Option<PreAuthSlot> {
        match self.admit_at(ip, Instant::now()) {
            Admission::Admitted(slot) => Some(slot),
            Admission::Banned { .. } | Admission::Limited { .. } => None,
        }
    }

    /// Полная проверка: бан, пре(auth)-лимит и учёт нарушений.
    fn admit(self: &Arc<Self>, ip: IpAddr) -> Admission {
        self.admit_at(ip, Instant::now())
    }

    /// Вариант с явным временем — детерминированные тесты TTL/бана.
    fn admit_at(self: &Arc<Self>, ip: IpAddr, now: Instant) -> Admission {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        Self::purge_expired(&mut state, now);
        if let Some(until) = state
            .reputation
            .get(&ip)
            .and_then(|entry| entry.banned_until)
            && until > now
        {
            return Admission::Banned {
                remaining: until.duration_since(now),
            };
        }
        let active_for_ip = state.by_ip.get(&ip).copied().unwrap_or(0);
        if state.total >= self.max_total || active_for_ip >= self.max_per_ip {
            // Нарушением считаем только превышение лимита этим IP. Общая
            // загруженность комнаты — не вина гостя: банить его нельзя.
            if active_for_ip >= self.max_per_ip
                && let Some(remaining) = Self::note_violation(&mut state, ip, now)
            {
                return Admission::Banned { remaining };
            }
            return Admission::Limited {
                total: state.total,
                per_ip: active_for_ip,
            };
        }
        state.total += 1;
        *state.by_ip.entry(ip).or_insert(0) += 1;
        Admission::Admitted(PreAuthSlot {
            limiter: Arc::clone(self),
            ip,
        })
    }

    /// Записывает нарушение и возвращает TTL нового бана, если порог достигнут.
    fn note_violation(state: &mut PreAuthState, ip: IpAddr, now: Instant) -> Option<Duration> {
        let entry = state.reputation.entry(ip).or_insert(IpReputation {
            violations: 0,
            first_violation: now,
            banned_until: None,
        });
        entry.violations = entry.violations.saturating_add(1);
        if entry.violations < IP_BAN_VIOLATION_THRESHOLD {
            return None;
        }
        let ttl = ban_ttl(entry.violations);
        entry.banned_until = Some(now + ttl);
        Some(ttl)
    }

    /// Удаляет записи, у которых истёк и бан, и окно учёта нарушений.
    fn purge_expired(state: &mut PreAuthState, now: Instant) -> usize {
        let before = state.reputation.len();
        state.reputation.retain(|_, entry| {
            entry.banned_until.is_some_and(|until| until > now)
                || now.saturating_duration_since(entry.first_violation) < IP_VIOLATION_WINDOW
        });
        before - state.reputation.len()
    }

    /// Возвращает слот. Повторный вызов для того же IP безопасен.
    fn release(&self, ip: IpAddr) {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let Some(active) = state.by_ip.get(&ip).copied() else {
            return;
        };
        if active <= 1 {
            state.by_ip.remove(&ip);
        } else {
            state.by_ip.insert(ip, active - 1);
        }
        state.total = state.total.saturating_sub(1);
    }

    #[cfg(test)]
    fn snapshot(&self, ip: IpAddr) -> (usize, usize) {
        let state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        (state.total, state.by_ip.get(&ip).copied().unwrap_or(0))
    }

    fn active_total(&self) -> usize {
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .total
    }

    /// Сколько нарушений зафиксировано за IP (для тестов и диагностики).
    #[cfg(test)]
    fn violations_at(&self, ip: IpAddr, now: Instant) -> u32 {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        Self::purge_expired(&mut state, now);
        state
            .reputation
            .get(&ip)
            .map(|entry| entry.violations)
            .unwrap_or(0)
    }

    #[cfg(test)]
    fn is_banned_at(&self, ip: IpAddr, now: Instant) -> bool {
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .reputation
            .get(&ip)
            .and_then(|entry| entry.banned_until)
            .is_some_and(|until| until > now)
    }

    /// Принудительная очистка истёкших записей (для тестов).
    #[cfg(test)]
    fn purge_expired_at(&self, now: Instant) -> usize {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        Self::purge_expired(&mut state, now)
    }
}

/// Экспоненциальный TTL: 10 с, 20 с, 40 с … с потолком 15 мин.
fn ban_ttl(violations: u32) -> Duration {
    let exponent = violations
        .saturating_sub(IP_BAN_VIOLATION_THRESHOLD)
        .min(16);
    IP_BAN_BASE_TTL
        .saturating_mul(1u32 << exponent)
        .min(IP_BAN_MAX_TTL)
}

/// Занятый pre-auth слот. Освобождается при `Drop`, в том числе при
/// принудительной отмене фоновой задачи (`JoinSet::abort_all`).
struct PreAuthSlot {
    limiter: Arc<PreAuthLimiter>,
    ip: IpAddr,
}

impl Drop for PreAuthSlot {
    fn drop(&mut self) {
        self.limiter.release(self.ip);
    }
}

/// Один подключённый гость в реестре хоста.
struct HostPeer {
    id: String,
    name: String,
    ready: bool,
    /// Hello с проверенным ключом подписи — используется для объявления
    /// этого гостя остальным и для обучения ключам новичка.
    hello: Message,
    tx: Outbox,
    /// R11.2: сигнал закрытия соединения зависшего получателя (очередь полна).
    kick: watch::Sender<bool>,
}

struct HostPeersState {
    peers: HashMap<String, HostPeer>,
    /// id уже разосланных кадров: не допускаем дублирования при ретрансляции.
    relay_seen: BoundedDedupSet,
    /// Версия голоса (message_id, emoji, sender_id). Подписи реакций
    /// детерминированы, поэтому после «снял → добавил» тот же кадр иначе
    /// считался бы дублем и не доходил бы до остальных гостей.
    reaction_versions: HashMap<(String, String, String), u64>,
}

/// Реестр одновременно подключённых гостей. Не привязан к одному TCP-каналу:
/// уход любого гостя не завершает комнату и не рвёт соединения остальных.
#[derive(Clone)]
struct HostPeers {
    host_name: String,
    state: Arc<Mutex<HostPeersState>>,
    /// Канал сообщений от UI. Активен, пока в комнате есть хотя бы один гость.
    outgoing: Arc<RwLock<Option<Outbox>>>,
    broadcast_tx: Outbox,
    stopped: Arc<AtomicBool>,
    events: mpsc::UnboundedSender<AppEvent>,
}

impl HostPeers {
    fn new(
        host_name: String,
        outgoing: Arc<RwLock<Option<Outbox>>>,
        broadcast_tx: Outbox,
        stopped: Arc<AtomicBool>,
        events: mpsc::UnboundedSender<AppEvent>,
    ) -> Self {
        Self {
            host_name,
            state: Arc::new(Mutex::new(HostPeersState {
                peers: HashMap::new(),
                relay_seen: BoundedDedupSet::new(4096),
                reaction_versions: HashMap::new(),
            })),
            outgoing,
            broadcast_tx,
            stopped,
            events,
        }
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, HostPeersState> {
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Регистрирует гостя. `false` — комната заполнена или такой id уже есть.
    fn register(
        &self,
        guest: &GuestInfo,
        tx: Outbox,
        kick: watch::Sender<bool>,
        ready: bool,
    ) -> bool {
        let mut state = self.lock();
        if state.peers.len() >= MAX_CONCURRENT_SESSIONS || state.peers.contains_key(&guest.id) {
            return false;
        }
        state.peers.insert(
            guest.id.clone(),
            HostPeer {
                id: guest.id.clone(),
                name: guest.name.clone(),
                ready,
                hello: guest.hello.clone(),
                tx,
                kick,
            },
        );
        if state.peers.len() == 1 && !self.stopped.load(Ordering::SeqCst) {
            *self
                .outgoing
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(self.broadcast_tx.clone());
        }
        true
    }

    fn unregister(&self, id: &str) -> Option<HostPeer> {
        let removed = self.lock().peers.remove(id);
        if removed.is_some() && self.is_empty() {
            *self
                .outgoing
                .write()
                .unwrap_or_else(|poisoned| poisoned.into_inner()) = None;
        }
        removed
    }

    fn set_ready(&self, id: &str, ready: bool) -> bool {
        let mut state = self.lock();
        let Some(peer) = state.peers.get_mut(id) else {
            return false;
        };
        peer.ready = ready;
        true
    }

    fn len(&self) -> usize {
        self.lock().peers.len()
    }

    fn is_empty(&self) -> bool {
        self.len() == 0
    }

    fn participants(&self) -> Vec<Participant> {
        let state = self.lock();
        let mut participants = Vec::with_capacity(state.peers.len() + 1);
        participants.push(Participant {
            id: HOST_ID.to_string(),
            name: self.host_name.clone(),
            is_host: true,
            ready: true,
        });
        for peer in state.peers.values() {
            participants.push(Participant {
                id: peer.id.clone(),
                name: peer.name.clone(),
                is_host: false,
                ready: peer.ready,
            });
        }
        participants
    }

    /// Сообщает новичку ключи подписи всех уже подключённых гостей.
    fn announce_existing_to(&self, tx: &Outbox, newcomer: &str) {
        let state = self.lock();
        for (id, peer) in &state.peers {
            if id != newcomer {
                let _ = tx.try_send_reliable(peer.hello.clone());
            }
        }
    }

    /// R11.2: снимает зависших/закрытых получателей из реестра, будит их
    /// соединения и рассылает оставшимся актуальный состав. Вызывается вне
    /// блокировки `state`.
    fn drop_stuck(&self, stuck: &[String]) {
        if stuck.is_empty() {
            return;
        }
        let mut removed = 0usize;
        {
            let mut state = self.lock();
            for id in stuck {
                if let Some(peer) = state.peers.remove(id) {
                    let _ = peer.kick.send(true);
                    removed += 1;
                }
            }
            if state.peers.is_empty() {
                *self
                    .outgoing
                    .write()
                    .unwrap_or_else(|poisoned| poisoned.into_inner()) = None;
            }
        }
        if removed == 0 {
            return;
        }
        send_log(
            &self.events,
            LogLevel::Warn,
            &format!("хост: отключено зависших получателей (очередь переполнена): {removed}"),
        );
        let participants = self.participants();
        self.broadcast(
            Message::Participants {
                participants: participants.clone(),
            },
            None,
        );
        send_event(&self.events, AppEvent::Participants(participants));
    }

    /// Рассылает актуальный состав всем подключённым и локальному UI.
    fn publish_participants(&self, events: &mpsc::UnboundedSender<AppEvent>) {
        let participants = self.participants();
        self.broadcast(
            Message::Participants {
                participants: participants.clone(),
            },
            None,
        );
        send_event(events, AppEvent::Participants(participants));
    }

    /// Рассылка всем, кроме `except` (обычно — отправителю кадра).
    fn broadcast(&self, message: Message, except: Option<&str>) {
        let mut stuck = Vec::new();
        {
            let state = self.lock();
            for (id, peer) in &state.peers {
                if except == Some(id.as_str()) {
                    continue;
                }
                if !peer.tx.send(message.clone()) {
                    stuck.push(id.clone());
                }
            }
        }
        self.drop_stuck(&stuck);
    }

    /// Ретранслирует кадр от одного гостя остальным. Отправитель его не
    /// получает — поэтому петля ретрансляции невозможна. Повторные кадры с
    /// тем же id отсекаются общим для комнаты дедупом.
    fn relay(&self, message: &Message, from: &str) {
        if !is_relayable(message) {
            return;
        }
        let mut state = self.lock();
        let reaction = match message {
            Message::Reaction {
                message_id,
                emoji,
                sender_id,
                ..
            }
            | Message::ReactionRemove {
                message_id,
                emoji,
                sender_id,
                ..
            } => Some((
                message_id.clone(),
                emoji.clone(),
                sender_id.clone().unwrap_or_default(),
                matches!(message, Message::ReactionRemove { .. }),
            )),
            _ => None,
        };
        let key = if let Some((id, emoji, sender, removing)) = &reaction {
            let version = state
                .reaction_versions
                .get(&(id.clone(), emoji.clone(), sender.clone()))
                .copied()
                .unwrap_or(0);
            Some(format!(
                "reaction:{}:{id}:{emoji}:{sender}:{version}",
                if *removing { "remove" } else { "add" }
            ))
        } else {
            relay_key(message)
        };
        if let Some(key) = key
            && !state.relay_seen.insert(&key)
        {
            return;
        }
        let mut stuck = Vec::new();
        for (id, peer) in &state.peers {
            if id == from {
                continue;
            }
            if !peer.tx.send(message.clone()) {
                stuck.push(id.clone());
            }
        }
        // Снятие голоса открывает новую версию: последующее добавление
        // того же эмодзи должно быть разослано заново.
        if let Some((id, emoji, sender, true)) = reaction {
            let entry = state
                .reaction_versions
                .entry((id, emoji, sender))
                .or_insert(0);
            *entry = entry.saturating_add(1);
        }
        drop(state);
        self.drop_stuck(&stuck);
    }
}

/// Кадры, которые хост пересылает от одного гостя остальным. `Ping`/`Pong`,
/// `Welcome`, `Anchor` и `Participants` остаются под контролем хоста.
/// `MediaUpdate` не ретранслируется принципиально: источник фильма — только
/// хост, иначе любой гость мог бы подменить «фильм хоста» у остальных.
fn is_relayable(message: &Message) -> bool {
    matches!(
        message,
        Message::Chat { .. }
            | Message::ChatImageChunk { .. }
            | Message::ChatAck { .. }
            | Message::ChatEdit { .. }
            | Message::ChatDelete { .. }
            | Message::Reaction { .. }
            | Message::ReactionRemove { .. }
            | Message::Typing { .. }
            | Message::PlaybackCommand { .. }
    )
}

/// Ключ дедупа ретрансляции. У кадров без id (Typing, MediaUpdate, команды)
/// они передаются каждый раз: это события, а не сообщения с историей.
fn relay_key(message: &Message) -> Option<String> {
    // В ключ входит подпись: повторная правка того же сообщения с новым
    // текстом — легитимное событие, а точный повтор кадра отсекается.
    match message {
        Message::Chat { id, signature, .. } => Some(format!("chat:{id}:{signature:?}")),
        Message::ChatImageChunk {
            message_id,
            index,
            signature,
            ..
        } => Some(format!("chunk:{message_id}:{index}:{signature:?}")),
        Message::ChatAck {
            ids,
            sender_id,
            read,
            signature,
            ..
        } => Some(format!(
            "ack:{}:{}:{}:{signature:?}",
            sender_id.as_deref().unwrap_or(""),
            read,
            ids.join(",")
        )),
        Message::ChatEdit { id, signature, .. } => Some(format!("edit:{id}:{signature:?}")),
        Message::ChatDelete { id, signature, .. } => Some(format!("delete:{id}:{signature:?}")),
        // Реакции дедуплицируются в `HostPeers::relay` с учётом версии голоса:
        // подпись детерминирована, а «снял → добавил» — новое событие.
        Message::Reaction { .. } | Message::ReactionRemove { .. } => None,
        _ => None,
    }
}

struct GuestInfo {
    id: String,
    name: String,
    key: Vec<u8>,
    /// Исходный Hello: хост пересылает его остальным гостям, чтобы они
    /// узнали ключ подписи нового участника (протокол v1 менять не нужно).
    hello: Message,
}

struct HostInfo {
    name: String,
    key: Vec<u8>,
    media: Option<MediaInfo>,
}

/// Успешно прошедший первую фазу (рукопожатие + Hello) кандидат.
struct PreAuthCandidate {
    stream: SecureStream<TcpStream>,
    guest: GuestInfo,
}

type PreAuthResult = std::result::Result<PreAuthCandidate, String>;

/// Первая фаза подключения: только TCP-рукопожатие и приём/проверка Hello.
///
/// Никакого approval и Welcome здесь нет: задача должна завершиться за
/// секунды, а главный цикл сам отменит остальные попытки и покажет запрос
/// пользователю. Слот лимитера живёт в задаче и возвращается при её
/// завершении или отмене.
async fn preauth_host_peer(psk: [u8; 32], stream: TcpStream) -> PreAuthResult {
    let mut secure = timeout(
        HOST_PREAUTH_HANDSHAKE_TIMEOUT,
        SecureStream::accept_host(stream, &psk),
    )
    .await
    .map_err(|_| "таймаут рукопожатия".to_string())?
    .map_err(|error| error.to_string())?;

    let hello = timeout(HOST_PREAUTH_HELLO_TIMEOUT, secure.recv_message())
        .await
        .map_err(|_| "таймаут Hello".to_string())?
        .map_err(|error| error.to_string())?
        .ok_or_else(|| "гость закрыл соединение до Hello".to_string())?;

    // Привязка к текущему ECDH-сеансу: перехваченный Hello из другой сессии
    // с тем же PSK больше не проходит (SEC-01-1).
    let binding = secure.binding();
    match validate_guest_hello(hello, Some(&binding)) {
        Ok(guest) => Ok(PreAuthCandidate {
            stream: secure,
            guest,
        }),
        Err(reason) => {
            let _ = timeout(
                Duration::from_secs(2),
                secure.send_message(&Message::Error {
                    code: "invalid_hello".into(),
                    detail: Some(reason.clone()),
                }),
            )
            .await;
            Err(reason)
        }
    }
}

/// Отменяет все незавершённые pre-auth попытки и ждёт их фактического
/// завершения. После возврата сокеты закрыты, а слоты лимитера возвращены.
async fn cancel_preauth_attempts(preauth: &mut JoinSet<PreAuthResult>) {
    preauth.abort_all();
    while preauth.join_next().await.is_some() {}
}

/// Комната заполнена: вежливо сообщаем кандидату и закрываем его сокет, не
/// не показывая пользователю лишний запрос на подтверждение.
async fn reject_full_candidate(cfg: &HostConfig, candidate: PreAuthCandidate) {
    let PreAuthCandidate {
        mut stream,
        guest: _,
    } = candidate;
    send_log(
        &cfg.events,
        LogLevel::Warn,
        &format!(
            "хост: отклонено лишнее подключение ({MAX_CONCURRENT_SESSIONS} гостей уже в комнате)"
        ),
    );
    let _ = timeout(
        Duration::from_secs(2),
        stream.send_message(&Message::Error {
            code: "room_full".into(),
            detail: Some(format!(
                "комната заполнена ({MAX_CONCURRENT_SESSIONS} гостей)"
            )),
        }),
    )
    .await;
}

enum HostApproval {
    Approved(Box<PreAuthCandidate>),
    Rejected(String),
    Shutdown,
}

/// Вторая фаза подключения: запрос подтверждения у пользователя и только
/// затем отправка Welcome. Выполняется в главном цикле хоста, поэтому
/// параллельных approval не бывает.
async fn await_host_approval(
    cfg: &HostConfig,
    candidate: PreAuthCandidate,
    media: Option<MediaInfo>,
    approval: &Arc<Mutex<Option<oneshot::Sender<bool>>>>,
    shutdown_rx: &mut watch::Receiver<bool>,
) -> HostApproval {
    let PreAuthCandidate { mut stream, guest } = candidate;
    if *shutdown_rx.borrow() {
        return HostApproval::Shutdown;
    }

    let (approval_tx, approval_rx) = oneshot::channel();
    *approval
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(approval_tx);
    send_event(
        &cfg.events,
        AppEvent::JoinRequest {
            id: guest.id.clone(),
            name: guest.name.clone(),
            room_id: cfg.room_id.clone(),
            key: guest.key.clone(),
        },
    );

    enum Decision {
        Approved,
        Denied,
        Shutdown,
    }

    // Ждём решение пользователя. Одновременно следим за гостем и остановкой
    // хоста: если гость закрыл соединение, что-то прислал до Welcome или
    // комнату закрыли, ждать подтверждения больше не нужно.
    let decision = tokio::select! {
        biased;
        changed = shutdown_rx.changed() => {
            if changed.is_err() || *shutdown_rx.borrow() {
                Decision::Shutdown
            } else {
                Decision::Denied
            }
        }
        decision = approval_rx => {
            if decision.unwrap_or(false) {
                Decision::Approved
            } else {
                Decision::Denied
            }
        }
        _ = stream.recv_message() => Decision::Denied,
        _ = tokio::time::sleep(HOST_APPROVAL_TIMEOUT) => Decision::Denied,
    };
    *approval
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner()) = None;
    send_event(
        &cfg.events,
        AppEvent::JoinRequestClosed {
            room_id: cfg.room_id.clone(),
        },
    );

    match decision {
        Decision::Shutdown => HostApproval::Shutdown,
        Decision::Denied => {
            let _ = timeout(
                Duration::from_secs(2),
                stream.send_message(&Message::Error {
                    code: "join_denied".into(),
                    detail: Some("Хост отклонил подключение или не подтвердил его вовремя".into()),
                }),
            )
            .await;
            HostApproval::Rejected("хост не подтвердил подключение гостя".into())
        }
        Decision::Approved => {
            if *shutdown_rx.borrow() {
                return HostApproval::Shutdown;
            }
            match timeout(
                Duration::from_secs(5),
                stream.send_message(&Message::Welcome {
                    protocol_version: PROTOCOL_VERSION,
                    device_name: cfg.device_name.clone(),
                    media,
                    signing_key: Some(Bytes(cfg.identity.public_key())),
                }),
            )
            .await
            {
                Ok(Ok(())) => HostApproval::Approved(Box::new(PreAuthCandidate { stream, guest })),
                Ok(Err(error)) => HostApproval::Rejected(error.to_string()),
                Err(_) => HostApproval::Rejected("таймаут отправки Welcome".into()),
            }
        }
    }
}

/// `binding = Some(...)` — проверка для нового подключения (обязательный proof
/// текущей сессии); `None` — проверка объявления уже подключённого гостя,
/// пересланного хостом (его сессионный binding нам неизвестен).
fn validate_guest_hello(
    hello: Message,
    binding: Option<&[u8; 32]>,
) -> std::result::Result<GuestInfo, String> {
    let hello_wire = hello.clone();
    let Message::Hello {
        protocol_version,
        role,
        device_name,
        device_id,
        auth_token: _,
        media: _,
        signing_key,
        key_proof,
        binding_proof,
    } = hello
    else {
        return Err(format!("ожидался Hello, получено {}", hello.kind()));
    };
    if protocol_version != PROTOCOL_VERSION {
        return Err(format!(
            "неподдерживаемая версия протокола: {protocol_version}"
        ));
    }
    if role != Role::Guest {
        return Err("Hello с ролью хоста отклонён".into());
    }
    let display_name = device_name.trim().to_string();
    if display_name.is_empty() || display_name.chars().count() > 32 {
        return Err("некорректное имя устройства".into());
    }
    let id = device_id
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty() && value.len() <= 64)
        .ok_or_else(|| "некорректный идентификатор устройства".to_string())?;
    let key = signing_key
        .map(|bytes| bytes.0)
        .ok_or_else(|| "гость не прислал ключ подписи".to_string())?;
    if !validate_public_key(&key) {
        return Err("некорректный ключ подписи гостя".into());
    }
    let proof = key_proof
        .map(|bytes| bytes.0)
        .ok_or_else(|| "гость не прислал доказательство ключа".to_string())?;
    let payload = signing::hello_proof_payload(
        PROTOCOL_VERSION,
        Role::Guest.as_str(),
        &device_name,
        Some(&id),
        &key,
    );
    if !verify_signature(&key, &payload, &proof) {
        return Err("доказательство ключа гостя не сошлось".into());
    }
    if let Some(binding) = binding {
        let Some(bound_proof) = binding_proof.map(|bytes| bytes.0) else {
            return Err("Hello без привязки к сессии отклонён".into());
        };
        let bound_payload = signing::hello_proof_payload_with_binding(
            PROTOCOL_VERSION,
            Role::Guest.as_str(),
            &device_name,
            Some(&id),
            &key,
            binding,
        );
        if !verify_signature(&key, &bound_payload, &bound_proof) {
            return Err("Hello привязан к другой сессии (возможен replay)".into());
        }
    }
    Ok(GuestInfo {
        id,
        name: display_name,
        key,
        hello: hello_wire,
    })
}

/// Ошибка попытки подключения гостя. Классификация повторяет Kotlin
/// `ConnectionFailurePolicy`: transient повторяем всегда, fatal — никогда,
/// а устойчивая недоступность сети прекращает автоповтор с ошибкой в UI.
enum ConnectFailure {
    /// Временная (хост не найден, таймаут, хост перезапускается) — пробуем снова.
    Transient(String),
    /// Сеть недоступна — пока transient, но несколько подряд = отказ.
    NetworkUnavailable(String),
    /// Принципиальная (чужой ключ хоста, неверный PSK, несовместимый протокол) —
    /// автоповторы не помогут, нужно показать ошибку пользователю.
    Fatal(String),
}

impl ConnectFailure {
    fn transient(message: impl Into<String>) -> Self {
        Self::Transient(message.into())
    }

    fn network_unavailable(message: impl Into<String>) -> Self {
        Self::NetworkUnavailable(message.into())
    }

    fn fatal(message: impl Into<String>) -> Self {
        Self::Fatal(message.into())
    }

    fn message(&self) -> &str {
        match self {
            Self::Transient(message) | Self::NetworkUnavailable(message) | Self::Fatal(message) => {
                message
            }
        }
    }

    fn is_fatal(&self) -> bool {
        matches!(self, Self::Fatal(_))
    }

    fn is_transient(&self) -> bool {
        !self.is_fatal()
    }

    /// Порог из `WifiRetryPolicy.shouldGiveUp`: только для сетевых ошибок.
    fn should_give_up(&self, consecutive: u32) -> bool {
        matches!(self, Self::NetworkUnavailable(_)) && consecutive >= MAX_CONSECUTIVE_UNAVAILABLE
    }
}

/// Ошибка рукопожатия считается принципиальной только при подтверждённой
/// криптографической проблеме (неверный PSK/подмена/несовместимый формат).
/// Обрыв сокета, неполный кадр или таймаут — временный сбой, его нужно
/// повторять: хост мог просто перезапускаться.
fn handshake_failure(error: CoreError) -> ConnectFailure {
    if matches!(error, CoreError::Crypto(_) | CoreError::Protocol(_)) {
        ConnectFailure::fatal(format!(
            "рукопожатие не удалось (проверьте код комнаты): {error}"
        ))
    } else {
        ConnectFailure::transient(format!("рукопожатие прервано: {error}"))
    }
}

/// Привязывает сокет (tokio TcpSocket/UdpSocket) к выбранной Wi-Fi-сети.
/// Исход различает отсутствие выбранной сети, успешную привязку и отказ
/// (R13.2): при обязательной сети отказ нельзя игнорировать.
#[cfg(unix)]
fn bind_socket_to_network<T: std::os::fd::AsRawFd>(
    socket: &T,
    platform: &dyn Platform,
) -> BindOutcome {
    platform.bind_socket_to_wifi(socket.as_raw_fd())
}

#[cfg(not(unix))]
fn bind_socket_to_network<T>(_socket: &T, platform: &dyn Platform) -> BindOutcome {
    // На не-Unix у сокета нет fd, а штатная десктопная платформа возвращает
    // NotRequired. Вызов оставлен для тестовых платформ, моделирующих отказ
    // обязательной привязки на любой ОС.
    platform.bind_socket_to_wifi(-1)
}

/// Гость: TCP-подключение к хосту с привязкой сокета к выбранной Wi-Fi-сети
/// (NET-04). Имя хоста резолвится, адреса пробуются по очереди в пределах
/// общего таймаута 6 с.
async fn connect_tcp(
    platform: &dyn Platform,
    host: &str,
    port: u16,
) -> std::result::Result<TcpStream, ConnectFailure> {
    timeout(Duration::from_secs(6), async {
        let addresses = lookup_host((host, port)).await.map_err(|error| {
            ConnectFailure::transient(format!("не удалось разрешить адрес {host}:{port}: {error}"))
        })?;
        let mut last_error: Option<std::io::Error> = None;
        for address in addresses {
            let socket = match address {
                SocketAddr::V4(_) => TcpSocket::new_v4(),
                SocketAddr::V6(_) => TcpSocket::new_v6(),
            }
            .map_err(|error| {
                ConnectFailure::transient(format!("не удалось создать TCP-сокет: {error}"))
            })?;
            // R13.2: при выбранной (обязательной) Wi-Fi сети отказ привязки
            // запрещает пробовать обычный маршрут через другой интерфейс.
            if bind_socket_to_network(&socket, platform) == BindOutcome::Failed {
                return Err(ConnectFailure::transient(format!(
                    "не удалось привязать сокет к выбранной Wi-Fi сети для {host}:{port}"
                )));
            }
            match socket.connect(address).await {
                Ok(stream) => return Ok(stream),
                Err(error) => last_error = Some(error),
            }
        }
        let error = last_error.unwrap_or_else(|| {
            std::io::Error::new(ErrorKind::InvalidInput, "хост не вернул адресов")
        });
        let message = format!("не удалось подключиться к {host}:{port}: {error}");
        if is_network_unavailable(&error.kind()) {
            Err(ConnectFailure::network_unavailable(message))
        } else {
            Err(ConnectFailure::transient(message))
        }
    })
    .await
    .map_err(|_| ConnectFailure::transient(format!("таймаут подключения к {host}:{port}")))?
}

/// Гость: TCP, рукопожатие, Hello/Welcome и проверка ключа хоста.
async fn guest_connect_once(
    cfg: &GuestConfig,
    host_address: &str,
    host_port: u16,
) -> std::result::Result<(SecureStream<TcpStream>, HostInfo), ConnectFailure> {
    let stream = connect_tcp(cfg.platform.as_ref(), host_address, host_port).await?;
    let _ = stream.set_nodelay(true);

    let mut secure = timeout(
        Duration::from_secs(10),
        SecureStream::connect_guest(stream, &cfg.psk),
    )
    .await
    .map_err(|_| ConnectFailure::transient("таймаут рукопожатия"))?
    .map_err(handshake_failure)?;

    let device_name: String = cfg.device_name.trim().chars().take(32).collect();
    let device_name = if device_name.is_empty() {
        "Гость".to_string()
    } else {
        device_name
    };
    let public_key = cfg.identity.public_key();
    let payload = signing::hello_proof_payload(
        PROTOCOL_VERSION,
        Role::Guest.as_str(),
        &device_name,
        Some(&cfg.device_id),
        &public_key,
    );
    let proof = signing::sign(&*cfg.identity, &payload)
        .map_err(|error| ConnectFailure::fatal(error.to_string()))?;
    let bound_payload = signing::hello_proof_payload_with_binding(
        PROTOCOL_VERSION,
        Role::Guest.as_str(),
        &device_name,
        Some(&cfg.device_id),
        &public_key,
        &secure.binding(),
    );
    let bound_proof = signing::sign(&*cfg.identity, &bound_payload)
        .map_err(|error| ConnectFailure::fatal(error.to_string()))?;
    let hello = Message::Hello {
        protocol_version: PROTOCOL_VERSION,
        role: Role::Guest,
        device_name: device_name.clone(),
        device_id: Some(cfg.device_id.clone()),
        auth_token: None,
        media: None,
        signing_key: Some(Bytes(public_key)),
        key_proof: Some(proof),
        binding_proof: Some(bound_proof),
    };
    timeout(Duration::from_secs(5), secure.send_message(&hello))
        .await
        .map_err(|_| ConnectFailure::transient("таймаут отправки Hello"))?
        .map_err(|error| ConnectFailure::transient(error.to_string()))?;

    send_status(&cfg.events, ConnectionStatus::AwaitingApproval);
    let response = timeout(GUEST_APPROVAL_TIMEOUT, secure.recv_message())
        .await
        .map_err(|_| ConnectFailure::transient("таймаут ожидания подтверждения хоста"))?
        .map_err(|error| ConnectFailure::transient(error.to_string()))?
        .ok_or_else(|| ConnectFailure::transient("хост закрыл соединение до приветствия"))?;

    match response {
        Message::Welcome {
            protocol_version,
            device_name,
            media,
            signing_key,
        } => {
            if protocol_version != PROTOCOL_VERSION {
                return Err(ConnectFailure::fatal(format!(
                    "неподдерживаемая версия протокола хоста: {protocol_version}"
                )));
            }
            let key = signing_key
                .map(|bytes| bytes.0)
                .ok_or_else(|| ConnectFailure::fatal("хост не прислал ключ подписи"))?;
            if !validate_public_key(&key) {
                return Err(ConnectFailure::fatal("некорректный ключ подписи хоста"));
            }
            if let Some(pinned) = &cfg.pinned_host_key
                && pinned.as_slice() != key.as_slice()
            {
                return Err(ConnectFailure::fatal(
                    "ключ хоста не совпадает с ключом из QR-кода",
                ));
            }
            Ok((
                secure,
                HostInfo {
                    name: device_name,
                    key,
                    media,
                },
            ))
        }
        Message::Error { code, detail } => Err(ConnectFailure::fatal(format!(
            "хост отклонил подключение: {code}{}",
            detail
                .map(|value| format!(" ({value})"))
                .unwrap_or_default()
        ))),
        other => Err(ConnectFailure::fatal(format!(
            "неожиданное сообщение от хоста: {}",
            other.kind()
        ))),
    }
}

fn apply_playback_command(platform: &Arc<dyn Platform>, action: PlaybackAction, position_ms: i64) {
    match action {
        PlaybackAction::Play => {
            let current = platform.player_position_ms();
            if (current - position_ms).abs() > 1500 {
                platform.player_seek(position_ms);
            }
            platform.player_play();
        }
        PlaybackAction::Pause => platform.player_pause(),
        PlaybackAction::Seek => platform.player_seek(position_ms),
    }
}

/// Одно гостевое соединение хоста. Реестр `peers` общий для всех гостей:
/// ретрансляция идёт мимо отправителя, а уход этого гостя не затрагивает
/// остальные соединения и сам listener.
async fn run_host_peer(
    cfg: HostConfig,
    stream: SecureStream<TcpStream>,
    guest: GuestInfo,
    peers: HostPeers,
    media: Arc<Mutex<Option<MediaInfo>>>,
    mut shutdown_rx: watch::Receiver<bool>,
    reaction_authors: ReactionAuthors,
) {
    let guest_id = guest.id.clone();
    let guest_name = guest.name.clone();
    let (mut writer, mut reader) = stream.split();
    let (out_tx, mut out_rx) = Outbox::channel(OUTBOX_RELIABLE_CAPACITY);

    let writer_events = cfg.events.clone();
    let mut writer_task = tokio::spawn(async move {
        while let Some(message) = out_rx.recv().await {
            if let Err(error) = writer.send_message(&message).await {
                send_log(
                    &writer_events,
                    LogLevel::Warn,
                    &format!("сеть: ошибка отправки ({})", safe_core_error_code(&error)),
                );
                break;
            }
        }
    });

    let (in_tx, mut in_rx) =
        mpsc::channel::<std::result::Result<Option<Message>, String>>(INBOUND_QUEUE_CAPACITY);
    let reader_task = tokio::spawn(async move {
        loop {
            let result = reader.recv_message().await;
            let terminal = !matches!(&result, Ok(Some(_)));
            let mapped = result.map_err(|error| error.to_string());
            if in_tx.send(mapped).await.is_err() || terminal {
                break;
            }
        }
    });

    let (kick_tx, mut kick_rx) = watch::channel(false);
    if !peers.register(&guest, out_tx.clone(), kick_tx, true) {
        let _ = out_tx.try_send_reliable(Message::Error {
            code: "room_full".into(),
            detail: Some(format!(
                "комната заполнена ({MAX_CONCURRENT_SESSIONS} гостей)"
            )),
        });
        drop(out_tx);
        writer_task.abort();
        reader_task.abort();
        return;
    }

    send_status(&cfg.events, ConnectionStatus::Connected);
    send_event(
        &cfg.events,
        AppEvent::PeerJoined {
            id: guest_id.clone(),
            name: guest_name.clone(),
            room_id: cfg.room_id.clone(),
            host_key: None,
            host_address: None,
            host_port: None,
        },
    );
    send_log(&cfg.events, LogLevel::Info, "хост: гость подключён");

    // Ключи подписи участников распространяются через уже проверенные
    // Hello: новичок узнаёт о старых гостях, старые — о новичке. Так подписи
    // ретранслируемых сообщений проверяются без изменений семантики v1.
    peers.announce_existing_to(&out_tx, &guest_id);
    peers.broadcast(guest.hello.clone(), Some(&guest_id));
    peers.publish_participants(&cfg.events);

    let join_at = crate::events::now_millis();
    // Присоединившийся уже создаёт у себя системное сообщение о входе.
    peers.broadcast(
        Message::System {
            kind: "join".into(),
            actor_name: Some(guest_name.clone()),
            at_millis: join_at,
        },
        Some(&guest_id),
    );
    let _ = local_system_message(
        &cfg.events,
        &cfg.store,
        &cfg.room_id,
        "join",
        &guest_name,
        join_at,
    );

    let initial_media = media.lock().unwrap_or_else(|p| p.into_inner()).is_some();
    if initial_media {
        let _ = out_tx.send(anchor_message(&cfg.platform));
    }

    let mut recv = ChatReceiver::new(
        cfg.room_id.clone(),
        HOST_ID.to_string(),
        cfg.device_name.clone(),
        cfg.identity.clone(),
        guest_id.clone(),
        guest_name.clone(),
        guest.key.clone(),
        cfg.store.clone(),
        cfg.events.clone(),
        reaction_authors,
    );

    let mut tick = interval(Duration::from_millis(250));
    tick.set_missed_tick_behavior(MissedTickBehavior::Skip);
    let initial_power_saving = cfg
        .settings
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .power_saving;
    let mut next_anchor =
        initial_media.then(|| Instant::now() + anchor_period(initial_power_saving));
    let mut last_inbound = Instant::now();

    loop {
        if *shutdown_rx.borrow() {
            break;
        }
        tokio::select! {
            biased;
            _ = shutdown_rx.changed() => {
                if *shutdown_rx.borrow() {
                    break;
                }
            }
            _ = kick_rx.changed() => {
                if *kick_rx.borrow() {
                    send_log(
                        &cfg.events,
                        LogLevel::Warn,
                        "хост: гость не читает очередь — соединение закрыто",
                    );
                    break;
                }
            }
            _ = &mut writer_task => break,
            incoming = in_rx.recv() => {
                match incoming {
                    Some(Ok(Some(message))) => {
                        last_inbound = Instant::now();
                        // Ретранслируем исходный кадр только после того, как
                        // хост проверил его подпись: иначе поддельный кадр
                        // отравил бы общий дедуп и заглушил легальный.
                        let wire = message.clone();
                        let (keep, relay) = handle_host_message(
                            message,
                            &mut recv,
                            &out_tx,
                            &cfg,
                            &peers,
                            &guest_id,
                        );
                        if relay {
                            peers.relay(&wire, &guest_id);
                        }
                        if !keep {
                            break;
                        }
                    }
                    Some(Ok(None)) => {
                        send_log(&cfg.events, LogLevel::Info, "хост: гость закрыл соединение");
                        break;
                    }
                    Some(Err(_error)) => {
                        send_log(&cfg.events, LogLevel::Warn, "хост: соединение прервано");
                        break;
                    }
                    None => break,
                }
            }
            _ = tick.tick() => {
                // NET-07: таймаут хоста не зависит от его собственной экономии
                // (см. host_liveness_timeout).
                if last_inbound.elapsed() > host_liveness_timeout() {
                    send_log(
                        &cfg.events,
                        LogLevel::Warn,
                        "хост: гость не отвечает — закрываем соединение",
                    );
                    break;
                }
                let power_saving = cfg
                    .settings
                    .lock()
                    .unwrap_or_else(|p| p.into_inner())
                    .power_saving;
                let period = anchor_period(power_saving);
                let now = Instant::now();
                let anchor_due = next_anchor.is_none_or(|at| now >= at);
                if anchor_due
                    && media.lock().unwrap_or_else(|p| p.into_inner()).is_some()
                {
                    if !out_tx.send(anchor_message(&cfg.platform)) {
                        break;
                    }
                    next_anchor = Some(advance_deadline(next_anchor, now, period));
                }
                recv.expire_photos();
                recv.flush_ack(&out_tx);
            }
        }
    }

    let shutting_down = *shutdown_rx.borrow();
    if shutting_down {
        let _ = out_tx.try_send_reliable(Message::Bye {
            reason: Some("closed".into()),
        });
        tokio::time::sleep(Duration::from_millis(40)).await;
    }
    drop(out_tx);
    writer_task.abort();
    reader_task.abort();

    // Уход одного гостя: обновляем состав у всех оставшихся, но не трогаем
    // ни listener, ни чужие TCP-соединения.
    peers.unregister(&guest_id);
    peers.publish_participants(&cfg.events);
    if !shutting_down {
        let left_at = crate::events::now_millis();
        peers.broadcast(
            Message::System {
                kind: "leave".into(),
                actor_name: Some(guest_name.clone()),
                at_millis: left_at,
            },
            None,
        );
        local_system_message(
            &cfg.events,
            &cfg.store,
            &cfg.room_id,
            "leave",
            &guest_name,
            left_at,
        );
        send_event(
            &cfg.events,
            AppEvent::PeerLeft {
                name: guest_name.clone(),
                room_id: cfg.room_id.clone(),
            },
        );
        if peers.is_empty() {
            send_status(&cfg.events, ConnectionStatus::Waiting);
        }
    }
    send_log(&cfg.events, LogLevel::Info, "хост: соединение завершено");
}

/// Обработка кадра от гостя. Возвращает (`keep_connection`, `relay`):
/// ретранслировать можно только кадр, прошедший проверку подписи.
#[allow(clippy::too_many_arguments)]
fn handle_host_message(
    message: Message,
    recv: &mut ChatReceiver,
    out_tx: &Outbox,
    cfg: &HostConfig,
    peers: &HostPeers,
    peer_id: &str,
) -> (bool, bool) {
    let mut relay = false;
    match message {
        Message::Ping { nonce, .. } => {
            let received = now_nanos();
            let _ = out_tx.send(Message::Pong {
                nonce,
                received_at_nanos: received,
                sent_at_nanos: now_nanos(),
            });
        }
        Message::PlaybackCommand {
            action,
            position_ms,
            sender_id,
            sender_key,
            signature,
        } => {
            if recv.verify_playback_command(action, position_ms, sender_id, sender_key, signature) {
                relay = true;
                apply_playback_command(&cfg.platform, action, position_ms);
                peers.broadcast(anchor_message(&cfg.platform), None);
                send_log(
                    &cfg.events,
                    LogLevel::Info,
                    &format!("хост: команда плеера от гостя: {action:?} @ {position_ms} мс"),
                );
            } else {
                send_log(
                    &cfg.events,
                    LogLevel::Warn,
                    "хост: отклонена команда плеера с неверной подписью",
                );
            }
        }
        Message::Chat {
            id,
            text,
            sent_at_millis,
            reply_to,
            image,
            image_chunks,
            sender_id,
            sender_name,
            sender_key,
            signature,
        } => {
            relay = recv.handle_chat(
                id,
                text,
                sent_at_millis,
                reply_to,
                image,
                image_chunks,
                sender_id,
                sender_name,
                sender_key,
                signature,
            )
        }
        Message::ChatImageChunk {
            message_id,
            index,
            total,
            data,
            sender_id,
            sender_key,
            signature,
        } => {
            relay = recv.handle_chunk(
                message_id, index, total, data, sender_id, sender_key, signature,
            )
        }
        Message::ChatAck {
            ids,
            read,
            sender_id,
            sender_key,
            to,
            signature,
        } => relay = recv.handle_ack(ids, read, sender_id, sender_key, to, signature),
        Message::ChatEdit {
            id,
            text,
            sender_id,
            sender_key,
            signature,
        } => relay = recv.handle_edit(id, text, sender_id, sender_key, signature),
        Message::ChatDelete {
            id,
            sender_id,
            sender_key,
            signature,
        } => relay = recv.handle_delete(id, sender_id, sender_key, signature),
        Message::Reaction {
            message_id,
            emoji,
            sender_id,
            sender_name: _,
            sender_key,
            signature,
        } => relay = recv.handle_reaction(message_id, emoji, sender_id, sender_key, signature),
        Message::ReactionRemove {
            message_id,
            emoji,
            sender_id,
            sender_name: _,
            sender_key,
            signature,
        } => {
            relay = recv.handle_reaction_remove(message_id, emoji, sender_id, sender_key, signature)
        }
        Message::Typing {
            active,
            sender_id,
            sender_name,
        } => relay = recv.handle_typing(active, sender_id, sender_name),
        Message::System { .. } => {
            send_log(
                &cfg.events,
                LogLevel::Warn,
                "хост: сетевое системное сообщение отклонено",
            );
        }
        Message::Bye { reason: _ } => {
            send_log(&cfg.events, LogLevel::Info, "хост: гость отключился");
            return (false, false);
        }
        Message::Error { code, detail: _ } => {
            send_log(
                &cfg.events,
                LogLevel::Warn,
                &format!("хост: гость сообщил об ошибке {}", safe_error_code(&code)),
            );
        }
        Message::Ready { ready } => {
            if peers.set_ready(peer_id, ready) {
                peers.publish_participants(&cfg.events);
                send_log(
                    &cfg.events,
                    LogLevel::Info,
                    &format!(
                        "хост: участник {}",
                        if ready {
                            "готов"
                        } else {
                            "не готов"
                        }
                    ),
                );
            }
        }
        Message::MediaUpdate { .. } => {
            send_log(
                &cfg.events,
                LogLevel::Warn,
                "хост: медиа от гостя отклонено — источник фильма только хост",
            );
        }
        Message::Pong { .. } | Message::Anchor { .. } | Message::Participants { .. } => {}
        Message::Hello { .. } | Message::Welcome { .. } => {
            send_log(
                &cfg.events,
                LogLevel::Warn,
                "хост: неожиданное приветствие в активной сессии",
            );
        }
    }
    (true, relay)
}

fn guest_tick(
    cfg: &GuestConfig,
    sync: &mut SyncCore,
    other: &Arc<dyn Platform>,
    settings: &Arc<Mutex<AppSettings>>,
) {
    let snapshot = settings.lock().unwrap_or_else(|p| p.into_inner()).clone();
    sync.audio_offset_ms = snapshot.audio_offset_ms;
    sync.power_saving = snapshot.power_saving;
    let background_paused =
        cfg.app_backgrounded.load(Ordering::Relaxed) && snapshot.pause_in_background;
    sync.background_paused = background_paused;

    if background_paused {
        if other.player_is_playing() {
            other.player_pause();
        }
        return;
    }
    let Some(anchor) = sync.remote_anchor() else {
        return;
    };
    if !sync.anchor_is_fresh() {
        return;
    }
    let now = now_nanos();
    if sync.target_for(now).is_none() {
        return;
    }
    if anchor.playing && !other.player_is_playing() && other.player_duration_ms() > 0 {
        other.player_play();
    }
    if !anchor.playing && other.player_is_playing() {
        other.player_pause();
    }
    let current = other.player_position_ms();
    if let Some(correction) = sync.correction_for(now, current) {
        if let Some(seek) = correction.seek_to_ms {
            other.player_seek(seek);
            other.player_set_speed(1.0);
        } else if let Some(speed) = correction.speed {
            other.player_set_speed(speed);
        }
    } else if sync.error_ms_for(now, current).is_some() {
        // Расхождение в пределах мёртвой зоны (40 мс, либо 120 мс в режиме
        // экономии): возвращаем обычную скорость, если она корректировалась.
        other.player_set_speed(1.0);
    }
}

fn apply_guest_anchor(cfg: &GuestConfig, sync: &mut SyncCore, anchor: Anchor) {
    let now = now_nanos();
    if !sync.on_anchor(now, anchor) {
        return;
    }
    let snapshot = cfg
        .settings
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .clone();
    sync.audio_offset_ms = snapshot.audio_offset_ms;
    sync.power_saving = snapshot.power_saving;
    let background_paused =
        cfg.app_backgrounded.load(Ordering::Relaxed) && snapshot.pause_in_background;
    sync.background_paused = background_paused;

    if !background_paused && cfg.platform.player_duration_ms() > 0 {
        if anchor.playing && !cfg.platform.player_is_playing() {
            cfg.platform.player_play();
        }
        if !anchor.playing && cfg.platform.player_is_playing() {
            cfg.platform.player_pause();
        }
    }
    if let Some(correction) = sync.correction_for(now, cfg.platform.player_position_ms()) {
        if let Some(seek) = correction.seek_to_ms {
            cfg.platform.player_seek(seek);
            cfg.platform.player_set_speed(1.0);
        } else if let Some(speed) = correction.speed {
            cfg.platform.player_set_speed(speed);
        }
    }
    send_event(
        &cfg.events,
        AppEvent::SyncInfo {
            offset_ms: sync.offset_ms(),
            playing: Some(anchor.playing),
            samples: sync.sample_count(),
        },
    );
}

async fn run_guest_connection(
    cfg: GuestConfig,
    stream: SecureStream<TcpStream>,
    host: HostInfo,
    outgoing: &Arc<RwLock<Option<Outbox>>>,
    mut shutdown_rx: watch::Receiver<bool>,
    reaction_authors: ReactionAuthors,
) {
    let (mut writer, mut reader) = stream.split();
    let (out_tx, mut out_rx) = Outbox::channel(OUTBOX_RELIABLE_CAPACITY);

    let writer_events = cfg.events.clone();
    let writer_task = tokio::spawn(async move {
        while let Some(message) = out_rx.recv().await {
            if let Err(error) = writer.send_message(&message).await {
                send_log(
                    &writer_events,
                    LogLevel::Warn,
                    &format!("сеть: ошибка отправки ({})", safe_core_error_code(&error)),
                );
                break;
            }
        }
    });

    let (in_tx, mut in_rx) =
        mpsc::channel::<std::result::Result<Option<Message>, String>>(INBOUND_QUEUE_CAPACITY);
    let reader_task = tokio::spawn(async move {
        loop {
            let result = reader.recv_message().await;
            let terminal = !matches!(&result, Ok(Some(_)));
            let mapped = result.map_err(|error| error.to_string());
            if in_tx.send(mapped).await.is_err() || terminal {
                break;
            }
        }
    });

    *outgoing.write().unwrap_or_else(|p| p.into_inner()) = Some(out_tx.clone());
    send_status(&cfg.events, ConnectionStatus::Connected);
    send_event(
        &cfg.events,
        AppEvent::Participants(vec![
            Participant {
                id: HOST_ID.to_string(),
                name: host.name.clone(),
                is_host: true,
                ready: true,
            },
            Participant {
                id: cfg.device_id.clone(),
                name: cfg.device_name.clone(),
                is_host: false,
                ready: true,
            },
        ]),
    );
    // Системные события не принимаются по сети (их легко подделать без
    // подписи), поэтому каждая сторона создаёт их локально.
    let _ = local_system_message(
        &cfg.events,
        &cfg.store,
        &cfg.room_id,
        "join",
        &cfg.device_name,
        crate::events::now_millis(),
    );

    let mut recv = ChatReceiver::new(
        cfg.room_id.clone(),
        cfg.device_id.clone(),
        cfg.device_name.clone(),
        cfg.identity.clone(),
        HOST_ID.to_string(),
        host.name.clone(),
        host.key.clone(),
        cfg.store.clone(),
        cfg.events.clone(),
        reaction_authors,
    );
    let mut sync = SyncCore::new(false);

    let mut tick = interval(Duration::from_millis(250));
    tick.set_missed_tick_behavior(MissedTickBehavior::Skip);
    // Проверяем необходимость пинга каждые 500 мс: период зависит от режима
    // экономии энергии (2 с обычно, 30 с при экономии).
    let mut ping_tick = interval(Duration::from_millis(500));
    ping_tick.set_missed_tick_behavior(MissedTickBehavior::Skip);
    let mut next_ping: Option<Instant> = None;
    let mut last_inbound = Instant::now();

    loop {
        if *shutdown_rx.borrow() {
            break;
        }
        tokio::select! {
            biased;
            _ = shutdown_rx.changed() => {
                if *shutdown_rx.borrow() {
                    break;
                }
            }
            incoming = in_rx.recv() => {
                match incoming {
                    Some(Ok(Some(message))) => {
                        last_inbound = Instant::now();
                        let keep = handle_guest_message(
                            message,
                            &mut recv,
                            &mut sync,
                            &out_tx,
                            &cfg,
                        );
                        if !keep {
                            break;
                        }
                    }
                    Some(Ok(None)) => {
                        send_log(&cfg.events, LogLevel::Info, "гость: хост закрыл соединение");
                        break;
                    }
                    Some(Err(error)) => {
                        send_log(&cfg.events, LogLevel::Warn, &format!("гость: соединение прервано ({})", safe_core_error_code_from_text(&error)));
                        break;
                    }
                    None => break,
                }
            }
            _ = tick.tick() => {
                let power_saving = cfg
                    .settings
                    .lock()
                    .unwrap_or_else(|p| p.into_inner())
                    .power_saving;
                let liveness_timeout = guest_liveness_timeout(power_saving);
                if last_inbound.elapsed() > liveness_timeout {
                    send_log(
                        &cfg.events,
                        LogLevel::Warn,
                        "гость: хост не отвечает — переподключаемся",
                    );
                    break;
                }
                guest_tick(&cfg, &mut sync, &cfg.platform, &cfg.settings);
                recv.expire_photos();
                recv.flush_ack(&out_tx);
            }
            _ = ping_tick.tick() => {
                let power_saving = cfg
                    .settings
                    .lock()
                    .unwrap_or_else(|p| p.into_inner())
                    .power_saving;
                let period = Duration::from_millis(if power_saving {
                    POWER_SAVE_PING_MS
                } else {
                    PING_INTERVAL_MS
                });
                let now_instant = Instant::now();
                let due = next_ping.is_none_or(|at| now_instant >= at);
                if due {
                    let now = now_nanos();
                    let (nonce, sent_at) = sync.next_ping(now);
                    if !out_tx.send(Message::Ping { nonce, sent_at_nanos: sent_at }) {
                        break;
                    }
                    next_ping = Some(advance_deadline(next_ping, now_instant, period));
                }
            }
        }
    }

    let shutting_down = *shutdown_rx.borrow();
    if shutting_down {
        let _ = out_tx.try_send_reliable(Message::Bye {
            reason: Some("closed".into()),
        });
        tokio::time::sleep(Duration::from_millis(40)).await;
    }
    *outgoing.write().unwrap_or_else(|p| p.into_inner()) = None;
    drop(out_tx);
    writer_task.abort();
    reader_task.abort();
    cfg.platform.player_set_speed(1.0);
    send_log(&cfg.events, LogLevel::Info, "гость: соединение завершено");
}

fn handle_guest_message(
    message: Message,
    recv: &mut ChatReceiver,
    sync: &mut SyncCore,
    out_tx: &Outbox,
    cfg: &GuestConfig,
) -> bool {
    match message {
        Message::Pong {
            nonce,
            received_at_nanos,
            sent_at_nanos,
        } => {
            if sync.handle_pong(now_nanos(), nonce, received_at_nanos, sent_at_nanos) {
                send_event(
                    &cfg.events,
                    AppEvent::SyncInfo {
                        offset_ms: sync.offset_ms(),
                        playing: None,
                        samples: sync.sample_count(),
                    },
                );
            }
        }
        Message::Anchor {
            position_ms,
            host_time_nanos,
            playing,
        } => {
            apply_guest_anchor(
                cfg,
                sync,
                Anchor {
                    position_ms,
                    host_time_nanos,
                    playing,
                },
            );
        }
        Message::MediaUpdate { media } => {
            send_event(
                &cfg.events,
                AppEvent::MediaChanged {
                    media,
                    from_host: true,
                },
            );
        }
        Message::Ping { nonce, .. } => {
            let received = now_nanos();
            let _ = out_tx.send(Message::Pong {
                nonce,
                received_at_nanos: received,
                sent_at_nanos: now_nanos(),
            });
        }
        Message::System {
            kind,
            actor_name,
            at_millis,
        } => {
            // Системные кадры шлёт только хост по защищённому каналу; гости
            // их не ретранслируют, поэтому подмена здесь невозможна.
            if let Some(actor) = actor_name {
                local_system_message(
                    &cfg.events,
                    &cfg.store,
                    &cfg.room_id,
                    &kind,
                    &actor,
                    at_millis,
                );
            }
        }
        Message::Chat {
            id,
            text,
            sent_at_millis,
            reply_to,
            image,
            image_chunks,
            sender_id,
            sender_name,
            sender_key,
            signature,
        } => {
            let _ = recv.handle_chat(
                id,
                text,
                sent_at_millis,
                reply_to,
                image,
                image_chunks,
                sender_id,
                sender_name,
                sender_key,
                signature,
            );
        }
        Message::ChatImageChunk {
            message_id,
            index,
            total,
            data,
            sender_id,
            sender_key,
            signature,
        } => {
            let _ = recv.handle_chunk(
                message_id, index, total, data, sender_id, sender_key, signature,
            );
        }
        Message::ChatAck {
            ids,
            read,
            sender_id,
            sender_key,
            to,
            signature,
        } => {
            let _ = recv.handle_ack(ids, read, sender_id, sender_key, to, signature);
        }
        Message::ChatEdit {
            id,
            text,
            sender_id,
            sender_key,
            signature,
        } => {
            let _ = recv.handle_edit(id, text, sender_id, sender_key, signature);
        }
        Message::ChatDelete {
            id,
            sender_id,
            sender_key,
            signature,
        } => {
            let _ = recv.handle_delete(id, sender_id, sender_key, signature);
        }
        Message::Reaction {
            message_id,
            emoji,
            sender_id,
            sender_name: _,
            sender_key,
            signature,
        } => {
            let _ = recv.handle_reaction(message_id, emoji, sender_id, sender_key, signature);
        }
        Message::ReactionRemove {
            message_id,
            emoji,
            sender_id,
            sender_name: _,
            sender_key,
            signature,
        } => {
            let _ =
                recv.handle_reaction_remove(message_id, emoji, sender_id, sender_key, signature);
        }
        Message::Typing {
            active,
            sender_id,
            sender_name,
        } => {
            let _ = recv.handle_typing(active, sender_id, sender_name);
        }
        Message::Participants { participants } => {
            // Состав — authoritative список хоста: забываем ключи ушедших.
            recv.retain_peers(&participants);
            send_event(&cfg.events, AppEvent::Participants(participants));
        }
        Message::Bye { reason: _ } => {
            send_log(
                &cfg.events,
                LogLevel::Info,
                "гость: хост отключил соединение",
            );
            return false;
        }
        Message::Error { code, detail: _ } => {
            send_log(
                &cfg.events,
                LogLevel::Warn,
                &format!("гость: ошибка от хоста {}", safe_error_code(&code)),
            );
        }
        Message::PlaybackCommand {
            action,
            position_ms,
            sender_id,
            sender_key,
            signature,
        } => {
            // Хост ретранслирует команды гостей: применяем только после
            // проверки подписи авторизованного отправителя.
            if recv.verify_playback_command(action, position_ms, sender_id, sender_key, signature) {
                apply_playback_command(&cfg.platform, action, position_ms);
            } else {
                send_log(
                    &cfg.events,
                    LogLevel::Warn,
                    "гость: отклонена команда плеера с неверной подписью",
                );
            }
        }
        Message::Ready { .. } => {}
        Message::Hello { .. } => {
            // Хост пересылает Hello нового гостя, чтобы остальные могли
            // проверять его подписи; ключ уже проверен хостом, но
            // проверяем его ещё раз и на месте.
            match validate_guest_hello(message.clone(), None) {
                Ok(peer) => {
                    recv.add_peer(peer.id.clone(), peer.name.clone(), peer.key);
                    send_log(
                        &cfg.events,
                        LogLevel::Info,
                        "гость: в комнате новый участник",
                    );
                }
                Err(_reason) => send_log(
                    &cfg.events,
                    LogLevel::Warn,
                    "гость: объявление участника отклонено",
                ),
            }
        }
        Message::Welcome { .. } => {}
    }
    true
}

/// Авторство голоса по реакции живёт дольше одного TCP-соединения: после
/// reconnect счётчик остаётся в БД, а снимать реакцию может только автор.
type ReactionAuthors = Arc<Mutex<HashMap<(String, String), HashSet<(String, Vec<u8>)>>>>;

struct PendingChat {
    id: String,
    text: String,
    sent_at_millis: i64,
    reply_to: Option<String>,
    image_chunks: u32,
    sender_id: Option<String>,
    sender_key: Option<Bytes>,
    signature: Option<Bytes>,
    /// R11: последняя активность (заголовок или принятая подписанная часть)
    /// по монотонным часам; по истечении `IMAGE_ASSEMBLY_TTL` заголовок
    /// удаляется синхронно вместе с частями в ImageAssembler.
    updated_at: Instant,
}

/// R11: монотонные часы для сроков сборки фото. В проде — `Instant::now()`,
/// в тестах — управляемый сдвиг, чтобы проверять TTL без реальных задержек.
#[derive(Clone)]
struct ChatClock {
    origin: Instant,
    manual_millis: Option<Arc<AtomicU64>>,
}

impl ChatClock {
    fn system() -> Self {
        Self {
            origin: Instant::now(),
            manual_millis: None,
        }
    }

    #[cfg(test)]
    fn manual() -> (Self, Arc<AtomicU64>) {
        let millis = Arc::new(AtomicU64::new(0));
        (
            Self {
                origin: Instant::now(),
                manual_millis: Some(millis.clone()),
            },
            millis,
        )
    }

    fn now(&self) -> Instant {
        match &self.manual_millis {
            Some(millis) => self.origin + Duration::from_millis(millis.load(Ordering::Relaxed)),
            None => Instant::now(),
        }
    }
}

struct ChatReceiver {
    room_id: String,
    local_id: String,
    #[allow(dead_code)]
    local_name: String,
    local_key: Vec<u8>,
    /// Основной собеседник (хост у гостя, гость у хоста).
    peer_id: String,
    peer_name: String,
    peer_key: Vec<u8>,
    /// Все доверенные отправители комнаты: id → (имя, ключ подписи).
    /// Помимо основного собеседника содержит других подключённых гостей.
    peers: HashMap<String, (String, Vec<u8>)>,
    identity: Arc<dyn DeviceSigner>,
    store: Arc<Mutex<Store>>,
    events: mpsc::UnboundedSender<AppEvent>,
    key_cache: VerifyingKeyCache,
    assembler: ImageAssembler,
    dedup: BoundedDedupSet,
    /// Кто именно поставил каждую реакцию: (message_id, emoji) → sender_id.
    /// В хранилище реакции учитываются только суммарно, поэтому авторство
    /// живёт здесь и разделяется между переподключениями одной сессии.
    reaction_authors: ReactionAuthors,
    pending: HashMap<String, PendingChat>,
    /// R11: монотонные часы для сроков незавершённой сборки фото.
    clock: ChatClock,
    /// (id сообщения, кому адресован ack — автору сообщения).
    ///
    /// R06: ack означает «сообщение с вложением и реакциями атомарно
    /// зафиксировано в SQLite получателя (COMMIT прошёл)». В очередь ack
    /// попадает только после успешного `Store::upsert_message`; при откате
    /// (ошибка записи/commit) ack не отправляется, dedup не помечается, и
    /// повторная доставка кадра обрабатывается заново. Доставленный ack не
    /// означает прочтение: `read` выставляется отдельным ack после отметки
    /// прочтения в UI.
    ack_queue: Vec<(String, String)>,
}

impl ChatReceiver {
    #[allow(clippy::too_many_arguments)]
    fn new(
        room_id: String,
        local_id: String,
        local_name: String,
        identity: Arc<dyn DeviceSigner>,
        peer_id: String,
        peer_name: String,
        peer_key: Vec<u8>,
        store: Arc<Mutex<Store>>,
        events: mpsc::UnboundedSender<AppEvent>,
        reaction_authors: ReactionAuthors,
    ) -> Self {
        let local_key = identity.public_key();
        let mut peers = HashMap::new();
        peers.insert(peer_id.clone(), (peer_name.clone(), peer_key.clone()));
        Self {
            room_id,
            local_id,
            local_name,
            local_key,
            peer_id,
            peer_name,
            peer_key,
            peers,
            identity,
            store,
            events,
            key_cache: VerifyingKeyCache::default(),
            assembler: ImageAssembler::new(),
            dedup: BoundedDedupSet::new(4096),
            reaction_authors,
            pending: HashMap::new(),
            clock: ChatClock::system(),
            ack_queue: Vec::new(),
        }
    }

    /// Регистрирует ключ подписи ещё одного участника комнаты.
    fn add_peer(&mut self, id: String, name: String, key: Vec<u8>) {
        self.peers.insert(id, (name, key));
    }

    /// Состав изменился: забываем ключи гостей, которых больше нет.
    fn retain_peers(&mut self, participants: &[Participant]) {
        let ids: Vec<String> = participants.iter().map(|p| p.id.clone()).collect();
        self.peers
            .retain(|id, _| id == &self.peer_id || ids.contains(id));
    }

    fn log(&self, level: LogLevel, message: &str) {
        send_log(&self.events, level, message);
    }

    /// R11: единая операция завершения/отмены сборки фото — удаляет и
    /// заголовок PendingChat, и части из ImageAssembler.
    fn finish_photo(&mut self, message_id: &str) -> Option<PendingChat> {
        self.assembler.cancel(message_id);
        self.pending.remove(message_id)
    }

    /// R11: синхронно удаляет просроченные заголовки и части по монотонным
    /// часам. Возвращает число удалённых заголовков.
    fn expire_photos_at(&mut self, now: Instant) -> usize {
        let expired: Vec<String> = self
            .pending
            .iter()
            .filter(|(_, pending)| {
                now.saturating_duration_since(pending.updated_at) >= IMAGE_ASSEMBLY_TTL
            })
            .map(|(id, _)| id.clone())
            .collect();
        for id in &expired {
            self.finish_photo(id);
        }
        self.assembler.expire_at(now, IMAGE_ASSEMBLY_TTL);
        expired.len()
    }

    /// R11: очистка по системным монотонным часам (вызывается на тике
    /// соединения и синхронно при приёме заголовка/части).
    fn expire_photos(&mut self) {
        let now = self.clock.now();
        self.expire_photos_at(now);
    }

    fn verify_peer(
        &mut self,
        sender_id: Option<&str>,
        sender_key: Option<&Bytes>,
        signature: Option<&Bytes>,
        payload: &[u8],
    ) -> bool {
        let Some(id) = sender_id else {
            return false;
        };
        let Some((_, expected_key)) = self.peers.get(id) else {
            return false;
        };
        let Some(key) = sender_key else {
            return false;
        };
        if key.0.as_slice() != expected_key.as_slice() {
            return false;
        }
        signing::verify(&mut self.key_cache, Some(key), signature, payload)
    }

    fn sender_fields_match(&self, sender_id: Option<&str>, sender_key: Option<&Bytes>) -> bool {
        let Some(id) = sender_id else {
            return false;
        };
        self.peers.get(id).is_some_and(|(_, expected)| {
            sender_key
                .map(|key| key.0.as_slice() == expected.as_slice())
                .unwrap_or(false)
        })
    }

    fn finish_message(&mut self, message: ChatMessage) -> bool {
        if self.dedup.contains(&message.id) {
            return false;
        }
        // R06: сначала фиксируем строку (текст + вложение + реакции) в БД.
        // При ошибке записи или COMMIT транзакция откачена: сообщение не
        // публикуем, dedup не помечаем и ack не ставим в очередь — повторная
        // доставка после восстановления хранилища создаст одну запись.
        let stored = match self.store.lock() {
            Ok(store) => store.upsert_message(&message),
            Err(_) => {
                self.log(
                    LogLevel::Warn,
                    "чат: хранилище недоступно, сообщение не сохранено",
                );
                return false;
            }
        };
        if let Err(error) = stored {
            // Конфликт автора нельзя публиковать в UI или пересылать другим гостям.
            if matches!(error, trainchat_core::Error::Invalid(_)) {
                return false;
            }
            self.log(LogLevel::Warn, "не удалось сохранить сообщение");
            return false;
        }
        // Согласованная точка сохранения: только теперь dedup, ack и событие.
        if !self.dedup.insert(&message.id) {
            return false;
        }
        send_event(
            &self.events,
            AppEvent::Typing {
                active: false,
                name: None,
            },
        );
        let recipient = message
            .sender_id
            .clone()
            .unwrap_or_else(|| self.peer_id.clone());
        self.ack_queue.push((message.id.clone(), recipient));
        send_event(&self.events, AppEvent::MessageUpsert { message });
        true
    }

    fn build_message(
        &self,
        id: String,
        text: String,
        sent_at_millis: i64,
        reply_to: Option<String>,
        image: Option<Vec<u8>>,
        sender_id: &str,
    ) -> ChatMessage {
        let mut message = ChatMessage::new_text(id, &self.room_id, text, sent_at_millis, false);
        message.status = MessageStatus::Delivered;
        message.reply_to = reply_to;
        message.image = image;
        let (name, key) = self
            .peers
            .get(sender_id)
            .cloned()
            .unwrap_or_else(|| (self.peer_name.clone(), self.peer_key.clone()));
        message.sender_id = Some(sender_id.to_string());
        message.sender_name = Some(name);
        message.sender_key = Some(key);
        message
    }

    #[allow(clippy::too_many_arguments)]
    fn handle_chat(
        &mut self,
        id: String,
        text: String,
        sent_at_millis: i64,
        reply_to: Option<String>,
        image: Option<Bytes>,
        image_chunks: Option<u32>,
        sender_id: Option<String>,
        sender_name: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    ) -> bool {
        let _ = sender_name;
        if id.is_empty() || id.len() > 80 || text.chars().count() > 4000 {
            self.log(
                LogLevel::Warn,
                "чат: отклонено сообщение с некорректными полями",
            );
            return false;
        }
        let now = self.clock.now();
        self.expire_photos_at(now);
        if self.dedup.contains(&id) || self.pending.contains_key(&id) {
            return false;
        }
        if let Some(chunks) = image_chunks {
            if image.is_some() || chunks == 0 || chunks as usize > MAX_IMAGE_CHUNKS {
                self.log(LogLevel::Warn, "чат: некорректное число частей фото");
                return false;
            }
            if !self.sender_fields_match(sender_id.as_deref(), sender_key.as_ref()) {
                self.log(LogLevel::Warn, "чат: чужой отправитель фото");
                return false;
            }
            if signature
                .as_ref()
                .map(|value| value.0.is_empty())
                .unwrap_or(true)
            {
                self.log(LogLevel::Warn, "чат: фото без подписи отклонено");
                return false;
            }
            if self.pending.len() >= 16 {
                self.log(LogLevel::Warn, "чат: слишком много незавершённых фото");
                return false;
            }
            self.pending.insert(
                id.clone(),
                PendingChat {
                    id,
                    text,
                    sent_at_millis,
                    reply_to,
                    image_chunks: chunks,
                    sender_id,
                    sender_key,
                    signature,
                    updated_at: now,
                },
            );
            // Заголовок фото прошёл проверку полей и ключа отправителя;
            // полная подпись проверяется после сборки всех частей.
            return true;
        }

        let image_bytes = match &image {
            Some(bytes) => {
                if validate_image(&bytes.0).is_err() {
                    self.log(LogLevel::Warn, "чат: фото не прошло проверку");
                    return false;
                }
                Some(bytes.0.clone())
            }
            None => None,
        };
        let payload = signing::chat_payload(
            &id,
            &text,
            sent_at_millis,
            reply_to.as_deref(),
            image_bytes.as_deref(),
            sender_id.as_deref(),
        );
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.log(LogLevel::Warn, "чат: подпись сообщения не сошлась");
            return false;
        }
        let sender = sender_id.as_deref().unwrap_or(&self.peer_id);
        let message = self.build_message(id, text, sent_at_millis, reply_to, image_bytes, sender);
        self.finish_message(message)
    }

    #[allow(clippy::too_many_arguments)]
    fn handle_chunk(
        &mut self,
        message_id: String,
        index: u32,
        total: u32,
        data: Bytes,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    ) -> bool {
        let now = self.clock.now();
        self.expire_photos_at(now);
        let Some(expected_total) = self.pending.get(&message_id).map(|p| p.image_chunks) else {
            // R11: поздняя часть не должна оставлять запись в ImageAssembler.
            self.finish_photo(&message_id);
            self.log(LogLevel::Warn, "чат: часть фото без заголовка сообщения");
            return false;
        };
        if total != expected_total {
            self.finish_photo(&message_id);
            self.log(LogLevel::Warn, "чат: число частей фото не совпало");
            return false;
        }
        let payload =
            signing::chunk_payload(&message_id, index, total, &data.0, sender_id.as_deref());
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.finish_photo(&message_id);
            self.log(LogLevel::Warn, "чат: подпись части фото не сошлась");
            return false;
        }
        match self
            .assembler
            .receive_chunk_at(&message_id, index, total, &data.0, now)
        {
            Ok(Some(image)) => {
                let Some(meta) = self.finish_photo(&message_id) else {
                    return false;
                };
                let payload = signing::chat_payload(
                    &meta.id,
                    &meta.text,
                    meta.sent_at_millis,
                    meta.reply_to.as_deref(),
                    Some(&image),
                    meta.sender_id.as_deref(),
                );
                if !self.verify_peer(
                    meta.sender_id.as_deref(),
                    meta.sender_key.as_ref(),
                    meta.signature.as_ref(),
                    &payload,
                ) {
                    self.log(LogLevel::Warn, "чат: подпись фото не сошлась");
                    return false;
                }
                let sender = meta.sender_id.as_deref().unwrap_or(&self.peer_id);
                let message = self.build_message(
                    meta.id,
                    meta.text,
                    meta.sent_at_millis,
                    meta.reply_to,
                    Some(image),
                    sender,
                );
                self.finish_message(message)
            }
            Ok(None) => {
                // Принятая часть продлевает срок и заголовка, и сборки.
                if let Some(pending) = self.pending.get_mut(&message_id) {
                    pending.updated_at = now;
                }
                true
            }
            Err(_error) => {
                self.finish_photo(&message_id);
                self.log(LogLevel::Warn, "чат: ошибка сборки фото");
                false
            }
        }
    }

    fn handle_ack(
        &mut self,
        ids: Vec<String>,
        read: bool,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        to: Option<String>,
        signature: Option<Bytes>,
    ) -> bool {
        if ids.is_empty() || ids.len() > 512 {
            return false;
        }
        let payload = signing::ack_payload(&ids, read, sender_id.as_deref(), to.as_deref());
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.log(LogLevel::Warn, "чат: подпись ack не сошлась");
            return false;
        }
        // В комнате с несколькими гостями ack может быть адресован другому
        // участнику: такой кадр ретранслируется, но локально не применяется.
        // Поле `to` входит в подпись, поэтому подменить адресата нельзя.
        if to.as_deref() != Some(self.local_id.as_str()) {
            return true;
        }
        // Статусы живут в SQLite и переживают reconnect. Не откатываем уже
        // прочитанные сообщения повторным delivered-ack из старой сессии и
        // не применяем ack к чужим/удалённым сообщениям.
        let mut applicable = Vec::with_capacity(ids.len());
        {
            let store = self
                .store
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            for id in ids {
                // R27.3: различаем «сообщение ещё не сохранено» (Ok(None))
                // и ошибку чтения БД (Err). Ошибка не должна применяться
                // как подтверждение и менять статус/уведомления.
                match store.message_meta(&self.room_id, &id) {
                    Ok(Some(meta)) => {
                        if !meta.is_mine || meta.is_system || meta.deleted {
                            continue;
                        }
                        // Повторный delivered-ack из старой сессии не должен
                        // откатывать уже прочитанное сообщение.
                        if !read && meta.status == MessageStatus::Read {
                            continue;
                        }
                    }
                    Ok(None) => {
                        // Сообщение может быть ещё не сохранено движком (например,
                        // отправлено через SessionHandle). Тогда применяем ack как есть:
                        // адресат уже проверен подписью поля `to`.
                    }
                    Err(_) => {
                        self.log(LogLevel::Warn, "чат: ошибка чтения сообщения для ack");
                        continue;
                    }
                }
                applicable.push(id);
            }
        }
        if applicable.is_empty() {
            return true;
        }
        send_event(
            &self.events,
            AppEvent::Ack {
                ids: applicable,
                read,
            },
        );
        true
    }

    fn handle_edit(
        &mut self,
        id: String,
        text: String,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    ) -> bool {
        if text.chars().count() > 4000 {
            return false;
        }
        let payload = signing::edit_payload(&id, &text, sender_id.as_deref());
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.log(LogLevel::Warn, "чат: подпись правки не сошлась");
            return false;
        }
        // R27.1/R27.3: для проверки авторства достаточно метаданных; ошибка
        // чтения явно отличается от отсутствующего сообщения.
        let meta_result = match self.store.lock() {
            Ok(store) => store.message_meta(&self.room_id, &id),
            Err(_) => {
                self.log(LogLevel::Warn, "чат: хранилище недоступно для правки");
                return false;
            }
        };
        let target = match meta_result {
            Ok(Some(meta)) => meta,
            Ok(None) => {
                self.log(LogLevel::Warn, "чат: правка несуществующего сообщения");
                return false;
            }
            Err(_) => {
                self.log(LogLevel::Warn, "чат: ошибка чтения сообщения для правки");
                return false;
            }
        };
        let author = sender_id.as_deref();
        let key_matches =
            sender_key.is_some_and(|key| target.sender_key.as_deref() == Some(key.0.as_slice()));
        if target.is_mine
            || target.is_system
            || target.deleted
            || (author.is_some() && target.sender_id.as_deref() != author)
            || !key_matches
        {
            self.log(LogLevel::Warn, "чат: попытка править чужое сообщение");
            return false;
        }
        let at = crate::events::now_millis();
        let stored = match self.store.lock() {
            Ok(store) => store.edit_message(&self.room_id, &id, &text, at).is_ok(),
            Err(_) => false,
        };
        if !stored {
            self.log(LogLevel::Warn, "чат: не удалось сохранить правку сообщения");
            return false;
        }
        send_event(
            &self.events,
            AppEvent::MessageEdited {
                id,
                text,
                edited_at_millis: at,
            },
        );
        true
    }

    fn handle_delete(
        &mut self,
        id: String,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    ) -> bool {
        let payload = signing::delete_payload(&id, sender_id.as_deref());
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.log(LogLevel::Warn, "чат: подпись удаления не сошлась");
            return false;
        }
        let meta_result = match self.store.lock() {
            Ok(store) => store.message_meta(&self.room_id, &id),
            Err(_) => {
                self.log(LogLevel::Warn, "чат: хранилище недоступно для удаления");
                return false;
            }
        };
        let target = match meta_result {
            Ok(Some(meta)) => meta,
            Ok(None) => return false,
            Err(_) => {
                self.log(LogLevel::Warn, "чат: ошибка чтения сообщения для удаления");
                return false;
            }
        };
        let author = sender_id.as_deref();
        let key_matches =
            sender_key.is_some_and(|key| target.sender_key.as_deref() == Some(key.0.as_slice()));
        if target.is_mine
            || target.is_system
            || (author.is_some() && target.sender_id.as_deref() != author)
            || !key_matches
        {
            self.log(LogLevel::Warn, "чат: попытка удалить чужое сообщение");
            return false;
        }
        let deleted = match self.store.lock() {
            Ok(store) => store.delete_message(&self.room_id, &id).is_ok(),
            Err(_) => false,
        };
        if !deleted {
            self.log(LogLevel::Warn, "чат: не удалось удалить сообщение");
            return false;
        }
        send_event(&self.events, AppEvent::MessageDeleted { id });
        true
    }

    fn handle_reaction(
        &mut self,
        message_id: String,
        emoji: String,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    ) -> bool {
        if emoji.is_empty() || emoji.chars().count() > 16 {
            return false;
        }
        let payload = signing::reaction_payload(&message_id, &emoji, sender_id.as_deref());
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.log(LogLevel::Warn, "чат: подпись реакции не сошлась");
            return false;
        }
        let exists = match self.store.lock() {
            Ok(store) => match store.message_meta(&self.room_id, &message_id) {
                Ok(Some(meta)) => !meta.is_system && !meta.deleted,
                Ok(None) => false,
                Err(_) => {
                    self.log(LogLevel::Warn, "чат: ошибка чтения сообщения для реакции");
                    return false;
                }
            },
            Err(_) => {
                self.log(LogLevel::Warn, "чат: хранилище недоступно для реакции");
                return false;
            }
        };
        if !exists {
            return false;
        }
        let reactor = sender_id.clone().unwrap_or_else(|| self.peer_id.clone());
        let Some(reactor_key) = sender_key.map(|bytes| bytes.0) else {
            return false;
        };
        // Помним авторство голоса вместе с ключом подписи: в хранилище реакция
        // одна на всех, и снять её должен только тот, кто её поставил. Ключ
        // нужен, чтобы переподключение под тем же device_id с другим ключом не
        // позволяло снять чужой голос. Повтор уже учтённого голоса (например,
        // реплей кадра) не увеличивает счётчик второй раз.
        let author = (reactor.clone(), reactor_key);
        let already_recorded = self
            .reaction_authors
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .get(&(message_id.clone(), emoji.clone()))
            .is_some_and(|authors| authors.contains(&author));
        if already_recorded {
            return true;
        }
        let stored = match self.store.lock() {
            Ok(store) => store
                .set_reaction(&self.room_id, &message_id, &emoji, &reactor, true)
                .is_ok(),
            Err(_) => false,
        };
        if !stored {
            self.log(LogLevel::Warn, "чат: не удалось сохранить реакцию");
            return false;
        }
        self.reaction_authors
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .entry((message_id.clone(), emoji.clone()))
            .or_default()
            .insert(author);
        send_event(
            &self.events,
            AppEvent::ReactionAdded {
                id: message_id,
                emoji,
            },
        );
        true
    }

    /// Снятие реакции: подпись домена `reaction_remove`, авторство голоса,
    /// дедуп и ретрансляция в `handle_host_message`/`handle_guest_message`.
    fn handle_reaction_remove(
        &mut self,
        message_id: String,
        emoji: String,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    ) -> bool {
        if emoji.is_empty() || emoji.chars().count() > 16 {
            return false;
        }
        let payload = signing::reaction_remove_payload(&message_id, &emoji);
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.log(LogLevel::Warn, "чат: подпись снятия реакции не сошлась");
            return false;
        }
        let Some(reactor) = sender_id else {
            return false;
        };
        let Some(reactor_key) = sender_key.map(|bytes| bytes.0) else {
            return false;
        };
        let author = (reactor.clone(), reactor_key);
        let exists = match self.store.lock() {
            Ok(store) => match store.message_meta(&self.room_id, &message_id) {
                Ok(Some(meta)) => !meta.is_system && !meta.deleted,
                Ok(None) => false,
                Err(_) => {
                    self.log(
                        LogLevel::Warn,
                        "чат: ошибка чтения сообщения для снятия реакции",
                    );
                    return false;
                }
            },
            Err(_) => {
                self.log(LogLevel::Warn, "чат: хранилище недоступно для реакции");
                return false;
            }
        };
        if !exists {
            return false;
        }
        let key = (message_id.clone(), emoji.clone());
        // Подпись `reaction_remove_payload` детерминирована, поэтому дедуп по
        // кадру сломал бы повторное «поставил → снял → поставил → снял».
        // Повтор кадра безопасен сам по себе: после первого снятия author
        // удаляется и `owns` больше не проходит.
        let owns = self
            .reaction_authors
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .get(&key)
            .is_some_and(|authors| authors.contains(&author));
        if !owns {
            self.log(LogLevel::Warn, "чат: попытка снять чужую реакцию");
            return false;
        }
        let stored = match self.store.lock() {
            Ok(store) => store
                .set_reaction(&self.room_id, &message_id, &emoji, &reactor, false)
                .is_ok(),
            Err(_) => false,
        };
        if !stored {
            self.log(LogLevel::Warn, "чат: не удалось снять реакцию");
            return false;
        }
        {
            let mut authors = self
                .reaction_authors
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(set) = authors.get_mut(&key) {
                set.remove(&author);
                if set.is_empty() {
                    authors.remove(&key);
                }
            }
        }
        send_event(
            &self.events,
            AppEvent::ReactionRemoved(message_id, emoji, reactor),
        );
        true
    }

    fn handle_typing(
        &mut self,
        active: bool,
        sender_id: Option<String>,
        sender_name: Option<String>,
    ) -> bool {
        let Some(id) = sender_id.as_deref() else {
            return false;
        };
        let Some((name, _)) = self.peers.get(id).cloned() else {
            return false;
        };
        let _ = sender_name;
        send_event(
            &self.events,
            AppEvent::Typing {
                active,
                name: Some(name),
            },
        );
        true
    }

    fn verify_playback_command(
        &mut self,
        action: PlaybackAction,
        position_ms: i64,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    ) -> bool {
        let Some((action, position_ms)) = command_action(action, position_ms) else {
            return false;
        };
        let payload = signing::playback_command_payload(action, position_ms, sender_id.as_deref());
        self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        )
    }

    /// Один ack на каждого автора сообщений: адресат входит в подпись, поэтому
    /// нельзя просто разослать общий ack всем участникам комнаты.
    fn flush_ack(&mut self, out_tx: &Outbox) {
        if self.ack_queue.is_empty() {
            return;
        }
        let queue = std::mem::take(&mut self.ack_queue);
        let mut groups: HashMap<String, Vec<String>> = HashMap::new();
        for (id, recipient) in queue {
            groups.entry(recipient).or_default().push(id);
        }
        for (to, ids) in groups {
            let payload = signing::ack_payload(&ids, false, Some(&self.local_id), Some(&to));
            let Ok(signature) = signing::sign(&*self.identity, &payload) else {
                continue;
            };
            let _ = out_tx.try_send_reliable(Message::ChatAck {
                ids,
                read: false,
                sender_id: Some(self.local_id.clone()),
                sender_key: Some(Bytes(self.local_key.clone())),
                to: Some(to),
                signature: Some(signature),
            });
        }
    }
}

/// Отправка изображения из чата: возвращает (wire-сообщение Chat, части).
#[allow(clippy::too_many_arguments)]
pub fn build_image_messages(
    identity: &dyn DeviceSigner,
    sender_id: &str,
    sender_key: &[u8],
    id: &str,
    text: &str,
    sent_at_millis: i64,
    reply_to: Option<&str>,
    image: Option<&[u8]>,
) -> CoreResult<(Message, Vec<Message>)> {
    let image_bytes = image.filter(|bytes| !bytes.is_empty());
    let payload = signing::chat_payload(
        id,
        text,
        sent_at_millis,
        reply_to,
        image_bytes,
        Some(sender_id),
    );
    let signature = signing::sign(identity, &payload)?;
    let key = Bytes(sender_key.to_vec());
    let mut chunks_out = Vec::new();
    let (wire_image, image_chunks) = match image_bytes {
        Some(bytes) if needs_chunks(bytes) => {
            let chunks = split_image_chunks(bytes, IMAGE_CHUNK_BYTES)?;
            for (index, chunk) in chunks.iter().enumerate() {
                let chunk_payload = signing::chunk_payload(
                    id,
                    index as u32,
                    chunks.len() as u32,
                    chunk,
                    Some(sender_id),
                );
                let chunk_signature = signing::sign(identity, &chunk_payload)?;
                chunks_out.push(Message::ChatImageChunk {
                    message_id: id.to_string(),
                    index: index as u32,
                    total: chunks.len() as u32,
                    data: Bytes(chunk.clone()),
                    sender_id: Some(sender_id.to_string()),
                    sender_key: Some(key.clone()),
                    signature: Some(chunk_signature),
                });
            }
            (None, Some(chunks.len() as u32))
        }
        Some(bytes) => (Some(Bytes(bytes.to_vec())), None),
        None => (None, None),
    };
    let chat = Message::Chat {
        id: id.to_string(),
        text: text.to_string(),
        sent_at_millis,
        reply_to: reply_to.map(|value| value.to_string()),
        image: wire_image,
        image_chunks,
        sender_id: Some(sender_id.to_string()),
        sender_name: None,
        sender_key: Some(key),
        signature: Some(signature),
    };
    Ok((chat, chunks_out))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, Ipv6Addr};

    #[tokio::test]
    async fn r11_outbox_bounds_reliable_frames_and_coalesces_player_state() {
        let (outbox, mut receiver) = Outbox::channel(1);
        let queued = Message::Bye {
            reason: Some("queued".into()),
        };
        assert!(outbox.send(queued.clone()));
        assert!(!outbox.send(Message::Bye {
            reason: Some("overflow".into()),
        }));

        assert!(outbox.send(Message::Anchor {
            position_ms: 10,
            host_time_nanos: 10,
            playing: true,
        }));
        assert!(outbox.send(Message::Anchor {
            position_ms: 20,
            host_time_nanos: 20,
            playing: false,
        }));

        // FIFO сохраняет управляющие кадры, затем выдаёт последнее состояние.
        assert_eq!(receiver.recv().await, Some(queued));
        assert_eq!(
            receiver.recv().await,
            Some(Message::Anchor {
                position_ms: 20,
                host_time_nanos: 20,
                playing: false,
            })
        );

        // После освобождения места команда завершения гарантированно может
        // занять очередь; при переполнении вызывающая сторона получает false.
        assert!(outbox.try_send_reliable(Message::Bye {
            reason: Some("pending".into()),
        }));
        assert!(!outbox.try_send_reliable(Message::Bye {
            reason: Some("shutdown".into()),
        }));
        assert!(matches!(receiver.recv().await, Some(Message::Bye { .. })));
        assert!(outbox.try_send_reliable(Message::Bye {
            reason: Some("shutdown".into()),
        }));
        assert!(matches!(receiver.recv().await, Some(Message::Bye { .. })));
    }

    #[tokio::test]
    async fn r11_full_guest_queue_disconnects_only_stuck_recipient() {
        let (broadcast_tx, _broadcast_rx) = Outbox::channel(8);
        let outgoing = Arc::new(RwLock::new(None));
        let (events, _event_rx) = mpsc::unbounded_channel();
        let peers = HostPeers::new(
            "Хост".into(),
            outgoing.clone(),
            broadcast_tx,
            Arc::new(AtomicBool::new(false)),
            events,
        );

        let (stuck_tx, mut stuck_rx) = Outbox::channel(1);
        let (stuck_kick_tx, mut stuck_kick_rx) = watch::channel(false);
        assert!(stuck_tx.send(Message::Bye { reason: None }));
        peers.lock().peers.insert(
            "stuck".into(),
            HostPeer {
                id: "stuck".into(),
                name: "Зависший".into(),
                ready: true,
                hello: Message::Bye { reason: None },
                tx: stuck_tx,
                kick: stuck_kick_tx,
            },
        );

        let (healthy_tx, mut healthy_rx) = Outbox::channel(2);
        let (healthy_kick_tx, _healthy_kick_rx) = watch::channel(false);
        peers.lock().peers.insert(
            "healthy".into(),
            HostPeer {
                id: "healthy".into(),
                name: "Исправный".into(),
                ready: true,
                hello: Message::Bye { reason: None },
                tx: healthy_tx,
                kick: healthy_kick_tx,
            },
        );

        peers.broadcast(
            Message::Bye {
                reason: Some("broadcast".into()),
            },
            None,
        );

        assert_eq!(peers.len(), 1);
        assert_eq!(peers.participants()[1].id, "healthy");
        assert_eq!(
            healthy_rx.recv().await,
            Some(Message::Bye {
                reason: Some("broadcast".into()),
            })
        );
        assert!(stuck_kick_rx.changed().await.is_ok());
        assert!(*stuck_kick_rx.borrow());
        assert!(stuck_rx.recv().await.is_some());
        assert!(matches!(
            healthy_rx.recv().await,
            Some(Message::Participants { .. })
        ));
    }

    struct R13BindPlatform {
        outcome: BindOutcome,
        identity: Arc<dyn DeviceSigner>,
        events: crate::platform::EventQueue,
    }

    impl R13BindPlatform {
        fn new(outcome: BindOutcome) -> Arc<Self> {
            use trainchat_core::crypto::identity::SoftwareIdentity;
            Arc::new(Self {
                outcome,
                identity: Arc::new(SoftwareIdentity::generate()),
                events: crate::platform::EventQueue::default(),
            })
        }
    }

    impl Platform for R13BindPlatform {
        fn data_dir(&self) -> std::path::PathBuf {
            std::env::temp_dir()
        }
        fn device_name(&self) -> String {
            "R13".into()
        }
        fn device_id(&self) -> String {
            "r13-device".into()
        }
        fn identity(&self) -> Arc<dyn DeviceSigner> {
            self.identity.clone()
        }
        fn attachment_key(&self) -> [u8; 32] {
            [13u8; 32]
        }
        fn take_events(&self) -> Vec<crate::platform::PlatformEvent> {
            self.events.drain()
        }
        fn set_foreground_service(&self, _active: bool, _title: &str, _text: &str) {}
        fn notify_message(&self, _room_id: &str, _action_id: &str, _sender: &str, _text: &str) {}
        fn copy_text(&self, _text: &str) {}
        fn bind_socket_to_wifi(&self, _fd: i32) -> BindOutcome {
            self.outcome
        }
    }

    #[tokio::test]
    async fn r13_required_wifi_bind_failure_blocks_tcp_without_plain_route() {
        let platform = R13BindPlatform::new(BindOutcome::Failed);
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        listener.set_nonblocking(true).unwrap();
        let port = listener.local_addr().unwrap().port();

        let error = connect_tcp(platform.as_ref(), "127.0.0.1", port)
            .await
            .expect_err("отказ обязательной привязки должен остановить TCP-попытку");
        assert!(error.is_transient());
        assert!(error.message().contains("привязать сокет"));
        // Ни одна попытка не дошла до обычного TCP-маршрута.
        assert!(matches!(
            listener.accept(),
            Err(ref error) if error.kind() == ErrorKind::WouldBlock
        ));
    }

    #[tokio::test]
    async fn r13_required_wifi_bind_failure_blocks_udp_discovery() {
        let platform = R13BindPlatform::new(BindOutcome::Failed);
        let receiver = std::net::UdpSocket::bind(("127.0.0.1", 0)).unwrap();
        receiver.set_nonblocking(true).unwrap();
        let target = receiver.local_addr().unwrap();

        let found = find_host_by_udp(
            platform.as_ref(),
            &[13u8; 32],
            target,
            Duration::from_millis(200),
        )
        .await;
        assert!(matches!(found, UdpDiscoveryOutcome::BindFailed));
        // Широковещательный запрос не ушёл через другой интерфейс.
        assert!(matches!(
            receiver.recv_from(&mut [0u8; 64]),
            Err(ref error) if error.kind() == ErrorKind::WouldBlock
        ));
    }

    fn v4(last: u8) -> IpAddr {
        IpAddr::V4(Ipv4Addr::new(192, 0, 2, last))
    }

    #[test]
    fn r12_remote_error_codes_are_allowlisted_before_logging() {
        assert_eq!(safe_error_code("room_full"), "room_full");
        assert_eq!(safe_error_code("invalid_payload"), "invalid_payload");
        assert_eq!(safe_error_code("PSK_SYNTHETIC_SECRET_41"), "other");
        assert_eq!(safe_error_code("Иванов synthetic participant"), "other");
    }

    #[test]
    fn preauth_limiter_allows_two_per_ip_and_rejects_third() {
        let limiter = Arc::new(PreAuthLimiter::new(4, 2));
        let first = limiter.try_acquire(v4(1)).expect("первый слот");
        let second = limiter.try_acquire(v4(1)).expect("второй слот");
        assert!(limiter.try_acquire(v4(1)).is_none());
        assert_eq!(limiter.snapshot(v4(1)), (2, 2));
        drop(first);
        assert_eq!(limiter.snapshot(v4(1)), (1, 1));
        let third = limiter.try_acquire(v4(1)).expect("слот освободился");
        assert_eq!(limiter.snapshot(v4(1)), (2, 2));
        drop(second);
        drop(third);
        assert_eq!(limiter.snapshot(v4(1)), (0, 0));
    }

    #[test]
    fn preauth_limiter_caps_total_across_addresses() {
        let limiter = Arc::new(PreAuthLimiter::new(4, 2));
        let _first = limiter.try_acquire(v4(1)).unwrap();
        let _second = limiter.try_acquire(v4(1)).unwrap();
        let third = limiter.try_acquire(v4(2)).unwrap();
        let _fourth = limiter.try_acquire(v4(3)).unwrap();
        assert!(limiter.try_acquire(v4(4)).is_none());
        assert_eq!(limiter.snapshot(v4(4)), (4, 0));
        // Слот с другого IP освобождён — новый адрес снова проходит.
        drop(third);
        assert!(limiter.try_acquire(v4(4)).is_some());
    }

    #[test]
    fn replayed_hello_from_another_session_is_rejected() {
        use trainchat_core::crypto::identity::SoftwareIdentity;

        let identity = SoftwareIdentity::generate();
        let key = identity.public_key();
        let (name, id) = ("Гость", "guest-replay");
        let session_a = [11u8; 32];
        let session_b = [22u8; 32];
        let legacy = signing::hello_proof_payload(
            PROTOCOL_VERSION,
            Role::Guest.as_str(),
            name,
            Some(id),
            &key,
        );
        let bound = signing::hello_proof_payload_with_binding(
            PROTOCOL_VERSION,
            Role::Guest.as_str(),
            name,
            Some(id),
            &key,
            &session_a,
        );
        let hello = Message::Hello {
            protocol_version: PROTOCOL_VERSION,
            role: Role::Guest,
            device_name: name.into(),
            device_id: Some(id.into()),
            auth_token: None,
            media: None,
            signing_key: Some(Bytes(key.clone())),
            key_proof: Some(signing::sign(&identity, &legacy).unwrap()),
            binding_proof: Some(signing::sign(&identity, &bound).unwrap()),
        };

        // В своей сессии кадр проходит.
        assert!(validate_guest_hello(hello.clone(), Some(&session_a)).is_ok());
        // Перехваченный кадр в другой сессии с тем же PSK — replay, отклоняем.
        let error = match validate_guest_hello(hello, Some(&session_b)) {
            Ok(_) => panic!("replay Hello должен быть отклонён"),
            Err(error) => error,
        };
        assert!(error.contains("другой сессии"), "{error}");

        // И кадр вообще без привязки к сессии не проходит новый хост.
        let without_binding = Message::Hello {
            protocol_version: PROTOCOL_VERSION,
            role: Role::Guest,
            device_name: name.into(),
            device_id: Some(id.into()),
            auth_token: None,
            media: None,
            signing_key: Some(Bytes(key.clone())),
            key_proof: Some(signing::sign(&identity, &legacy).unwrap()),
            binding_proof: None,
        };
        let error = match validate_guest_hello(without_binding, Some(&session_a)) {
            Ok(_) => panic!("Hello без привязки к сессии должен быть отклонён"),
            Err(error) => error,
        };
        assert!(error.contains("привязки"), "{error}");
    }

    #[test]
    fn preauth_slot_release_is_idempotent_and_counts_ipv6() {
        let limiter = Arc::new(PreAuthLimiter::new(4, 2));
        let slot = limiter.try_acquire(v4(7)).unwrap();
        drop(slot);
        // Повторный release не должен уводить счётчик в минус.
        limiter.release(v4(7));
        assert_eq!(limiter.snapshot(v4(7)), (0, 0));
        let ipv6 = IpAddr::V6(Ipv6Addr::LOCALHOST);
        let _slot = limiter.try_acquire(ipv6).expect("IPv6 тоже учитывается");
        assert_eq!(limiter.snapshot(ipv6), (1, 1));
        assert_eq!(limiter.snapshot(v4(7)), (1, 0));
    }

    #[test]
    fn repeated_preauth_violations_ban_ip_with_exponential_ttl_then_lift() {
        let limiter = Arc::new(PreAuthLimiter::new(4, 2));
        let t0 = Instant::now();
        let _first = limiter.admit_at(v4(1), t0);
        let _second = limiter.admit_at(v4(1), t0);
        assert!(matches!(
            limiter.admit_at(v4(1), t0),
            Admission::Limited { .. }
        ));
        assert_eq!(limiter.violations_at(v4(1), t0), 1);
        assert!(!limiter.is_banned_at(v4(1), t0));

        // Второе нарушение подряд — бан с базовым TTL, экспоненциально растёт.
        match limiter.admit_at(v4(1), t0) {
            Admission::Banned { remaining } => {
                assert!(
                    remaining >= IP_BAN_BASE_TTL
                        && remaining <= IP_BAN_BASE_TTL + Duration::from_millis(50)
                );
            }
            _ => panic!("повторное нарушение должно банить IP"),
        }
        assert!(limiter.is_banned_at(v4(1), t0));
        let t1 = t0 + IP_BAN_BASE_TTL + Duration::from_millis(1);
        assert!(!limiter.is_banned_at(v4(1), t1));
        // После истечения бана слот снова доступен — легальный гость не заблокирован.
        drop(_first);
        drop(_second);
        assert!(matches!(
            limiter.admit_at(v4(1), t1),
            Admission::Admitted(_)
        ));

        // Третье нарушение в том же окне — следующий уровень backoff (20 с).
        let _live = limiter.admit_at(v4(1), t1);
        let _live2 = limiter.admit_at(v4(1), t1);
        match limiter.admit_at(v4(1), t1) {
            Admission::Banned { remaining } => {
                assert!(remaining >= 2 * IP_BAN_BASE_TTL);
            }
            _ => panic!("третье нарушение должно продлевать бан"),
        }
        // Истекло окно учёта — запись удаляется, счётчик начинается заново.
        let t2 = t0 + IP_VIOLATION_WINDOW + Duration::from_secs(1);
        assert_eq!(limiter.purge_expired_at(t2), 1);
        assert_eq!(limiter.violations_at(v4(1), t2), 0);
        drop(_live);
        drop(_live2);
        assert!(matches!(
            limiter.admit_at(v4(1), t2),
            Admission::Admitted(_)
        ));
    }

    #[test]
    fn ip_ban_does_not_touch_other_ipv4_or_ipv6_addresses() {
        let limiter = Arc::new(PreAuthLimiter::new(8, 2));
        let now = Instant::now();
        let _a = limiter.admit_at(v4(1), now);
        let _b = limiter.admit_at(v4(1), now);
        let _c = limiter.admit_at(v4(1), now);
        assert!(matches!(
            limiter.admit_at(v4(1), now),
            Admission::Banned { .. }
        ));
        assert!(matches!(
            limiter.admit_at(v4(2), now),
            Admission::Admitted(_)
        ));
        let ipv6 = IpAddr::V6(Ipv6Addr::LOCALHOST);
        assert!(matches!(
            limiter.admit_at(ipv6, now),
            Admission::Admitted(_)
        ));
        assert_eq!(limiter.violations_at(ipv6, now), 0);
        assert!(!limiter.is_banned_at(ipv6, now));
    }

    #[test]
    fn global_preauth_saturation_does_not_ban_innocent_ip() {
        let limiter = Arc::new(PreAuthLimiter::new(2, 2));
        let now = Instant::now();
        let _a = limiter.admit_at(v4(1), now);
        let _b = limiter.admit_at(v4(2), now);
        // Чужой IP попал под общий лимит, но сам по себе ничего не нарушил.
        assert!(matches!(
            limiter.admit_at(v4(3), now),
            Admission::Limited { .. }
        ));
        assert!(matches!(
            limiter.admit_at(v4(3), now),
            Admission::Limited { .. }
        ));
        assert_eq!(limiter.violations_at(v4(3), now), 0);
        assert!(!limiter.is_banned_at(v4(3), now));
    }

    #[test]
    fn bind_host_listener_falls_back_to_ephemeral_port_when_preferred_is_busy() {
        // SEC-05a: занятый сохранённый порт не должен ронять восстановление.
        let occupied = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let preferred = occupied.local_addr().unwrap().port();
        let bind = bind_host_listener_with(preferred, |port| {
            std::net::TcpListener::bind(("127.0.0.1", port))
        })
        .unwrap();
        assert!(bind.used_fallback, "занятый порт обязан уйти в fallback");
        assert_eq!(bind.preferred_port, preferred);
        assert_ne!(bind.port, preferred);
        assert_ne!(bind.port, 0);
        assert_eq!(bind.listener.local_addr().unwrap().port(), bind.port);
    }

    #[test]
    fn bind_host_listener_keeps_preferred_port_when_it_is_free() {
        let reservation = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let preferred = reservation.local_addr().unwrap().port();
        drop(reservation);
        let bind = bind_host_listener_with(preferred, |port| {
            std::net::TcpListener::bind(("127.0.0.1", port))
        })
        .unwrap();
        assert!(!bind.used_fallback);
        assert_eq!(bind.port, preferred);
    }

    #[test]
    fn bind_host_listener_does_not_fallback_on_non_busy_port_errors() {
        // SEC-05a: fallback только при AddrInUse; прочие ошибки пробрасываем,
        // чтобы контроллер показал настоящую причину, а не молча ушёл на :0.
        let bind = bind_host_listener_with(8988, |_| {
            Err(std::io::Error::new(
                ErrorKind::PermissionDenied,
                "нет прав на порт",
            ))
        });
        assert_eq!(bind.unwrap_err().kind(), ErrorKind::PermissionDenied,);
    }

    #[test]
    fn timeouts_follow_net07_kotlin_values_and_liveness_invariants() {
        // NET-07: approve — паритет Kotlin (host 60 с / guest 90 с).
        assert_eq!(HOST_APPROVAL_TIMEOUT, Duration::from_secs(60));
        assert_eq!(GUEST_APPROVAL_TIMEOUT, Duration::from_secs(90));
        assert!(GUEST_APPROVAL_TIMEOUT > HOST_APPROVAL_TIMEOUT);
        // Pre-auth без изменений: рукопожатие 3 с, Hello 4 с.
        assert_eq!(HOST_PREAUTH_HANDSHAKE_TIMEOUT, Duration::from_secs(3));
        assert_eq!(HOST_PREAUTH_HELLO_TIMEOUT, Duration::from_secs(4));
        // Liveness: синковый Ping ядра — паритет Kotlin SyncEngine (2 с/30 с).
        assert_eq!(PING_INTERVAL_MS, 2_000);
        assert_eq!(POWER_SAVE_PING_MS, 30_000);
        // Обычный таймаут замечает half-open не медленнее Kotlin (18 с),
        // но обязан пережить несколько циклов Ping по 2 с.
        assert_eq!(NORMAL_LIVENESS_TIMEOUT, Duration::from_secs(15));
        assert!(NORMAL_LIVENESS_TIMEOUT < Duration::from_secs(18));
        assert!(NORMAL_LIVENESS_TIMEOUT > Duration::from_millis(PING_INTERVAL_MS) * 3);
        // Экономия: таймаут обязан пережить 30-секундный цикл Ping с запасом.
        assert_eq!(POWER_SAVE_LIVENESS_TIMEOUT, Duration::from_secs(75));
        assert!(POWER_SAVE_LIVENESS_TIMEOUT > Duration::from_millis(POWER_SAVE_PING_MS) * 2);
        assert_eq!(guest_liveness_timeout(false), NORMAL_LIVENESS_TIMEOUT);
        assert_eq!(guest_liveness_timeout(true), POWER_SAVE_LIVENESS_TIMEOUT);
        // Хост не знает период Ping гостя — всегда терпит 75 с (см. NET-07).
        assert_eq!(host_liveness_timeout(), POWER_SAVE_LIVENESS_TIMEOUT);
    }

    #[test]
    fn backoff_delay_follows_kotlin_backoff_policy() {
        assert_eq!(backoff_delay(1), Duration::from_secs(1));
        assert_eq!(backoff_delay(2), Duration::from_secs(2));
        assert_eq!(backoff_delay(3), Duration::from_secs(4));
        assert_eq!(backoff_delay(4), Duration::from_secs(8));
        // Бесконечные повторы, но задержка больше не растёт.
        assert_eq!(backoff_delay(5), Duration::from_secs(8));
        assert_eq!(backoff_delay(u32::MAX), Duration::from_secs(8));
    }

    #[test]
    fn connection_failure_policy_classifies_transient_fatal_and_unavailable() {
        let transient = ConnectFailure::transient("хост не найден");
        let fatal = ConnectFailure::fatal("чужой ключ");
        let unavailable = ConnectFailure::network_unavailable("нет сети");
        assert!(transient.is_transient() && !transient.is_fatal());
        assert!(!fatal.is_transient() && fatal.is_fatal());
        assert!(unavailable.is_transient());
        // Обычная transient-ошибка не приводит к отказу, сколько бы ни было попыток.
        assert!(!transient.should_give_up(100));
        assert!(!unavailable.should_give_up(1));
        assert!(unavailable.should_give_up(MAX_CONSECUTIVE_UNAVAILABLE));
        assert!(is_network_unavailable(&ErrorKind::NetworkUnreachable));
        assert!(is_network_unavailable(&ErrorKind::NetworkDown));
        assert!(!is_network_unavailable(&ErrorKind::ConnectionRefused));
        assert!(!is_network_unavailable(&ErrorKind::TimedOut));
    }

    #[test]
    fn discovery_retry_is_scheduled_every_third_failure() {
        assert!(!should_retry_discovery(0));
        assert!(!should_retry_discovery(1));
        assert!(!should_retry_discovery(2));
        assert!(should_retry_discovery(3));
        assert!(!should_retry_discovery(4));
        assert!(should_retry_discovery(6));
    }

    #[test]
    fn room_subnet_accepts_only_the_room_prefix() {
        let subnet = RoomSubnet::new(Ipv4Addr::new(192, 168, 43, 1), 24).unwrap();
        assert!(subnet.accepts(Ipv4Addr::new(192, 168, 43, 2).into()));
        assert!(!subnet.accepts(Ipv4Addr::new(192, 168, 1, 2).into()));
        assert!(!subnet.accepts(Ipv6Addr::LOCALHOST.into()));
        let host_only = RoomSubnet::new(Ipv4Addr::new(10, 0, 0, 5), 32).unwrap();
        assert!(host_only.accepts(Ipv4Addr::new(10, 0, 0, 5).into()));
        assert!(!host_only.accepts(Ipv4Addr::new(10, 0, 0, 6).into()));
        assert!(RoomSubnet::new(Ipv4Addr::LOCALHOST, 0).is_none());
        assert!(RoomSubnet::new(Ipv4Addr::LOCALHOST, 33).is_none());
        // Loopback-фильтр /8 прежнего поведения тестов не ломает.
        let loopback = RoomSubnet::new(Ipv4Addr::LOCALHOST, 8).unwrap();
        assert!(loopback.accepts(IpAddr::V4(Ipv4Addr::LOCALHOST)));
    }

    #[test]
    fn discovery_hmac_checks_nonce_psk_and_answer_source() {
        let psk = [9u8; 32];
        let nonce = "0123456789abcdef";
        let query = build_discovery_query(nonce, &psk);
        assert_eq!(parse_discovery_query(&query, &psk).as_deref(), Some(nonce));
        assert_eq!(parse_discovery_query(&query, &[8u8; 32]), None);
        // Поддельный nonce в запросе без знания PSK не пройдёт.
        assert_eq!(
            parse_discovery_query("TC2Q|0123456789abcdef|0000", &psk),
            None
        );

        let answer = build_discovery_answer(&psk, nonce, "Хост", "192.168.43.1");
        let found = parse_discovery_answer(
            &psk,
            Some(nonce),
            &answer,
            IpAddr::V4(Ipv4Addr::new(192, 168, 43, 1)),
            8988,
        )
        .expect("валидный ответ");
        assert_eq!(found.address, "192.168.43.1");
        assert_eq!(found.name, "Хост");
        assert_eq!(found.port, 8988, "legacy-ответ сохраняет известный порт");
        // Чужой nonce (replay старого ответа) отклоняется.
        assert_eq!(
            parse_discovery_answer(
                &psk,
                Some("fedcba9876543210"),
                &answer,
                IpAddr::V4(Ipv4Addr::new(192, 168, 43, 1)),
                8988,
            ),
            None
        );
        // Источник пакета не совпал с адресом в ответе — отказ.
        assert_eq!(
            parse_discovery_answer(
                &psk,
                Some(nonce),
                &answer,
                IpAddr::V4(Ipv4Addr::new(192, 168, 43, 9)),
                8988,
            ),
            None
        );
        // Чужой PSK / подменённый MAC — отказ.
        assert_eq!(
            parse_discovery_answer(
                [8u8; 32].as_slice(),
                Some(nonce),
                &answer,
                IpAddr::V4(Ipv4Addr::new(192, 168, 43, 1)),
                8988,
            ),
            None
        );
        let tampered = answer.replace("192.168.43.1", "192.168.43.2");
        assert_eq!(
            parse_discovery_answer(
                &psk,
                Some(nonce),
                &tampered,
                IpAddr::V4(Ipv4Addr::new(192, 168, 43, 2)),
                8988,
            ),
            None
        );
    }

    // ── R10: версия ответа discovery, аутентифицированный TCP-порт ──────

    #[test]
    fn r10_discovery_format_reference_vectors_v1_v2_and_unsupported_version() {
        let psk = [0x11u8; 32];
        let nonce = "0123456789abcdef";
        let source = IpAddr::V4(Ipv4Addr::new(192, 168, 43, 1));

        // Эталон запроса: префикс и HMAC(PSK, "TC2Q|<nonce>") фиксированы.
        let query = build_discovery_query(nonce, &psk);
        assert_eq!(
            query,
            format!(
                "TC2Q|{nonce}|{}",
                discovery_hmac_hex(&psk, &format!("TC2Q|{nonce}"))
            )
        );
        assert_eq!(parse_discovery_query(&query, &psk).as_deref(), Some(nonce));

        // Legacy v1 (порт не менялся): 5 полей, порт — известный гостю.
        let legacy = build_discovery_answer(&psk, nonce, "Хост", "192.168.43.1");
        assert_eq!(legacy.split('|').count(), 5);
        let parsed = parse_discovery_answer(&psk, Some(nonce), &legacy, source, 47632).unwrap();
        assert_eq!(
            parsed,
            DiscoveredHost {
                address: "192.168.43.1".into(),
                name: "Хост".into(),
                port: 47632,
            }
        );

        // v2 с фактическим TCP-портом после fallback: 7 полей с версией 2.
        let v2 = build_discovery_answer_v2(&psk, nonce, "Хост", "192.168.43.1", 51234);
        assert_eq!(
            v2,
            format!(
                "TC2A|2|{nonce}|Хост|192.168.43.1|51234|{}",
                discovery_hmac_hex(&psk, &format!("TC2A|2|{nonce}|Хост|192.168.43.1|51234"))
            )
        );
        let parsed = parse_discovery_answer(&psk, Some(nonce), &v2, source, 8988).unwrap();
        assert_eq!(
            parsed,
            DiscoveredHost {
                address: "192.168.43.1".into(),
                name: "Хост".into(),
                port: 51234,
            }
        );

        // Подмена порта ломает HMAC(PSK) — новый порт не принимается.
        let tampered_port = v2.replace("51234", "51235");
        assert_eq!(
            parse_discovery_answer(&psk, Some(nonce), &tampered_port, source, 8988),
            None
        );
        // Некорректный/неподдерживаемый порт в v2.
        for bad_port in ["0", "80", "65536", "abc", ""] {
            let bad = build_discovery_answer_v2(&psk, nonce, "Хост", "192.168.43.1", 51234)
                .replace("51234", bad_port);
            assert_eq!(
                parse_discovery_answer(&psk, Some(nonce), &bad, source, 8988),
                None,
                "порт {bad_port}"
            );
        }
        // Неканоническая запись порта при каноническом HMAC отклоняется:
        // HMAC проверяется по исходному тексту поля порта.
        for odd in ["+51234", "051234"] {
            let noncanonical =
                build_discovery_answer_v2(&psk, nonce, "Хост", "192.168.43.1", 51234)
                    .replace("51234", odd);
            assert_eq!(
                parse_discovery_answer(&psk, Some(nonce), &noncanonical, source, 8988),
                None,
                "неканонический порт {odd}"
            );
        }
        // Неподдерживаемая версия ответа (3) отклоняется, а не читается как v2.
        let future = format!(
            "TC2A|3|{nonce}|Хост|192.168.43.1|51234|{}",
            discovery_hmac_hex(&psk, &format!("TC2A|3|{nonce}|Хост|192.168.43.1|51234"))
        );
        assert_eq!(
            parse_discovery_answer(&psk, Some(nonce), &future, source, 8988),
            None
        );
        assert_eq!(
            parse_discovery_answer(&psk, Some(nonce), "TC2A|2|too|short", source, 8988),
            None
        );
        // v2 с чужим nonce/источником/PSK отклоняется так же, как v1.
        assert_eq!(
            parse_discovery_answer(&psk, Some("fedcba9876543210"), &v2, source, 8988),
            None
        );
        assert_eq!(
            parse_discovery_answer(
                &psk,
                Some(nonce),
                &v2,
                IpAddr::V4(Ipv4Addr::new(192, 168, 43, 9)),
                8988
            ),
            None
        );
        assert_eq!(
            parse_discovery_answer(&[0x22u8; 32], Some(nonce), &v2, source, 8988),
            None
        );
    }

    #[test]
    fn r10_unreachable_discovery_returns_none_without_endpoint() {
        // Свободный UDP-порт без ответчика: поиск истекает и возвращает None,
        // не предлагая никакого нового адреса/порта.
        let free = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        let closed_port = free.local_addr().unwrap().port();
        drop(free);
        let engine = NetworkEngine::new().unwrap();
        let target = SocketAddr::from(([127, 0, 0, 1], closed_port));
        let found = engine.runtime().block_on(async move {
            let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            find_host_with_socket(socket, &[0x33u8; 32], target, Duration::from_millis(150)).await
        });
        assert_eq!(found, None);
    }

    // ── R06: dedup и ack только после согласованной записи в БД ─────────

    fn r06_receiver(
        path: &std::path::Path,
    ) -> (
        ChatReceiver,
        mpsc::UnboundedReceiver<AppEvent>,
        Arc<Mutex<Store>>,
    ) {
        use trainchat_core::crypto::identity::SoftwareIdentity;
        use trainchat_core::model::RoomSummary;

        let store = Store::open(path).unwrap();
        store
            .upsert_room(&RoomSummary {
                id: "room-r06".into(),
                name: "Комната".into(),
                role: Role::Host,
                psk: Some(vec![5u8; 32]),
                last_connected_at_millis: 1,
                host_address: None,
                port: 8988,
                host_signing_key: None,
            })
            .unwrap();
        let store = Arc::new(Mutex::new(store));
        let identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
        let peer = SoftwareIdentity::generate();
        let (tx, rx) = mpsc::unbounded_channel::<AppEvent>();
        let receiver = ChatReceiver::new(
            "room-r06".into(),
            HOST_ID.into(),
            "Хост".into(),
            identity,
            "guest".into(),
            "Гость".into(),
            peer.public_key(),
            store.clone(),
            tx,
            Arc::new(Mutex::new(HashMap::new())),
        );
        (receiver, rx, store)
    }

    fn r06_incoming(id: &str) -> ChatMessage {
        let mut message = ChatMessage::new_text(id, "room-r06", "входящее", 10, false);
        message.status = MessageStatus::Delivered;
        message.sender_id = Some("guest".into());
        message.sender_name = Some("Гость".into());
        message.sender_key = Some(vec![9u8; 65]);
        message.image = Some(vec![1, 2, 3, 4]);
        message.reactions.insert("👍".into(), 1);
        message
    }

    fn r06_upsert_events(rx: &mut mpsc::UnboundedReceiver<AppEvent>) -> Vec<ChatMessage> {
        let mut out = Vec::new();
        while let Ok(event) = rx.try_recv() {
            if let AppEvent::MessageUpsert { message } = event {
                out.push(message);
            }
        }
        out
    }

    #[test]
    fn write_failure_keeps_message_out_of_dedup_ack_and_ui_until_redelivery() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r06-engine-write.sqlite");
        let (mut recv, mut events, store) = r06_receiver(&path);
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch(
                "CREATE TRIGGER fail_write BEFORE INSERT ON messages
                 WHEN NEW.id = 'm-write-fail'
                 BEGIN SELECT RAISE(ABORT, 'injected write failure'); END;",
            )
            .unwrap();
        }
        let message = r06_incoming("m-write-fail");
        assert!(!recv.finish_message(message.clone()));
        // Откат: dedup не помечен, ack не в очереди, UI-события нет, в БД пусто.
        assert!(!recv.dedup.contains(&message.id));
        assert!(recv.ack_queue.is_empty());
        assert!(r06_upsert_events(&mut events).is_empty());
        assert!(
            store
                .lock()
                .unwrap()
                .load_messages("room-r06")
                .unwrap()
                .is_empty()
        );

        // Лечим причину отказа и доставляем сообщение повторно — ровно одна запись.
        rusqlite::Connection::open(&path)
            .unwrap()
            .execute_batch("DROP TRIGGER fail_write;")
            .unwrap();
        assert!(recv.finish_message(message.clone()));
        assert!(recv.dedup.contains(&message.id));
        assert_eq!(recv.ack_queue.len(), 1);
        assert_eq!(recv.ack_queue[0].0, "m-write-fail");
        assert_eq!(r06_upsert_events(&mut events), vec![message.clone()]);
        let stored = store.lock().unwrap().load_messages("room-r06").unwrap();
        assert_eq!(stored, vec![message.clone()]);

        // Повторная доставка после commit: ни второй записи, ни второго ack/события.
        assert!(!recv.finish_message(message));
        assert_eq!(recv.ack_queue.len(), 1);
        assert!(r06_upsert_events(&mut events).is_empty());
        assert_eq!(
            store
                .lock()
                .unwrap()
                .load_messages("room-r06")
                .unwrap()
                .len(),
            1
        );
    }

    #[test]
    fn commit_failure_keeps_message_out_of_dedup_ack_and_ui_until_redelivery() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r06-engine-commit.sqlite");
        let (mut recv, mut events, store) = r06_receiver(&path);
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch(
                "CREATE TABLE commit_probe(
                     room_id TEXT,
                     message_id TEXT,
                     FOREIGN KEY(room_id, message_id)
                       REFERENCES messages(room_id, id)
                       DEFERRABLE INITIALLY DEFERRED
                 );
                 CREATE TRIGGER fail_commit AFTER INSERT ON messages
                 WHEN NEW.id = 'm-commit-fail'
                 BEGIN
                     INSERT INTO commit_probe VALUES ('missing-room', 'missing-id');
                 END;",
            )
            .unwrap();
        }
        let message = r06_incoming("m-commit-fail");
        assert!(!recv.finish_message(message.clone()));
        assert!(!recv.dedup.contains(&message.id));
        assert!(recv.ack_queue.is_empty());
        assert!(r06_upsert_events(&mut events).is_empty());
        assert!(
            store
                .lock()
                .unwrap()
                .load_messages("room-r06")
                .unwrap()
                .is_empty()
        );

        rusqlite::Connection::open(&path)
            .unwrap()
            .execute_batch("DROP TRIGGER fail_commit;")
            .unwrap();
        assert!(recv.finish_message(message.clone()));
        assert_eq!(r06_upsert_events(&mut events), vec![message.clone()]);
        assert_eq!(
            store.lock().unwrap().load_messages("room-r06").unwrap(),
            vec![message]
        );
    }

    // ── R09: согласованный запуск хоста (AP → адрес → bind → HostReady) ──

    struct R09State {
        hotspot_active: bool,
        active_owner: Option<u64>,
        fail_hotspot: bool,
        block_next_start: bool,
        block_notify: Option<std::sync::mpsc::Sender<u64>>,
        release: Option<std::sync::mpsc::Receiver<()>>,
        started: Vec<u64>,
        stop_calls: Vec<u64>,
    }

    struct R09Platform {
        identity: Arc<dyn DeviceSigner>,
        state: Mutex<R09State>,
        events: crate::platform::EventQueue,
    }

    impl R09Platform {
        fn new() -> Arc<Self> {
            use trainchat_core::crypto::identity::SoftwareIdentity;
            Arc::new(Self {
                identity: Arc::new(SoftwareIdentity::generate()),
                state: Mutex::new(R09State {
                    hotspot_active: false,
                    active_owner: None,
                    fail_hotspot: false,
                    block_next_start: false,
                    block_notify: None,
                    release: None,
                    started: Vec::new(),
                    stop_calls: Vec::new(),
                }),
                events: crate::platform::EventQueue::default(),
            })
        }

        fn arm_block(&self) -> (std::sync::mpsc::Receiver<u64>, std::sync::mpsc::Sender<()>) {
            let (notify_tx, notify_rx) = std::sync::mpsc::channel();
            let (release_tx, release_rx) = std::sync::mpsc::channel();
            let mut state = self.state.lock().unwrap();
            state.block_next_start = true;
            state.block_notify = Some(notify_tx);
            state.release = Some(release_rx);
            (notify_rx, release_tx)
        }

        fn owner(&self) -> Option<u64> {
            self.state.lock().unwrap().active_owner
        }

        fn stop_calls(&self) -> Vec<u64> {
            self.state.lock().unwrap().stop_calls.clone()
        }

        fn started(&self) -> Vec<u64> {
            self.state.lock().unwrap().started.clone()
        }
    }

    impl Platform for R09Platform {
        fn data_dir(&self) -> std::path::PathBuf {
            std::env::temp_dir()
        }
        fn device_name(&self) -> String {
            "R09 Host".into()
        }
        fn device_id(&self) -> String {
            "r09-device".into()
        }
        fn identity(&self) -> Arc<dyn DeviceSigner> {
            self.identity.clone()
        }
        fn attachment_key(&self) -> [u8; 32] {
            [9u8; 32]
        }
        fn take_events(&self) -> Vec<crate::platform::PlatformEvent> {
            self.events.drain()
        }
        fn set_foreground_service(&self, _active: bool, _title: &str, _text: &str) {}
        fn notify_message(&self, _room_id: &str, _action_id: &str, _sender: &str, _text: &str) {}
        fn copy_text(&self, _text: &str) {}

        fn start_hotspot_for(
            &self,
            generation: u64,
        ) -> std::result::Result<WifiCredentials, String> {
            let block = {
                let mut state = self.state.lock().unwrap();
                state.started.push(generation);
                let block = state.block_next_start;
                state.block_next_start = false;
                block
            };
            if block {
                let notify = self.state.lock().unwrap().block_notify.take();
                if let Some(sender) = notify {
                    let _ = sender.send(generation);
                }
                let release = self.state.lock().unwrap().release.take();
                if let Some(receiver) = release {
                    let _ = receiver.recv_timeout(Duration::from_secs(10));
                }
            }
            let mut state = self.state.lock().unwrap();
            if state.fail_hotspot {
                return Err("AP недоступна (тест)".into());
            }
            // Запоздалый Ok старого поколения не должен отбирать владение
            // уже поднятой новой сетью.
            if state.active_owner.is_none() || state.active_owner == Some(generation) {
                state.active_owner = Some(generation);
                state.hotspot_active = true;
            }
            Ok(WifiCredentials {
                ssid: " R09 Spot ".into(),
                passphrase: "pass phrase".into(),
            })
        }

        fn stop_hotspot_for(&self, generation: u64) {
            let mut state = self.state.lock().unwrap();
            state.stop_calls.push(generation);
            if state.active_owner == Some(generation) {
                state.active_owner = None;
                state.hotspot_active = false;
            }
        }

        fn host_bind_address(&self) -> Option<String> {
            let state = self.state.lock().unwrap();
            Some(if state.hotspot_active {
                "127.0.0.2".into()
            } else {
                "127.0.0.1".into()
            })
        }

        fn local_address(&self) -> Option<String> {
            self.host_bind_address()
        }

        fn local_addresses(&self) -> Vec<crate::platform::LocalIfaceAddress> {
            use crate::platform::LocalIfaceAddress;
            let state = self.state.lock().unwrap();
            let mut entries = vec![LocalIfaceAddress {
                interface: "wlan0".into(),
                address: Ipv4Addr::new(127, 0, 0, 1),
                prefix_length: 8,
            }];
            if state.hotspot_active {
                entries.push(LocalIfaceAddress {
                    interface: "ap0".into(),
                    address: Ipv4Addr::new(127, 0, 0, 2),
                    prefix_length: 8,
                });
            }
            entries
        }
    }

    fn r09_config(
        platform: Arc<R09Platform>,
        psk: [u8; 32],
    ) -> (HostConfig, mpsc::UnboundedReceiver<AppEvent>) {
        use trainchat_core::model::RoomSummary;
        let (tx, rx) = mpsc::unbounded_channel();
        let store = Store::open_in_memory().unwrap();
        store
            .upsert_room(&RoomSummary {
                id: "r09-room".into(),
                name: "Комната R09".into(),
                role: Role::Host,
                psk: Some(psk.to_vec()),
                last_connected_at_millis: 1,
                host_address: None,
                port: 0,
                host_signing_key: None,
            })
            .unwrap();
        let cfg = HostConfig {
            room_id: "r09-room".into(),
            psk,
            device_name: "R09 Host".into(),
            identity: platform.identity(),
            platform: platform.clone(),
            store: Arc::new(Mutex::new(store)),
            settings: Arc::new(Mutex::new(AppSettings::default())),
            events: tx,
        };
        (cfg, rx)
    }

    fn r09_wait_ready(
        engine: &NetworkEngine,
        rx: &mut mpsc::UnboundedReceiver<AppEvent>,
    ) -> HostReady {
        engine.runtime().block_on(async {
            let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
            loop {
                let event = tokio::time::timeout_at(deadline, rx.recv())
                    .await
                    .expect("таймаут ожидания HostReady")
                    .expect("канал событий закрыт");
                if let AppEvent::HostReady(ready) = event {
                    return ready;
                }
            }
        })
    }

    fn r09_wait_until(mut condition: impl FnMut() -> bool) {
        let deadline = Instant::now() + Duration::from_secs(5);
        while Instant::now() < deadline {
            if condition() {
                return;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        panic!("условие не выполнилось за 5 с");
    }

    fn r09_free_port(address: &str) -> u16 {
        let listener = std::net::TcpListener::bind((address, 0)).unwrap();
        listener.local_addr().unwrap().port()
    }

    fn r09_discovery_probe(address: &str, port: u16, psk: &[u8; 32]) -> DiscoveredHost {
        let socket = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(3)))
            .unwrap();
        let nonce = "0123456789abcdef";
        let query = build_discovery_query(nonce, psk);
        socket.send_to(query.as_bytes(), (address, port)).unwrap();
        let mut buffer = [0u8; 512];
        let (len, source) = socket.recv_from(&mut buffer).unwrap();
        let text = std::str::from_utf8(&buffer[..len]).unwrap();
        parse_discovery_answer(psk, Some(nonce), text, source.ip(), port).expect("валидный TC2A")
    }

    #[test]
    fn r09_auto_host_waits_for_hotspot_ap_and_publishes_one_ready_result() {
        use trainchat_core::crypto::pairing::PairingPayload;

        let psk = [0x91u8; 32];
        let platform = R09Platform::new();
        let (cfg, mut rx) = r09_config(platform.clone(), psk);
        let engine = NetworkEngine::new().unwrap();
        let preferred = r09_free_port("127.0.0.2");
        let handle = engine.start_host_auto(cfg, preferred);

        let ready = r09_wait_ready(&engine, &mut rx);
        assert_eq!(ready.generation, handle.generation());
        assert_eq!(platform.started(), vec![handle.generation()]);
        // AP поднялась до выбора адреса: listener, фильтр/UDP и QR — на AP.
        assert_eq!(ready.address, "127.0.0.2");
        assert_eq!(ready.port, preferred);
        assert!(!ready.used_fallback_port);
        assert_eq!(handle.bound_port(), Some(preferred));
        assert_eq!(
            handle.bound_addr(),
            Some(std::net::SocketAddr::from(([127, 0, 0, 2], preferred)))
        );
        let wifi = ready.wifi.as_ref().expect("AP должна быть в HostReady");
        assert_eq!(wifi.ssid, " R09 Spot ", "пробелы SSID сохраняются");
        assert_eq!(wifi.passphrase, "pass phrase");

        // QR, запись комнаты и SavedSession строятся из одного HostReady.
        let artifacts = crate::host_ready_artifacts(
            &ready,
            "r09-room",
            "Комната R09",
            psk,
            "R09 Host",
            Some(trainchat_core::crypto::identity::SoftwareIdentity::generate().public_key()),
            1_700_000_000_000,
        )
        .unwrap();
        let payload = PairingPayload::decode(&artifacts.code).unwrap();
        assert_eq!(payload.port, preferred);
        assert_eq!(payload.host_address.as_deref(), Some("127.0.0.2"));
        assert_eq!(payload.wifi_ssid.as_deref(), Some(" R09 Spot "));
        assert_eq!(payload.wifi_password.as_deref(), Some("pass phrase"));
        assert_eq!(artifacts.session.port, preferred);
        assert_eq!(artifacts.session.host_address.as_deref(), Some("127.0.0.2"));
        assert_eq!(artifacts.room.port, preferred);
        assert_eq!(artifacts.room.host_address.as_deref(), Some("127.0.0.2"));

        // UDP-discovery отвечает на том же фактическом адресе/порте.
        let found = r09_discovery_probe(&ready.address, ready.port, &psk);
        assert_eq!(found.address, "127.0.0.2");
        assert_eq!(found.name, "R09 Host");

        handle.stop();
        r09_wait_until(|| platform.owner().is_none());
        assert!(platform.stop_calls().contains(&handle.generation()));
    }

    #[test]
    fn r09_hotspot_failure_falls_back_to_shared_network_consistently() {
        use trainchat_core::crypto::pairing::PairingPayload;

        let psk = [0x92u8; 32];
        let platform = R09Platform::new();
        platform.state.lock().unwrap().fail_hotspot = true;
        let (cfg, mut rx) = r09_config(platform.clone(), psk);
        let engine = NetworkEngine::new().unwrap();
        let preferred = r09_free_port("127.0.0.1");
        let handle = engine.start_host_auto(cfg, preferred);

        let ready = r09_wait_ready(&engine, &mut rx);
        assert!(ready.wifi.is_none());
        assert_eq!(ready.address, "127.0.0.1");
        assert_eq!(ready.port, preferred);
        assert_eq!(
            handle.bound_addr(),
            Some(std::net::SocketAddr::from(([127, 0, 0, 1], preferred)))
        );
        let artifacts = crate::host_ready_artifacts(
            &ready,
            "r09-room",
            "Комната R09",
            psk,
            "R09 Host",
            Some(trainchat_core::crypto::identity::SoftwareIdentity::generate().public_key()),
            1_700_000_000_000,
        )
        .unwrap();
        let payload = PairingPayload::decode(&artifacts.code).unwrap();
        assert_eq!(payload.port, preferred);
        assert_eq!(payload.host_address.as_deref(), Some("127.0.0.1"));
        assert!(payload.wifi_ssid.is_none());
        assert_eq!(artifacts.session.port, preferred);
        assert_eq!(artifacts.session.host_address.as_deref(), Some("127.0.0.1"));
        assert_eq!(artifacts.room.port, preferred);
        assert_eq!(artifacts.room.host_address.as_deref(), Some("127.0.0.1"));
        let found = r09_discovery_probe("127.0.0.1", preferred, &psk);
        assert_eq!(found.address, "127.0.0.1");
        handle.stop();
        // reservation не поднимался — чужой stop не нужен.
        assert!(platform.stop_calls().is_empty());
    }

    #[test]
    fn r09_busy_port_fallback_updates_ready_qr_session_and_discovery() {
        use trainchat_core::crypto::pairing::PairingPayload;

        let psk = [0x93u8; 32];
        let occupied = std::net::TcpListener::bind(("0.0.0.0", 0)).unwrap();
        let preferred = occupied.local_addr().unwrap().port();
        // На Windows 0.0.0.0 и конкретный адрес могут не конфликтовать —
        // занимаем и 127.0.0.2, чтобы порт был занят на обеих ветках bind.
        let _occupied_specific = std::net::TcpListener::bind(("127.0.0.2", preferred)).ok();

        let platform = R09Platform::new();
        let (cfg, mut rx) = r09_config(platform.clone(), psk);
        let engine = NetworkEngine::new().unwrap();
        let handle = engine.start_host_auto(cfg, preferred);

        let ready = r09_wait_ready(&engine, &mut rx);
        assert!(ready.used_fallback_port);
        assert_eq!(ready.preferred_port, preferred);
        assert_ne!(ready.port, preferred);
        assert_eq!(ready.address, "127.0.0.2");
        assert_eq!(handle.bound_port(), Some(ready.port));
        assert_eq!(
            handle.bound_addr(),
            Some(std::net::SocketAddr::from(([127, 0, 0, 2], ready.port)))
        );
        let artifacts = crate::host_ready_artifacts(
            &ready,
            "r09-room",
            "Комната R09",
            psk,
            "R09 Host",
            Some(trainchat_core::crypto::identity::SoftwareIdentity::generate().public_key()),
            1_700_000_000_000,
        )
        .unwrap();
        let payload = PairingPayload::decode(&artifacts.code).unwrap();
        assert_eq!(payload.port, ready.port, "QR обязан нести фактический порт");
        assert_eq!(payload.host_address.as_deref(), Some("127.0.0.2"));
        assert_eq!(artifacts.session.port, ready.port);
        assert_eq!(artifacts.room.port, ready.port);
        // R10: UDP-ответчик слушает стабильный предпочитаемый порт (старый),
        // а v2-ответ сообщает фактический fallback-порт TCP.
        let found = r09_discovery_probe(&ready.address, preferred, &psk);
        assert_eq!(found.address, "127.0.0.2");
        assert_eq!(found.port, ready.port);
        // R10: ответчик также слушает фактический TCP-порт fallback (его
        // знает обновлённый QR) и отвечает legacy v1: гость с новым портом
        // может переоткрыть хост через UDP без нового QR.
        let at_tcp_port = r09_discovery_probe(&ready.address, ready.port, &psk);
        assert_eq!(at_tcp_port.address, "127.0.0.2");
        assert_eq!(at_tcp_port.port, ready.port);
        drop(occupied);
        handle.stop();
    }

    #[test]
    fn r09_cancel_during_hotspot_start_releases_own_reservation_and_never_publishes() {
        let psk = [0x94u8; 32];
        let platform = R09Platform::new();
        let (notify, release) = platform.arm_block();
        let (cfg, mut rx) = r09_config(platform.clone(), psk);
        let engine = NetworkEngine::new().unwrap();
        let preferred = r09_free_port("127.0.0.2");
        let handle = engine.start_host_auto(cfg, preferred);
        let generation = handle.generation();
        assert_eq!(
            notify.recv_timeout(Duration::from_secs(3)).unwrap(),
            generation
        );
        // Пока AP/привязка не готовы, данные слушателя не публикуются.
        assert_eq!(handle.bound_port(), None);
        assert_eq!(handle.bound_addr(), None);
        handle.stop();
        // Отпускаем «запоздалый callback» AP: задача обязана освободить
        // reservation своего поколения и не выдать HostReady.
        release.send(()).unwrap();
        r09_wait_until(|| platform.stop_calls().contains(&generation));
        assert_eq!(platform.owner(), None);
        assert_eq!(platform.stop_calls(), vec![generation]);
        assert_eq!(handle.bound_port(), None);
        assert_eq!(handle.bound_addr(), None);
        let events = engine.runtime().block_on(async {
            tokio::time::sleep(Duration::from_millis(150)).await;
            let mut ready_events = Vec::new();
            while let Ok(event) = rx.try_recv() {
                if let AppEvent::HostReady(ready) = event {
                    ready_events.push(ready);
                }
            }
            ready_events
        });
        assert!(
            events.is_empty(),
            "отменённый запуск не должен публиковать HostReady"
        );
    }

    #[test]
    fn r09_late_old_generation_hotspot_callback_does_not_stop_new_session() {
        let psk = [0x95u8; 32];
        let platform = R09Platform::new();
        let (notify, release) = platform.arm_block();
        let engine = NetworkEngine::new().unwrap();

        let (cfg1, mut rx1) = r09_config(platform.clone(), psk);
        let preferred1 = r09_free_port("127.0.0.2");
        let handle1 = engine.start_host_auto(cfg1, preferred1);
        let gen1 = handle1.generation();
        assert_eq!(notify.recv_timeout(Duration::from_secs(3)).unwrap(), gen1);
        handle1.stop();

        // Новая сессия успевает подняться и получить готовность, пока старый
        // запуск всё ещё ждёт блокирующий callback AP.
        let (cfg2, mut rx2) = r09_config(platform.clone(), psk);
        let preferred2 = r09_free_port("127.0.0.2");
        let handle2 = engine.start_host_auto(cfg2, preferred2);
        let gen2 = handle2.generation();
        assert_ne!(gen1, gen2);
        let ready2 = r09_wait_ready(&engine, &mut rx2);
        assert_eq!(ready2.generation, gen2);
        assert_eq!(platform.owner(), Some(gen2));
        assert_eq!(
            handle2.bound_addr(),
            Some(std::net::SocketAddr::from(([127, 0, 0, 2], preferred2)))
        );

        // Запоздалый callback старого запуска: его stop не должен погасить
        // reservation и комнату нового поколения.
        release.send(()).unwrap();
        r09_wait_until(|| platform.stop_calls().contains(&gen1));
        assert_eq!(
            platform.owner(),
            Some(gen2),
            "новая AP должна остаться активной"
        );
        assert_eq!(handle2.bound_port(), Some(preferred2));
        let old_ready = engine.runtime().block_on(async {
            tokio::time::sleep(Duration::from_millis(150)).await;
            let mut found = Vec::new();
            while let Ok(event) = rx1.try_recv() {
                if let AppEvent::HostReady(ready) = event {
                    found.push(ready);
                }
            }
            found
        });
        assert!(
            old_ready.is_empty(),
            "старое поколение не публикует HostReady"
        );
        handle2.stop();
        r09_wait_until(|| platform.owner().is_none());
    }

    // ── R11: сроки сборки фото по монотонным часам ──────────────────────

    fn r11_png(width: u32, height: u32) -> Vec<u8> {
        let mut bytes = vec![0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];
        bytes.extend_from_slice(&13u32.to_be_bytes());
        bytes.extend_from_slice(b"IHDR");
        bytes.extend_from_slice(&width.to_be_bytes());
        bytes.extend_from_slice(&height.to_be_bytes());
        bytes.extend_from_slice(&[8, 6, 0, 0, 0]);
        bytes.extend_from_slice(&[0, 0, 0, 0]);
        bytes
    }

    fn r11_photo_receiver() -> (
        ChatReceiver,
        mpsc::UnboundedReceiver<AppEvent>,
        Arc<Mutex<Store>>,
        trainchat_core::crypto::identity::SoftwareIdentity,
        Arc<AtomicU64>,
    ) {
        use trainchat_core::crypto::identity::SoftwareIdentity;
        use trainchat_core::model::RoomSummary;

        let store = Store::open_in_memory().unwrap();
        store
            .upsert_room(&RoomSummary {
                id: "room-r11".into(),
                name: "Комната".into(),
                role: Role::Host,
                psk: Some(vec![5u8; 32]),
                last_connected_at_millis: 1,
                host_address: None,
                port: 8988,
                host_signing_key: None,
            })
            .unwrap();
        let store = Arc::new(Mutex::new(store));
        let identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
        let peer = SoftwareIdentity::generate();
        let (tx, rx) = mpsc::unbounded_channel::<AppEvent>();
        let mut receiver = ChatReceiver::new(
            "room-r11".into(),
            HOST_ID.into(),
            "Хост".into(),
            identity,
            "guest".into(),
            "Гость".into(),
            peer.public_key(),
            store.clone(),
            tx,
            Arc::new(Mutex::new(HashMap::new())),
        );
        let (clock, millis) = ChatClock::manual();
        receiver.clock = clock;
        (receiver, rx, store, peer, millis)
    }

    fn r11_header(
        recv: &mut ChatReceiver,
        peer: &trainchat_core::crypto::identity::SoftwareIdentity,
        id: &str,
        chunks: u32,
        image: Option<&[u8]>,
    ) -> bool {
        let payload = signing::chat_payload(id, "фото", 10, None, image, Some("guest"));
        let signature = signing::sign(peer, &payload).unwrap();
        recv.handle_chat(
            id.to_string(),
            "фото".into(),
            10,
            None,
            None,
            Some(chunks),
            Some("guest".into()),
            Some("Гость".into()),
            Some(Bytes(peer.public_key())),
            Some(signature),
        )
    }

    fn r11_chunk(
        recv: &mut ChatReceiver,
        peer: &trainchat_core::crypto::identity::SoftwareIdentity,
        id: &str,
        index: u32,
        total: u32,
        data: &[u8],
    ) -> bool {
        let payload = signing::chunk_payload(id, index, total, data, Some("guest"));
        let signature = signing::sign(peer, &payload).unwrap();
        recv.handle_chunk(
            id.to_string(),
            index,
            total,
            Bytes(data.to_vec()),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(signature),
        )
    }

    #[test]
    fn r11_pending_photos_expire_by_monotonic_clock_and_accept_new_without_reconnect() {
        let (mut recv, _events, store, peer, millis) = r11_photo_receiver();
        for index in 0..16 {
            assert!(r11_header(&mut recv, &peer, &format!("p{index}"), 2, None));
        }
        assert_eq!(recv.pending.len(), 16);
        assert_eq!(recv.assembler.pending_count(), 0);
        assert!(!r11_header(&mut recv, &peer, "overflow", 2, None));
        // Одна часть первого фото удерживает байты в ImageAssembler.
        assert!(r11_chunk(&mut recv, &peer, "p0", 0, 2, &[1, 2, 3]));
        assert_eq!(recv.assembler.pending_count(), 1);
        assert_eq!(recv.assembler.pending_bytes(), 3);

        // До TTL слоты заняты: новый заголовок отклоняется.
        millis.store(
            (IMAGE_ASSEMBLY_TTL - Duration::from_millis(1)).as_millis() as u64,
            Ordering::Relaxed,
        );
        assert!(!r11_header(&mut recv, &peer, "still-full", 2, None));
        assert_eq!(recv.pending.len(), 16);

        // Ровно на границе TTL синхронная очистка срабатывает по первому же
        // обращению (поздняя часть), удаляя и заголовки, и части.
        millis.store(IMAGE_ASSEMBLY_TTL.as_millis() as u64, Ordering::Relaxed);
        assert!(!r11_chunk(&mut recv, &peer, "p0", 1, 2, &[4]));
        assert_eq!(recv.pending.len(), 0);
        assert_eq!(recv.assembler.pending_count(), 0);
        assert_eq!(recv.assembler.pending_bytes(), 0);

        // Слоты свободны без reconnect: новое фото принимается и собирается.
        let image = r11_png(64, 48);
        assert!(r11_header(&mut recv, &peer, "fresh", 1, Some(&image)));
        assert_eq!(recv.pending.len(), 1);
        assert!(r11_chunk(&mut recv, &peer, "fresh", 0, 1, &image));
        assert_eq!(recv.pending.len(), 0);
        assert_eq!(recv.assembler.pending_count(), 0);
        assert_eq!(recv.assembler.pending_bytes(), 0);
        let stored = store.lock().unwrap().load_messages("room-r11").unwrap();
        assert_eq!(stored.len(), 1);
        assert_eq!(stored[0].image.as_deref(), Some(image.as_slice()));

        // Поздняя часть уже завершённого (в dedup) фото отклоняется без мусора.
        assert!(!r11_chunk(&mut recv, &peer, "fresh", 0, 1, &image));
        assert_eq!(recv.assembler.pending_count(), 0);
        assert_eq!(recv.assembler.pending_bytes(), 0);
    }

    #[test]
    fn r11_photo_finish_cancel_expiry_and_disconnect_clear_both_maps_and_bytes() {
        let (mut recv, _events, _store, peer, millis) = r11_photo_receiver();

        // Успех: заголовок + все части -> обе записи удалены, байты свободны.
        let image = r11_png(64, 48);
        let half = image.len().div_ceil(2);
        let chunks = split_image_chunks(&image, half).unwrap();
        assert_eq!(chunks.len(), 2);
        assert!(r11_header(&mut recv, &peer, "ok", 2, Some(&image)));
        assert!(r11_chunk(&mut recv, &peer, "ok", 0, 2, &chunks[0]));
        assert_eq!(recv.pending.len(), 1);
        assert_eq!(recv.assembler.pending_count(), 1);
        assert_eq!(recv.assembler.pending_bytes(), chunks[0].len());
        assert!(r11_chunk(&mut recv, &peer, "ok", 1, 2, &chunks[1]));
        assert_eq!(recv.pending.len(), 0);
        assert_eq!(recv.assembler.pending_count(), 0);
        assert_eq!(recv.assembler.pending_bytes(), 0);

        // Отмена ошибкой (несовпадение total / плохая подпись части).
        assert!(r11_header(&mut recv, &peer, "cancel-total", 2, None));
        assert!(r11_chunk(
            &mut recv,
            &peer,
            "cancel-total",
            0,
            2,
            &[1, 2, 3]
        ));
        assert!(!r11_chunk(&mut recv, &peer, "cancel-total", 1, 3, &[4, 5]));
        assert_eq!(recv.pending.len(), 0);
        assert_eq!(recv.assembler.pending_count(), 0);
        assert_eq!(recv.assembler.pending_bytes(), 0);

        assert!(r11_header(&mut recv, &peer, "cancel-sign", 2, None));
        let good_payload = signing::chunk_payload("cancel-sign", 0, 2, &[7, 8], Some("guest"));
        let good_sig = signing::sign(&peer, &good_payload).unwrap();
        assert!(recv.handle_chunk(
            "cancel-sign".into(),
            0,
            2,
            Bytes(vec![7, 8]),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(good_sig),
        ));
        assert_eq!(recv.assembler.pending_bytes(), 2);
        assert!(!r11_chunk(&mut recv, &peer, "cancel-sign", 1, 2, &[9]));
        assert_eq!(recv.pending.len(), 0);
        assert_eq!(recv.assembler.pending_count(), 0);
        assert_eq!(recv.assembler.pending_bytes(), 0);

        // Активность продлевает срок и для заголовка, и для частей; на тике
        // (expire_photos) просроченное удаляется синхронно.
        assert!(r11_header(&mut recv, &peer, "slow", 3, None));
        assert!(r11_chunk(&mut recv, &peer, "slow", 0, 3, &[1, 2]));
        let halfway = (IMAGE_ASSEMBLY_TTL / 2).as_millis() as u64;
        millis.store(halfway, Ordering::Relaxed);
        assert!(r11_chunk(&mut recv, &peer, "slow", 1, 3, &[3, 4, 5]));
        assert_eq!(recv.assembler.pending_bytes(), 5);
        // Исходный дедлайн (t0+TTL) уже прошёл, но активность в t0+TTL/2
        // продлила срок обеих записей.
        millis.store(
            IMAGE_ASSEMBLY_TTL.as_millis() as u64 + 100,
            Ordering::Relaxed,
        );
        recv.expire_photos();
        assert_eq!(recv.pending.len(), 1);
        assert_eq!(recv.assembler.pending_count(), 1);
        assert_eq!(recv.assembler.pending_bytes(), 5);
        // Поздняя часть после истечения продлённого срока отклоняется, запись
        // в ImageAssembler не остаётся.
        millis.store(
            halfway + IMAGE_ASSEMBLY_TTL.as_millis() as u64,
            Ordering::Relaxed,
        );
        assert!(!r11_chunk(&mut recv, &peer, "slow", 2, 3, &[6]));
        assert_eq!(recv.pending.len(), 0);
        assert_eq!(recv.assembler.pending_count(), 0);
        assert_eq!(recv.assembler.pending_bytes(), 0);

        // Разрыв соединения: ChatReceiver соединения уничтожается, новое
        // соединение начинает с нуля и принимает фото без остатков старого.
        assert!(r11_header(&mut recv, &peer, "before-drop", 2, None));
        assert!(r11_chunk(&mut recv, &peer, "before-drop", 0, 2, &[9, 9, 9]));
        assert_eq!(recv.assembler.pending_bytes(), 3);
        drop(recv);
        let (mut next, _events2, _store2, next_peer, _millis2) = r11_photo_receiver();
        assert_eq!(next.pending.len(), 0);
        assert_eq!(next.assembler.pending_count(), 0);
        assert_eq!(next.assembler.pending_bytes(), 0);
        assert!(r11_header(&mut next, &next_peer, "after-drop", 2, None));
        assert!(r11_chunk(&mut next, &next_peer, "after-drop", 0, 2, &[1]));
        assert_eq!(next.pending.len(), 1);
        assert_eq!(next.assembler.pending_bytes(), 1);
    }

    // ── R27: точечное чтение сообщения и Ok(None)/Err в обработчиках ─────

    fn r27_receiver(
        path: &std::path::Path,
    ) -> (
        ChatReceiver,
        mpsc::UnboundedReceiver<AppEvent>,
        Arc<Mutex<Store>>,
        trainchat_core::crypto::identity::SoftwareIdentity,
    ) {
        use trainchat_core::crypto::identity::SoftwareIdentity;
        use trainchat_core::model::RoomSummary;

        let mut store = Store::open(path).unwrap();
        store.set_at_rest_key([7u8; 32]).unwrap();
        store
            .upsert_room(&RoomSummary {
                id: "room-r27".into(),
                name: "R27".into(),
                role: Role::Host,
                psk: Some(vec![5u8; 32]),
                last_connected_at_millis: 1,
                host_address: None,
                port: 8988,
                host_signing_key: None,
            })
            .unwrap();
        let store = Arc::new(Mutex::new(store));
        let identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
        let peer = SoftwareIdentity::generate();
        let (tx, rx) = mpsc::unbounded_channel::<AppEvent>();
        let receiver = ChatReceiver::new(
            "room-r27".into(),
            HOST_ID.into(),
            "Хост".into(),
            identity,
            "guest".into(),
            "Гость".into(),
            peer.public_key(),
            store.clone(),
            tx,
            Arc::new(Mutex::new(HashMap::new())),
        );
        (receiver, rx, store, peer)
    }

    fn r27_incoming(
        id: &str,
        peer: &trainchat_core::crypto::identity::SoftwareIdentity,
    ) -> ChatMessage {
        let mut message = ChatMessage::new_text(id, "room-r27", "входящее", 10, false);
        message.status = MessageStatus::Delivered;
        message.sender_id = Some("guest".into());
        message.sender_name = Some("Гость".into());
        message.sender_key = Some(peer.public_key());
        message
    }

    fn r27_events(rx: &mut mpsc::UnboundedReceiver<AppEvent>) -> Vec<AppEvent> {
        let mut out = Vec::new();
        while let Ok(event) = rx.try_recv() {
            if matches!(event, AppEvent::Log { .. }) {
                continue;
            }
            out.push(event);
        }
        out
    }

    fn r27_sign(
        peer: &trainchat_core::crypto::identity::SoftwareIdentity,
        payload: &[u8],
    ) -> Bytes {
        signing::sign(peer, payload).unwrap()
    }

    #[test]
    fn r27_ack_uses_message_metadata_and_distinguishes_missing_and_read_error() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r27-ack.sqlite");
        let (mut recv, mut events, store, peer) = r27_receiver(&path);
        {
            let store = store.lock().unwrap();
            let own = ChatMessage::new_text("m-own", "room-r27", "своё", 1, true);
            store.upsert_message(&own).unwrap();
            let mut read = ChatMessage::new_text("m-read", "room-r27", "прочитано", 2, true);
            read.status = MessageStatus::Read;
            store.upsert_message(&read).unwrap();
            let mut deleted = ChatMessage::new_text("m-deleted", "room-r27", "", 3, true);
            deleted.deleted = true;
            store.upsert_message(&deleted).unwrap();
            let other = r27_incoming("m-other", &peer);
            store.upsert_message(&other).unwrap();
            // Повреждённая соседняя строка не мешает ack здоровых сообщений.
            let corrupt = ChatMessage::new_text("m-corrupt", "room-r27", "x", 4, false);
            store.upsert_message(&corrupt).unwrap();
        }
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute(
                "UPDATE messages SET text = 'tcenc:v1:broken' WHERE room_id = 'room-r27' AND id = 'm-corrupt'",
                [],
            )
            .unwrap();
        }
        let ids: Vec<String> = ["m-own", "m-missing", "m-read", "m-deleted", "m-other"]
            .into_iter()
            .map(String::from)
            .collect();
        let payload = signing::ack_payload(&ids, false, Some("guest"), Some(HOST_ID));
        let sig = r27_sign(&peer, &payload);
        assert!(recv.handle_ack(
            ids,
            false,
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(HOST_ID.into()),
            Some(sig),
        ));
        let events_out = r27_events(&mut events);
        assert_eq!(events_out.len(), 1);
        match &events_out[0] {
            AppEvent::Ack { ids, read } => {
                assert!(!read);
                assert_eq!(ids, &vec!["m-own".to_string(), "m-missing".to_string()]);
            }
            other => panic!("unexpected event: {other:?}"),
        }

        // Ошибка чтения БД: ack не применяется и событие не отправляется.
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch("ALTER TABLE messages RENAME TO messages_r27_bak;")
                .unwrap();
        }
        let ids = vec!["m-own".to_string()];
        let payload = signing::ack_payload(&ids, false, Some("guest"), Some(HOST_ID));
        let sig = r27_sign(&peer, &payload);
        assert!(recv.handle_ack(
            ids,
            false,
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(HOST_ID.into()),
            Some(sig),
        ));
        assert!(r27_events(&mut events).is_empty());
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch("ALTER TABLE messages_r27_bak RENAME TO messages;")
                .unwrap();
        }
        assert_eq!(
            store
                .lock()
                .unwrap()
                .message("room-r27", "m-own")
                .unwrap()
                .unwrap()
                .status,
            MessageStatus::Sending
        );
    }

    #[test]
    fn r27_edit_and_delete_distinguish_missing_read_error_and_write_error() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r27-edit-delete.sqlite");
        let (mut recv, mut events, store, peer) = r27_receiver(&path);
        for id in ["m-edit", "m-del", "m-del2"] {
            store
                .lock()
                .unwrap()
                .upsert_message(&r27_incoming(id, &peer))
                .unwrap();
        }

        // Успешная правка.
        let payload = signing::edit_payload("m-edit", "новый", Some("guest"));
        let sig = r27_sign(&peer, &payload);
        assert!(recv.handle_edit(
            "m-edit".into(),
            "новый".into(),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(sig),
        ));
        let out = r27_events(&mut events);
        assert!(
            matches!(&out[0], AppEvent::MessageEdited { id, text, .. } if id == "m-edit" && text == "новый")
        );
        assert_eq!(
            store
                .lock()
                .unwrap()
                .message("room-r27", "m-edit")
                .unwrap()
                .unwrap()
                .text,
            "новый"
        );

        // Отсутствующее сообщение (Ok(None)).
        let payload = signing::edit_payload("absent", "x", Some("guest"));
        let sig = r27_sign(&peer, &payload);
        assert!(!recv.handle_edit(
            "absent".into(),
            "x".into(),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(sig),
        ));
        assert!(r27_events(&mut events).is_empty());

        // Ошибка записи правки: откат, без события, повтор после лечения.
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch(
                "CREATE TRIGGER fail_edit BEFORE UPDATE ON messages
                 WHEN OLD.id = 'm-edit'
                 BEGIN SELECT RAISE(ABORT, 'injected edit failure'); END;",
            )
            .unwrap();
        }
        let payload = signing::edit_payload("m-edit", "отказ", Some("guest"));
        let sig = r27_sign(&peer, &payload);
        assert!(!recv.handle_edit(
            "m-edit".into(),
            "отказ".into(),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(sig),
        ));
        assert!(r27_events(&mut events).is_empty());
        assert_eq!(
            store
                .lock()
                .unwrap()
                .message("room-r27", "m-edit")
                .unwrap()
                .unwrap()
                .text,
            "новый"
        );
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch("DROP TRIGGER fail_edit;").unwrap();
        }
        let payload = signing::edit_payload("m-edit", "после лечения", Some("guest"));
        let sig = r27_sign(&peer, &payload);
        assert!(recv.handle_edit(
            "m-edit".into(),
            "после лечения".into(),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(sig),
        ));
        assert!(matches!(
            r27_events(&mut events).as_slice(),
            [AppEvent::MessageEdited { .. }]
        ));

        // Ошибка чтения правки и удаления: false, без событий.
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch("ALTER TABLE messages RENAME TO messages_r27_bak;")
                .unwrap();
        }
        let payload = signing::edit_payload("m-edit", "при ошибке чтения", Some("guest"));
        let sig = r27_sign(&peer, &payload);
        assert!(!recv.handle_edit(
            "m-edit".into(),
            "при ошибке чтения".into(),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(sig),
        ));
        let payload = signing::delete_payload("m-del", Some("guest"));
        let sig = r27_sign(&peer, &payload);
        assert!(!recv.handle_delete(
            "m-del".into(),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(sig),
        ));
        assert!(r27_events(&mut events).is_empty());
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch("ALTER TABLE messages_r27_bak RENAME TO messages;")
                .unwrap();
        }

        // Успешное удаление и отсутствующее сообщение.
        let payload = signing::delete_payload("m-del", Some("guest"));
        let sig = r27_sign(&peer, &payload);
        assert!(recv.handle_delete(
            "m-del".into(),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(sig),
        ));
        assert!(matches!(
            r27_events(&mut events).as_slice(),
            [AppEvent::MessageDeleted { id }] if id == "m-del"
        ));
        assert!(
            store
                .lock()
                .unwrap()
                .message("room-r27", "m-del")
                .unwrap()
                .unwrap()
                .deleted
        );
        let payload = signing::delete_payload("absent", Some("guest"));
        let sig = r27_sign(&peer, &payload);
        assert!(!recv.handle_delete(
            "absent".into(),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(sig),
        ));
        assert!(r27_events(&mut events).is_empty());

        // Ошибка записи удаления: запись цела, события нет, повтор успешен.
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch(
                "CREATE TRIGGER fail_delete BEFORE UPDATE ON messages
                 WHEN OLD.id = 'm-del2'
                 BEGIN SELECT RAISE(ABORT, 'injected delete failure'); END;",
            )
            .unwrap();
        }
        let payload = signing::delete_payload("m-del2", Some("guest"));
        let sig = r27_sign(&peer, &payload);
        assert!(!recv.handle_delete(
            "m-del2".into(),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(sig),
        ));
        assert!(r27_events(&mut events).is_empty());
        assert!(
            !store
                .lock()
                .unwrap()
                .message("room-r27", "m-del2")
                .unwrap()
                .unwrap()
                .deleted
        );
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch("DROP TRIGGER fail_delete;").unwrap();
        }
        let payload = signing::delete_payload("m-del2", Some("guest"));
        let sig = r27_sign(&peer, &payload);
        assert!(recv.handle_delete(
            "m-del2".into(),
            Some("guest".into()),
            Some(Bytes(peer.public_key())),
            Some(sig),
        ));
        assert!(matches!(
            r27_events(&mut events).as_slice(),
            [AppEvent::MessageDeleted { id }] if id == "m-del2"
        ));
        assert!(
            store
                .lock()
                .unwrap()
                .message("room-r27", "m-del2")
                .unwrap()
                .unwrap()
                .deleted
        );
    }

    #[test]
    fn r27_reactions_distinguish_missing_read_error_and_write_error() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("r27-reactions.sqlite");
        let (mut recv, mut events, store, peer) = r27_receiver(&path);
        for id in ["m-react", "m-react2"] {
            store
                .lock()
                .unwrap()
                .upsert_message(&r27_incoming(id, &peer))
                .unwrap();
        }
        let add = |recv: &mut ChatReceiver, peer: &_, id: &str, emoji: &str| {
            let payload = signing::reaction_payload(id, emoji, Some("guest"));
            let sig = r27_sign(peer, &payload);
            recv.handle_reaction(
                id.into(),
                emoji.into(),
                Some("guest".into()),
                Some(Bytes(peer.public_key())),
                Some(sig),
            )
        };
        let remove = |recv: &mut ChatReceiver, peer: &_, id: &str, emoji: &str| {
            let payload = signing::reaction_remove_payload(id, emoji);
            let sig = r27_sign(peer, &payload);
            recv.handle_reaction_remove(
                id.into(),
                emoji.into(),
                Some("guest".into()),
                Some(Bytes(peer.public_key())),
                Some(sig),
            )
        };

        // Успешная реакция и повтор кадра без второго события/счётчика.
        assert!(add(&mut recv, &peer, "m-react", "ok"));
        assert!(matches!(
            r27_events(&mut events).as_slice(),
            [AppEvent::ReactionAdded { id, emoji }] if id == "m-react" && emoji == "ok"
        ));
        assert_eq!(
            store
                .lock()
                .unwrap()
                .message("room-r27", "m-react")
                .unwrap()
                .unwrap()
                .reactions["ok"],
            1
        );
        assert!(add(&mut recv, &peer, "m-react", "ok"));
        assert!(r27_events(&mut events).is_empty());
        assert_eq!(
            store
                .lock()
                .unwrap()
                .message("room-r27", "m-react")
                .unwrap()
                .unwrap()
                .reactions["ok"],
            1
        );

        // Отсутствующее сообщение.
        assert!(!add(&mut recv, &peer, "absent", "ok"));
        assert!(r27_events(&mut events).is_empty());

        // Ошибка записи реакции: событие не отправляется, авторство не
        // фиксируется, повтор после лечения проходит.
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch(
                "CREATE TRIGGER fail_reaction BEFORE INSERT ON reactions
                 WHEN NEW.message_id = 'm-react2'
                 BEGIN SELECT RAISE(ABORT, 'injected reaction failure'); END;",
            )
            .unwrap();
        }
        assert!(!add(&mut recv, &peer, "m-react2", "ok"));
        assert!(r27_events(&mut events).is_empty());
        assert!(
            store
                .lock()
                .unwrap()
                .message("room-r27", "m-react2")
                .unwrap()
                .unwrap()
                .reactions
                .is_empty()
        );
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch("DROP TRIGGER fail_reaction;").unwrap();
        }
        assert!(add(&mut recv, &peer, "m-react2", "ok"));
        assert!(matches!(
            r27_events(&mut events).as_slice(),
            [AppEvent::ReactionAdded { id, emoji }] if id == "m-react2" && emoji == "ok"
        ));

        // Ошибка чтения: false, без событий.
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch("ALTER TABLE messages RENAME TO messages_r27_bak;")
                .unwrap();
        }
        assert!(!add(&mut recv, &peer, "m-react", "new"));
        assert!(!remove(&mut recv, &peer, "m-react", "ok"));
        assert!(r27_events(&mut events).is_empty());
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch("ALTER TABLE messages_r27_bak RENAME TO messages;")
                .unwrap();
        }

        // Ошибка записи снятия реакции: событие не отправляется, авторство
        // сохраняется; повтор после лечения снимает реакцию.
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch(
                "CREATE TRIGGER fail_reaction_remove BEFORE UPDATE ON reactions
                 WHEN OLD.message_id = 'm-react' AND OLD.emoji = 'ok'
                 BEGIN SELECT RAISE(ABORT, 'injected reaction remove failure'); END;",
            )
            .unwrap();
        }
        assert!(!remove(&mut recv, &peer, "m-react", "ok"));
        assert!(r27_events(&mut events).is_empty());
        assert_eq!(
            store
                .lock()
                .unwrap()
                .message("room-r27", "m-react")
                .unwrap()
                .unwrap()
                .reactions["ok"],
            1
        );
        {
            let raw = rusqlite::Connection::open(&path).unwrap();
            raw.execute_batch("DROP TRIGGER fail_reaction_remove;")
                .unwrap();
        }
        assert!(remove(&mut recv, &peer, "m-react", "ok"));
        assert!(matches!(
            r27_events(&mut events).as_slice(),
            [AppEvent::ReactionRemoved(id, emoji, reactor)] if id == "m-react" && emoji == "ok" && reactor == "guest"
        ));
        assert!(
            store
                .lock()
                .unwrap()
                .message("room-r27", "m-react")
                .unwrap()
                .unwrap()
                .reactions
                .is_empty()
        );

        // Повтор снятия без авторства отклоняется.
        assert!(!remove(&mut recv, &peer, "m-react", "ok"));
        assert!(r27_events(&mut events).is_empty());
    }
}
