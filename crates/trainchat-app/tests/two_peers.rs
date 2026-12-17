//! Интеграционный тест движка: хост и гость на loopback TCP обмениваются
//! подписанными сообщениями, ack, правками и командами плеера.

use std::collections::VecDeque;
use std::io::Read;
use std::path::PathBuf;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use tokio::sync::mpsc;

use trainchat_app::engine::{GuestConfig, HOST_ID, HostConfig, NetworkEngine, SessionHandle};
use trainchat_app::events::{AppEvent, ConnectionStatus};
use trainchat_app::platform::{EventQueue, Platform, PlatformEvent};
use trainchat_app::settings::AppSettings;
use trainchat_core::crypto::identity::{DeviceSigner, SoftwareIdentity};
use trainchat_core::crypto::pairing::PairingPayload;
use trainchat_core::crypto::room_id::room_id_of_psk;
use trainchat_core::crypto::signing;
use trainchat_core::diagnostics::LogLevel;
use trainchat_core::model::{MessageStatus, Role};
use trainchat_core::proto::{Bytes, MediaInfo, Message, PlaybackAction};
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
}

impl TestPlatform {
    fn new(identity: Arc<dyn DeviceSigner>, data_dir: PathBuf) -> Arc<Self> {
        Arc::new(Self {
            identity,
            data_dir,
            events: EventQueue::default(),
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
    fn notify_message(&self, _sender: &str, _text: &str) {}
    fn copy_text(&self, _text: &str) {}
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
