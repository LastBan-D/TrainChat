//! Десктопная платформа: окно/файлы/буфер обмена и симулятор плеера.
//! Используется для разработки и автотестов движка на ПК.

#[cfg(target_os = "windows")]
use std::io::Write;
use std::path::PathBuf;
#[cfg(target_os = "windows")]
use std::process::{Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::Instant;

use trainchat_core::crypto::identity::DeviceSigner;

use super::{
    BindOutcome, EventQueue, MediaScanFailure, MediaScanResult, PickedVideo, Platform,
    PlatformEvent, WifiCredentials, default_device_name, load_or_create_file_key,
    load_or_create_identity, random_hex,
};

pub struct DesktopPlatform {
    data_dir: PathBuf,
    device_name: String,
    device_id: String,
    identity: Arc<dyn DeviceSigner>,
    attachment_key: [u8; 32],
    events: EventQueue,
    player: Mutex<SimPlayer>,
}

#[derive(Default)]
struct SimPlayer {
    path: Option<String>,
    playing: bool,
    position_ms: i64,
    duration_ms: i64,
    speed: f64,
    last_update: Option<Instant>,
    ended: bool,
}

impl SimPlayer {
    fn advance(&mut self) {
        if let Some(last) = self.last_update {
            let now = Instant::now();
            let elapsed = now.duration_since(last).as_millis() as i64;
            self.last_update = Some(now);
            if self.playing {
                self.position_ms += (elapsed as f64 * self.speed.max(0.0)) as i64;
                if self.duration_ms > 0 && self.position_ms >= self.duration_ms {
                    self.position_ms = self.duration_ms;
                    self.playing = false;
                    self.ended = true;
                }
            }
        }
    }
}

impl DesktopPlatform {
    pub fn new() -> Arc<Self> {
        let data_dir = desktop_data_dir();
        let _ = std::fs::create_dir_all(&data_dir);
        let identity =
            load_or_create_identity(&data_dir.join("identity.key")).unwrap_or_else(|_| {
                Arc::new(trainchat_core::crypto::identity::SoftwareIdentity::generate())
            });
        let attachment_key = load_or_create_file_key(&data_dir.join("attachments.key"));
        let device_id = std::fs::read_to_string(data_dir.join("device_id.txt"))
            .ok()
            .map(|value| value.trim().to_string())
            .filter(|value| !value.is_empty())
            .unwrap_or_else(|| {
                let id = random_hex(8);
                let _ = std::fs::write(data_dir.join("device_id.txt"), &id);
                id
            });
        Arc::new(Self {
            data_dir,
            device_name: default_device_name(),
            device_id,
            identity,
            attachment_key,
            events: EventQueue::default(),
            player: Mutex::new(SimPlayer {
                speed: 1.0,
                duration_ms: 0,
                ..Default::default()
            }),
        })
    }
}

fn desktop_data_dir() -> PathBuf {
    if let Ok(dir) = std::env::var("TRAINCHAT_DATA_DIR")
        && !dir.trim().is_empty()
    {
        return PathBuf::from(dir);
    }
    if let Ok(appdata) = std::env::var("APPDATA")
        && !appdata.trim().is_empty()
    {
        return PathBuf::from(appdata).join("TrainChat");
    }
    if let Ok(home) = std::env::var("HOME") {
        return PathBuf::from(home).join(".local/share/trainchat");
    }
    std::env::temp_dir().join("trainchat")
}

impl Platform for DesktopPlatform {
    fn data_dir(&self) -> PathBuf {
        self.data_dir.clone()
    }

    fn device_name(&self) -> String {
        self.device_name.clone()
    }

    fn device_id(&self) -> String {
        self.device_id.clone()
    }

    fn identity(&self) -> Arc<dyn DeviceSigner> {
        self.identity.clone()
    }

    fn attachment_key(&self) -> [u8; 32] {
        self.attachment_key
    }

    fn take_events(&self) -> Vec<PlatformEvent> {
        self.events.drain()
    }

    fn set_foreground_service(&self, _active: bool, _title: &str, _text: &str) {}

    fn notify_message(&self, _room_id: &str, action_id: &str, sender: &str, text: &str) {
        let _ = (action_id, sender, text);
        eprintln!("[TrainChat] уведомление о сообщении");
    }

    fn pick_image(&self) -> bool {
        let Some(path) = rfd::FileDialog::new()
            .add_filter("Изображения", &["png", "jpg", "jpeg", "webp"])
            .pick_file()
        else {
            return false;
        };
        match std::fs::read(&path) {
            Ok(bytes) => {
                self.events.push(PlatformEvent::ImagePicked(bytes));
                true
            }
            Err(error) => {
                let _ = error;
                eprintln!("не удалось прочитать выбранное изображение");
                false
            }
        }
    }

    fn pick_video(&self) -> bool {
        let Some(path) = rfd::FileDialog::new()
            .add_filter(
                "Видео",
                &["mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "3gp"],
            )
            .pick_file()
        else {
            return false;
        };
        let metadata = std::fs::metadata(&path).ok();
        let name = path
            .file_name()
            .map(|name| name.to_string_lossy().into_owned())
            .unwrap_or_else(|| "video".into());
        self.events.push(PlatformEvent::VideoPicked(PickedVideo {
            name,
            path: path.to_string_lossy().into_owned(),
            size_bytes: metadata.as_ref().map(|m| m.len() as i64),
            duration_ms: None,
        }));
        true
    }

    // MEDIA-01: автосканирования MediaStore на десктопе нет — медиатека
    // пополняется только ручным выбором файла (pick_video).
    fn scan_media_store(&self) -> std::result::Result<MediaScanResult, MediaScanFailure> {
        Err(MediaScanFailure::Unsupported)
    }

    fn push_event(&self, event: PlatformEvent) {
        self.events.push(event);
    }

    fn copy_text(&self, text: &str) {
        #[cfg(target_os = "windows")]
        {
            if let Ok(mut child) = Command::new("cmd")
                .args(["/C", "clip"])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
            {
                if let Some(mut stdin) = child.stdin.take() {
                    let _ = stdin.write_all(text.as_bytes());
                }
                let _ = child.wait();
                return;
            }
        }
        let _ = text;
        eprintln!("[TrainChat] текст скопирован в буфер обмена");
    }

    fn share_text(&self, title: &str, _text: &str) -> bool {
        // PLAT-04: десктоп — dev-only (решение владельца): системного
        // share-chooser нет, текст никуда не отправляем.
        eprintln!(
            "[TrainChat] «{title}»: шаринг не поддерживается на десктопе \
             (sharing is not supported on desktop, dev-only)"
        );
        false
    }

    fn open_url(&self, url: &str) -> bool {
        // PLAT-05: десктоп — dev-only: браузер не открываем, URL уходит
        // в тост вызывающего кода.
        let _ = url;
        eprintln!("[TrainChat] открытие ссылки не поддерживается на десктопе");
        false
    }

    fn exit_app(&self) {
        std::process::exit(0);
    }

    fn player_load(&self, path: &str) {
        let mut player = self.player.lock().unwrap();
        player.path = Some(path.to_string());
        player.position_ms = 0;
        player.playing = false;
        player.ended = false;
        player.speed = 1.0;
        player.duration_ms = 3_600_000;
        player.last_update = Some(Instant::now());
    }

    fn player_play(&self) {
        let mut player = self.player.lock().unwrap();
        if player.path.is_none() {
            return;
        }
        if player.ended {
            player.position_ms = 0;
            player.ended = false;
        }
        player.playing = true;
        player.last_update = Some(Instant::now());
    }

    fn player_pause(&self) {
        let mut player = self.player.lock().unwrap();
        player.advance();
        player.playing = false;
    }

    fn player_seek(&self, position_ms: i64) {
        let mut player = self.player.lock().unwrap();
        player.advance();
        let max = if player.duration_ms > 0 {
            player.duration_ms
        } else {
            i64::MAX
        };
        player.position_ms = position_ms.clamp(0, max);
        player.ended = false;
        player.last_update = Some(Instant::now());
    }

    fn player_set_speed(&self, speed: f64) {
        let mut player = self.player.lock().unwrap();
        player.advance();
        player.speed = speed.clamp(0.25, 2.0);
        player.last_update = Some(Instant::now());
    }

    fn player_set_bounds(&self, _x: f32, _y: f32, _w: f32, _h: f32) {}

    // MEDIA-03: на десктопе видео — симулятор позиции, кадр рисует Slint;
    // fullscreen там только меняет разметку (границы/панели), системные
    // бары прятать не нужно.
    fn player_set_fullscreen(&self, _on: bool) {}

    fn player_release(&self) {
        let mut player = self.player.lock().unwrap();
        *player = SimPlayer {
            speed: 1.0,
            ..Default::default()
        };
    }

    fn player_position_ms(&self) -> i64 {
        let mut player = self.player.lock().unwrap();
        player.advance();
        player.position_ms
    }

    fn player_duration_ms(&self) -> i64 {
        let player = self.player.lock().unwrap();
        if player.path.is_none() {
            0
        } else {
            player.duration_ms
        }
    }

    fn player_is_playing(&self) -> bool {
        let mut player = self.player.lock().unwrap();
        player.advance();
        player.playing
    }

    fn player_is_ended(&self) -> bool {
        self.player.lock().unwrap().ended
    }

    // NET-02/NET-04: на десктопе точки доступа и Wi-Fi-подключения нет —
    // движок работает через общую сеть и не привязывает сокеты к Wi-Fi-сети.
    fn start_hotspot(&self) -> std::result::Result<WifiCredentials, String> {
        Err("локальная точка доступа Wi-Fi недоступна на десктопе".into())
    }

    fn stop_hotspot(&self) {}

    fn connect_wifi(&self, _ssid: &str, _passphrase: &str) -> std::result::Result<(), String> {
        Err("подключение к Wi-Fi недоступно на десктопе".into())
    }

    fn disconnect_wifi(&self) {}

    fn bind_socket_to_wifi(&self, _fd: i32) -> BindOutcome {
        BindOutcome::NotRequired
    }
}
