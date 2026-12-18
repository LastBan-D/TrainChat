//! Платформенный слой: всё, что зависит от ОС (Android / десктоп).
//!
//! Ядро и UI не знают про Android: они работают через трейт [`Platform`].
//! На Android тонкая Java-обёртка даёт Keystore, уведомления, foreground
//! service, выбор файлов, камеру для QR и ExoPlayer; вся остальная логика —
//! в Rust.

use std::collections::VecDeque;
use std::net::{Ipv4Addr, SocketAddr};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use rand_core::{OsRng, RngCore};
use trainchat_core::crypto::identity::DeviceSigner;
#[cfg(not(target_os = "android"))]
use trainchat_core::crypto::identity::SoftwareIdentity;
#[cfg(not(target_os = "android"))]
use trainchat_core::error::{Error, Result};

#[cfg(not(target_os = "android"))]
pub mod desktop;

#[cfg(target_os = "android")]
pub mod android;

/// Выбранный пользователем видеофайл (URI на Android, путь на десктопе).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PickedVideo {
    pub name: String,
    pub path: String,
    pub size_bytes: Option<i64>,
    pub duration_ms: Option<i64>,
}

/// Уровень доступа к медиатеке устройства при сканировании (MEDIA-01).
/// `Partial` — Android 14+: пользователь выбрал лишь часть видео
/// (`READ_MEDIA_VISUAL_USER_SELECTED`), остальные скрыты системой.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MediaAccess {
    Full,
    Partial,
    None,
}

/// Результат автосканирования медиатеки (Android MediaStore, MEDIA-01).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MediaScanResult {
    pub videos: Vec<PickedVideo>,
    pub access: MediaAccess,
    /// `false` — список обрезан лимитом скана (200): отсутствующие записи
    /// удалять нельзя, их может скрывать только обрезка.
    pub complete: bool,
}

/// Причина отказа автосканирования медиатеки (MEDIA-01): UI превращает её
/// в понятный тост на текущем языке, а не показывает сырой текст платформы.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MediaScanFailure {
    /// Нет разрешения на доступ к медиа: Java-мост уже запросил его у
    /// пользователя, следующий скан (после выдачи) увидит файлы.
    AccessDenied,
    /// Платформа не умеет сканировать (десктоп и тесты).
    Unsupported,
    /// Прочие ошибки платформы (нет контекста, сбой запроса и т.п.).
    Failed(String),
}

/// Результат привязки уже созданного сокета к выбранной сети (R13.2).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BindOutcome {
    /// Сеть не выбрана (десктоп или Wi-Fi не подключён): маршрут по умолчанию.
    NotRequired,
    /// Сокет привязан к выбранной Wi-Fi-сети хоста.
    Bound,
    /// Сеть выбрана, но привязка не удалась: другой интерфейс использовать нельзя.
    Failed,
}

/// Разбирает ответ `MediaStoreBridge.scanVideos` (MEDIA-01).
///
/// Формат: первая строка — заголовок `v1\t<full|partial|none|error>\t<complete>`,
/// далее строки видео `path\tname\tsize\tduration` (`-1` — неизвестно).
/// Поля экранируются в Java (`\` → `\\`, переводы строки/табы — `\\n`/`\\t`).
pub fn parse_media_scan(text: &str) -> std::result::Result<MediaScanResult, MediaScanFailure> {
    let mut lines = text.lines();
    let header = lines
        .next()
        .ok_or_else(|| MediaScanFailure::Failed("пустой ответ MediaStore".into()))?;
    let mut fields = header.split('\t');
    let (access, complete) = match (fields.next(), fields.next(), fields.next()) {
        (Some("v1"), Some(level), complete) => {
            let complete = complete == Some("1");
            let access = match level {
                "none" => return Err(MediaScanFailure::AccessDenied),
                "error" => {
                    let detail = lines.next().map(unescape_media_field).unwrap_or_default();
                    return Err(MediaScanFailure::Failed(if detail.trim().is_empty() {
                        "ошибка сканирования MediaStore".into()
                    } else {
                        detail
                    }));
                }
                "full" => MediaAccess::Full,
                "partial" => MediaAccess::Partial,
                other => {
                    return Err(MediaScanFailure::Failed(format!(
                        "неожиданный уровень доступа MediaStore: {other}"
                    )));
                }
            };
            (access, complete)
        }
        _ => {
            return Err(MediaScanFailure::Failed(
                "неожиданный формат ответа MediaStore".into(),
            ));
        }
    };
    let mut videos = Vec::new();
    for line in lines {
        if line.is_empty() {
            continue;
        }
        let fields: Vec<&str> = line.split('\t').collect();
        if fields.len() != 4 {
            continue;
        }
        let path = unescape_media_field(fields[0]);
        if path.trim().is_empty() {
            continue;
        }
        let positive = |raw: &str| raw.trim().parse::<i64>().ok().filter(|value| *value > 0);
        videos.push(PickedVideo {
            path,
            name: unescape_media_field(fields[1]),
            size_bytes: positive(fields[2]),
            duration_ms: positive(fields[3]),
        });
    }
    Ok(MediaScanResult {
        videos,
        access,
        complete,
    })
}

fn unescape_media_field(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut chars = raw.chars();
    while let Some(char) = chars.next() {
        if char != '\\' {
            out.push(char);
            continue;
        }
        match chars.next() {
            Some('n') => out.push('\n'),
            Some('t') => out.push('\t'),
            Some('r') => out.push('\r'),
            Some(other) => out.push(other),
            None => out.push('\\'),
        }
    }
    out
}

/// IPv4-адрес не-loopback интерфейса с длиной сетевого префикса
/// (аналог `LocalAddresses.Entry` из старого Kotlin-приложения).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LocalIfaceAddress {
    pub interface: String,
    pub address: Ipv4Addr,
    pub prefix_length: u8,
}

/// Параметры Wi-Fi сети: точка доступа хоста (NET-02) или сеть из QR-кода,
/// к которой подключается гость.
#[derive(Clone, PartialEq, Eq)]
pub struct WifiCredentials {
    pub ssid: String,
    pub passphrase: String,
}

impl std::fmt::Debug for WifiCredentials {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("WifiCredentials")
            .field("ssid", &self.ssid)
            .field("passphrase", &"***")
            .finish()
    }
}

/// Команда управления воспроизведением извне UI: шторка/экран блокировки
/// (MEDIA-04), медиа-кнопки и жесты по видео (MEDIA-06). Обрабатывается в
/// `AppController` тем же путём синхронизации, что и кнопки UI: для гостя
/// это `PlaybackCommand` хосту, для хоста/соло — локальный плеер.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MediaCommand {
    Play,
    Pause,
    /// Остановка из медиа-уведомления. В комнате трактуется как пауза через
    /// путь синхронизации: плеер остаётся загружен, возобновить можно из UI
    /// или из шторки.
    Stop,
    /// Тап по видео: показать/скрыть контролы плеера.
    ToggleControls,
    /// Перемотка с seek-полосы медиа-контролов (позиция, мс).
    Seek(i64),
    /// Двойной тап по видео (±10 с, относительный сдвиг в мс).
    Skip(i64),
}

/// Разбирает коды медиа-команд Java-моста (`PlayerBridge.nativeMediaCommand`):
/// 1 — play, 2 — pause, 3 — stop, 4 — тап по видео, 5 — seek (`value` — позиция
/// в мс), 6 — двойной тап (`value` — сдвиг в мс). Неизвестный код — `None`.
pub fn media_command_from_jni(command: i32, value: i64) -> Option<MediaCommand> {
    match command {
        1 => Some(MediaCommand::Play),
        2 => Some(MediaCommand::Pause),
        3 => Some(MediaCommand::Stop),
        4 => Some(MediaCommand::ToggleControls),
        5 => Some(MediaCommand::Seek(value)),
        6 => Some(MediaCommand::Skip(value)),
        _ => None,
    }
}

/// События от платформы (Java-колбэки, диалоги выбора файлов).
#[derive(Clone, Debug)]
pub enum PlatformEvent {
    QrScanned(String),
    ImagePicked(Vec<u8>),
    VideoPicked(PickedVideo),
    /// Завершение фонового автосканирования медиатеки (MEDIA-01):
    /// `manual` — скан запущен кнопкой «Сканировать», а не открытием экрана.
    /// R19.2: `request_id` связывает результат с конкретным запуском; старый
    /// результат не применяется после нового запроса или отзыва доступа.
    MediaScanCompleted {
        request_id: u64,
        manual: bool,
        result: std::result::Result<MediaScanResult, MediaScanFailure>,
    },
    /// R07: быстрый ответ из уведомления несёт неизменяемую привязку к
    /// исходной комнате и идентификатор действия конкретного уведомления;
    /// платформа возвращает их без изменений в этом событии.
    NotificationReply {
        text: String,
        room_id: String,
        action_id: String,
    },
    OpenChat,
    Foreground(bool),
    BackPressed,
    MediaCommand(MediaCommand),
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
    /// R07: показывает уведомление о сообщении. `room_id` и `action_id` —
    /// неизменяемая привязка быстрого ответа к исходной комнате и конкретному
    /// уведомлению; платформа возвращает их в [`PlatformEvent::NotificationReply`].
    fn notify_message(&self, room_id: &str, action_id: &str, sender: &str, text: &str);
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
    /// Автосканирование медиатеки устройства (MEDIA-01, Android MediaStore).
    ///
    /// Блокирующий вызов (запрос к ContentResolver по до 200 видео):
    /// вызывать только из фонового потока, результат приходит на UI через
    /// [`PlatformEvent::MediaScanCompleted`] (см. `push_event`).
    /// По умолчанию не поддерживается (десктоп/тесты): фильмы добавляются
    /// только ручным выбором файла.
    fn scan_media_store(&self) -> std::result::Result<MediaScanResult, MediaScanFailure> {
        Err(MediaScanFailure::Unsupported)
    }
    /// Кладёт событие в очередь платформы. Нужно фоновой задаче сканирования,
    /// чтобы вернуть результат на UI-поток без блокировки Slint-цикла.
    fn push_event(&self, _event: PlatformEvent) {}
    fn copy_text(&self, text: &str);
    /// PLAT-04: делится текстом через системный механизм ОС (на Android —
    /// `Intent.ACTION_SEND` с chooser). `true` — платформа приняла текст к
    /// отправке/показу chooser; по умолчанию (десктоп/тесты) не поддерживается.
    fn share_text(&self, _title: &str, _text: &str) -> bool {
        false
    }
    /// PLAT-05: открывает URL в браузере по умолчанию (на Android —
    /// `Intent.ACTION_VIEW`). `true` — браузер запрошен; по умолчанию
    /// (десктоп/тесты) не поддерживается.
    fn open_url(&self, _url: &str) -> bool {
        false
    }
    /// PLAT-05: HTTPS GET GitHub Releases API. Возвращает строку вида
    /// `"<код>\n<тело>"` при любом HTTP-ответе (как `parse_release_http_response`
    /// в lib.rs) или `Err` при сетевой проблеме. На Android реализован через
    /// `HttpsURLConnection` (TLS на стороне платформы); на десктопе недоступно.
    fn fetch_latest_release(&self) -> std::result::Result<String, String> {
        Err("HTTPS недоступен на этой платформе".into())
    }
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
    /// Полноэкранный режим плеера (MEDIA-03): на Android — immersive-скрытие
    /// системных баров, на десктопе — no-op (видео рисует сам Slint).
    fn player_set_fullscreen(&self, _on: bool) {}

    // Wi-Fi (NET-02, NET-04). На десктопе и в тестах по умолчанию это
    // заглушки: хост продолжает работать в общей сети, гость — без Wi-Fi.

    /// Поднимает локальную точку доступа (Android `LocalOnlyHotspot`).
    ///
    /// Блокирующий вызов (до 15 с), движок вызывает его из фонового потока.
    /// Ошибка означает fallback на общую сеть, а не отказ комнаты.
    fn start_hotspot(&self) -> std::result::Result<WifiCredentials, String> {
        Err("локальная точка доступа Wi-Fi не поддерживается на этой платформе".into())
    }

    fn stop_hotspot(&self) {}

    /// R09: запуск точки доступа для конкретного поколения хоста. Платформа
    /// помнит владельца reservation и освобождает его только для этого
    /// поколения; запоздалый запуск старой сессии не трогает новую сеть.
    fn start_hotspot_for(&self, _generation: u64) -> std::result::Result<WifiCredentials, String> {
        self.start_hotspot()
    }

    fn stop_hotspot_for(&self, _generation: u64) {
        self.stop_hotspot();
    }

    /// Подключает гостя к Wi-Fi сети хоста по SSID/паролю из QR-кода
    /// (Android `WifiNetworkSpecifier`). Блокирующий вызов.
    fn connect_wifi(&self, _ssid: &str, _passphrase: &str) -> std::result::Result<(), String> {
        Err("подключение к Wi-Fi не поддерживается на этой платформе".into())
    }

    /// Освобождает запрошенную Wi-Fi сеть и callback после завершения сессии.
    fn disconnect_wifi(&self) {}

    /// Привязывает уже созданный сокет к выбранной Wi-Fi-сети (NET-04).
    /// Исходы различаются явно (R13.2): без выбранной сети привязка не нужна,
    /// успешная привязка разрешает маршрут через выбранную сеть, а отказ при
    /// обязательной сети запрещает незаметный обход через другой интерфейс.
    fn bind_socket_to_wifi(&self, _fd: i32) -> BindOutcome {
        BindOutcome::NotRequired
    }

    /// IPv4-адреса не-loopback интерфейсов с префиксами; на Android берутся
    /// через `NetworkInterface` (аналог Kotlin `LocalAddresses`).
    fn local_addresses(&self) -> Vec<LocalIfaceAddress> {
        Vec::new()
    }

    /// Адрес, к которому привязывать TCP-слушатель комнаты. `None` — запасной
    /// вариант `0.0.0.0` (адрес интерфейса не определён).
    fn host_bind_address(&self) -> Option<String> {
        self.local_address()
    }

    /// Адрес назначения UDP-запроса поиска хоста (NET-03): по умолчанию
    /// широковещательный `255.255.255.255:<port>`.
    fn discovery_target(&self, port: u16) -> SocketAddr {
        discovery_target_for(&[], port)
    }
}

/// Разбирает строки `iface|addr|prefix` Java-моста (`WifiBridge.localAddressEntries`).
pub fn parse_local_addresses(text: &str) -> Vec<LocalIfaceAddress> {
    text.lines()
        .filter_map(|line| {
            let mut parts = line.split('|');
            let interface = parts.next()?.trim();
            let address: Ipv4Addr = parts.next()?.trim().parse().ok()?;
            let prefix_length: u8 = parts.next()?.trim().parse().ok()?;
            if interface.is_empty() || !(1..=32).contains(&prefix_length) {
                return None;
            }
            Some(LocalIfaceAddress {
                interface: interface.to_string(),
                address,
                prefix_length,
            })
        })
        .collect()
}

/// Выбирает интерфейс комнаты в порядке приоритета Kotlin
/// `RoomSubnet.roomInterface`: при активной точке доступа — `ap*`/`swlan*`/
/// `wlan1`, затем Wi-Fi (`wlan*`), затем Ethernet (`eth*`).
pub fn select_room_interface(
    entries: &[LocalIfaceAddress],
    hotspot: bool,
) -> Option<&LocalIfaceAddress> {
    let supported = || {
        entries
            .iter()
            .filter(|entry| (1..=32).contains(&entry.prefix_length))
    };
    let access_point = supported().find(|entry| {
        entry.interface.starts_with("ap")
            || entry.interface.starts_with("swlan")
            || entry.interface == "wlan1"
    });
    let wifi = supported().find(|entry| {
        entry.interface.starts_with("wlan")
            && access_point
                .is_none_or(|ap| ap.interface != entry.interface || ap.address != entry.address)
    });
    let ethernet = supported().find(|entry| entry.interface.starts_with("eth"));
    if hotspot {
        access_point.or(wifi).or(ethernet)
    } else {
        wifi.or(ethernet)
    }
}

/// Адрес назначения UDP-поиска хоста (NET-03, R04).
///
/// Если среди интерфейсов есть подходящий для комнаты (Wi-Fi/Ethernet),
/// возвращается directed broadcast его подсети с тем же портом; иначе —
/// общий broadcast `255.255.255.255:<port>` (контракт
/// [`Platform::discovery_target`]).
///
/// Границы префикса проверяются до побитового сдвига: `prefix_length = 0`
/// или `> 32` не должны паниковать (сдвиг на 32 — переполнение) и дают
/// fallback на общий broadcast, как и отсутствие интерфейса.
pub fn discovery_target_for(entries: &[LocalIfaceAddress], port: u16) -> SocketAddr {
    const FALLBACK_BROADCAST: [u8; 4] = [255, 255, 255, 255];
    if let Some(entry) = select_room_interface(entries, false)
        && (1..=32).contains(&entry.prefix_length)
    {
        let prefix = u32::from(entry.prefix_length);
        let mask = if prefix == 32 {
            u32::MAX
        } else {
            u32::MAX << (32 - prefix)
        };
        let broadcast = Ipv4Addr::from(u32::from(entry.address) | !mask);
        return SocketAddr::from((broadcast, port));
    }
    SocketAddr::from((FALLBACK_BROADCAST, port))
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

/// Файловый (программный) ключ подписи — **только для десктопа/разработки**.
///
/// На Android этот путь запрещён: приватный ключ обязан жить в Keystore и не
/// покидать его. Функция вынесена под `cfg(not(target_os = "android"))`, чтобы
/// случайный вызов из Android-кода не собрался.
#[cfg(not(target_os = "android"))]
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

/// Файловый at-rest ключ — **только для десктопа/разработки**.
///
/// На Android ключ вложений оборачивается Keystore-ключом; открытый файл
/// создаваться не должен (fail closed). См. `platform::android::load_wrapped_key`.
#[cfg(not(target_os = "android"))]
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

/// Решение по результату `JNIEnv::exception_check()` после JNI-вызова.
///
/// `Ok(false)` — исключения нет, вызов можно использовать. `Ok(true)` — Java
/// бросила исключение, результат вызова недостоверен. `Err(_)` — состояние
/// проверить не удалось; считаем вызов проваленным (fail closed), чтобы
/// pending-исключение не сломало последующие вызовы, включая крипто.
#[cfg(any(target_os = "android", test))]
pub(crate) fn jni_call_failed<E>(exception_check: std::result::Result<bool, E>) -> bool {
    !matches!(exception_check, Ok(false))
}

pub fn default_device_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .ok()
        .filter(|name| !name.trim().is_empty())
        .map(|name| name.chars().take(24).collect())
        .unwrap_or_else(|| "Компьютер".into())
}

#[cfg(test)]
mod tests {
    use super::{
        LocalIfaceAddress, MediaAccess, MediaCommand, MediaScanFailure, PickedVideo,
        discovery_target_for, jni_call_failed, media_command_from_jni, parse_local_addresses,
        parse_media_scan, select_room_interface,
    };
    use std::net::{Ipv4Addr, SocketAddr};

    fn entry(interface: &str, address: [u8; 4], prefix_length: u8) -> LocalIfaceAddress {
        LocalIfaceAddress {
            interface: interface.into(),
            address: Ipv4Addr::from(address),
            prefix_length,
        }
    }

    #[test]
    fn local_address_entries_are_parsed_and_invalid_lines_skipped() {
        let parsed = parse_local_addresses(
            "wlan0|192.168.1.23|24\nap0|192.168.43.1|24\n\nbad|not-an-ip|24\neth0|10.0.0.5|33\n",
        );
        assert_eq!(
            parsed,
            vec![
                entry("wlan0", [192, 168, 1, 23], 24),
                entry("ap0", [192, 168, 43, 1], 24),
            ]
        );
    }

    #[test]
    fn room_interface_prefers_hotspot_access_point_then_wifi_then_ethernet() {
        let entries = vec![
            entry("eth0", [10, 0, 0, 2], 24),
            entry("wlan0", [192, 168, 1, 5], 24),
            entry("ap0", [192, 168, 43, 1], 24),
        ];
        assert_eq!(
            select_room_interface(&entries, true).map(|entry| entry.interface.as_str()),
            Some("ap0")
        );
        assert_eq!(
            select_room_interface(&entries, false).map(|entry| entry.interface.as_str()),
            Some("wlan0")
        );
        let wired_only = vec![
            entry("rmnet0", [10, 1, 0, 2], 24),
            entry("eth0", [10, 0, 0, 2], 24),
        ];
        assert_eq!(
            select_room_interface(&wired_only, true).map(|entry| entry.interface.as_str()),
            Some("eth0")
        );
        assert!(select_room_interface(&[], true).is_none());
    }

    #[test]
    fn discovery_target_uses_directed_broadcast_for_24_and_preserves_port() {
        let entries = vec![entry("wlan0", [192, 168, 10, 7], 24)];
        assert_eq!(
            discovery_target_for(&entries, 47_632),
            SocketAddr::from((Ipv4Addr::new(192, 168, 10, 255), 47_632))
        );
        assert_eq!(
            discovery_target_for(&entries, 0),
            SocketAddr::from((Ipv4Addr::new(192, 168, 10, 255), 0))
        );
        assert_eq!(
            discovery_target_for(&entries, 65_535),
            SocketAddr::from((Ipv4Addr::new(192, 168, 10, 255), 65_535))
        );
    }

    #[test]
    fn discovery_target_32_prefix_is_the_address_itself_with_port() {
        let entries = vec![entry("wlan0", [192, 168, 10, 7], 32)];
        assert_eq!(
            discovery_target_for(&entries, 5000),
            SocketAddr::from((Ipv4Addr::new(192, 168, 10, 7), 5000))
        );
    }

    #[test]
    fn discovery_target_empty_or_unsuitable_interface_falls_back_to_global_broadcast() {
        // Пустой список.
        assert_eq!(
            discovery_target_for(&[], 47632),
            SocketAddr::from((Ipv4Addr::new(255, 255, 255, 255), 47632))
        );
        // Только сотовый/loopback/AP без клиентского wlan/eth: для гостя
        // (hotspot = false) интерфейс комнаты не выбирается.
        let unsuitable = vec![
            entry("rmnet0", [10, 1, 0, 2], 24),
            entry("lo", [127, 0, 0, 1], 8),
            entry("ap0", [192, 168, 43, 1], 24),
            entry("dummy0", [192, 168, 50, 1], 24),
        ];
        assert_eq!(
            discovery_target_for(&unsuitable, 47632),
            SocketAddr::from((Ipv4Addr::new(255, 255, 255, 255), 47632))
        );
    }

    #[test]
    fn discovery_target_checks_prefix_bounds_before_shift() {
        // prefix_length = 0 раньше дал бы сдвиг на 32 (паника в debug),
        // 33+ — переполнение/некорректную маску: оба обязаны дать fallback.
        for prefix in [0u8, 33, 64, 255] {
            let entries = vec![entry("wlan0", [192, 168, 10, 7], prefix)];
            assert_eq!(
                discovery_target_for(&entries, 47632),
                SocketAddr::from((Ipv4Addr::new(255, 255, 255, 255), 47632)),
                "prefix {prefix}"
            );
        }
        // Верхняя корректная граница 32 остаётся валидной.
        let entries = vec![entry("wlan0", [10, 0, 0, 1], 32)];
        assert_eq!(
            discovery_target_for(&entries, 1),
            SocketAddr::from((Ipv4Addr::new(10, 0, 0, 1), 1))
        );
    }

    #[test]
    fn discovery_target_prefers_wifi_over_ethernet_and_handles_other_prefixes() {
        let entries = vec![
            entry("eth0", [10, 0, 5, 7], 16),
            entry("wlan0", [192, 168, 10, 7], 23),
        ];
        assert_eq!(
            discovery_target_for(&entries, 47632),
            SocketAddr::from((Ipv4Addr::new(192, 168, 11, 255), 47632))
        );
        let wired_only = vec![entry("eth0", [10, 0, 5, 7], 16)];
        assert_eq!(
            discovery_target_for(&wired_only, 47632),
            SocketAddr::from((Ipv4Addr::new(10, 0, 255, 255), 47632))
        );
        let point_to_point = vec![entry("wlan0", [192, 168, 10, 6], 31)];
        assert_eq!(
            discovery_target_for(&point_to_point, 47632),
            SocketAddr::from((Ipv4Addr::new(192, 168, 10, 7), 47632))
        );
    }

    #[test]
    fn repeated_discovery_target_calls_after_interface_disappears_use_fallback() {
        let present = vec![entry("wlan0", [192, 168, 10, 7], 24)];
        let first = discovery_target_for(&present, 47632);
        let second = discovery_target_for(&present, 47632);
        assert_eq!(first, second);
        assert_eq!(first.ip(), Ipv4Addr::new(192, 168, 10, 255));
        // Интерфейс исчез (Wi-Fi выключен): без паники возвращается общий broadcast.
        let gone: Vec<LocalIfaceAddress> = Vec::new();
        assert_eq!(
            discovery_target_for(&gone, 47632),
            SocketAddr::from((Ipv4Addr::new(255, 255, 255, 255), 47632))
        );
        assert_eq!(discovery_target_for(&present, 47632), first);
    }

    #[test]
    fn media_command_codes_are_mapped_and_unknown_codes_skipped() {
        assert_eq!(media_command_from_jni(1, 0), Some(MediaCommand::Play));
        assert_eq!(media_command_from_jni(2, 0), Some(MediaCommand::Pause));
        assert_eq!(media_command_from_jni(3, 0), Some(MediaCommand::Stop));
        assert_eq!(
            media_command_from_jni(4, 0),
            Some(MediaCommand::ToggleControls)
        );
        assert_eq!(
            media_command_from_jni(5, 123_000),
            Some(MediaCommand::Seek(123_000))
        );
        assert_eq!(
            media_command_from_jni(6, -10_000),
            Some(MediaCommand::Skip(-10_000))
        );
        assert_eq!(media_command_from_jni(0, 0), None);
        assert_eq!(media_command_from_jni(99, 0), None);
    }

    #[test]
    fn pending_or_uncheckable_java_exception_fails_the_jni_call() {
        assert!(!jni_call_failed(Ok::<bool, &str>(false)));
        assert!(jni_call_failed(Ok::<bool, &str>(true)));
        assert!(jni_call_failed(Err::<bool, _>(
            "exception_check unavailable"
        )));
    }

    #[test]
    fn media_scan_parses_full_and_partial_results() {
        let scan = parse_media_scan(
            "v1\tfull\t1\n/storage/emulated/0/Movies/a.mp4\ta.mp4\t12345\t90000\n",
        )
        .expect("full scan");
        assert_eq!(scan.access, MediaAccess::Full);
        assert!(scan.complete);
        assert_eq!(
            scan.videos,
            vec![PickedVideo {
                path: "/storage/emulated/0/Movies/a.mp4".into(),
                name: "a.mp4".into(),
                size_bytes: Some(12345),
                duration_ms: Some(90000),
            }]
        );

        let scan = parse_media_scan("v1\tpartial\t0\n/storage/x.mkv\tx.mkv\t-1\t-1\nbad-line\n")
            .expect("partial scan");
        assert_eq!(scan.access, MediaAccess::Partial);
        assert!(!scan.complete);
        assert_eq!(scan.videos.len(), 1);
        assert_eq!(scan.videos[0].size_bytes, None);
        assert_eq!(scan.videos[0].duration_ms, None);
    }

    #[test]
    fn media_scan_maps_denied_error_and_bad_header() {
        assert_eq!(
            parse_media_scan("v1\tnone\t0\n"),
            Err(MediaScanFailure::AccessDenied)
        );
        assert_eq!(
            parse_media_scan("v1\terror\t0\nнет контекста приложения"),
            Err(MediaScanFailure::Failed("нет контекста приложения".into()))
        );
        assert!(matches!(
            parse_media_scan(""),
            Err(MediaScanFailure::Failed(_))
        ));
        assert!(matches!(
            parse_media_scan("garbage\n"),
            Err(MediaScanFailure::Failed(_))
        ));
    }

    #[test]
    fn media_scan_unescapes_java_escaped_fields() {
        // В wire-формате таб/перевод строки/backslash в имени экранированы Java.
        let scan =
            parse_media_scan("v1\tfull\t1\n/m/a\\tb.mp4\tim\\nya\\\\x.mp4\t5\t6\n").expect("scan");
        assert_eq!(scan.videos[0].path, "/m/a\tb.mp4");
        assert_eq!(scan.videos[0].name, "im\nya\\x.mp4");
    }

    // Полный round-trip (Java бросает исключение → Rust его видит и чистит →
    // следующий JNI-вызов работает) требует живой JVM: требует dynamic test
    // на Android-эмуляторе/устройстве (TEST-06). Здесь проверяется только
    // логика решения, доступная без JVM.
}
