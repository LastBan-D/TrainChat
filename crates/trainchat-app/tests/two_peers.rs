//! Интеграционный тест движка: хост и гость на loopback TCP обмениваются
//! подписанными сообщениями, ack, правками и командами плеера.

use std::collections::VecDeque;
use std::io::Read;
use std::path::PathBuf;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use tokio::sync::mpsc;

use trainchat_app::engine::{
    GUEST_APPROVAL_TIMEOUT, GuestConfig, HOST_APPROVAL_TIMEOUT, HOST_ID, HostConfig, NetworkEngine,
    SessionHandle, bind_host_listener_with_fallback,
};
use trainchat_app::events::{AppEvent, ConnectionStatus, now_millis};
use trainchat_app::platform::{BindOutcome, EventQueue, Platform, PlatformEvent, WifiCredentials};
use trainchat_app::session::{PendingReply, SavedSession};
use trainchat_app::settings::AppSettings;
use trainchat_core::crypto::identity::{DeviceSigner, SoftwareIdentity};
use trainchat_core::crypto::pairing::PairingPayload;
use trainchat_core::crypto::room_id::room_id_of_psk;
use trainchat_core::crypto::signing;
use trainchat_core::diagnostics::LogLevel;
use trainchat_core::model::{ChatMessage, MessageStatus, Role};
use trainchat_core::proto::{Bytes, MediaInfo, Message, Participant, PlaybackAction};
use trainchat_core::storage::Store;

#[derive(Default)]
struct PlayerState {
    path: Option<String>,
    playing: bool,
    position_ms: i64,
    duration_ms: i64,
    speed: f64,
}

struct TestPlatform {
    identity: Arc<dyn DeviceSigner>,
    data_dir: PathBuf,
    events: EventQueue,
    player: Mutex<PlayerState>,
    fail_connect_wifi: AtomicBool,
    wifi_connected: AtomicBool,
    fail_bind_socket: AtomicBool,
    /// R10: явный адрес привязки хоста и адрес назначения UDP-поиска.
    bind_ip: Mutex<Option<String>>,
    discovery_host: Mutex<Option<std::net::IpAddr>>,
}

impl TestPlatform {
    fn set_bind_ip(&self, ip: &str) {
        *self.bind_ip.lock().unwrap() = Some(ip.to_string());
    }

    fn set_discovery_host(&self, ip: std::net::IpAddr) {
        *self.discovery_host.lock().unwrap() = Some(ip);
    }

    fn set_wifi_failures(&self, fail: bool) {
        self.set_wifi_connect_failure(fail);
        self.set_bind_failure(fail);
    }

    fn set_wifi_connect_failure(&self, fail: bool) {
        self.fail_connect_wifi
            .store(fail, std::sync::atomic::Ordering::SeqCst);
    }

    fn set_bind_failure(&self, fail: bool) {
        self.fail_bind_socket
            .store(fail, std::sync::atomic::Ordering::SeqCst);
    }

    fn new(identity: Arc<dyn DeviceSigner>, data_dir: PathBuf) -> Arc<Self> {
        Arc::new(Self {
            identity,
            data_dir,
            events: EventQueue::default(),
            fail_connect_wifi: AtomicBool::new(false),
            wifi_connected: AtomicBool::new(false),
            fail_bind_socket: AtomicBool::new(false),
            bind_ip: Mutex::new(None),
            discovery_host: Mutex::new(None),
            player: Mutex::new(PlayerState {
                speed: 1.0,
                duration_ms: 0,
                ..Default::default()
            }),
        })
    }
}

impl Platform for TestPlatform {
    fn data_dir(&self) -> PathBuf {
        self.data_dir.clone()
    }
    fn device_name(&self) -> String {
        "test".into()
    }
    fn device_id(&self) -> String {
        "test-device".into()
    }
    fn identity(&self) -> Arc<dyn DeviceSigner> {
        self.identity.clone()
    }
    fn attachment_key(&self) -> [u8; 32] {
        [7u8; 32]
    }
    fn take_events(&self) -> Vec<PlatformEvent> {
        self.events.drain()
    }
    fn set_foreground_service(&self, _active: bool, _title: &str, _text: &str) {}
    fn notify_message(&self, _room_id: &str, _action_id: &str, _sender: &str, _text: &str) {}
    fn copy_text(&self, _text: &str) {}
    fn connect_wifi(&self, _ssid: &str, _passphrase: &str) -> std::result::Result<(), String> {
        if self
            .fail_connect_wifi
            .load(std::sync::atomic::Ordering::SeqCst)
        {
            self.wifi_connected
                .store(false, std::sync::atomic::Ordering::SeqCst);
            Err("тест: Wi-Fi недоступен".into())
        } else {
            self.wifi_connected
                .store(true, std::sync::atomic::Ordering::SeqCst);
            Ok(())
        }
    }

    fn bind_socket_to_wifi(&self, _fd: i32) -> BindOutcome {
        // R13.2: без выбранной сети привязка не требуется; отказ учитывается
        // только когда Wi-Fi хоста действительно подключён.
        if !self
            .wifi_connected
            .load(std::sync::atomic::Ordering::SeqCst)
        {
            return BindOutcome::NotRequired;
        }
        if self
            .fail_bind_socket
            .load(std::sync::atomic::Ordering::SeqCst)
        {
            BindOutcome::Failed
        } else {
            BindOutcome::Bound
        }
    }

    fn host_bind_address(&self) -> Option<String> {
        if let Some(ip) = self.bind_ip.lock().unwrap().clone() {
            return Some(ip);
        }
        self.local_address()
    }

    fn discovery_target(&self, port: u16) -> std::net::SocketAddr {
        if let Some(ip) = *self.discovery_host.lock().unwrap() {
            return std::net::SocketAddr::new(ip, port);
        }
        std::net::SocketAddr::from(([255, 255, 255, 255], port))
    }

    fn player_load(&self, path: &str) {
        let mut player = self.player.lock().unwrap();
        player.path = Some(path.to_string());
        player.position_ms = 0;
        player.playing = false;
        player.duration_ms = 10_000;
    }
    fn player_play(&self) {
        self.player.lock().unwrap().playing = true;
    }
    fn player_pause(&self) {
        self.player.lock().unwrap().playing = false;
    }
    fn player_seek(&self, position_ms: i64) {
        self.player.lock().unwrap().position_ms = position_ms;
    }
    fn player_set_speed(&self, speed: f64) {
        self.player.lock().unwrap().speed = speed;
    }
    fn player_release(&self) {
        *self.player.lock().unwrap() = PlayerState {
            speed: 1.0,
            ..Default::default()
        };
    }
    fn player_position_ms(&self) -> i64 {
        self.player.lock().unwrap().position_ms
    }
    fn player_duration_ms(&self) -> i64 {
        self.player.lock().unwrap().duration_ms
    }
    fn player_is_playing(&self) -> bool {
        self.player.lock().unwrap().playing
    }
}

fn wait_for<T>(
    events: &mut mpsc::UnboundedReceiver<AppEvent>,
    deadline: Duration,
    mut predicate: impl FnMut(&AppEvent) -> Option<T>,
) -> Option<T> {
    let start = Instant::now();
    let mut backlog = VecDeque::new();
    loop {
        while let Ok(event) = events.try_recv() {
            if let Some(value) = predicate(&event) {
                return Some(value);
            }
            backlog.push_back(event);
        }
        if start.elapsed() > deadline {
            eprintln!("не дождались события; в очереди: {}", backlog.len());
            for event in backlog.iter().take(20) {
                eprintln!("  {event:?}");
            }
            return None;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
}

fn next_join_request(host_rx: &mut mpsc::UnboundedReceiver<AppEvent>) -> String {
    wait_for(host_rx, Duration::from_secs(8), |event| match event {
        AppEvent::JoinRequest { name, .. } => Some(name.clone()),
        _ => None,
    })
    .expect("хост не получил запрос на подтверждение гостя")
}

fn approve_next_guest(
    host_handle: &SessionHandle,
    host_rx: &mut mpsc::UnboundedReceiver<AppEvent>,
) {
    let name = next_join_request(host_rx);
    assert!(!name.is_empty());
    assert!(
        host_handle.resolve_join(true),
        "запрос на подключение должен быть активен"
    );
}

fn reject_next_guest(
    host_handle: &SessionHandle,
    host_rx: &mut mpsc::UnboundedReceiver<AppEvent>,
) -> String {
    let name = next_join_request(host_rx);
    assert!(
        host_handle.resolve_join(false),
        "запрос на подключение должен быть активен"
    );
    name
}

#[test]
fn host_and_guest_exchange_signed_messages_ack_edit_and_playback() {
    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    let host_platform_dyn: Arc<dyn Platform> = host_platform.clone();

    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let psk = [21u8; 32];
    let room_id = room_id_of_psk(&psk);
    for (store, role, name) in [
        (&host_store, Role::Host, "Хост"),
        (&guest_store, Role::Guest, "Гость"),
    ] {
        store
            .lock()
            .unwrap()
            .upsert_room(&trainchat_core::model::RoomSummary {
                id: room_id.clone(),
                name: name.into(),
                role,
                psk: Some(psk.to_vec()),
                last_connected_at_millis: 0,
                host_address: Some("127.0.0.1".into()),
                port: 0,
                host_signing_key: None,
            })
            .unwrap();
    }
    let settings = Arc::new(Mutex::new(AppSettings {
        device_name: "Хост".into(),
        ..Default::default()
    }));

    let engine = NetworkEngine::new().unwrap();
    let (host_tx, mut host_rx) = mpsc::unbounded_channel();
    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();

    let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    let host_cfg = HostConfig {
        room_id: room_id.clone(),
        psk,
        device_name: "Хост".into(),
        identity: host_identity.clone(),
        platform: host_platform.clone(),
        store: host_store.clone(),
        settings: settings.clone(),
        events: host_tx,
    };
    let host_handle: SessionHandle = engine.start_host(host_cfg, listener).unwrap();

    // Проверяем, что PairingPayload сериализует ключ хоста и адрес.
    let mut payload = PairingPayload::new(port, psk, "Хост").unwrap();
    payload.host_address = Some("127.0.0.1".into());
    payload.host_signing_key = Some(host_identity.public_key());
    let code = payload.encode().unwrap();
    let decoded = PairingPayload::decode(&code).unwrap();
    assert_eq!(decoded.psk, psk);

    let guest_cfg = GuestConfig {
        room_id: room_id.clone(),
        psk,
        host_address: "127.0.0.1".into(),
        port,
        device_name: "Гость".into(),
        device_id: "guest-1".into(),
        identity: guest_identity.clone(),
        pinned_host_key: decoded.host_signing_key.clone(),
        platform: guest_platform.clone(),
        store: guest_store.clone(),
        settings: settings.clone(),
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    };
    let guest_handle = engine.start_guest(guest_cfg);
    approve_next_guest(&host_handle, &mut host_rx);

    assert!(
        wait_for(&mut host_rx, Duration::from_secs(8), |event| match event {
            AppEvent::PeerJoined { name, .. } if name == "Гость" => Some(()),
            _ => None,
        })
        .is_some(),
        "хост не увидел гостя"
    );
    assert!(
        wait_for(&mut guest_rx, Duration::from_secs(8), |event| match event {
            AppEvent::PeerJoined { name, .. } if name == "Хост" => Some(()),
            _ => None,
        })
        .is_some(),
        "гость не увидел хоста"
    );
    assert!(guest_handle.connected());
    assert!(host_handle.connected());

    // 1. Хост отправляет подписанное сообщение.
    let host_pub = host_identity.public_key();
    let (chat, chunks) = trainchat_app::engine::build_image_messages(
        &*host_identity,
        HOST_ID,
        &host_pub,
        "m1",
        "привет из теста",
        1_700_000_000_000,
        None,
        None,
    )
    .unwrap();
    assert!(chunks.is_empty());
    assert!(host_handle.send(chat));
    let received = wait_for(&mut guest_rx, Duration::from_secs(5), |event| match event {
        AppEvent::MessageUpsert { message } if message.id == "m1" => Some(message.clone()),
        _ => None,
    })
    .expect("гость не получил сообщение");
    assert_eq!(received.text, "привет из теста");
    assert!(!received.is_mine);
    assert_eq!(received.sender_name.as_deref(), Some("Хост"));
    // Гость сохранил сообщение в своей БД.
    let saved = guest_store.lock().unwrap().load_messages(&room_id).unwrap();
    assert!(saved.iter().any(|message| message.id == "m1"));

    // 2. Гость отправил ack о доставке (автоматически, пачкой) — хост получил.
    let ack = wait_for(&mut host_rx, Duration::from_secs(5), |event| match event {
        AppEvent::Ack { ids, read } if ids.iter().any(|id| id == "m1") => Some(*read),
        _ => None,
    })
    .expect("хост не получил ack");
    assert!(!ack);

    // 3. Гость отправляет сообщение и правку, хост получает и сохраняет.
    let guest_pub = guest_identity.public_key();
    let (guest_chat, _) = trainchat_app::engine::build_image_messages(
        &*guest_identity,
        "guest-1",
        &guest_pub,
        "m2",
        "ответ гостя",
        1_700_000_001_000,
        Some("m1"),
        None,
    )
    .unwrap();
    assert!(guest_handle.send(guest_chat));
    let received = wait_for(&mut host_rx, Duration::from_secs(5), |event| match event {
        AppEvent::MessageUpsert { message } if message.id == "m2" => Some(message.clone()),
        _ => None,
    })
    .expect("хост не получил сообщение гостя");
    assert_eq!(received.reply_to.as_deref(), Some("m1"));
    assert_eq!(received.sender_id.as_deref(), Some("guest-1"));

    let edit_payload = signing::edit_payload("m2", "исправленный ответ", Some("guest-1"));
    let edit_signature = signing::sign(&*guest_identity, &edit_payload).unwrap();
    assert!(guest_handle.send(Message::ChatEdit {
        id: "m2".into(),
        text: "исправленный ответ".into(),
        sender_id: Some("guest-1".into()),
        sender_key: Some(Bytes(guest_pub.clone())),
        signature: Some(edit_signature),
    }));
    let edited = wait_for(&mut host_rx, Duration::from_secs(5), |event| match event {
        AppEvent::MessageEdited { id, text, .. } if id == "m2" => Some(text.clone()),
        _ => None,
    })
    .expect("хост не получил правку");
    assert_eq!(edited, "исправленный ответ");

    // 4. Чужая правка (подписана не тем ключом) отклоняется.
    let forged_payload = signing::edit_payload("m1", "взлом", Some("guest-1"));
    let forged_signature = signing::sign(&*guest_identity, &forged_payload).unwrap();
    assert!(guest_handle.send(Message::ChatEdit {
        id: "m1".into(),
        text: "взлом".into(),
        sender_id: Some("guest-1".into()),
        sender_key: Some(Bytes(guest_pub.clone())),
        signature: Some(forged_signature),
    }));
    std::thread::sleep(Duration::from_millis(200));
    let saved_m1 = guest_store
        .lock()
        .unwrap()
        .message(&room_id, "m1")
        .unwrap()
        .unwrap();
    assert_eq!(saved_m1.text, "привет из теста");

    // 5. Хост выбрал фильм, гость получил MediaUpdate, команда Seek гостя
    //    применяется к плееру хоста.
    let media = MediaInfo {
        name: Some("film.mkv".into()),
        size_bytes: Some(123),
        duration_ms: Some(10_000),
        sha256: None,
    };
    host_platform.player_load("film.mkv");
    host_handle.set_media(Some(media.clone()));
    assert!(host_handle.send(Message::MediaUpdate {
        media: Some(media.clone()),
    }));
    let guest_media = wait_for(&mut guest_rx, Duration::from_secs(5), |event| match event {
        AppEvent::MediaChanged {
            media: Some(media), ..
        } if media.name.as_deref() == Some("film.mkv") => Some(media.clone()),
        _ => None,
    })
    .expect("гость не получил MediaUpdate");
    assert_eq!(guest_media.size_bytes, Some(123));

    let seek_payload =
        signing::playback_command_payload(PlaybackAction::Seek, 4_200, Some("guest-1"));
    let seek_signature = signing::sign(&*guest_identity, &seek_payload).unwrap();
    assert!(guest_handle.send(Message::PlaybackCommand {
        action: PlaybackAction::Seek,
        position_ms: 4_200,
        sender_id: Some("guest-1".into()),
        sender_key: Some(Bytes(guest_pub.clone())),
        signature: Some(seek_signature),
    }));
    // Ждём, пока хост применит команду (событие в логе + изменение позиции).
    let start = Instant::now();
    while host_platform.player_position_ms() != 4_200 && start.elapsed() < Duration::from_secs(5) {
        std::thread::sleep(Duration::from_millis(20));
    }
    assert_eq!(host_platform.player_position_ms(), 4_200);

    // 6. Хост шлёт Anchor — гость обновляет SyncInfo.
    assert!(
        host_handle.send(trainchat_app::engine::build_anchor_message(
            &host_platform_dyn
        ))
    );
    let sync = wait_for(&mut guest_rx, Duration::from_secs(5), |event| match event {
        AppEvent::SyncInfo {
            playing: Some(playing),
            ..
        } => Some(*playing),
        _ => None,
    });
    assert_eq!(sync, Some(false));

    // 7. Статусы ack: гость шлёт read-ack на m1, хост обновляет статус.
    let read_payload =
        signing::ack_payload(&["m1".to_string()], true, Some("guest-1"), Some(HOST_ID));
    let read_signature = signing::sign(&*guest_identity, &read_payload).unwrap();
    assert!(guest_handle.send(Message::ChatAck {
        ids: vec!["m1".into()],
        read: true,
        sender_id: Some("guest-1".into()),
        sender_key: Some(Bytes(guest_pub)),
        to: Some(HOST_ID.into()),
        signature: Some(read_signature),
    }));
    let read_ack = wait_for(&mut host_rx, Duration::from_secs(5), |event| match event {
        AppEvent::Ack { ids, read } if ids.iter().any(|id| id == "m1") && *read => Some(()),
        _ => None,
    });
    assert!(read_ack.is_some(), "хост не получил read-ack");
    let _ = LogLevel::Info;
    let _ = MessageStatus::Read;
    let _ = Role::Guest;

    host_handle.stop();
    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn guest_reports_pinned_host_key_mismatch_as_fatal_error() {
    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let other_identity = SoftwareIdentity::generate();
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let psk = [33u8; 32];
    let room_id = room_id_of_psk(&psk);
    let settings = Arc::new(Mutex::new(AppSettings {
        device_name: "Хост".into(),
        ..Default::default()
    }));

    let engine = NetworkEngine::new().unwrap();
    let (host_tx, mut host_rx) = mpsc::unbounded_channel();
    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
    let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    let host_handle = engine
        .start_host(
            HostConfig {
                room_id: room_id.clone(),
                psk,
                device_name: "Хост".into(),
                identity: host_identity.clone(),
                platform: host_platform.clone(),
                store: host_store.clone(),
                settings: settings.clone(),
                events: host_tx,
            },
            listener,
        )
        .unwrap();

    // Гость закрепил чужой ключ (как будто подменили QR-код).
    let guest_handle = engine.start_guest(GuestConfig {
        room_id: room_id.clone(),
        psk,
        host_address: "127.0.0.1".into(),
        port,
        device_name: "Гость".into(),
        device_id: "guest-1".into(),
        identity: guest_identity.clone(),
        pinned_host_key: Some(other_identity.public_key()),
        platform: guest_platform.clone(),
        store: guest_store.clone(),
        settings: settings.clone(),
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });
    approve_next_guest(&host_handle, &mut host_rx);

    let error = wait_for(&mut guest_rx, Duration::from_secs(8), |event| match event {
        AppEvent::Status(ConnectionStatus::Error(message)) => Some(message.clone()),
        _ => None,
    })
    .expect("гость должен показать принципиальную ошибку подключения");
    assert!(
        error.contains("ключ хоста"),
        "неожиданный текст ошибки: {error}"
    );
    // Автоповторов быть не должно: статус ошибки не сменяется на «Восстанавливаем».
    let mut statuses = Vec::new();
    let deadline = Instant::now() + Duration::from_millis(700);
    while Instant::now() < deadline {
        while let Ok(event) = guest_rx.try_recv() {
            if let AppEvent::Status(status) = event {
                statuses.push(status);
            }
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(
        !statuses.iter().any(|status| matches!(
            status,
            ConnectionStatus::Reconnecting | ConnectionStatus::Connecting
        )),
        "после принципиальной ошибки не должно быть переподключений: {statuses:?}"
    );
    assert!(!guest_handle.connected());

    host_handle.stop();
    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

fn guest_settings() -> Arc<Mutex<AppSettings>> {
    Arc::new(Mutex::new(AppSettings {
        device_name: "Гость".into(),
        ..Default::default()
    }))
}

#[test]
fn host_rejects_join_request() {
    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let psk = [41u8; 32];
    let room_id = room_id_of_psk(&psk);
    let settings = guest_settings();

    let engine = NetworkEngine::new().unwrap();
    let (host_tx, mut host_rx) = mpsc::unbounded_channel();
    let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    let host_handle = engine
        .start_host(
            HostConfig {
                room_id: room_id.clone(),
                psk,
                device_name: "Хост".into(),
                identity: host_identity.clone(),
                platform: host_platform,
                store: host_store,
                settings: settings.clone(),
                events: host_tx,
            },
            listener,
        )
        .unwrap();

    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest(GuestConfig {
        room_id,
        psk,
        host_address: "127.0.0.1".into(),
        port,
        device_name: "Гость".into(),
        device_id: "guest-rejected".into(),
        identity: guest_identity.clone(),
        pinned_host_key: Some(host_identity.public_key()),
        platform: guest_platform,
        store: guest_store,
        settings,
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });

    let rejected = reject_next_guest(&host_handle, &mut host_rx);
    assert_eq!(rejected, "Гость");
    let error = wait_for(&mut guest_rx, Duration::from_secs(8), |event| match event {
        AppEvent::Status(ConnectionStatus::Error(message)) => Some(message.clone()),
        _ => None,
    })
    .expect("отклонённый гость должен получить понятную ошибку");
    assert!(
        error.contains("отклонил"),
        "неожиданный текст отказа: {error}"
    );
    assert!(!guest_handle.connected());
    let waiting = wait_for(&mut host_rx, Duration::from_secs(5), |event| {
        matches!(event, AppEvent::Status(ConnectionStatus::Waiting)).then_some(())
    });
    assert!(
        waiting.is_some(),
        "после отказа хост должен снова ждать гостя"
    );

    // Отказ не ломает сервер: следующий гость снова получает запрос,
    // который можно подтвердить.
    let (second_tx, mut second_rx) = mpsc::unbounded_channel();
    let second_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let second_platform =
        TestPlatform::new(second_identity.clone(), dir.path().join("second-guest"));
    let second_handle = engine.start_guest(GuestConfig {
        room_id: room_id_of_psk(&psk),
        psk,
        host_address: "127.0.0.1".into(),
        port,
        device_name: "Второй гость".into(),
        device_id: "guest-second".into(),
        identity: second_identity,
        pinned_host_key: Some(host_identity.public_key()),
        platform: second_platform,
        store: Arc::new(Mutex::new(Store::open_in_memory().unwrap())),
        settings: Arc::new(Mutex::new(AppSettings {
            device_name: "Второй гость".into(),
            ..Default::default()
        })),
        events: second_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });
    approve_next_guest(&host_handle, &mut host_rx);
    let joined = wait_for(&mut second_rx, Duration::from_secs(8), |event| {
        matches!(event, AppEvent::PeerJoined { .. }).then_some(())
    });
    assert!(
        joined.is_some(),
        "после отказа следующий гость должен подключаться после подтверждения"
    );

    host_handle.stop();
    guest_handle.stop();
    second_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn guest_leaving_while_waiting_for_approval_closes_request() {
    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let psk = [42u8; 32];
    let room_id = room_id_of_psk(&psk);
    let settings = guest_settings();

    let engine = NetworkEngine::new().unwrap();
    let (host_tx, mut host_rx) = mpsc::unbounded_channel();
    let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    let host_handle = engine
        .start_host(
            HostConfig {
                room_id: room_id.clone(),
                psk,
                device_name: "Хост".into(),
                identity: host_identity.clone(),
                platform: host_platform,
                store: host_store,
                settings: settings.clone(),
                events: host_tx,
            },
            listener,
        )
        .unwrap();

    let (guest_tx, _guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest(GuestConfig {
        room_id,
        psk,
        host_address: "127.0.0.1".into(),
        port,
        device_name: "Гость".into(),
        device_id: "guest-cancels-approval".into(),
        identity: guest_identity,
        pinned_host_key: Some(host_identity.public_key()),
        platform: guest_platform,
        store: guest_store,
        settings,
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });

    let _ = next_join_request(&mut host_rx);
    guest_handle.stop();
    let waiting = wait_for(&mut host_rx, Duration::from_secs(3), |event| {
        matches!(event, AppEvent::Status(ConnectionStatus::Waiting)).then_some(())
    });
    assert!(
        waiting.is_some(),
        "уход гостя должен сразу закрыть запрос и вернуть хост в ожидание"
    );
    assert!(
        !host_handle.resolve_join(true),
        "после ухода гостя подтверждать уже нечего"
    );

    host_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn wrong_psk_is_fatal_and_is_not_retried() {
    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let host_psk = [51u8; 32];
    let guest_psk = [52u8; 32];
    let room_id = room_id_of_psk(&host_psk);
    let settings = guest_settings();

    let engine = NetworkEngine::new().unwrap();
    let (host_tx, _host_rx) = mpsc::unbounded_channel();
    let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    let host_handle = engine
        .start_host(
            HostConfig {
                room_id: room_id.clone(),
                psk: host_psk,
                device_name: "Хост".into(),
                identity: host_identity.clone(),
                platform: host_platform.clone(),
                store: host_store,
                settings: settings.clone(),
                events: host_tx,
            },
            listener,
        )
        .unwrap();

    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest(GuestConfig {
        room_id,
        psk: guest_psk,
        host_address: "127.0.0.1".into(),
        port,
        device_name: "Гость".into(),
        device_id: "guest-wrong-psk".into(),
        identity: guest_identity.clone(),
        pinned_host_key: None,
        platform: guest_platform.clone(),
        store: guest_store,
        settings,
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });

    let error = wait_for(&mut guest_rx, Duration::from_secs(8), |event| match event {
        AppEvent::Status(ConnectionStatus::Error(message)) => Some(message.clone()),
        _ => None,
    })
    .expect("неверный PSK должен давать принципиальную ошибку");
    assert!(
        error.contains("рукопожатие"),
        "неожиданный текст ошибки: {error}"
    );

    let mut statuses = Vec::new();
    let deadline = Instant::now() + Duration::from_millis(700);
    while Instant::now() < deadline {
        while let Ok(event) = guest_rx.try_recv() {
            if let AppEvent::Status(status) = event {
                statuses.push(status);
            }
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(
        !statuses.iter().any(|status| matches!(
            status,
            ConnectionStatus::Reconnecting | ConnectionStatus::Connecting
        )),
        "неверный PSK не должен запускать автоповторы: {statuses:?}"
    );
    assert!(!guest_handle.connected());

    host_handle.stop();
    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn host_closing_during_handshake_is_transient_and_retries() {
    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let psk = [56u8; 32];
    let room_id = room_id_of_psk(&psk);
    let settings = guest_settings();

    // Сначала «хост» принимает TCP и сразу закрывает соединение, не завершив
    // рукопожатие. Это не должно считаться неверным кодом комнаты.
    let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    let engine = NetworkEngine::new().unwrap();
    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest(GuestConfig {
        room_id: room_id.clone(),
        psk,
        host_address: "127.0.0.1".into(),
        port,
        device_name: "Гость".into(),
        device_id: "guest-handshake-drop".into(),
        identity: guest_identity.clone(),
        pinned_host_key: Some(host_identity.public_key()),
        platform: guest_platform.clone(),
        store: guest_store,
        settings: settings.clone(),
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });
    let (accepted, _) = listener.accept().unwrap();
    drop(accepted);
    drop(listener);

    let reconnecting = wait_for(&mut guest_rx, Duration::from_secs(5), |event| {
        matches!(event, AppEvent::Status(ConnectionStatus::Reconnecting)).then_some(())
    });
    assert!(
        reconnecting.is_some(),
        "обрыв рукопожатия должен считаться временной ошибкой"
    );

    // Настоящий хост появляется на том же порту — повтор должен увенчаться успехом.
    let listener = std::net::TcpListener::bind(("127.0.0.1", port)).unwrap();
    let (host_tx, mut host_rx) = mpsc::unbounded_channel();
    let host_handle = engine
        .start_host(
            HostConfig {
                room_id,
                psk,
                device_name: "Хост".into(),
                identity: host_identity.clone(),
                platform: host_platform,
                store: host_store,
                settings,
                events: host_tx,
            },
            listener,
        )
        .unwrap();
    approve_next_guest(&host_handle, &mut host_rx);

    let joined = wait_for(&mut guest_rx, Duration::from_secs(6), |event| {
        matches!(event, AppEvent::PeerJoined { .. }).then_some(())
    });
    assert!(
        joined.is_some(),
        "гость должен переподключиться после обрыва рукопожатия"
    );

    host_handle.stop();
    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn guest_retries_transient_connection_failure_until_host_appears() {
    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let psk = [61u8; 32];
    let room_id = room_id_of_psk(&psk);
    let settings = guest_settings();

    // Занимаем порт и сразу освобождаем: первый шаг гостя получит отказ.
    let reservation = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = reservation.local_addr().unwrap().port();
    drop(reservation);

    let engine = NetworkEngine::new().unwrap();
    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest(GuestConfig {
        room_id: room_id.clone(),
        psk,
        host_address: "127.0.0.1".into(),
        port,
        device_name: "Гость".into(),
        device_id: "guest-retry".into(),
        identity: guest_identity.clone(),
        pinned_host_key: Some(host_identity.public_key()),
        platform: guest_platform.clone(),
        store: guest_store,
        settings: settings.clone(),
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });
    let first_error = wait_for(&mut guest_rx, Duration::from_secs(5), |event| match event {
        AppEvent::Status(ConnectionStatus::Reconnecting) => Some(()),
        _ => None,
    });
    assert!(
        first_error.is_some(),
        "гость должен сообщить о временной ошибке и перейти к переподключению"
    );

    // Хост появляется уже после первой неудачной попытки.
    std::thread::sleep(Duration::from_millis(250));
    let listener = std::net::TcpListener::bind(("127.0.0.1", port)).unwrap();
    let (host_tx, mut host_rx) = mpsc::unbounded_channel();
    let host_handle = engine
        .start_host(
            HostConfig {
                room_id,
                psk,
                device_name: "Хост".into(),
                identity: host_identity.clone(),
                platform: host_platform.clone(),
                store: host_store,
                settings,
                events: host_tx,
            },
            listener,
        )
        .unwrap();
    approve_next_guest(&host_handle, &mut host_rx);

    let joined = wait_for(&mut guest_rx, Duration::from_secs(6), |event| {
        matches!(event, AppEvent::PeerJoined { .. }).then_some(())
    });
    assert!(
        joined.is_some(),
        "гость должен переподключиться, когда хост появился"
    );
    assert!(guest_handle.connected());

    host_handle.stop();
    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn stop_cancels_guest_handshake_in_progress() {
    let dir = tempfile::tempdir().unwrap();
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let psk = [71u8; 32];
    let room_id = room_id_of_psk(&psk);

    // Сервер принимает соединение, но не отвечает на рукопожатие: гость
    // остаётся в ожидании ответа, пока его не остановят.
    let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    let engine = NetworkEngine::new().unwrap();
    let (guest_tx, _guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest(GuestConfig {
        room_id,
        psk,
        host_address: "127.0.0.1".into(),
        port,
        device_name: "Гость".into(),
        device_id: "guest-cancel".into(),
        identity: guest_identity.clone(),
        pinned_host_key: None,
        platform: guest_platform,
        store: guest_store,
        settings: guest_settings(),
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });

    let (mut stream, _) = listener.accept().unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(2)))
        .unwrap();
    let mut buffer = [0u8; 4096];
    let first = stream
        .read(&mut buffer)
        .expect("гость должен начать рукопожатие");
    assert!(first > 0);

    guest_handle.stop();
    // После остановки будущее рукопожатия отменяется и сокет закрывается,
    // а не продолжает ждать ответ хоста до 10-секундного таймаута.
    let mut closed = false;
    let deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < deadline {
        match stream.read(&mut buffer) {
            Ok(0) => {
                closed = true;
                break;
            }
            Ok(_) => continue,
            Err(error)
                if matches!(
                    error.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) =>
            {
                break;
            }
            Err(error) => panic!("неожиданная ошибка чтения: {error}"),
        }
    }
    assert!(
        closed,
        "остановка должна немедленно закрыть незавершённое рукопожатие"
    );
}

/// Небольшой стенд для тестов pre-auth: хост на loopback и запуск гостей
/// с общими настройками комнаты.
struct HostHarness {
    dir: tempfile::TempDir,
    engine: NetworkEngine,
    handle: SessionHandle,
    events: mpsc::UnboundedReceiver<AppEvent>,
    port: u16,
    psk: [u8; 32],
    room_id: String,
    identity: Arc<dyn DeviceSigner>,
    settings: Arc<Mutex<AppSettings>>,
}

impl HostHarness {
    fn start(psk: [u8; 32]) -> Self {
        let dir = tempfile::tempdir().unwrap();
        let identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
        let platform = TestPlatform::new(identity.clone(), dir.path().join("host"));
        let store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
        let room_id = room_id_of_psk(&psk);
        // R06: finish_message сохраняет сообщение до ack/UI; FK messages→rooms
        // требует строку комнаты, как в рабочем AppController (upsert_room).
        store
            .lock()
            .unwrap()
            .upsert_room(&trainchat_core::model::RoomSummary {
                id: room_id.clone(),
                name: "Хост".into(),
                role: Role::Host,
                psk: Some(psk.to_vec()),
                last_connected_at_millis: 0,
                host_address: Some("127.0.0.1".into()),
                port: 0,
                host_signing_key: None,
            })
            .unwrap();
        let settings = guest_settings();
        let engine = NetworkEngine::new().unwrap();
        let (tx, events) = mpsc::unbounded_channel();
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = engine
            .start_host(
                HostConfig {
                    room_id: room_id.clone(),
                    psk,
                    device_name: "Хост".into(),
                    identity: identity.clone(),
                    platform,
                    store,
                    settings: settings.clone(),
                    events: tx,
                },
                listener,
            )
            .unwrap();
        Self {
            dir,
            engine,
            handle,
            events,
            port,
            psk,
            room_id,
            identity,
            settings,
        }
    }

    fn start_guest(&self, device_id: &str) -> (SessionHandle, mpsc::UnboundedReceiver<AppEvent>) {
        let (handle, events, _) = self.start_named_guest(device_id, "Гость");
        (handle, events)
    }

    fn start_named_guest(
        &self,
        device_id: &str,
        name: &str,
    ) -> (
        SessionHandle,
        mpsc::UnboundedReceiver<AppEvent>,
        Arc<dyn DeviceSigner>,
    ) {
        let identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
        let platform = TestPlatform::new(
            identity.clone(),
            self.dir.path().join(format!("guest-{device_id}")),
        );
        let (tx, events) = mpsc::unbounded_channel();
        let store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
        store
            .lock()
            .unwrap()
            .upsert_room(&trainchat_core::model::RoomSummary {
                id: self.room_id.clone(),
                name: name.into(),
                role: Role::Guest,
                psk: Some(self.psk.to_vec()),
                last_connected_at_millis: 0,
                host_address: Some("127.0.0.1".into()),
                port: self.port,
                host_signing_key: None,
            })
            .unwrap();
        let handle = self.engine.start_guest(GuestConfig {
            room_id: self.room_id.clone(),
            psk: self.psk,
            host_address: "127.0.0.1".into(),
            port: self.port,
            device_name: name.into(),
            device_id: device_id.into(),
            identity: identity.clone(),
            pinned_host_key: Some(self.identity.public_key()),
            platform,
            store,
            settings: self.settings.clone(),
            events: tx,
            app_backgrounded: Arc::new(AtomicBool::new(false)),
        });
        (handle, events, identity)
    }
}

/// «Молчащий» TCP-клиент: подключился и ничего не отправляет.
fn connect_silent(port: u16) -> std::net::TcpStream {
    let stream = std::net::TcpStream::connect(("127.0.0.1", port))
        .expect("не удалось подключиться к тестовому хосту");
    stream
        .set_read_timeout(Some(Duration::from_millis(100)))
        .unwrap();
    stream
}

/// Ждёт, пока хост примет очередное соединение в pre-auth (статус Connecting).
fn wait_until_preauth_accepted(host_rx: &mut mpsc::UnboundedReceiver<AppEvent>) {
    let accepted = wait_for(host_rx, Duration::from_secs(3), |event| {
        matches!(event, AppEvent::Status(ConnectionStatus::Connecting)).then_some(())
    });
    assert!(
        accepted.is_some(),
        "хост не принял TCP-соединение в pre-auth"
    );
}

fn wait_for_log(
    host_rx: &mut mpsc::UnboundedReceiver<AppEvent>,
    needle: &str,
    deadline: Duration,
) -> String {
    wait_for(host_rx, deadline, |event| match event {
        AppEvent::Log { message, .. } if message.contains(needle) => Some(message.clone()),
        _ => None,
    })
    .unwrap_or_else(|| panic!("не дождались лога с «{needle}»"))
}

/// Проверяет, что сервер закрыл TCP-соединение (EOF или reset) в пределах
/// `deadline`. Данные от хоста, если пришли, дочитываются до EOF.
fn assert_closed_within(stream: &mut std::net::TcpStream, deadline: Duration, what: &str) {
    let started = Instant::now();
    let mut buffer = [0u8; 128];
    loop {
        match stream.read(&mut buffer) {
            Ok(0) => return,
            Ok(_) => {}
            Err(error)
                if matches!(
                    error.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) => {}
            Err(error)
                if matches!(
                    error.kind(),
                    std::io::ErrorKind::ConnectionReset
                        | std::io::ErrorKind::ConnectionAborted
                        | std::io::ErrorKind::BrokenPipe
                ) =>
            {
                return;
            }
            Err(error) => panic!("неожиданная ошибка чтения ({what}): {error}"),
        }
        if started.elapsed() >= deadline {
            panic!("{what}: соединение не закрыто за {deadline:?}");
        }
    }
}

#[test]
fn silent_tcp_client_does_not_block_legitimate_guest() {
    let mut host = HostHarness::start([81u8; 32]);

    // Молчащий клиент занимает pre-auth слот и ничего не шлёт.
    let mut silent = connect_silent(host.port);
    wait_until_preauth_accepted(&mut host.events);

    let (guest_handle, mut guest_events) = host.start_guest("guest-despite-silent");
    let request_started = Instant::now();
    let requested = wait_for(
        &mut host.events,
        Duration::from_secs(2),
        |event| match event {
            AppEvent::JoinRequest { name, .. } => Some(name.clone()),
            _ => None,
        },
    );
    let requested = requested.expect(
        "легальный гость должен дойти до JoinRequest, пока молчащий клиент ещё в пределах таймаута",
    );
    assert_eq!(requested, "Гость");
    assert!(
        request_started.elapsed() < Duration::from_secs(2),
        "accept не должен блокироваться на молчащем клиенте: {:?}",
        request_started.elapsed()
    );

    // Успешное рукопожатие легального гостя отменяет оставшуюся pre-auth
    // попытку: сокет молчащего клиента закрывается ещё до approval.
    assert_closed_within(
        &mut silent,
        Duration::from_secs(2),
        "молчащий клиент после успешного рукопожатия гостя",
    );
    assert!(!host.handle.connected());

    assert!(host.handle.resolve_join(true), "запрос должен быть активен");
    assert!(
        wait_for(&mut host.events, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::PeerJoined { name, .. } if name == "Гость").then_some(())
        })
        .is_some(),
        "хост не увидел гостя после подтверждения"
    );
    assert!(
        wait_for(&mut guest_events, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::PeerJoined { name, .. } if name == "Хост").then_some(())
        })
        .is_some(),
        "гость не увидел хоста после подтверждения"
    );
    assert!(host.handle.connected());
    assert!(guest_handle.connected());

    host.handle.stop();
    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn preauth_per_ip_limit_rejects_excess_connections_and_releases_slot() {
    let mut host = HostHarness::start([82u8; 32]);

    let mut first = connect_silent(host.port);
    wait_until_preauth_accepted(&mut host.events);
    let second = connect_silent(host.port);
    wait_until_preauth_accepted(&mut host.events);

    // Третье соединение с того же 127.0.0.1 не должно занять слот и должно
    // быть сразу закрыто с записью в лог.
    let mut third = connect_silent(host.port);
    let rejected = wait_for_log(&mut host.events, "pre-auth", Duration::from_secs(2));
    assert!(
        rejected.contains("2/4") && rejected.contains("2/2"),
        "в логе отказа должны быть видны занятые слоты: {rejected}"
    );
    assert_closed_within(&mut third, Duration::from_secs(2), "лишнее соединение");

    // Один silent-клиент уходит: его слот освобождается, и легальный гость с
    // того же IP проходит, хотя второй молчащий клиент ещё висит.
    drop(second);
    let failed = wait_for_log(&mut host.events, "гость отклонён", Duration::from_secs(2));
    assert!(failed.contains("гость отклонён"), "{failed}");

    let (guest_handle, mut guest_events) = host.start_guest("guest-after-slot-release");
    let requested = wait_for(
        &mut host.events,
        Duration::from_secs(3),
        |event| match event {
            AppEvent::JoinRequest { name, .. } => Some(name.clone()),
            _ => None,
        },
    );
    assert_eq!(
        requested.as_deref(),
        Some("Гость"),
        "после освобождения слота гость должен дойти до JoinRequest"
    );
    assert!(host.handle.resolve_join(true));
    assert!(
        wait_for(&mut guest_events, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::PeerJoined { name, .. } if name == "Хост").then_some(())
        })
        .is_some(),
        "гость не подключился после освобождения слота"
    );
    assert!(
        wait_for(&mut host.events, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::PeerJoined { name, .. } if name == "Гость").then_some(())
        })
        .is_some(),
        "хост не увидел гостя после освобождения слота"
    );

    // Оставшийся silent-клиент тоже отменён успешным рукопожатием гостя.
    assert_closed_within(
        &mut first,
        Duration::from_secs(2),
        "оставшийся silent-клиент",
    );

    host.handle.stop();
    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn silent_preauth_attempts_time_out_quickly_and_free_slots() {
    let mut host = HostHarness::start([85u8; 32]);
    let mut first = connect_silent(host.port);
    wait_until_preauth_accepted(&mut host.events);
    let mut second = connect_silent(host.port);
    wait_until_preauth_accepted(&mut host.events);

    let started = Instant::now();
    for _ in 0..2 {
        let message = wait_for_log(
            &mut host.events,
            "таймаут рукопожатия",
            Duration::from_secs(6),
        );
        assert!(message.contains("таймаут рукопожатия"), "{message}");
    }
    let elapsed = started.elapsed();
    assert!(
        elapsed < Duration::from_secs(6),
        "молчащие клиенты должны отвалиться по короткому таймауту, а не висеть 10 с: {elapsed:?}"
    );

    assert_closed_within(
        &mut first,
        Duration::from_secs(2),
        "silent #1 после таймаута",
    );
    assert_closed_within(
        &mut second,
        Duration::from_secs(2),
        "silent #2 после таймаута",
    );

    // Слоты вернулись: легальный гость снова проходит.
    let (guest_handle, mut guest_events) = host.start_guest("guest-after-preauth-timeout");
    let requested = wait_for(
        &mut host.events,
        Duration::from_secs(3),
        |event| match event {
            AppEvent::JoinRequest { name, .. } => Some(name.clone()),
            _ => None,
        },
    );
    assert_eq!(requested.as_deref(), Some("Гость"));
    assert!(host.handle.resolve_join(true));
    assert!(
        wait_for(&mut guest_events, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::PeerJoined { name, .. } if name == "Хост").then_some(())
        })
        .is_some(),
        "гость не подключился после освобождения слотов по таймауту"
    );

    host.handle.stop();
    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn stopping_host_cancels_preauth_attempts_without_events_or_leaked_slots() {
    let mut host = HostHarness::start([83u8; 32]);
    let mut first = connect_silent(host.port);
    wait_until_preauth_accepted(&mut host.events);
    let mut second = connect_silent(host.port);
    wait_until_preauth_accepted(&mut host.events);
    assert!(
        !host.handle.resolve_join(true),
        "до Hello запроса на подтверждение быть не должно"
    );

    host.handle.stop();
    let stopped = wait_for_log(
        &mut host.events,
        "сервер остановлен",
        Duration::from_secs(3),
    );
    assert!(
        stopped.contains("pre-auth 0/4"),
        "при остановке все pre-auth слоты должны быть возвращены: {stopped}"
    );

    assert_closed_within(&mut first, Duration::from_secs(2), "silent #1 после stop");
    assert_closed_within(&mut second, Duration::from_secs(2), "silent #2 после stop");

    // Отменённые pre-auth задачи не должны присылать события после остановки.
    let mut stray = Vec::new();
    let deadline = Instant::now() + Duration::from_millis(500);
    while Instant::now() < deadline {
        while let Ok(event) = host.events.try_recv() {
            stray.push(event);
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(
        stray.is_empty(),
        "фоновые pre-auth задачи оставили события после остановки: {stray:?}"
    );
    assert!(
        !host.handle.resolve_join(true),
        "после остановки подтверждать нечего"
    );
}

#[test]
fn stopping_host_while_awaiting_approval_closes_join_request() {
    let mut host = HostHarness::start([84u8; 32]);
    let (guest_handle, mut guest_events) = host.start_guest("guest-waiting-for-approval");

    let requested = wait_for(
        &mut host.events,
        Duration::from_secs(3),
        |event| match event {
            AppEvent::JoinRequest { name, .. } => Some(name.clone()),
            _ => None,
        },
    );
    assert_eq!(requested.as_deref(), Some("Гость"));
    assert!(!host.handle.connected());

    host.handle.stop();

    let closed = wait_for(&mut host.events, Duration::from_secs(2), |event| {
        matches!(event, AppEvent::JoinRequestClosed { .. }).then_some(())
    });
    assert!(
        closed.is_some(),
        "остановка хоста должна закрыть открытый JoinRequest"
    );
    let stopped = wait_for_log(
        &mut host.events,
        "сервер остановлен",
        Duration::from_secs(3),
    );
    assert!(stopped.contains("pre-auth 0/4"), "{stopped}");
    assert!(
        !host.handle.resolve_join(true),
        "после остановки подтверждать нечего"
    );

    let reconnecting = wait_for(&mut guest_events, Duration::from_secs(3), |event| {
        matches!(event, AppEvent::Status(ConnectionStatus::Reconnecting)).then_some(())
    });
    assert!(
        reconnecting.is_some(),
        "гость должен заметить закрытие соединения хостом"
    );
    assert!(!guest_handle.connected());

    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

/// Хост + два гостя: состав из трёх участников, сообщения ретранслируются
/// между гостями с исходными подписями, а уход одного не рвёт соединение
/// второго и не останавливает комнату.
#[test]
fn host_relays_chat_and_roster_between_two_guests() {
    let mut host = HostHarness::start([91u8; 32]);
    let (guest1, mut g1_rx, g1_identity) = host.start_named_guest("guest-one", "Гость Один");
    approve_next_guest(&host.handle, &mut host.events);
    assert!(
        wait_for(&mut g1_rx, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::PeerJoined { name, .. } if name == "Хост").then_some(())
        })
        .is_some(),
        "первый гость не подключился"
    );

    let (guest2, mut g2_rx, g2_identity) = host.start_named_guest("guest-two", "Гость Два");
    approve_next_guest(&host.handle, &mut host.events);

    let roster_of_three = |participants: &Vec<Participant>| {
        participants.len() == 3
            && participants.iter().any(|p| p.id == HOST_ID && p.is_host)
            && participants
                .iter()
                .any(|p| p.id == "guest-one" && p.name == "Гость Один")
            && participants
                .iter()
                .any(|p| p.id == "guest-two" && p.name == "Гость Два")
    };
    let roster1 = wait_for(&mut g1_rx, Duration::from_secs(5), |event| match event {
        AppEvent::Participants(participants) if roster_of_three(participants) => {
            Some(participants.clone())
        }
        _ => None,
    })
    .expect("первый гость не увидел состав из трёх участников");
    let roster2 = wait_for(&mut g2_rx, Duration::from_secs(5), |event| match event {
        AppEvent::Participants(participants) if roster_of_three(participants) => {
            Some(participants.clone())
        }
        _ => None,
    })
    .expect("второй гость не увидел состав из трёх участников");
    assert_eq!(roster1, roster2);
    assert!(
        wait_for(
            &mut host.events,
            Duration::from_secs(5),
            |event| match event {
                AppEvent::Participants(participants) if roster_of_three(participants) => {
                    Some(participants.clone())
                }
                _ => None,
            }
        )
        .is_some(),
        "хост не увидел состав из трёх участников"
    );
    assert!(guest1.connected() && guest2.connected());

    // SEC-01-5: источник фильма — только хост. Подмена MediaUpdate от гостя
    // не ретранслируется и не помечает чужое медиа как host-медиа.
    assert!(guest2.send(Message::MediaUpdate {
        media: Some(MediaInfo {
            name: Some("подмена.mkv".into()),
            size_bytes: Some(1),
            duration_ms: Some(1),
            sha256: None,
        }),
    }));
    let spoof_at_host = wait_for(&mut host.events, Duration::from_millis(700), |event| {
        matches!(event, AppEvent::MediaChanged { .. }).then_some(())
    });
    assert!(spoof_at_host.is_none(), "хост принял медиа от гостя");
    let spoof_at_guest = wait_for(&mut g1_rx, Duration::from_millis(700), |event| {
        matches!(event, AppEvent::MediaChanged { .. }).then_some(())
    });
    assert!(
        spoof_at_guest.is_none(),
        "медиа от гостя было ретранслировано другому гостю"
    );

    // 1. Сообщение первого гостя получают и хост, и второй гость.
    let (chat1, _) = trainchat_app::engine::build_image_messages(
        &*g1_identity,
        "guest-one",
        &g1_identity.public_key(),
        "multi-1",
        "привет от первого гостя",
        1_700_000_100_000,
        None,
        None,
    )
    .unwrap();
    assert!(guest1.send(chat1));
    let at_host = wait_for(
        &mut host.events,
        Duration::from_secs(5),
        |event| match event {
            AppEvent::MessageUpsert { message } if message.id == "multi-1" => Some(message.clone()),
            _ => None,
        },
    )
    .expect("хост не получил сообщение первого гостя");
    let at_guest2 = wait_for(&mut g2_rx, Duration::from_secs(5), |event| match event {
        AppEvent::MessageUpsert { message } if message.id == "multi-1" => Some(message.clone()),
        _ => None,
    })
    .expect("второй гость не получил сообщение первого гостя");
    assert_eq!(at_guest2.text, at_host.text);
    assert_eq!(at_guest2.sender_id.as_deref(), Some("guest-one"));
    assert_eq!(at_guest2.sender_key, at_host.sender_key);

    // 2. Сообщение второго гостя получает первый.
    let (chat2, _) = trainchat_app::engine::build_image_messages(
        &*g2_identity,
        "guest-two",
        &g2_identity.public_key(),
        "multi-2",
        "ответ второго гостя",
        1_700_000_200_000,
        None,
        None,
    )
    .unwrap();
    assert!(guest2.send(chat2));
    let at_guest1 = wait_for(&mut g1_rx, Duration::from_secs(5), |event| match event {
        AppEvent::MessageUpsert { message } if message.id == "multi-2" => Some(message.clone()),
        _ => None,
    })
    .expect("первый гость не получил сообщение второго");
    assert_eq!(at_guest1.sender_id.as_deref(), Some("guest-two"));
    assert_eq!(at_guest1.text, "ответ второго гостя");

    // 3. Ready меняет состав у всех, не завершая сессию.
    assert!(guest2.send(Message::Ready { ready: false }));
    assert!(
        wait_for(&mut g1_rx, Duration::from_secs(5), |event| match event {
            AppEvent::Participants(participants)
                if participants.iter().any(|p| p.id == "guest-two" && !p.ready) =>
            {
                Some(())
            }
            _ => None,
        })
        .is_some(),
        "готовность второго гостя не дошла до первого"
    );

    // 4. Уход первого гостя не рвёт соединение второго с хостом.
    guest1.stop();
    let after_leave = wait_for(&mut g2_rx, Duration::from_secs(5), |event| match event {
        AppEvent::Participants(participants)
            if participants.len() == 2 && !participants.iter().any(|p| p.id == "guest-one") =>
        {
            Some(participants.clone())
        }
        _ => None,
    })
    .expect("второй гость не увидел уход первого из состава");
    assert!(after_leave.iter().any(|p| p.id == HOST_ID));
    assert!(host.handle.connected(), "хост должен остаться в комнате");
    assert!(guest2.connected(), "второй гость не должен отключиться");

    let (chat3, _) = trainchat_app::engine::build_image_messages(
        &*g2_identity,
        "guest-two",
        &g2_identity.public_key(),
        "multi-3",
        "второй гость всё ещё здесь",
        1_700_000_300_000,
        None,
        None,
    )
    .unwrap();
    assert!(guest2.send(chat3));
    assert!(
        wait_for(
            &mut host.events,
            Duration::from_secs(5),
            |event| match event {
                AppEvent::MessageUpsert { message } if message.id == "multi-3" => Some(()),
                _ => None,
            }
        )
        .is_some(),
        "сообщение оставшегося гостя должно доходить до хоста"
    );

    guest2.stop();
    host.handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

/// Пара «хост + гость» с доступными из теста хранилищами и ключами: нужно
/// для проверки status/reaction после reconnect.
struct ChatPair {
    _dir: tempfile::TempDir,
    host: SessionHandle,
    guest: SessionHandle,
    host_rx: mpsc::UnboundedReceiver<AppEvent>,
    guest_rx: mpsc::UnboundedReceiver<AppEvent>,
    host_store: Arc<Mutex<Store>>,
    host_identity: Arc<dyn DeviceSigner>,
    guest_identity: Arc<dyn DeviceSigner>,
    room_id: String,
    psk: [u8; 32],
    engine: NetworkEngine,
    settings: Arc<Mutex<AppSettings>>,
    port: u16,
}

impl ChatPair {
    fn start() -> Self {
        let dir = tempfile::tempdir().unwrap();
        let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
        let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
        let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
        let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
        let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
        let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
        let psk = [44u8; 32];
        let room_id = room_id_of_psk(&psk);
        for (store, role, name) in [
            (&host_store, Role::Host, "Хост"),
            (&guest_store, Role::Guest, "Гость"),
        ] {
            store
                .lock()
                .unwrap()
                .upsert_room(&trainchat_core::model::RoomSummary {
                    id: room_id.clone(),
                    name: name.into(),
                    role,
                    psk: Some(psk.to_vec()),
                    last_connected_at_millis: 0,
                    host_address: Some("127.0.0.1".into()),
                    port: 0,
                    host_signing_key: None,
                })
                .unwrap();
        }
        let settings = Arc::new(Mutex::new(AppSettings {
            device_name: "Хост".into(),
            ..Default::default()
        }));
        let engine = NetworkEngine::new().unwrap();
        let (host_tx, mut host_rx) = mpsc::unbounded_channel();
        let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        let host = engine
            .start_host(
                HostConfig {
                    room_id: room_id.clone(),
                    psk,
                    device_name: "Хост".into(),
                    identity: host_identity.clone(),
                    platform: host_platform,
                    store: host_store.clone(),
                    settings: settings.clone(),
                    events: host_tx,
                },
                listener,
            )
            .unwrap();
        let guest = engine.start_guest(GuestConfig {
            room_id: room_id.clone(),
            psk,
            host_address: "127.0.0.1".into(),
            port,
            device_name: "Гость".into(),
            device_id: "guest-1".into(),
            identity: guest_identity.clone(),
            pinned_host_key: Some(host_identity.public_key()),
            platform: guest_platform,
            store: guest_store.clone(),
            settings: settings.clone(),
            events: guest_tx,
            app_backgrounded: Arc::new(AtomicBool::new(false)),
        });
        approve_next_guest(&host, &mut host_rx);
        assert!(
            wait_for(&mut host_rx, Duration::from_secs(8), |event| matches!(
                event,
                AppEvent::PeerJoined { name, .. } if name == "Гость"
            )
            .then_some(()))
            .is_some(),
            "хост не увидел гостя"
        );
        assert!(
            wait_for(&mut guest_rx, Duration::from_secs(8), |event| matches!(
                event,
                AppEvent::PeerJoined { name, .. } if name == "Хост"
            )
            .then_some(()))
            .is_some(),
            "гость не увидел хоста"
        );
        Self {
            _dir: dir,
            host,
            guest,
            host_rx,
            guest_rx,
            host_store,
            host_identity,
            guest_identity,
            room_id,
            psk,
            engine,
            settings,
            port,
        }
    }

    /// Второй гость с отдельным ключом — для проверки авторства реакции.
    fn add_guest(
        &self,
        device_id: &str,
        name: &str,
    ) -> (
        SessionHandle,
        mpsc::UnboundedReceiver<AppEvent>,
        Arc<dyn DeviceSigner>,
        Arc<Mutex<Store>>,
    ) {
        let identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
        let platform = TestPlatform::new(identity.clone(), self._dir.path().join(device_id));
        let store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
        store
            .lock()
            .unwrap()
            .upsert_room(&trainchat_core::model::RoomSummary {
                id: self.room_id.clone(),
                name: name.into(),
                role: Role::Guest,
                psk: Some(self.psk.to_vec()),
                last_connected_at_millis: 0,
                host_address: Some("127.0.0.1".into()),
                port: self.port,
                host_signing_key: None,
            })
            .unwrap();
        let (tx, events) = mpsc::unbounded_channel();
        let handle = self.engine.start_guest(GuestConfig {
            room_id: self.room_id.clone(),
            psk: self.psk,
            host_address: "127.0.0.1".into(),
            port: self.port,
            device_name: name.into(),
            device_id: device_id.into(),
            identity: identity.clone(),
            pinned_host_key: Some(self.host_identity.public_key()),
            platform,
            store: store.clone(),
            settings: self.settings.clone(),
            events: tx,
            app_backgrounded: Arc::new(AtomicBool::new(false)),
        });
        (handle, events, identity, store)
    }

    /// Гость с тем же device_id/ключом после обрыва: проверяет, что авторство
    /// реакций и ack переживают переподключение в рамках сессии.
    fn reconnect_guest(
        &self,
        identity: Arc<dyn DeviceSigner>,
    ) -> (SessionHandle, mpsc::UnboundedReceiver<AppEvent>) {
        let platform =
            TestPlatform::new(identity.clone(), self._dir.path().join("guest-reconnected"));
        let store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
        store
            .lock()
            .unwrap()
            .upsert_room(&trainchat_core::model::RoomSummary {
                id: self.room_id.clone(),
                name: "Гость".into(),
                role: Role::Guest,
                psk: Some(self.psk.to_vec()),
                last_connected_at_millis: 0,
                host_address: Some("127.0.0.1".into()),
                port: self.port,
                host_signing_key: None,
            })
            .unwrap();
        let (tx, events) = mpsc::unbounded_channel();
        let handle = self.engine.start_guest(GuestConfig {
            room_id: self.room_id.clone(),
            psk: self.psk,
            host_address: "127.0.0.1".into(),
            port: self.port,
            device_name: "Гость".into(),
            device_id: "guest-1".into(),
            identity,
            pinned_host_key: Some(self.host_identity.public_key()),
            platform,
            store,
            settings: self.settings.clone(),
            events: tx,
            app_backgrounded: Arc::new(AtomicBool::new(false)),
        });
        (handle, events)
    }

    fn stop(&self) {
        self.host.stop();
        self.guest.stop();
        std::thread::sleep(Duration::from_millis(200));
    }
}

fn signed_add(identity: &dyn DeviceSigner, id: &str, emoji: &str, sender_id: &str) -> Message {
    let payload = signing::reaction_payload(id, emoji, Some(sender_id));
    Message::Reaction {
        message_id: id.into(),
        emoji: emoji.into(),
        sender_id: Some(sender_id.into()),
        sender_name: None,
        sender_key: Some(Bytes(identity.public_key())),
        signature: Some(signing::sign(identity, &payload).unwrap()),
    }
}

fn signed_remove(identity: &dyn DeviceSigner, id: &str, emoji: &str, sender_id: &str) -> Message {
    let payload = signing::reaction_remove_payload(id, emoji);
    Message::ReactionRemove {
        message_id: id.into(),
        emoji: emoji.into(),
        sender_id: Some(sender_id.into()),
        sender_name: None,
        sender_key: Some(Bytes(identity.public_key())),
        signature: Some(signing::sign(identity, &payload).unwrap()),
    }
}

fn reaction_count(store: &Store, room_id: &str, id: &str, emoji: &str) -> u32 {
    store
        .message(room_id, id)
        .ok()
        .flatten()
        .and_then(|message| message.reactions.get(emoji).copied())
        .unwrap_or(0)
}

#[test]
fn signed_reaction_remove_is_applied_and_relayed_only_for_its_author() {
    let mut pair = ChatPair::start();
    let (guest2, mut guest2_rx, guest2_identity, guest2_store) =
        pair.add_guest("guest-2", "Второй");
    approve_next_guest(&pair.host, &mut pair.host_rx);
    assert!(
        wait_for(&mut guest2_rx, Duration::from_secs(8), |event| matches!(
            event,
            AppEvent::PeerJoined { name, .. } if name == "Хост"
        )
        .then_some(()))
        .is_some(),
        "второй гость не подключился"
    );
    assert!(
        wait_for(&mut guest2_rx, Duration::from_secs(5), |event| matches!(
            event,
            AppEvent::Participants(_)
        )
        .then_some(()))
        .is_some(),
        "второй гость не узнал состав комнаты"
    );

    let host_pub = pair.host_identity.public_key();
    let (chat, _) = trainchat_app::engine::build_image_messages(
        &*pair.host_identity,
        HOST_ID,
        &host_pub,
        "reaction-message",
        "реакции",
        1_700_000_400_000,
        None,
        None,
    )
    .unwrap();
    // В реальном приложении своё сообщение сохраняет UI-слой; в тесте
    // делаем это явно, иначе хост не сможет проверить существование цели.
    let mut own = ChatMessage::new_text(
        "reaction-message",
        &pair.room_id,
        "реакции",
        1_700_000_400_000,
        true,
    );
    own.sender_id = Some(HOST_ID.into());
    pair.host_store
        .lock()
        .unwrap()
        .upsert_message(&own)
        .unwrap();
    assert!(pair.host.send(chat));
    assert!(
        wait_for(&mut pair.guest_rx, Duration::from_secs(5), |event| {
            matches!(
                event,
                AppEvent::MessageUpsert { message } if message.id == "reaction-message"
            )
            .then_some(())
        })
        .is_some()
    );

    let emoji = "👍";
    // Гость 1 ставит реакцию — хост и гость 2 должны её увидеть.
    let add_payload = signing::reaction_payload("reaction-message", emoji, Some("guest-1"));
    let add_signature = signing::sign(&*pair.guest_identity, &add_payload).unwrap();
    assert!(pair.guest.send(Message::Reaction {
        message_id: "reaction-message".into(),
        emoji: emoji.into(),
        sender_id: Some("guest-1".into()),
        sender_name: Some("Гость".into()),
        sender_key: Some(Bytes(pair.guest_identity.public_key())),
        signature: Some(add_signature),
    }));
    assert!(
        wait_for(&mut pair.host_rx, Duration::from_secs(5), |event| matches!(
            event,
            AppEvent::ReactionAdded { id, emoji: e } if id == "reaction-message" && e == emoji
        )
        .then_some(()))
        .is_some(),
        "хост не применил реакцию"
    );
    assert!(
        wait_for(&mut guest2_rx, Duration::from_secs(5), |event| matches!(
            event,
            AppEvent::ReactionAdded { id, emoji: e } if id == "reaction-message" && e == emoji
        )
        .then_some(()))
        .is_some(),
        "реакция не была ретранслирована второму гостю"
    );
    // Хост хранит сообщение, отправленное через SessionHandle, только у гостей;
    // проверяем счётчик в хранилище второго гостя.
    assert_eq!(
        reaction_count(
            &guest2_store.lock().unwrap(),
            &pair.room_id,
            "reaction-message",
            emoji
        ),
        1
    );

    // Гость 2 пытается снять чужую реакцию: подпись корректная, автор — нет.
    let remove_payload = signing::reaction_remove_payload("reaction-message", emoji);
    let foreign_signature = signing::sign(&*guest2_identity, &remove_payload).unwrap();
    assert!(guest2.send(Message::ReactionRemove {
        message_id: "reaction-message".into(),
        emoji: emoji.into(),
        sender_id: Some("guest-2".into()),
        sender_name: Some("Второй".into()),
        sender_key: Some(Bytes(guest2_identity.public_key())),
        signature: Some(foreign_signature),
    }));
    assert!(
        wait_for(&mut pair.host_rx, Duration::from_secs(2), |event| matches!(
            event,
            AppEvent::ReactionRemoved(..)
        )
        .then_some(()))
        .is_none(),
        "чужую реакцию снимать нельзя"
    );
    assert_eq!(
        reaction_count(
            &guest2_store.lock().unwrap(),
            &pair.room_id,
            "reaction-message",
            emoji
        ),
        1
    );

    // Автор реакции снимает её: событие у хоста и у второго гостя, счётчик 0.
    let own_signature = signing::sign(&*pair.guest_identity, &remove_payload).unwrap();
    assert!(pair.guest.send(Message::ReactionRemove {
        message_id: "reaction-message".into(),
        emoji: emoji.into(),
        sender_id: Some("guest-1".into()),
        sender_name: Some("Гость".into()),
        sender_key: Some(Bytes(pair.guest_identity.public_key())),
        signature: Some(own_signature),
    }));
    let removed = wait_for(
        &mut pair.host_rx,
        Duration::from_secs(5),
        |event| match event {
            AppEvent::ReactionRemoved(id, e, sender) => {
                Some((id.clone(), e.clone(), sender.clone()))
            }
            _ => None,
        },
    )
    .expect("хост не получил снятие реакции");
    assert_eq!(
        removed,
        ("reaction-message".into(), emoji.into(), "guest-1".into())
    );
    assert!(
        wait_for(&mut guest2_rx, Duration::from_secs(5), |event| matches!(
            event,
            AppEvent::ReactionRemoved(..)
        )
        .then_some(()))
        .is_some(),
        "снятие реакции не ретранслировано"
    );
    assert_eq!(
        reaction_count(
            &guest2_store.lock().unwrap(),
            &pair.room_id,
            "reaction-message",
            emoji
        ),
        0
    );

    guest2.stop();
    pair.stop();
}

#[test]
fn ack_statuses_survive_reconnect_and_ignore_foreign_addressee() {
    let mut pair = ChatPair::start();

    // История восстановлена из SQLite: своё сообщение уже прочитано.
    let mut own = ChatMessage::new_text("acked", &pair.room_id, "своё", 1_700_000_500_000, true);
    own.sender_id = Some(HOST_ID.into());
    own.status = MessageStatus::Read;
    pair.host_store
        .lock()
        .unwrap()
        .upsert_message(&own)
        .unwrap();

    // Устаревший delivered-ack из прошлой сессии не должен откатить Read.
    let delivered_payload =
        signing::ack_payload(&["acked".into()], false, Some("guest-1"), Some(HOST_ID));
    let delivered_signature = signing::sign(&*pair.guest_identity, &delivered_payload).unwrap();
    assert!(pair.guest.send(Message::ChatAck {
        ids: vec!["acked".into()],
        read: false,
        sender_id: Some("guest-1".into()),
        sender_key: Some(Bytes(pair.guest_identity.public_key())),
        to: Some(HOST_ID.into()),
        signature: Some(delivered_signature),
    }));
    assert!(
        wait_for(&mut pair.host_rx, Duration::from_millis(500), |event| {
            matches!(
                event,
                AppEvent::Ack { ids, .. } if ids.iter().any(|id| id == "acked")
            )
            .then_some(())
        })
        .is_none(),
        "delivered-ack не должен откатывать уже прочитанное сообщение"
    );
    assert_eq!(
        pair.host_store
            .lock()
            .unwrap()
            .message(&pair.room_id, "acked")
            .unwrap()
            .unwrap()
            .status,
        MessageStatus::Read
    );

    // Ack, адресованный другому участнику, ретранслируется, но не применяется.
    let guest_pub = pair.guest_identity.public_key();
    let foreign_payload =
        signing::ack_payload(&["acked".into()], true, Some("guest-1"), Some("guest-2"));
    let foreign_signature = signing::sign(&*pair.guest_identity, &foreign_payload).unwrap();
    assert!(pair.guest.send(Message::ChatAck {
        ids: vec!["acked".into()],
        read: true,
        sender_id: Some("guest-1".into()),
        sender_key: Some(Bytes(guest_pub)),
        to: Some("guest-2".into()),
        signature: Some(foreign_signature),
    }));
    assert!(
        wait_for(&mut pair.host_rx, Duration::from_millis(500), |event| {
            matches!(
                event,
                AppEvent::Ack { ids, .. } if ids.iter().any(|id| id == "acked")
            )
            .then_some(())
        })
        .is_none(),
        "ack для другого участника не должен применяться локально"
    );

    // Новый read-ack, адресованный автору, применяется после reconnect.
    let delivered = pair
        .host_store
        .lock()
        .unwrap()
        .message(&pair.room_id, "acked")
        .unwrap()
        .unwrap();
    let mut redelivered = delivered;
    redelivered.status = MessageStatus::Delivered;
    pair.host_store
        .lock()
        .unwrap()
        .upsert_message(&redelivered)
        .unwrap();
    let read_payload =
        signing::ack_payload(&["acked".into()], true, Some("guest-1"), Some(HOST_ID));
    let read_signature = signing::sign(&*pair.guest_identity, &read_payload).unwrap();
    assert!(pair.guest.send(Message::ChatAck {
        ids: vec!["acked".into()],
        read: true,
        sender_id: Some("guest-1".into()),
        sender_key: Some(Bytes(pair.guest_identity.public_key())),
        to: Some(HOST_ID.into()),
        signature: Some(read_signature),
    }));
    assert!(
        wait_for(&mut pair.host_rx, Duration::from_secs(5), |event| {
            matches!(
                event,
                AppEvent::Ack { ids, read: true } if ids.iter().any(|id| id == "acked")
            )
            .then_some(())
        })
        .is_some(),
        "read-ack, адресованный автору, должен примениться"
    );
    // Само сохранение статуса делает UI-слой (lib.rs); здесь проверяем, что
    // движок выпустил событие для своего сообщения.

    pair.stop();
}

#[test]
fn reaction_toggle_is_relayed_after_remove_and_readd() {
    let mut pair = ChatPair::start();
    let (guest2, mut guest2_rx, _, guest2_store) = pair.add_guest("guest-2", "Второй");
    approve_next_guest(&pair.host, &mut pair.host_rx);
    assert!(
        wait_for(&mut guest2_rx, Duration::from_secs(8), |event| {
            matches!(
                event,
                AppEvent::PeerJoined { name, .. } if name == "Хост"
            )
            .then_some(())
        })
        .is_some()
    );

    let mut own =
        ChatMessage::new_text("toggle", &pair.room_id, "реакции", 1_700_000_600_000, true);
    own.sender_id = Some(HOST_ID.into());
    pair.host_store
        .lock()
        .unwrap()
        .upsert_message(&own)
        .unwrap();
    let (chat, _) = trainchat_app::engine::build_image_messages(
        &*pair.host_identity,
        HOST_ID,
        &pair.host_identity.public_key(),
        "toggle",
        "реакции",
        1_700_000_600_000,
        None,
        None,
    )
    .unwrap();
    assert!(pair.host.send(chat));
    assert!(
        wait_for(&mut guest2_rx, Duration::from_secs(5), |event| {
            matches!(
                event,
                AppEvent::MessageUpsert { message } if message.id == "toggle"
            )
            .then_some(())
        })
        .is_some()
    );

    let emoji = "🔥";
    // Два полных цикла: подпись детерминирована, но каждое новое голосование
    // должно дойти и до хоста, и до второго гостя.
    for _ in 0..2 {
        assert!(pair.guest.send(signed_add(
            &*pair.guest_identity,
            "toggle",
            emoji,
            "guest-1"
        )));
        assert!(
            wait_for(&mut pair.host_rx, Duration::from_secs(5), |event| {
                matches!(
                    event,
                    AppEvent::ReactionAdded { id, .. } if id == "toggle"
                )
                .then_some(())
            })
            .is_some(),
            "хост не увидел повторное добавление реакции"
        );
        assert!(
            wait_for(&mut guest2_rx, Duration::from_secs(5), |event| {
                matches!(
                    event,
                    AppEvent::ReactionAdded { id, .. } if id == "toggle"
                )
                .then_some(())
            })
            .is_some(),
            "повторное добавление не было ретранслировано"
        );
        assert_eq!(
            reaction_count(
                &guest2_store.lock().unwrap(),
                &pair.room_id,
                "toggle",
                emoji
            ),
            1
        );

        assert!(pair.guest.send(signed_remove(
            &*pair.guest_identity,
            "toggle",
            emoji,
            "guest-1"
        )));
        assert!(
            wait_for(&mut pair.host_rx, Duration::from_secs(5), |event| {
                matches!(event, AppEvent::ReactionRemoved(..)).then_some(())
            })
            .is_some(),
            "хост не увидел повторное снятие реакции"
        );
        assert!(
            wait_for(&mut guest2_rx, Duration::from_secs(5), |event| {
                matches!(event, AppEvent::ReactionRemoved(..)).then_some(())
            })
            .is_some(),
            "повторное снятие не было ретранслировано"
        );
        assert_eq!(
            reaction_count(
                &guest2_store.lock().unwrap(),
                &pair.room_id,
                "toggle",
                emoji
            ),
            0
        );
    }

    guest2.stop();
    pair.stop();
}

#[test]
fn reaction_author_survives_guest_reconnect() {
    let mut pair = ChatPair::start();
    let mut own = ChatMessage::new_text(
        "after-reconnect",
        &pair.room_id,
        "реакции",
        1_700_000_700_000,
        true,
    );
    own.sender_id = Some(HOST_ID.into());
    pair.host_store
        .lock()
        .unwrap()
        .upsert_message(&own)
        .unwrap();
    let emoji = "❤";
    assert!(pair.guest.send(signed_add(
        &*pair.guest_identity,
        "after-reconnect",
        emoji,
        "guest-1"
    )));
    assert!(
        wait_for(&mut pair.host_rx, Duration::from_secs(5), |event| {
            matches!(
                event,
                AppEvent::ReactionAdded { id, .. } if id == "after-reconnect"
            )
            .then_some(())
        })
        .is_some()
    );

    // Гость оборвал соединение и вернулся с тем же device_id/ключом.
    pair.guest.stop();
    std::thread::sleep(Duration::from_millis(200));
    let (guest1, mut guest1_rx) = pair.reconnect_guest(pair.guest_identity.clone());
    approve_next_guest(&pair.host, &mut pair.host_rx);
    assert!(
        wait_for(&mut pair.host_rx, Duration::from_secs(8), |event| {
            matches!(
                event,
                AppEvent::PeerJoined { name, .. } if name == "Гость"
            )
            .then_some(())
        })
        .is_some()
    );
    assert!(
        wait_for(&mut guest1_rx, Duration::from_secs(8), |event| {
            matches!(
                event,
                AppEvent::PeerJoined { name, .. } if name == "Хост"
            )
            .then_some(())
        })
        .is_some()
    );

    assert!(guest1.send(signed_remove(
        &*pair.guest_identity,
        "after-reconnect",
        emoji,
        "guest-1"
    )));
    let removed = wait_for(
        &mut pair.host_rx,
        Duration::from_secs(5),
        |event| match event {
            AppEvent::ReactionRemoved(id, e, sender) => {
                Some((id.clone(), e.clone(), sender.clone()))
            }
            _ => None,
        },
    )
    .expect("автор реакции должен снять её и после reconnect");
    assert_eq!(
        removed,
        ("after-reconnect".into(), emoji.into(), "guest-1".into())
    );
    assert_eq!(
        reaction_count(
            &pair.host_store.lock().unwrap(),
            &pair.room_id,
            "after-reconnect",
            emoji
        ),
        0
    );

    guest1.stop();
    pair.stop();
}

#[test]
fn guest_falls_back_to_plain_tcp_when_wifi_connect_fails() {
    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    // NET-02/NET-04 fallback: если Wi-Fi хоста не подключился, сеть не
    // выбрана (BindOutcome::NotRequired), и обычное TCP-подключение в той же
    // LAN должно работать. Отказ привязки при подключённой сети — отдельный
    // случай R13.2: он запрещает обход через другой интерфейс.
    guest_platform.set_wifi_failures(true);
    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let psk = [43u8; 32];
    let room_id = room_id_of_psk(&psk);
    let settings = guest_settings();

    let engine = NetworkEngine::new().unwrap();
    let (host_tx, mut host_rx) = mpsc::unbounded_channel();
    let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    let host_handle = engine
        .start_host(
            HostConfig {
                room_id: room_id.clone(),
                psk,
                device_name: "Хост".into(),
                identity: host_identity.clone(),
                platform: host_platform,
                store: host_store,
                settings: settings.clone(),
                events: host_tx,
            },
            listener,
        )
        .unwrap();

    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest_with_wifi(
        GuestConfig {
            room_id,
            psk,
            host_address: "127.0.0.1".into(),
            port,
            device_name: "Гость".into(),
            device_id: "guest-wifi-fallback".into(),
            identity: guest_identity.clone(),
            pinned_host_key: Some(host_identity.public_key()),
            platform: guest_platform,
            store: guest_store,
            settings,
            events: guest_tx,
            app_backgrounded: Arc::new(AtomicBool::new(false)),
        },
        Some(WifiCredentials {
            ssid: "TrainChat-Test".into(),
            passphrase: "test-passphrase".into(),
        }),
    );

    approve_next_guest(&host_handle, &mut host_rx);
    assert!(
        wait_for(&mut guest_rx, Duration::from_secs(8), |event| match event {
            AppEvent::PeerJoined { name, .. } if name == "Хост" => Some(()),
            _ => None,
        })
        .is_some(),
        "гость должен подключиться по обычному TCP после отказа Wi-Fi"
    );
    assert!(guest_handle.connected());

    guest_handle.stop();
    host_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn guest_does_not_connect_when_selected_wifi_bind_fails() {
    let dir = tempfile::tempdir().unwrap();
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    // Wi-Fi хоста подключается успешно (сеть выбрана), но bind сокета
    // возвращает Failed: гость обязан остаться на повторе и не пробовать
    // обычный TCP-маршрут к доступному локальному слушателю.
    guest_platform.set_bind_failure(true);
    let psk = [44u8; 32];
    let room_id = room_id_of_psk(&psk);
    let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    listener.set_nonblocking(true).unwrap();
    let port = listener.local_addr().unwrap().port();

    let engine = NetworkEngine::new().unwrap();
    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest_with_wifi(
        GuestConfig {
            room_id,
            psk,
            host_address: "127.0.0.1".into(),
            port,
            device_name: "Гость".into(),
            device_id: "guest-wifi-bind-fail".into(),
            identity: guest_identity,
            pinned_host_key: None,
            platform: guest_platform,
            store: Arc::new(Mutex::new(Store::open_in_memory().unwrap())),
            settings: guest_settings(),
            events: guest_tx,
            app_backgrounded: Arc::new(AtomicBool::new(false)),
        },
        Some(WifiCredentials {
            ssid: "TrainChat-Test".into(),
            passphrase: "test-passphrase".into(),
        }),
    );

    assert!(
        wait_for(&mut guest_rx, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::Status(ConnectionStatus::Reconnecting)).then_some(())
        })
        .is_some(),
        "после BindOutcome::Failed гость должен перейти в повтор, а не подключиться"
    );
    assert!(
        matches!(
            listener.accept(),
            Err(ref error) if error.kind() == std::io::ErrorKind::WouldBlock
        ),
        "при отказе обязательной привязки нельзя открывать TCP через обычный маршрут"
    );

    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn host_restore_on_busy_port_falls_back_and_guest_connects_to_new_port() {
    // SEC-05a/NET-07: занятый при restore порт — эфемерный fallback, новый
    // порт виден через SessionHandle::bound_port, гость подключается на него.
    assert_eq!(HOST_APPROVAL_TIMEOUT, Duration::from_secs(60));
    assert_eq!(GUEST_APPROVAL_TIMEOUT, Duration::from_secs(90));

    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let psk = [91u8; 32];
    let room_id = room_id_of_psk(&psk);
    let settings = guest_settings();

    // Занимаем порт и на 0.0.0.0, и (если платформа сообщает адрес интерфейса,
    // как десктопная по умолчанию) на нём же: bind_host_listener пробует сначала
    // адрес интерфейса, и на Windows перекрывающиеся привязки ведут себя иначе,
    // чем на Unix, — занимаем обе ветки, чтобы fallback был неизбежен.
    let occupied = std::net::TcpListener::bind(("0.0.0.0", 0)).unwrap();
    let preferred = occupied.local_addr().unwrap().port();
    let host_lan = host_platform.local_address();
    let _occupied_specific = host_lan
        .as_deref()
        .and_then(|address| std::net::TcpListener::bind((address, preferred)).ok());
    let bind = bind_host_listener_with_fallback(host_platform.as_ref(), preferred)
        .expect("fallback на эфемерный порт");
    assert!(
        bind.used_fallback,
        "порт {preferred} занят — нужен fallback"
    );
    assert_ne!(bind.port, preferred);

    let engine = NetworkEngine::new().unwrap();
    let (host_tx, mut host_rx) = mpsc::unbounded_channel();
    let host_handle = engine
        .start_host(
            HostConfig {
                room_id: room_id.clone(),
                psk,
                device_name: "Хост".into(),
                identity: host_identity.clone(),
                platform: host_platform,
                store: host_store,
                settings: settings.clone(),
                events: host_tx,
            },
            bind.listener,
        )
        .unwrap();
    assert_eq!(host_handle.bound_port(), Some(bind.port));

    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
    // Слушатель после fallback привязан к адресу интерфейса (если задан) или
    // к 0.0.0.0; в обоих случаях гость идёт на этот адрес.
    let guest_host = host_lan.unwrap_or_else(|| "127.0.0.1".into());
    let guest_handle = engine.start_guest(GuestConfig {
        room_id,
        psk,
        host_address: guest_host,
        port: bind.port,
        device_name: "Гость".into(),
        device_id: "guest-fallback-port".into(),
        identity: guest_identity.clone(),
        pinned_host_key: Some(host_identity.public_key()),
        platform: guest_platform,
        store: Arc::new(Mutex::new(Store::open_in_memory().unwrap())),
        settings,
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });
    assert_eq!(guest_handle.bound_port(), None, "у гостя слушателя нет");

    approve_next_guest(&host_handle, &mut host_rx);
    assert!(
        wait_for(&mut guest_rx, Duration::from_secs(8), |event| {
            matches!(event, AppEvent::PeerJoined { name, .. } if name == "Хост").then_some(())
        })
        .is_some(),
        "гость должен подключиться к хосту на fallback-порту"
    );

    guest_handle.stop();
    host_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

#[test]
fn pending_reply_survives_store_reopen_and_handle_clears_it_after_send() {
    // SEC-05b: быстрый ответ холодного старта лежит в Store settings на диске:
    // «убийство процесса» выше эмулируется закрытием и повторным открытием БД.
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("chat.db");
    let psk = [92u8; 32];
    let room_id = room_id_of_psk(&psk);
    let now = now_millis();
    {
        let store = Store::open(&path).unwrap();
        PendingReply::new(
            "m-cold-reply".into(),
            room_id.clone(),
            "n-cold-action".into(),
            "ответ с холодного старта".into(),
            now,
        )
        .unwrap()
        .save(&store);
    }
    let store = Arc::new(Mutex::new(Store::open(&path).unwrap()));
    let loaded = PendingReply::load(&store.lock().unwrap(), now + 1_000).unwrap();
    assert_eq!(loaded.room_id, room_id);
    assert_eq!(loaded.action_id, "n-cold-action");
    assert_eq!(loaded.text, "ответ с холодного старта");

    // Точка движка: SessionHandle видит pending reply своей комнаты и чистит
    // его после успешной отправки (вызывает контроллер, см. сниппет в отчёте).
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    let engine = NetworkEngine::new().unwrap();
    let (guest_tx, _guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest(GuestConfig {
        room_id: room_id.clone(),
        psk,
        host_address: "127.0.0.1".into(),
        port: 1,
        device_name: "Гость".into(),
        device_id: "guest-pending-reply".into(),
        identity: guest_identity,
        pinned_host_key: None,
        platform: guest_platform,
        store: store.clone(),
        settings: guest_settings(),
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });
    assert_eq!(
        guest_handle.pending_reply().map(|reply| reply.text),
        Some("ответ с холодного старта".into())
    );
    guest_handle.clear_pending_reply();
    assert!(guest_handle.pending_reply().is_none());
    assert!(PendingReply::load(&store.lock().unwrap(), now + 1_000).is_none());

    guest_handle.stop();
    std::thread::sleep(Duration::from_millis(200));
}

// ── R10: занятый порт, стабильный UDP-поиск и подтверждённый endpoint ────

struct OccupiedTcpPort {
    port: u16,
    stop: Arc<AtomicBool>,
    handles: Vec<std::thread::JoinHandle<()>>,
}

impl OccupiedTcpPort {
    fn new() -> Self {
        Self::bind_on(0)
    }

    fn at(port: u16) -> Self {
        Self::bind_on(port)
    }

    fn bind_on(port: u16) -> Self {
        let deadline = Instant::now() + Duration::from_secs(3);
        loop {
            match std::net::TcpListener::bind(("0.0.0.0", port)) {
                Ok(wildcard) => {
                    let chosen = wildcard.local_addr().unwrap().port();
                    let mut listeners = vec![wildcard];
                    // На Windows 0.0.0.0 и 127.0.0.1 могут не конфликтовать —
                    // занимаем обе ветки, чтобы порт был точно занят.
                    if let Ok(specific) = std::net::TcpListener::bind(("127.0.0.1", chosen)) {
                        listeners.push(specific);
                    }
                    let stop = Arc::new(AtomicBool::new(false));
                    let mut handles = Vec::new();
                    for listener in listeners {
                        listener.set_nonblocking(true).unwrap();
                        let stop = stop.clone();
                        handles.push(std::thread::spawn(move || {
                            while !stop.load(std::sync::atomic::Ordering::Relaxed) {
                                match listener.accept() {
                                    // Быстрый обрыв: рукопожатие гостя падает
                                    // сразу, без 10-секундного таймаута.
                                    Ok((stream, _)) => drop(stream),
                                    Err(_) => std::thread::sleep(Duration::from_millis(5)),
                                }
                            }
                        }));
                    }
                    return Self {
                        port: chosen,
                        stop,
                        handles,
                    };
                }
                Err(_) if Instant::now() < deadline => {
                    std::thread::sleep(Duration::from_millis(50));
                }
                Err(error) => panic!("не удалось занять тестовый порт {port}: {error}"),
            }
        }
    }
}

impl Drop for OccupiedTcpPort {
    fn drop(&mut self) {
        self.stop.store(true, std::sync::atomic::Ordering::Relaxed);
        for handle in self.handles.drain(..) {
            let _ = handle.join();
        }
    }
}

fn r10_guest_settings() -> Arc<Mutex<AppSettings>> {
    guest_settings()
}

#[test]
fn r10_busy_port_discovery_with_old_port_updates_guest_and_saved_session_twice() {
    use trainchat_core::model::RoomSummary;

    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    host_platform.set_bind_ip("127.0.0.1");
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    guest_platform.set_discovery_host(std::net::IpAddr::V4(std::net::Ipv4Addr::LOCALHOST));
    let psk = [0x6au8; 32];
    let room_id = room_id_of_psk(&psk);
    let now = now_millis();

    // Восстановление №1: предпочитаемый порт P1 занят чужим TCP-листенером.
    let occupied1 = OccupiedTcpPort::new();
    let p1 = occupied1.port;
    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    host_store
        .lock()
        .unwrap()
        .upsert_room(&RoomSummary {
            id: room_id.clone(),
            name: "Комната".into(),
            role: Role::Host,
            psk: Some(psk.to_vec()),
            last_connected_at_millis: now,
            host_address: Some("127.0.0.1".into()),
            port: p1,
            host_signing_key: None,
        })
        .unwrap();
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    {
        let store = guest_store.lock().unwrap();
        store
            .upsert_room(&RoomSummary {
                id: room_id.clone(),
                name: "Комната".into(),
                role: Role::Guest,
                psk: Some(psk.to_vec()),
                last_connected_at_millis: now,
                host_address: Some("127.0.0.1".into()),
                port: p1,
                host_signing_key: Some(host_identity.public_key()),
            })
            .unwrap();
        SavedSession::new(
            Role::Guest,
            room_id.clone(),
            "Комната".into(),
            psk.to_vec(),
            p1,
            Some("127.0.0.1".into()),
            Some(host_identity.public_key()),
            now,
        )
        .save(&store);
    }

    let engine = NetworkEngine::new().unwrap();
    let (host_tx, mut host_rx) = mpsc::unbounded_channel();
    let host_handle = engine.start_host_auto(
        HostConfig {
            room_id: room_id.clone(),
            psk,
            device_name: "Хост R10".into(),
            identity: host_identity.clone(),
            platform: host_platform.clone(),
            store: host_store.clone(),
            settings: Arc::new(Mutex::new(AppSettings::default())),
            events: host_tx,
        },
        p1,
    );
    let host_ready = wait_for(&mut host_rx, Duration::from_secs(5), |event| match event {
        AppEvent::HostReady(ready) => Some(ready.clone()),
        _ => None,
    })
    .expect("хост не опубликовал HostReady");
    let p2 = host_ready.port;
    assert_ne!(p2, p1, "занятый порт обязан уйти в fallback");
    assert!(host_ready.used_fallback_port);
    assert_eq!(host_ready.address, "127.0.0.1");

    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest(GuestConfig {
        room_id: room_id.clone(),
        psk,
        host_address: "127.0.0.1".into(),
        port: p1, // гость знает только старый порт P1
        device_name: "Гость R10".into(),
        device_id: "guest-r10".into(),
        identity: guest_identity.clone(),
        pinned_host_key: Some(host_identity.public_key()),
        platform: guest_platform.clone(),
        store: guest_store.clone(),
        settings: r10_guest_settings(),
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });

    // Гость нашёл хост через UDP на P1, подключился к P2 и ждёт approve.
    let join_name = next_join_request(&mut host_rx);
    assert_eq!(join_name, "Гость R10");
    // До подтверждения (Welcome с проверенным ключом хоста ещё не получен)
    // новый порт НЕ сохраняется в SavedSession и комнате.
    {
        let store = guest_store.lock().unwrap();
        assert_eq!(
            SavedSession::load(&store, now_millis() + 1_000)
                .unwrap()
                .port,
            p1,
            "неподтверждённый discovery-порт не должен сохраняться"
        );
        let room = store
            .rooms()
            .unwrap()
            .into_iter()
            .find(|room| room.id == room_id)
            .unwrap();
        assert_eq!(room.port, p1);
    }
    assert!(host_handle.resolve_join(true));
    assert!(
        wait_for(&mut guest_rx, Duration::from_secs(8), |event| match event {
            AppEvent::PeerJoined {
                name,
                host_address,
                host_port,
                ..
            } if name == "Хост R10" => {
                // R10: контроллер получает подтверждённый endpoint в событии,
                // а не только устаревшие поля формы.
                assert_eq!(host_address.as_deref(), Some("127.0.0.1"));
                assert_eq!(*host_port, Some(p2));
                Some(())
            }
            _ => None,
        })
        .is_some(),
        "гость не подключился к fallback-порту через discovery"
    );
    {
        let store = guest_store.lock().unwrap();
        let saved = SavedSession::load(&store, now_millis() + 1_000).unwrap();
        assert_eq!(
            saved.port, p2,
            "SavedSession обязан получить P2 после подключения"
        );
        assert_eq!(saved.host_address.as_deref(), Some("127.0.0.1"));
        let room = store
            .rooms()
            .unwrap()
            .into_iter()
            .find(|room| room.id == room_id)
            .unwrap();
        assert_eq!(room.port, p2);
        assert_eq!(room.host_address.as_deref(), Some("127.0.0.1"));
    }
    // Успешный обмен сообщениями на fallback-порту.
    let (chat, _) = trainchat_app::engine::build_image_messages(
        &*guest_identity,
        "guest-r10",
        &guest_identity.public_key(),
        "r10-msg-1",
        "привет через discovery",
        now_millis(),
        None,
        None,
    )
    .unwrap();
    assert!(guest_handle.send(chat));
    assert!(
        wait_for(&mut host_rx, Duration::from_secs(5), |event| match event {
            AppEvent::MessageUpsert { message } if message.id == "r10-msg-1" => Some(()),
            _ => None,
        })
        .is_some(),
        "хост не получил сообщение гостя на fallback-порту"
    );

    guest_handle.stop();
    host_handle.stop();
    // Ждём фактической остановки обеих сессий (до 2 с на дренаж соединений
    // хостом), и только затем занимаем P2 под второе восстановление.
    assert!(
        wait_for(&mut guest_rx, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::Log { message, .. } if message.contains("гость: остановлено"))
                .then_some(())
        })
        .is_some(),
        "гость не остановился перед вторым восстановлением"
    );
    assert!(
        wait_for(&mut host_rx, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::Log { message, .. } if message.contains("хост: сервер остановлен"))
                .then_some(())
        })
        .is_some(),
        "хост не остановился перед вторым восстановлением"
    );
    drop(occupied1);

    // Восстановление №2: гость знает уже P2 (из SavedSession), а P2 снова
    // занят → хост уходит на P3; discovery на P2 обязан сообщить P3.
    let occupied2 = OccupiedTcpPort::at(p2);
    let (host_tx2, mut host_rx2) = mpsc::unbounded_channel();
    let host_handle2 = engine.start_host_auto(
        HostConfig {
            room_id: room_id.clone(),
            psk,
            device_name: "Хост R10".into(),
            identity: host_identity.clone(),
            platform: host_platform.clone(),
            store: host_store.clone(),
            settings: Arc::new(Mutex::new(AppSettings::default())),
            events: host_tx2,
        },
        p2,
    );
    let host_ready2 = wait_for(&mut host_rx2, Duration::from_secs(5), |event| match event {
        AppEvent::HostReady(ready) => Some(ready.clone()),
        _ => None,
    })
    .expect("второй хост не опубликовал HostReady");
    let p3 = host_ready2.port;
    assert_ne!(p3, p2, "второй занятый порт тоже обязан уйти в fallback");
    assert!(host_ready2.used_fallback_port);

    let saved_port = {
        let store = guest_store.lock().unwrap();
        SavedSession::load(&store, now_millis() + 1_000)
            .unwrap()
            .port
    };
    assert_eq!(
        saved_port, p2,
        "перед вторым восстановлением гость знает P2"
    );
    let (guest_tx2, mut guest_rx2) = mpsc::unbounded_channel();
    let guest_handle2 = engine.start_guest(GuestConfig {
        room_id: room_id.clone(),
        psk,
        host_address: "127.0.0.1".into(),
        port: saved_port,
        device_name: "Гость R10".into(),
        device_id: "guest-r10".into(),
        identity: guest_identity.clone(),
        pinned_host_key: Some(host_identity.public_key()),
        platform: guest_platform.clone(),
        store: guest_store.clone(),
        settings: r10_guest_settings(),
        events: guest_tx2,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });
    let join_name2 = next_join_request(&mut host_rx2);
    assert_eq!(join_name2, "Гость R10");
    // И снова до подтверждения порт P2 не заменяется на P3.
    {
        let store = guest_store.lock().unwrap();
        assert_eq!(
            SavedSession::load(&store, now_millis() + 1_000)
                .unwrap()
                .port,
            p2
        );
    }
    assert!(host_handle2.resolve_join(true));
    assert!(
        wait_for(
            &mut guest_rx2,
            Duration::from_secs(8),
            |event| match event {
                AppEvent::PeerJoined {
                    name,
                    host_address,
                    host_port,
                    ..
                } if name == "Хост R10" => {
                    assert_eq!(host_address.as_deref(), Some("127.0.0.1"));
                    assert_eq!(*host_port, Some(p3));
                    Some(())
                }
                _ => None,
            }
        )
        .is_some(),
        "гость не подключился ко второму fallback-порту"
    );
    {
        let store = guest_store.lock().unwrap();
        let saved = SavedSession::load(&store, now_millis() + 1_000).unwrap();
        assert_eq!(saved.port, p3, "SavedSession обязан получить P3");
        assert_eq!(saved.host_address.as_deref(), Some("127.0.0.1"));
        let room = store
            .rooms()
            .unwrap()
            .into_iter()
            .find(|room| room.id == room_id)
            .unwrap();
        assert_eq!(room.port, p3);
    }
    guest_handle2.stop();
    host_handle2.stop();
    assert!(
        wait_for(&mut guest_rx2, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::Log { message, .. } if message.contains("гость: остановлено"))
                .then_some(())
        })
        .is_some(),
        "второй гость не остановился"
    );
    assert!(
        wait_for(&mut host_rx2, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::Log { message, .. } if message.contains("хост: сервер остановлен"))
                .then_some(())
        })
        .is_some(),
        "второй хост не остановился"
    );
    drop(occupied2);
}

#[test]
fn r10_key_mismatch_does_not_persist_discovered_candidate_endpoint() {
    use trainchat_core::model::RoomSummary;

    let dir = tempfile::tempdir().unwrap();
    let host_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let guest_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let other_identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let host_platform = TestPlatform::new(host_identity.clone(), dir.path().join("host"));
    host_platform.set_bind_ip("127.0.0.1");
    let guest_platform = TestPlatform::new(guest_identity.clone(), dir.path().join("guest"));
    guest_platform.set_discovery_host(std::net::IpAddr::V4(std::net::Ipv4Addr::LOCALHOST));
    let psk = [0x6cu8; 32];
    let room_id = room_id_of_psk(&psk);
    let now = now_millis();

    // Хост: старый порт P1 занят → fallback на P2, discovery на P1 сообщает P2.
    let occupied = OccupiedTcpPort::new();
    let p1 = occupied.port;
    let host_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    host_store
        .lock()
        .unwrap()
        .upsert_room(&RoomSummary {
            id: room_id.clone(),
            name: "Комната".into(),
            role: Role::Host,
            psk: Some(psk.to_vec()),
            last_connected_at_millis: now,
            host_address: Some("127.0.0.1".into()),
            port: p1,
            host_signing_key: None,
        })
        .unwrap();
    // Гость: сохранённая сессия и комната указывают на P1, но закреплён
    // ЧУЖОЙ ключ хоста — после обнаружения P2 рукопожатие не подтверждает
    // личность хоста, и кандидат не должен попасть в сохранённое состояние.
    let guest_store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    {
        let store = guest_store.lock().unwrap();
        store
            .upsert_room(&RoomSummary {
                id: room_id.clone(),
                name: "Комната".into(),
                role: Role::Guest,
                psk: Some(psk.to_vec()),
                last_connected_at_millis: now,
                host_address: Some("127.0.0.1".into()),
                port: p1,
                host_signing_key: Some(other_identity.public_key()),
            })
            .unwrap();
        SavedSession::new(
            Role::Guest,
            room_id.clone(),
            "Комната".into(),
            psk.to_vec(),
            p1,
            Some("127.0.0.1".into()),
            Some(other_identity.public_key()),
            now,
        )
        .save(&store);
    }

    let engine = NetworkEngine::new().unwrap();
    let (host_tx, mut host_rx) = mpsc::unbounded_channel();
    let host_handle = engine.start_host_auto(
        HostConfig {
            room_id: room_id.clone(),
            psk,
            device_name: "Хост R10".into(),
            identity: host_identity.clone(),
            platform: host_platform.clone(),
            store: host_store.clone(),
            settings: Arc::new(Mutex::new(AppSettings::default())),
            events: host_tx,
        },
        p1,
    );
    let host_ready = wait_for(&mut host_rx, Duration::from_secs(5), |event| match event {
        AppEvent::HostReady(ready) => Some(ready.clone()),
        _ => None,
    })
    .expect("хост не опубликовал HostReady");
    assert_ne!(host_ready.port, p1);
    assert!(host_ready.used_fallback_port);

    let (guest_tx, mut guest_rx) = mpsc::unbounded_channel();
    let guest_handle = engine.start_guest(GuestConfig {
        room_id: room_id.clone(),
        psk,
        host_address: "127.0.0.1".into(),
        port: p1,
        device_name: "Гость R10".into(),
        device_id: "guest-r10-mismatch".into(),
        identity: guest_identity.clone(),
        pinned_host_key: Some(other_identity.public_key()),
        platform: guest_platform.clone(),
        store: guest_store.clone(),
        settings: r10_guest_settings(),
        events: guest_tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });
    // Гость нашёл P2 через discovery; хост подтверждает вход и присылает
    // Welcome со своим ключом — закреплённый чужой ключ должен остановить гостя.
    approve_next_guest(&host_handle, &mut host_rx);
    assert!(
        wait_for(
            &mut guest_rx,
            Duration::from_secs(10),
            |event| match event {
                AppEvent::Status(ConnectionStatus::Error(message))
                    if message.contains("ключ хоста не совпадает") =>
                {
                    Some(())
                }
                _ => None,
            }
        )
        .is_some(),
        "гость должен остановиться с фатальной ошибкой закреплённого ключа"
    );
    {
        let store = guest_store.lock().unwrap();
        let saved = SavedSession::load(&store, now_millis() + 1_000).unwrap();
        assert_eq!(saved.port, p1, "неподтверждённый кандидат не сохраняется");
        assert_eq!(
            saved.host_signing_key.as_deref(),
            Some(other_identity.public_key().as_slice())
        );
        let room = store
            .rooms()
            .unwrap()
            .into_iter()
            .find(|room| room.id == room_id)
            .unwrap();
        assert_eq!(room.port, p1, "комната не должна получить порт P2");
        assert_eq!(room.host_address.as_deref(), Some("127.0.0.1"));
    }
    guest_handle.stop();
    host_handle.stop();
    assert!(
        wait_for(&mut host_rx, Duration::from_secs(5), |event| {
            matches!(event, AppEvent::Log { message, .. } if message.contains("хост: сервер остановлен"))
                .then_some(())
        })
        .is_some(),
        "хост не остановился после проверки несовпадения ключа"
    );
    drop(occupied);
}

#[test]
fn r10_guest_stops_promptly_while_waiting_for_discovery() {
    let dir = tempfile::tempdir().unwrap();
    let identity: Arc<dyn DeviceSigner> = Arc::new(SoftwareIdentity::generate());
    let platform = TestPlatform::new(identity.clone(), dir.path().join("guest"));
    platform.set_discovery_host(std::net::IpAddr::V4(std::net::Ipv4Addr::LOCALHOST));
    let closed = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let closed_port = closed.local_addr().unwrap().port();
    drop(closed);
    let store = Arc::new(Mutex::new(Store::open_in_memory().unwrap()));
    let engine = NetworkEngine::new().unwrap();
    let (tx, mut rx) = mpsc::unbounded_channel();
    let handle = engine.start_guest(GuestConfig {
        room_id: room_id_of_psk(&[0x6bu8; 32]),
        psk: [0x6bu8; 32],
        host_address: "127.0.0.1".into(),
        port: closed_port,
        device_name: "Гость".into(),
        device_id: "guest-stop".into(),
        identity,
        pinned_host_key: None,
        platform,
        store,
        settings: guest_settings(),
        events: tx,
        app_backgrounded: Arc::new(AtomicBool::new(false)),
    });
    assert!(
        wait_for(&mut rx, Duration::from_secs(10), |event| match event {
            AppEvent::Log { message, .. } if message.contains("повтор поиска хоста через UDP") =>
            {
                Some(())
            }
            _ => None,
        })
        .is_some(),
        "гость не дошёл до UDP-поиска"
    );
    let started = Instant::now();
    handle.stop();
    assert!(
        wait_for(&mut rx, Duration::from_secs(2), |event| match event {
            AppEvent::Log { message, .. } if message.contains("гость: остановлено") =>
                Some(()),
            _ => None,
        })
        .is_some(),
        "stop() должен прервать поиск/сон без ожидания backoff"
    );
    assert!(
        started.elapsed() < Duration::from_secs(2),
        "остановка заняла {:?}",
        started.elapsed()
    );
}
