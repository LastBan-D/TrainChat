//! Android-платформа: тонкие JNI-вызовы в Java-оболочку (`dev.trainchat.app.*`).
//!
//! В Java живут только вещи, требующие JVM/Android API: Keystore, уведомления,
//! foreground service, выбор файлов, камера для QR и ExoPlayer. Всё остальное
//! (сеть, криптография, SQLite, чат, синхронизация, UI) — в Rust.

use std::collections::VecDeque;
use std::ffi::c_void;
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};

use jni::JavaVM;
use jni::objects::{JByteArray, JObject, JString, JValue, JValueOwned};
use rand_core::{OsRng, RngCore};
use trainchat_core::crypto::identity::{DeviceSigner, PUBLIC_KEY_SIZE, validate_public_key};
use trainchat_core::error::{Error, Result};

use super::{
    EventQueue, Platform, PlatformEvent, detect_local_ipv4, load_or_create_file_key,
    load_or_create_identity, random_hex,
};

const BRIDGE: &str = "dev/trainchat/app/NativeBridge";
const PLAYER: &str = "dev/trainchat/app/PlayerBridge";

static ANDROID_EVENTS: OnceLock<EventQueue> = OnceLock::new();

/// Общая очередь событий Java → Rust. Создаётся при первом обращении, чтобы
/// события, пришедшие до инициализации `AndroidPlatform` (например, открытие
/// чата по уведомлению при холодном старте), не терялись.
fn android_events() -> &'static EventQueue {
    ANDROID_EVENTS.get_or_init(EventQueue::default)
}

/// Вызывается из JNI-экспортов (Java → Rust): складывает событие в очередь.
pub fn push_android_event(event: PlatformEvent) {
    android_events().push(event);
}

pub struct AndroidJni {
    vm: JavaVM,
}

// JavaVM можно использовать из любого потока: каждый вызов сам делает
// attach_current_thread.
unsafe impl Send for AndroidJni {}
unsafe impl Sync for AndroidJni {}

impl AndroidJni {
    /// # Safety
    /// `vm_ptr` должен быть валидным указателем на JavaVM, полученным из AndroidApp.
    pub unsafe fn new(vm_ptr: *mut c_void) -> Option<Arc<Self>> {
        let vm = unsafe { JavaVM::from_raw(vm_ptr as *mut jni::sys::JavaVM) }.ok()?;
        Some(Arc::new(Self { vm }))
    }

    fn with_env<T>(
        &self,
        f: impl FnOnce(&mut jni::JNIEnv) -> std::result::Result<T, jni::errors::Error>,
    ) -> Option<T> {
        // attach_current_thread_permanently — no-op для уже подключённого
        // потока; при первом вызове подключает поток и автоматически
        // отцепляет его при завершении (без attach/detach на каждый вызов).
        let mut env = self.vm.attach_current_thread_permanently().ok()?;
        // На постоянно подключённом потоке JNI не освобождает локальные
        // ссылки автоматически. Каждый вызов получает собственный local frame,
        // иначе высокочастотный опрос плеера (несколько вызовов в секунду) переполнит
        // local reference table.
        env.with_local_frame(32, |env| f(env)).ok()
    }

    fn call_void(&self, class: &str, name: &str, sig: &str) {
        let _ = self.with_env(|env| {
            env.call_static_method(class, name, sig, &[])?;
            Ok(())
        });
    }

    fn call_bool(&self, class: &str, name: &str, sig: &str) -> bool {
        self.with_env(|env| {
            let value: JValueOwned = env.call_static_method(class, name, sig, &[])?;
            value.z()
        })
        .unwrap_or(false)
    }

    fn call_i64(&self, class: &str, name: &str, sig: &str) -> i64 {
        self.with_env(|env| {
            let value: JValueOwned = env.call_static_method(class, name, sig, &[])?;
            value.j()
        })
        .unwrap_or(0)
    }

    fn call_string(&self, class: &str, name: &str, sig: &str) -> Option<String> {
        self.with_env(|env| {
            let value: JValueOwned = env.call_static_method(class, name, sig, &[])?;
            let object = value.l()?;
            let text = JString::from(object);
            let java_str = env.get_string(&text)?;
            Ok(String::from(java_str))
        })
    }

    fn call_void_str(&self, class: &str, name: &str, sig: &str, value: &str) {
        let _ = self.with_env(|env| {
            let arg = env.new_string(value)?;
            env.call_static_method(class, name, sig, &[JValue::Object(&arg)])?;
            Ok(())
        });
    }

    fn call_void_str2(&self, class: &str, name: &str, sig: &str, first: &str, second: &str) {
        let _ = self.with_env(|env| {
            let a = env.new_string(first)?;
            let b = env.new_string(second)?;
            env.call_static_method(class, name, sig, &[JValue::Object(&a), JValue::Object(&b)])?;
            Ok(())
        });
    }

    fn call_void_bool(&self, class: &str, name: &str, sig: &str, value: bool) {
        let _ = self.with_env(|env| {
            env.call_static_method(class, name, sig, &[JValue::Bool(u8::from(value))])?;
            Ok(())
        });
    }

    fn call_void_long(&self, class: &str, name: &str, sig: &str, value: i64) {
        let _ = self.with_env(|env| {
            env.call_static_method(class, name, sig, &[JValue::Long(value as jni::sys::jlong)])?;
            Ok(())
        });
    }

    fn call_void_float(&self, class: &str, name: &str, sig: &str, value: f32) {
        let _ = self.with_env(|env| {
            env.call_static_method(
                class,
                name,
                sig,
                &[JValue::Float(value as jni::sys::jfloat)],
            )?;
            Ok(())
        });
    }

    fn call_void_floats(&self, class: &str, name: &str, sig: &str, values: [f32; 4]) {
        let _ = self.with_env(|env| {
            env.call_static_method(
                class,
                name,
                sig,
                &[
                    JValue::Float(values[0]),
                    JValue::Float(values[1]),
                    JValue::Float(values[2]),
                    JValue::Float(values[3]),
                ],
            )?;
            Ok(())
        });
    }

    fn call_bytes(&self, class: &str, name: &str, sig: &str) -> Option<Vec<u8>> {
        self.with_env(|env| {
            let value: JValueOwned = env.call_static_method(class, name, sig, &[])?;
            let object = value.l()?;
            let array = JByteArray::from(object);
            env.convert_byte_array(array)
        })
    }

    fn call_bytes_bytes(&self, class: &str, name: &str, sig: &str, data: &[u8]) -> Option<Vec<u8>> {
        self.with_env(|env| {
            let input = env.byte_array_from_slice(data)?;
            let value: JValueOwned =
                env.call_static_method(class, name, sig, &[JValue::Object(&input)])?;
            let object = value.l()?;
            let array = JByteArray::from(object);
            env.convert_byte_array(array)
        })
    }
}

/// Подписант, приватный ключ которого живёт в Android Keystore (не покидает TEE/StrongBox).
struct KeystoreSigner {
    jni: Arc<AndroidJni>,
    public_key: Vec<u8>,
}

impl KeystoreSigner {
    fn new(jni: Arc<AndroidJni>) -> Option<Self> {
        let public_key = jni.call_bytes(BRIDGE, "publicKey", "()[B")?;
        if public_key.len() != PUBLIC_KEY_SIZE || !validate_public_key(&public_key) {
            return None;
        }
        Some(Self { jni, public_key })
    }
}

impl DeviceSigner for KeystoreSigner {
    fn public_key(&self) -> Vec<u8> {
        self.public_key.clone()
    }

    fn sign(&self, message: &[u8]) -> Result<Vec<u8>> {
        self.jni
            .call_bytes_bytes(BRIDGE, "sign", "([B)[B", message)
            .ok_or_else(|| Error::crypto("Android Keystore sign failed"))
    }
}

pub struct AndroidPlatform {
    jni: Arc<AndroidJni>,
    data_dir: PathBuf,
    device_name: String,
    device_id: String,
    identity: Arc<dyn DeviceSigner>,
    attachment_key: [u8; 32],
    events: EventQueue,
}

impl AndroidPlatform {
    /// # Safety
    /// `vm_ptr` — указатель на JavaVM из `AndroidApp::vm_as_ptr()`.
    pub unsafe fn new(vm_ptr: *mut c_void, data_dir: PathBuf) -> Option<Arc<Self>> {
        let jni = unsafe { AndroidJni::new(vm_ptr) }?;
        // Используем ту же очередь, что и JNI-колбэки: события, пришедшие до
        // создания платформы, остаются в ней и будут обработаны в UI-тике.
        let events = android_events().clone();
        let _ = std::fs::create_dir_all(&data_dir);

        let device_id = std::fs::read_to_string(data_dir.join("device_id.txt"))
            .ok()
            .map(|value| value.trim().to_string())
            .filter(|value| !value.is_empty())
            .unwrap_or_else(|| {
                let id = random_hex(8);
                let _ = std::fs::write(data_dir.join("device_id.txt"), &id);
                id
            });

        let identity: Arc<dyn DeviceSigner> = match KeystoreSigner::new(jni.clone()) {
            Some(signer) => Arc::new(signer),
            None => load_or_create_identity(&data_dir.join("identity.key")).ok()?,
        };

        let attachment_key = load_wrapped_key(&jni, &data_dir)
            .unwrap_or_else(|| load_or_create_file_key(&data_dir.join("attachments.key")));

        let device_name = jni
            .call_string(BRIDGE, "deviceName", "()Ljava/lang/String;")
            .filter(|name| !name.trim().is_empty())
            .unwrap_or_else(|| "Android".into());

        Some(Arc::new(Self {
            jni,
            data_dir,
            device_name,
            device_id,
            identity,
            attachment_key,
            events,
        }))
    }
}

fn load_wrapped_key(jni: &AndroidJni, data_dir: &std::path::Path) -> Option<[u8; 32]> {
    let wrapped_path = data_dir.join("attachments.key.wrapped");
    let plain_path = data_dir.join("attachments.key");
    match std::fs::read(&wrapped_path) {
        Ok(wrapped) => {
            if let Some(raw) = jni.call_bytes_bytes(BRIDGE, "unwrapSecret", "([B)[B", &wrapped) {
                if raw.len() == 32 {
                    let mut key = [0u8; 32];
                    key.copy_from_slice(&raw);
                    return Some(key);
                }
            }
            // Ключ не расшифрован (например, ключ Keystore инвалидирован):
            // не перезаписываем wrapped-файл, чтобы не потерять старые данные
            // безвозвратно; caller использует/создаст файловый ключ.
            return None;
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => return None,
    }
    // Если обёртка в Keystore когда-то не удалась, ключ уже лежит в
    // attachments.key. Его нельзя заменять новым случайным ключом: иначе
    // вложения, зашифрованные в прошлом запуске, станут нечитаемыми.
    if let Ok(existing) = std::fs::read(&plain_path) {
        if existing.len() == 32 {
            let mut key = [0u8; 32];
            key.copy_from_slice(&existing);
            return Some(key);
        }
    }
    let mut key = [0u8; 32];
    OsRng.fill_bytes(&mut key);
    match jni.call_bytes_bytes(BRIDGE, "wrapSecret", "([B)[B", &key) {
        Some(wrapped) if !wrapped.is_empty() => {
            if std::fs::write(&wrapped_path, wrapped).is_ok() {
                return Some(key);
            }
        }
        _ => {}
    }
    // Не удалось обернуть ключ в Keystore — сохраняем его в файл, чтобы при
    // следующем запуске использовать тот же ключ, а не генерировать новый.
    std::fs::write(&plain_path, key).ok()?;
    Some(key)
}

impl Platform for AndroidPlatform {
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

    fn local_address(&self) -> Option<String> {
        // На Android берём адрес Wi-Fi/Ethernet-сети через ConnectivityManager:
        // маршрут по умолчанию может идти через мобильный интернет, и адрес
        // сотового интерфейса для локальной комнаты не подходит.
        let address = self
            .jni
            .call_string(BRIDGE, "localIpAddress", "()Ljava/lang/String;")
            .map(|value| value.trim().to_string())
            .filter(|value| !value.is_empty());
        address.or_else(detect_local_ipv4)
    }

    fn set_foreground_service(&self, active: bool, title: &str, text: &str) {
        if active {
            self.jni.call_void_str2(
                BRIDGE,
                "startForegroundService",
                "(Ljava/lang/String;Ljava/lang/String;)V",
                title,
                text,
            );
        } else {
            self.jni.call_void(BRIDGE, "stopForegroundService", "()V");
        }
    }

    fn notify_message(&self, sender: &str, text: &str) {
        self.jni.call_void_str2(
            BRIDGE,
            "notifyMessage",
            "(Ljava/lang/String;Ljava/lang/String;)V",
            sender,
            text,
        );
    }

    fn cancel_chat_notification(&self) {
        self.jni.call_void(BRIDGE, "cancelChatNotification", "()V");
    }

    fn start_qr_scan(&self) -> bool {
        self.jni.call_void(BRIDGE, "startQrScanner", "()V");
        true
    }

    fn pick_image(&self) -> bool {
        self.jni.call_void(BRIDGE, "pickImage", "()V");
        true
    }

    fn pick_video(&self) -> bool {
        self.jni.call_void(BRIDGE, "pickVideo", "()V");
        true
    }

    fn copy_text(&self, text: &str) {
        self.jni
            .call_void_str(BRIDGE, "copyText", "(Ljava/lang/String;)V", text);
    }

    fn copy_sensitive_text(&self, text: &str) {
        self.jni
            .call_void_str(BRIDGE, "copySensitiveText", "(Ljava/lang/String;)V", text);
    }

    fn set_secure_screen(&self, secure: bool) {
        self.jni
            .call_void_bool(BRIDGE, "setSecureScreen", "(Z)V", secure);
    }

    fn set_keep_screen_on(&self, on: bool) {
        self.jni
            .call_void_bool(BRIDGE, "setKeepScreenOn", "(Z)V", on);
    }

    fn exit_app(&self) {
        self.jni.call_void(BRIDGE, "finishActivity", "()V");
    }

    fn player_load(&self, path: &str) {
        self.jni
            .call_void_str(PLAYER, "load", "(Ljava/lang/String;)V", path);
    }

    fn player_play(&self) {
        self.jni.call_void(PLAYER, "play", "()V");
    }

    fn player_pause(&self) {
        self.jni.call_void(PLAYER, "pause", "()V");
    }

    fn player_seek(&self, position_ms: i64) {
        self.jni
            .call_void_long(PLAYER, "seekTo", "(J)V", position_ms);
    }

    fn player_set_speed(&self, speed: f64) {
        self.jni
            .call_void_float(PLAYER, "setSpeed", "(F)V", speed as f32);
    }

    fn player_set_bounds(&self, x: f32, y: f32, w: f32, h: f32) {
        self.jni
            .call_void_floats(PLAYER, "setBounds", "(FFFF)V", [x, y, w, h]);
    }

    fn player_release(&self) {
        self.jni.call_void(PLAYER, "release", "()V");
    }

    fn player_position_ms(&self) -> i64 {
        self.jni.call_i64(PLAYER, "positionMs", "()J")
    }

    fn player_duration_ms(&self) -> i64 {
        self.jni.call_i64(PLAYER, "durationMs", "()J")
    }

    fn player_is_playing(&self) -> bool {
        self.jni.call_bool(PLAYER, "isPlaying", "()Z")
    }

    fn player_is_ended(&self) -> bool {
        self.jni.call_bool(PLAYER, "isEnded", "()Z")
    }
}

// Заглушки неиспользуемых импортов, чтобы не было предупреждений на Android.
#[allow(dead_code)]
fn _unused(_: VecDeque<PlatformEvent>, _: JObject) {}
