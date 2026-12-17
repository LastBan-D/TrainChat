//! Сетевой движок: хост-сервер и гость, чат, подписи, синхронизация плеера.
//!
//! Движок ничего не знает про Slint: он общается с UI событиями [`AppEvent`]
//! и принимает сообщения через [`SessionHandle`]. Вся криптография, кадры и
//! хранилище — из `trainchat-core`.

use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, oneshot, watch};
use tokio::task::JoinSet;
use tokio::time::{MissedTickBehavior, interval, timeout};

use trainchat_core::chat::{
    BoundedDedupSet, IMAGE_CHUNK_BYTES, ImageAssembler, MAX_IMAGE_CHUNKS, needs_chunks,
    split_image_chunks, validate_image,
};
use trainchat_core::crypto::identity::{
    DeviceSigner, VerifyingKeyCache, validate_public_key, verify_signature,
};
use trainchat_core::crypto::signing;
use trainchat_core::diagnostics::LogLevel;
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

use crate::events::{AppEvent, ConnectionStatus, now_nanos};
use crate::platform::Platform;
use crate::settings::AppSettings;

/// Стабильный идентификатор хоста в протоколе (у гостя — его device_id).
pub const HOST_ID: &str = "host";
/// Сколько хост ждёт решения пользователя по запросу нового гостя.
pub const HOST_APPROVAL_TIMEOUT: Duration = Duration::from_secs(45);
/// Гость ждёт чуть дольше хоста, чтобы успеть получить `Error` об отказе
/// или таймауте, а не оборвать ожидание первым.
pub const GUEST_APPROVAL_TIMEOUT: Duration = Duration::from_secs(60);
/// Сколько хост ждёт завершения TCP-рукопожатия нового клиента.
const HOST_PREAUTH_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(3);
/// Сколько хост ждёт Hello после завершения рукопожатия.
const HOST_PREAUTH_HELLO_TIMEOUT: Duration = Duration::from_secs(4);
/// Максимум одновременных TCP-попыток до подтверждения (pre-auth).
const PREAUTH_MAX_TOTAL: usize = 4;
/// Не больше двух одновременных pre-auth попыток с одного IP.
const PREAUTH_MAX_PER_IP: usize = 2;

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

#[derive(Clone)]
pub struct SessionHandle {
    pub room_id: String,
    pub role: Role,
    pub local_id: String,
    pub outgoing: Arc<RwLock<Option<mpsc::UnboundedSender<Message>>>>,
    pub media: Arc<Mutex<Option<MediaInfo>>>,
    pub peer_id: Arc<RwLock<Option<String>>>,
    /// Канал решения хоста по текущему запросу на подключение.
    approval: Arc<Mutex<Option<oneshot::Sender<bool>>>>,
    shutdown: watch::Sender<bool>,
}

impl SessionHandle {
    pub fn send(&self, message: Message) -> bool {
        let sender = self
            .outgoing
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone();
        match sender {
            Some(sender) => sender.send(message).is_ok(),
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

    /// Запускает хост-сервер на уже привязанном слушателе.
    pub fn start_host(
        &self,
        cfg: HostConfig,
        listener: std::net::TcpListener,
    ) -> CoreResult<SessionHandle> {
        let _guard = self.runtime.enter();
        listener.set_nonblocking(true)?;
        let listener = TcpListener::from_std(listener)?;
        let (shutdown_tx, shutdown_rx) = watch::channel(false);
        let outgoing: Arc<RwLock<Option<mpsc::UnboundedSender<Message>>>> =
            Arc::new(RwLock::new(None));
        let media: Arc<Mutex<Option<MediaInfo>>> = Arc::new(Mutex::new(None));
        let peer_id: Arc<RwLock<Option<String>>> = Arc::new(RwLock::new(None));
        let approval = Arc::new(Mutex::new(None));

        let handle = SessionHandle {
            room_id: cfg.room_id.clone(),
            role: Role::Host,
            local_id: HOST_ID.to_string(),
            outgoing: outgoing.clone(),
            media: media.clone(),
            peer_id: peer_id.clone(),
            approval: approval.clone(),
            shutdown: shutdown_tx,
        };

        self.runtime.spawn(async move {
            let events = cfg.events.clone();
            let mut shutdown_rx = shutdown_rx;
            send_status(&events, ConnectionStatus::Waiting);
            send_log(&events, LogLevel::Info, "хост: сервер запущен, ожидание гостя");

            let limiter = Arc::new(PreAuthLimiter::new(
                PREAUTH_MAX_TOTAL,
                PREAUTH_MAX_PER_IP,
            ));
            // Рукопожатие и Hello выполняются в отдельных задачах: молчащий
            // TCP-клиент не должен блокировать accept и мешать легальному гостю.
            let mut preauth: JoinSet<PreAuthResult> = JoinSet::new();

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
                        let Some(joined) = joined else {
                            continue;
                        };
                        match joined {
                            Ok(Ok(candidate)) => {
                                // Успешное рукопожатие: остальные pre-auth
                                // попытки больше не нужны. Гасим их до approval,
                                // чтобы не было параллельных запросов и висящих
                                // гостей, и только потом спрашиваем пользователя.
                                cancel_preauth_attempts(&mut preauth).await;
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
                                        run_host_connection(
                                            cfg.clone(),
                                            stream,
                                            guest,
                                            &outgoing,
                                            &media,
                                            shutdown_rx.clone(),
                                        )
                                        .await;
                                        *outgoing.write().unwrap_or_else(|p| p.into_inner()) = None;
                                        *peer_id.write().unwrap_or_else(|p| p.into_inner()) = None;
                                        if *shutdown_rx.borrow() {
                                            break;
                                        }
                                        send_status(&events, ConnectionStatus::Waiting);
                                    }
                                    HostApproval::Rejected(reason) => {
                                        send_log(
                                            &events,
                                            LogLevel::Warn,
                                            &format!("хост: гость отклонён: {reason}"),
                                        );
                                        send_status(&events, ConnectionStatus::Waiting);
                                    }
                                    HostApproval::Shutdown => break,
                                }
                            }
                            Ok(Err(error)) => {
                                send_log(
                                    &events,
                                    LogLevel::Warn,
                                    &format!("хост: гость отклонён: {error}"),
                                );
                                if preauth.is_empty() {
                                    send_status(&events, ConnectionStatus::Waiting);
                                }
                            }
                            Err(error) => {
                                if !error.is_cancelled() {
                                    send_log(
                                        &events,
                                        LogLevel::Warn,
                                        &format!("хост: ошибка фоновой попытки подключения: {error}"),
                                    );
                                    if preauth.is_empty() {
                                        send_status(&events, ConnectionStatus::Waiting);
                                    }
                                }
                            }
                        }
                    }
                    accepted = listener.accept() => {
                        let (stream, addr) = match accepted {
                            Ok(value) => value,
                            Err(error) => {
                                send_log(&events, LogLevel::Warn, &format!("хост: ошибка accept: {error}"));
                                tokio::time::sleep(Duration::from_millis(300)).await;
                                continue;
                            }
                        };
                        let ip = addr.ip();
                        let Some(slot) = limiter.try_acquire(ip) else {
                            let (total, per_ip) = limiter.snapshot(ip);
                            send_log(
                                &events,
                                LogLevel::Warn,
                                &format!(
                                    "хост: отклонено лишнее подключение до аутентификации: лимит pre-auth исчерпан (всего {total}/{PREAUTH_MAX_TOTAL}, {ip}: {per_ip}/{PREAUTH_MAX_PER_IP})"
                                ),
                            );
                            drop(stream);
                            continue;
                        };
                        let _ = stream.set_nodelay(true);
                        send_status(&events, ConnectionStatus::Connecting);
                        let psk = cfg.psk;
                        preauth.spawn(async move {
                            // Слот живёт ровно столько, сколько задача
                            // рукопожатия: при отмене или завершении он
                            // вернётся в лимитер через Drop.
                            let _slot = slot;
                            preauth_host_peer(psk, stream).await
                        });
                    }
                }
            }

            // Остановка хоста должна прерывать незавершённые рукопожатия.
            // Дожидаемся реального завершения задач: после этого сокеты
            // закрыты, слоты возвращены, а события от старых попыток не придут.
            cancel_preauth_attempts(&mut preauth).await;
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

        Ok(handle)
    }

    /// Запускает гостя: подключение, автопереподключение, чат и синхронизация.
    pub fn start_guest(&self, cfg: GuestConfig) -> SessionHandle {
        let (shutdown_tx, shutdown_rx) = watch::channel(false);
        let outgoing: Arc<RwLock<Option<mpsc::UnboundedSender<Message>>>> =
            Arc::new(RwLock::new(None));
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
            approval,
            shutdown: shutdown_tx,
        };

        self.runtime.spawn(async move {
            let events = cfg.events.clone();
            let mut shutdown_rx = shutdown_rx;
            let mut attempt: u32 = 0;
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
                    result = guest_connect_once(&cfg) => Some(result),
                };
                let Some(connected) = connected else {
                    break;
                };
                match connected {
                    Ok((stream, host)) => {
                        let host_name = host.name.clone();
                        *peer_id.write().unwrap_or_else(|p| p.into_inner()) =
                            Some(HOST_ID.to_string());
                        send_log(
                            &events,
                            LogLevel::Info,
                            &format!("гость: подключено к {}", host.name),
                        );
                        send_event(
                            &events,
                            AppEvent::PeerJoined {
                                id: HOST_ID.to_string(),
                                name: host.name.clone(),
                                room_id: cfg.room_id.clone(),
                                host_key: Some(host.key.clone()),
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
                    }
                    Err(error) => {
                        let message = error.message();
                        send_log(&events, LogLevel::Warn, &format!("гость: {message}"));
                        if error.is_fatal() {
                            // Принципиальная ошибка (чужой ключ хоста, неверный PSK,
                            // несовместимый протокол): автоповторы бессмысленны,
                            // показываем ошибку и ждём действий пользователя.
                            send_status(&events, ConnectionStatus::Error(message.to_string()));
                            let _ = shutdown_rx.changed().await;
                            break;
                        }
                        attempt = attempt.saturating_add(1);
                        if attempt == 1 {
                            send_status(&events, ConnectionStatus::Reconnecting);
                        }
                    }
                }
                let delay = backoff_delay(attempt);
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
            *outgoing.write().unwrap_or_else(|p| p.into_inner()) = None;
            send_log(&events, LogLevel::Info, "гость: остановлено");
        });

        handle
    }
}

fn backoff_delay(attempt: u32) -> Duration {
    match attempt {
        0 => Duration::from_millis(200),
        1 => Duration::from_secs(1),
        2 => Duration::from_secs(2),
        3 => Duration::from_secs(3),
        _ => Duration::from_secs(5),
    }
}

const HOST_ANCHOR_INTERVAL_MS: u64 = 250;
const POWER_SAVE_ANCHOR_INTERVAL_MS: u64 = 2000;
/// Гость шлёт Ping каждые 2 с, поэтому при обычном режиме трёх пропущенных
/// Pong достаточно, чтобы признать TCP-соединение полуоткрытым.
const NORMAL_LIVENESS_TIMEOUT: Duration = Duration::from_secs(15);
/// В экономии Ping идёт раз в 30 с; таймаут должен пережить хотя бы один
/// пропущенный цикл, иначе соединение будет рваться на ровном месте.
const POWER_SAVE_LIVENESS_TIMEOUT: Duration = Duration::from_secs(75);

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
            message: message.to_string(),
        },
    );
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

#[derive(Default)]
struct PreAuthState {
    total: usize,
    by_ip: HashMap<IpAddr, usize>,
}

/// Лимит TCP-соединений до аутентификации (аналог старого `PreAuthLimiter`).
///
/// Слот занимается при `accept` и возвращается, как только рукопожатие
/// завершилось — успехом, ошибкой или таймаутом. Установленные гости
/// учитываются отдельно. Без ограничения один узел в LAN мог бы занять все
/// слоты молчащими сокетами и закрыть комнату для легальных гостей.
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

    /// Занимает слот для `ip`; `None`, если исчерпан общий или IP-лимит.
    fn try_acquire(self: &Arc<Self>, ip: IpAddr) -> Option<PreAuthSlot> {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let active_for_ip = state.by_ip.get(&ip).copied().unwrap_or(0);
        if state.total >= self.max_total || active_for_ip >= self.max_per_ip {
            return None;
        }
        state.total += 1;
        *state.by_ip.entry(ip).or_insert(0) += 1;
        Some(PreAuthSlot {
            limiter: Arc::clone(self),
            ip,
        })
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

struct GuestInfo {
    id: String,
    name: String,
    key: Vec<u8>,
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

    match validate_guest_hello(hello) {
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

fn validate_guest_hello(hello: Message) -> std::result::Result<GuestInfo, String> {
    let Message::Hello {
        protocol_version,
        role,
        device_name,
        device_id,
        auth_token: _,
        media: _,
        signing_key,
        key_proof,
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
    Ok(GuestInfo {
        id,
        name: display_name,
        key,
    })
}

/// Ошибка попытки подключения гостя.
enum ConnectFailure {
    /// Временная (сеть недоступна, таймаут, хост перезапускается) — пробуем снова.
    Transient(String),
    /// Принципиальная (чужой ключ хоста, неверный PSK, несовместимый протокол) —
    /// автоповторы не помогут, нужно показать ошибку пользователю.
    Fatal(String),
}

impl ConnectFailure {
    fn transient(message: impl Into<String>) -> Self {
        Self::Transient(message.into())
    }

    fn fatal(message: impl Into<String>) -> Self {
        Self::Fatal(message.into())
    }

    fn message(&self) -> &str {
        match self {
            Self::Transient(message) | Self::Fatal(message) => message,
        }
    }

    fn is_fatal(&self) -> bool {
        matches!(self, Self::Fatal(_))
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

/// Гость: TCP, рукопожатие, Hello/Welcome и проверка ключа хоста.
async fn guest_connect_once(
    cfg: &GuestConfig,
) -> std::result::Result<(SecureStream<TcpStream>, HostInfo), ConnectFailure> {
    let stream = timeout(
        Duration::from_secs(6),
        TcpStream::connect((cfg.host_address.as_str(), cfg.port)),
    )
    .await
    .map_err(|_| {
        ConnectFailure::transient(format!(
            "таймаут подключения к {}:{}",
            cfg.host_address, cfg.port
        ))
    })?
    .map_err(|error| {
        ConnectFailure::transient(format!(
            "не удалось подключиться к {}:{}: {error}",
            cfg.host_address, cfg.port
        ))
    })?;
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
    let hello = Message::Hello {
        protocol_version: PROTOCOL_VERSION,
        role: Role::Guest,
        device_name: device_name.clone(),
        device_id: Some(cfg.device_id.clone()),
        auth_token: None,
        media: None,
        signing_key: Some(Bytes(public_key)),
        key_proof: Some(proof),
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

async fn run_host_connection(
    cfg: HostConfig,
    stream: SecureStream<TcpStream>,
    guest: GuestInfo,
    outgoing: &Arc<RwLock<Option<mpsc::UnboundedSender<Message>>>>,
    media: &Arc<Mutex<Option<MediaInfo>>>,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let host_id = HOST_ID.to_string();
    let (mut writer, mut reader) = stream.split();
    let (out_tx, mut out_rx) = mpsc::unbounded_channel::<Message>();

    let writer_events = cfg.events.clone();
    let writer_task = tokio::spawn(async move {
        while let Some(message) = out_rx.recv().await {
            if let Err(error) = writer.send_message(&message).await {
                send_log(
                    &writer_events,
                    LogLevel::Warn,
                    &format!("сеть: ошибка отправки: {error}"),
                );
                break;
            }
        }
    });

    let (in_tx, mut in_rx) =
        mpsc::unbounded_channel::<std::result::Result<Option<Message>, String>>();
    let reader_task = tokio::spawn(async move {
        loop {
            let result = reader.recv_message().await;
            let terminal = !matches!(&result, Ok(Some(_)));
            let mapped = result.map_err(|error| error.to_string());
            if in_tx.send(mapped).is_err() || terminal {
                break;
            }
        }
    });

    *outgoing.write().unwrap_or_else(|p| p.into_inner()) = Some(out_tx.clone());
    send_status(&cfg.events, ConnectionStatus::Connected);
    send_event(
        &cfg.events,
        AppEvent::PeerJoined {
            id: guest.id.clone(),
            name: guest.name.clone(),
            room_id: cfg.room_id.clone(),
            host_key: None,
        },
    );
    send_log(
        &cfg.events,
        LogLevel::Info,
        &format!("хост: гость подключён: {}", guest.name),
    );

    let participants = vec![
        Participant {
            id: host_id.clone(),
            name: cfg.device_name.clone(),
            is_host: true,
            ready: true,
        },
        Participant {
            id: guest.id.clone(),
            name: guest.name.clone(),
            is_host: false,
            ready: true,
        },
    ];
    let _ = out_tx.send(Message::Participants {
        participants: participants.clone(),
    });
    send_event(&cfg.events, AppEvent::Participants(participants));

    let join_at = crate::events::now_millis();
    let _ = local_system_message(
        &cfg.events,
        &cfg.store,
        &cfg.room_id,
        "join",
        &guest.name,
        join_at,
    );

    let initial_media = media.lock().unwrap_or_else(|p| p.into_inner()).is_some();
    if initial_media {
        let _ = out_tx.send(anchor_message(&cfg.platform));
    }

    let mut recv = ChatReceiver::new(
        cfg.room_id.clone(),
        host_id.clone(),
        cfg.device_name.clone(),
        cfg.identity.clone(),
        guest.id.clone(),
        guest.name.clone(),
        guest.key.clone(),
        cfg.store.clone(),
        cfg.events.clone(),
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
            incoming = in_rx.recv() => {
                match incoming {
                    Some(Ok(Some(message))) => {
                        last_inbound = Instant::now();
                        let keep = handle_host_message(
                            message,
                            &mut recv,
                            &out_tx,
                            &cfg,
                        );
                        if !keep {
                            break;
                        }
                    }
                    Some(Ok(None)) => {
                        send_log(&cfg.events, LogLevel::Info, "хост: гость закрыл соединение");
                        break;
                    }
                    Some(Err(error)) => {
                        send_log(&cfg.events, LogLevel::Warn, &format!("хост: соединение прервано: {error}"));
                        break;
                    }
                    None => break,
                }
            }
            _ = tick.tick() => {
                if last_inbound.elapsed() > POWER_SAVE_LIVENESS_TIMEOUT {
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
                    if out_tx.send(anchor_message(&cfg.platform)).is_err() {
                        break;
                    }
                    next_anchor = Some(advance_deadline(next_anchor, now, period));
                }
                recv.flush_ack(&out_tx);
            }
        }
    }

    let shutting_down = *shutdown_rx.borrow();
    if shutting_down {
        let _ = out_tx.send(Message::Bye {
            reason: Some("closed".into()),
        });
        tokio::time::sleep(Duration::from_millis(40)).await;
    }
    *outgoing.write().unwrap_or_else(|p| p.into_inner()) = None;
    drop(out_tx);
    writer_task.abort();
    reader_task.abort();

    local_system_message(
        &cfg.events,
        &cfg.store,
        &cfg.room_id,
        "leave",
        &guest.name,
        crate::events::now_millis(),
    );
    if !shutting_down {
        send_event(
            &cfg.events,
            AppEvent::PeerLeft {
                name: guest.name.clone(),
                room_id: cfg.room_id.clone(),
            },
        );
    }
    send_log(&cfg.events, LogLevel::Info, "хост: соединение завершено");
}

fn handle_host_message(
    message: Message,
    recv: &mut ChatReceiver,
    out_tx: &mpsc::UnboundedSender<Message>,
    cfg: &HostConfig,
) -> bool {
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
                apply_playback_command(&cfg.platform, action, position_ms);
                let _ = out_tx.send(anchor_message(&cfg.platform));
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
        } => recv.handle_chat(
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
        ),
        Message::ChatImageChunk {
            message_id,
            index,
            total,
            data,
            sender_id,
            sender_key,
            signature,
        } => recv.handle_chunk(
            message_id, index, total, data, sender_id, sender_key, signature,
        ),
        Message::ChatAck {
            ids,
            read,
            sender_id,
            sender_key,
            to,
            signature,
        } => recv.handle_ack(ids, read, sender_id, sender_key, to, signature),
        Message::ChatEdit {
            id,
            text,
            sender_id,
            sender_key,
            signature,
        } => recv.handle_edit(id, text, sender_id, sender_key, signature),
        Message::ChatDelete {
            id,
            sender_id,
            sender_key,
            signature,
        } => recv.handle_delete(id, sender_id, sender_key, signature),
        Message::Reaction {
            message_id,
            emoji,
            sender_id,
            sender_name: _,
            sender_key,
            signature,
        } => recv.handle_reaction(message_id, emoji, sender_id, sender_key, signature),
        Message::Typing {
            active,
            sender_id,
            sender_name,
        } => recv.handle_typing(active, sender_id, sender_name),
        Message::System { .. } => {
            send_log(
                &cfg.events,
                LogLevel::Warn,
                "хост: сетевое системное сообщение отклонено",
            );
        }
        Message::Bye { reason } => {
            send_log(
                &cfg.events,
                LogLevel::Info,
                &format!("хост: гость попрощался ({})", reason.unwrap_or_default()),
            );
            return false;
        }
        Message::Error { code, detail } => {
            send_log(
                &cfg.events,
                LogLevel::Warn,
                &format!(
                    "хост: гость сообщил об ошибке {code}: {}",
                    detail.unwrap_or_default()
                ),
            );
        }
        Message::Pong { .. }
        | Message::Anchor { .. }
        | Message::MediaUpdate { .. }
        | Message::Ready { .. }
        | Message::Participants { .. } => {}
        Message::Hello { .. } | Message::Welcome { .. } => {
            send_log(
                &cfg.events,
                LogLevel::Warn,
                "хост: неожиданное приветствие в активной сессии",
            );
        }
    }
    true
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
    outgoing: &Arc<RwLock<Option<mpsc::UnboundedSender<Message>>>>,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let (mut writer, mut reader) = stream.split();
    let (out_tx, mut out_rx) = mpsc::unbounded_channel::<Message>();

    let writer_events = cfg.events.clone();
    let writer_task = tokio::spawn(async move {
        while let Some(message) = out_rx.recv().await {
            if let Err(error) = writer.send_message(&message).await {
                send_log(
                    &writer_events,
                    LogLevel::Warn,
                    &format!("сеть: ошибка отправки: {error}"),
                );
                break;
            }
        }
    });

    let (in_tx, mut in_rx) =
        mpsc::unbounded_channel::<std::result::Result<Option<Message>, String>>();
    let reader_task = tokio::spawn(async move {
        loop {
            let result = reader.recv_message().await;
            let terminal = !matches!(&result, Ok(Some(_)));
            let mapped = result.map_err(|error| error.to_string());
            if in_tx.send(mapped).is_err() || terminal {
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
                        send_log(&cfg.events, LogLevel::Warn, &format!("гость: соединение прервано: {error}"));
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
                let liveness_timeout = if power_saving {
                    POWER_SAVE_LIVENESS_TIMEOUT
                } else {
                    NORMAL_LIVENESS_TIMEOUT
                };
                if last_inbound.elapsed() > liveness_timeout {
                    send_log(
                        &cfg.events,
                        LogLevel::Warn,
                        "гость: хост не отвечает — переподключаемся",
                    );
                    break;
                }
                guest_tick(&cfg, &mut sync, &cfg.platform, &cfg.settings);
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
                    if out_tx.send(Message::Ping { nonce, sent_at_nanos: sent_at }).is_err() {
                        break;
                    }
                    next_ping = Some(advance_deadline(next_ping, now_instant, period));
                }
            }
        }
    }

    let shutting_down = *shutdown_rx.borrow();
    if shutting_down {
        let _ = out_tx.send(Message::Bye {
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
    out_tx: &mpsc::UnboundedSender<Message>,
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
        Message::System { .. } => {
            send_log(
                &cfg.events,
                LogLevel::Warn,
                "гость: сетевое системное сообщение отклонено",
            );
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
        } => recv.handle_chat(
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
        ),
        Message::ChatImageChunk {
            message_id,
            index,
            total,
            data,
            sender_id,
            sender_key,
            signature,
        } => recv.handle_chunk(
            message_id, index, total, data, sender_id, sender_key, signature,
        ),
        Message::ChatAck {
            ids,
            read,
            sender_id,
            sender_key,
            to,
            signature,
        } => recv.handle_ack(ids, read, sender_id, sender_key, to, signature),
        Message::ChatEdit {
            id,
            text,
            sender_id,
            sender_key,
            signature,
        } => recv.handle_edit(id, text, sender_id, sender_key, signature),
        Message::ChatDelete {
            id,
            sender_id,
            sender_key,
            signature,
        } => recv.handle_delete(id, sender_id, sender_key, signature),
        Message::Reaction {
            message_id,
            emoji,
            sender_id,
            sender_name: _,
            sender_key,
            signature,
        } => recv.handle_reaction(message_id, emoji, sender_id, sender_key, signature),
        Message::Typing {
            active,
            sender_id,
            sender_name,
        } => recv.handle_typing(active, sender_id, sender_name),
        Message::Participants { participants } => {
            send_event(&cfg.events, AppEvent::Participants(participants));
        }
        Message::Bye { reason } => {
            send_log(
                &cfg.events,
                LogLevel::Info,
                &format!("гость: хост попрощался ({})", reason.unwrap_or_default()),
            );
            return false;
        }
        Message::Error { code, detail } => {
            send_log(
                &cfg.events,
                LogLevel::Warn,
                &format!(
                    "гость: ошибка от хоста {code}: {}",
                    detail.unwrap_or_default()
                ),
            );
        }
        Message::PlaybackCommand { .. } | Message::Ready { .. } => {}
        Message::Hello { .. } | Message::Welcome { .. } => {}
    }
    true
}

struct PendingChat {
    id: String,
    text: String,
    sent_at_millis: i64,
    reply_to: Option<String>,
    image_chunks: u32,
    sender_id: Option<String>,
    sender_key: Option<Bytes>,
    signature: Option<Bytes>,
}

struct ChatReceiver {
    room_id: String,
    local_id: String,
    #[allow(dead_code)]
    local_name: String,
    local_key: Vec<u8>,
    peer_id: String,
    peer_name: String,
    peer_key: Vec<u8>,
    identity: Arc<dyn DeviceSigner>,
    store: Arc<Mutex<Store>>,
    events: mpsc::UnboundedSender<AppEvent>,
    key_cache: VerifyingKeyCache,
    assembler: ImageAssembler,
    dedup: BoundedDedupSet,
    pending: HashMap<String, PendingChat>,
    ack_queue: Vec<String>,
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
    ) -> Self {
        let local_key = identity.public_key();
        Self {
            room_id,
            local_id,
            local_name,
            local_key,
            peer_id,
            peer_name,
            peer_key,
            identity,
            store,
            events,
            key_cache: VerifyingKeyCache::default(),
            assembler: ImageAssembler::new(),
            dedup: BoundedDedupSet::new(4096),
            pending: HashMap::new(),
            ack_queue: Vec::new(),
        }
    }

    fn log(&self, level: LogLevel, message: &str) {
        send_log(&self.events, level, message);
    }

    fn verify_peer(
        &mut self,
        sender_id: Option<&str>,
        sender_key: Option<&Bytes>,
        signature: Option<&Bytes>,
        payload: &[u8],
    ) -> bool {
        if sender_id != Some(self.peer_id.as_str()) {
            return false;
        }
        let Some(key) = sender_key else {
            return false;
        };
        if key.0 != self.peer_key {
            return false;
        }
        signing::verify(&mut self.key_cache, Some(key), signature, payload)
    }

    fn sender_fields_match(&self, sender_id: Option<&str>, sender_key: Option<&Bytes>) -> bool {
        sender_id == Some(self.peer_id.as_str())
            && sender_key
                .map(|key| key.0.as_slice() == self.peer_key.as_slice())
                .unwrap_or(false)
    }

    fn finish_message(&mut self, message: ChatMessage) {
        if !self.dedup.insert(&message.id) {
            return;
        }
        if let Ok(store) = self.store.lock()
            && let Err(error) = store.upsert_message(&message)
        {
            self.log(
                LogLevel::Warn,
                &format!("не удалось сохранить сообщение: {error}"),
            );
        }
        send_event(
            &self.events,
            AppEvent::Typing {
                active: false,
                name: None,
            },
        );
        self.ack_queue.push(message.id.clone());
        send_event(&self.events, AppEvent::MessageUpsert { message });
    }

    fn build_message(
        &self,
        id: String,
        text: String,
        sent_at_millis: i64,
        reply_to: Option<String>,
        image: Option<Vec<u8>>,
    ) -> ChatMessage {
        let mut message = ChatMessage::new_text(id, &self.room_id, text, sent_at_millis, false);
        message.status = MessageStatus::Delivered;
        message.reply_to = reply_to;
        message.image = image;
        message.sender_id = Some(self.peer_id.clone());
        message.sender_name = Some(self.peer_name.clone());
        message.sender_key = Some(self.peer_key.clone());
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
    ) {
        let _ = sender_name;
        if id.is_empty() || id.len() > 80 || text.chars().count() > 4000 {
            self.log(
                LogLevel::Warn,
                "чат: отклонено сообщение с некорректными полями",
            );
            return;
        }
        if self.dedup.contains(&id) || self.pending.contains_key(&id) {
            return;
        }
        if let Some(chunks) = image_chunks {
            if image.is_some() || chunks == 0 || chunks as usize > MAX_IMAGE_CHUNKS {
                self.log(LogLevel::Warn, "чат: некорректное число частей фото");
                return;
            }
            if !self.sender_fields_match(sender_id.as_deref(), sender_key.as_ref()) {
                self.log(LogLevel::Warn, "чат: чужой отправитель фото");
                return;
            }
            if signature
                .as_ref()
                .map(|value| value.0.is_empty())
                .unwrap_or(true)
            {
                self.log(LogLevel::Warn, "чат: фото без подписи отклонено");
                return;
            }
            if self.pending.len() >= 16 {
                self.log(LogLevel::Warn, "чат: слишком много незавершённых фото");
                return;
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
                },
            );
            return;
        }

        let image_bytes = match &image {
            Some(bytes) => {
                if validate_image(&bytes.0).is_err() {
                    self.log(LogLevel::Warn, "чат: фото не прошло проверку");
                    return;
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
            return;
        }
        let message = self.build_message(id, text, sent_at_millis, reply_to, image_bytes);
        self.finish_message(message);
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
    ) {
        let Some(expected_total) = self.pending.get(&message_id).map(|p| p.image_chunks) else {
            self.log(LogLevel::Warn, "чат: часть фото без заголовка сообщения");
            return;
        };
        if total != expected_total {
            self.pending.remove(&message_id);
            self.assembler.cancel(&message_id);
            self.log(LogLevel::Warn, "чат: число частей фото не совпало");
            return;
        }
        let payload =
            signing::chunk_payload(&message_id, index, total, &data.0, sender_id.as_deref());
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.pending.remove(&message_id);
            self.assembler.cancel(&message_id);
            self.log(LogLevel::Warn, "чат: подпись части фото не сошлась");
            return;
        }
        match self
            .assembler
            .receive_chunk(&message_id, index, total, &data.0)
        {
            Ok(Some(image)) => {
                let Some(meta) = self.pending.remove(&message_id) else {
                    return;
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
                    return;
                }
                let message = self.build_message(
                    meta.id,
                    meta.text,
                    meta.sent_at_millis,
                    meta.reply_to,
                    Some(image),
                );
                self.finish_message(message);
            }
            Ok(None) => {}
            Err(error) => {
                self.pending.remove(&message_id);
                self.assembler.cancel(&message_id);
                self.log(LogLevel::Warn, &format!("чат: ошибка сборки фото: {error}"));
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
    ) {
        if ids.is_empty() || ids.len() > 512 {
            return;
        }
        if to.as_deref() != Some(self.local_id.as_str()) {
            self.log(LogLevel::Warn, "чат: ack адресован не нам");
            return;
        }
        let payload = signing::ack_payload(&ids, read, sender_id.as_deref(), to.as_deref());
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.log(LogLevel::Warn, "чат: подпись ack не сошлась");
            return;
        }
        send_event(&self.events, AppEvent::Ack { ids, read });
    }

    fn handle_edit(
        &mut self,
        id: String,
        text: String,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    ) {
        if text.chars().count() > 4000 {
            return;
        }
        let payload = signing::edit_payload(&id, &text, sender_id.as_deref());
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.log(LogLevel::Warn, "чат: подпись правки не сошлась");
            return;
        }
        let target = {
            let Ok(store) = self.store.lock() else {
                return;
            };
            store.message(&self.room_id, &id).ok().flatten()
        };
        let Some(target) = target else {
            self.log(LogLevel::Warn, "чат: правка несуществующего сообщения");
            return;
        };
        if target.is_mine
            || target.is_system
            || target.deleted
            || target.sender_id.as_deref() != Some(self.peer_id.as_str())
            || target.sender_key.as_deref() != Some(self.peer_key.as_slice())
        {
            self.log(LogLevel::Warn, "чат: попытка править чужое сообщение");
            return;
        }
        let at = crate::events::now_millis();
        if let Ok(store) = self.store.lock() {
            let _ = store.edit_message(&id, &text, at);
        }
        send_event(
            &self.events,
            AppEvent::MessageEdited {
                id,
                text,
                edited_at_millis: at,
            },
        );
    }

    fn handle_delete(
        &mut self,
        id: String,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    ) {
        let payload = signing::delete_payload(&id, sender_id.as_deref());
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.log(LogLevel::Warn, "чат: подпись удаления не сошлась");
            return;
        }
        let target = {
            let Ok(store) = self.store.lock() else {
                return;
            };
            store.message(&self.room_id, &id).ok().flatten()
        };
        let Some(target) = target else {
            return;
        };
        if target.is_mine
            || target.is_system
            || target.sender_id.as_deref() != Some(self.peer_id.as_str())
            || target.sender_key.as_deref() != Some(self.peer_key.as_slice())
        {
            self.log(LogLevel::Warn, "чат: попытка удалить чужое сообщение");
            return;
        }
        if let Ok(store) = self.store.lock() {
            let _ = store.delete_message(&id);
        }
        send_event(&self.events, AppEvent::MessageDeleted { id });
    }

    fn handle_reaction(
        &mut self,
        message_id: String,
        emoji: String,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    ) {
        if emoji.is_empty() || emoji.chars().count() > 16 {
            return;
        }
        let payload = signing::reaction_payload(&message_id, &emoji, sender_id.as_deref());
        if !self.verify_peer(
            sender_id.as_deref(),
            sender_key.as_ref(),
            signature.as_ref(),
            &payload,
        ) {
            self.log(LogLevel::Warn, "чат: подпись реакции не сошлась");
            return;
        }
        let exists = {
            let Ok(store) = self.store.lock() else {
                return;
            };
            store
                .message(&self.room_id, &message_id)
                .ok()
                .flatten()
                .map(|message| !message.is_system && !message.deleted)
                .unwrap_or(false)
        };
        if !exists {
            return;
        }
        if let Ok(store) = self.store.lock() {
            let _ = store.set_reaction(&message_id, &emoji, &self.peer_id, true);
        }
        send_event(
            &self.events,
            AppEvent::ReactionAdded {
                id: message_id,
                emoji,
            },
        );
    }

    fn handle_typing(
        &mut self,
        active: bool,
        sender_id: Option<String>,
        sender_name: Option<String>,
    ) {
        let _ = sender_name;
        if sender_id.as_deref() != Some(self.peer_id.as_str()) {
            return;
        }
        send_event(
            &self.events,
            AppEvent::Typing {
                active,
                name: Some(self.peer_name.clone()),
            },
        );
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

    fn flush_ack(&mut self, out_tx: &mpsc::UnboundedSender<Message>) {
        if self.ack_queue.is_empty() {
            return;
        }
        let ids = std::mem::take(&mut self.ack_queue);
        let payload = signing::ack_payload(&ids, false, Some(&self.local_id), Some(&self.peer_id));
        let Ok(signature) = signing::sign(&*self.identity, &payload) else {
            return;
        };
        let _ = out_tx.send(Message::ChatAck {
            ids,
            read: false,
            sender_id: Some(self.local_id.clone()),
            sender_key: Some(Bytes(self.local_key.clone())),
            to: Some(self.peer_id.clone()),
            signature: Some(signature),
        });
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

    fn v4(last: u8) -> IpAddr {
        IpAddr::V4(Ipv4Addr::new(192, 0, 2, last))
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
}
