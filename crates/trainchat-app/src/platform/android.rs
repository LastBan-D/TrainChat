//! Android-платформа: тонкие JNI-вызовы в Java-оболочку (`dev.trainchat.app.*`).
//!
//! В Java живут только вещи, требующие JVM/Android API: Keystore, уведомления,
//! foreground service, выбор файлов, камера для QR и ExoPlayer. Всё остальное
//! (сеть, криптография, SQLite, чат, синхронизация, UI) — в Rust.

use std::collections::HashMap;
use std::ffi::c_void;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, OnceLock};

use jni::JNIEnv;
use jni::JavaVM;
use jni::objects::{GlobalRef, JByteArray, JClass, JString, JValue, JValueOwned};
use rand_core::{OsRng, RngCore};
use trainchat_core::crypto::identity::{DeviceSigner, PUBLIC_KEY_SIZE, validate_public_key};
use trainchat_core::error::{Error, Result};

use super::{
    BindOutcome, EventQueue, LocalIfaceAddress, MediaScanFailure, MediaScanResult, Platform,
    PlatformEvent, WifiCredentials, detect_local_ipv4, jni_call_failed, parse_local_addresses,
    parse_media_scan, random_hex, select_room_interface,
};

const BRIDGE: &str = "dev/trainchat/app/NativeBridge";
const PLAYER: &str = "dev/trainchat/app/PlayerBridge";
/// Wi-Fi-мост (LocalOnlyHotspot, WifiNetworkSpecifier, привязка сокетов).
const WIFI: &str = "dev/trainchat/app/WifiBridge";
/// Мост автосканирования медиатеки (MediaStore, MEDIA-01).
const MEDIA: &str = "dev/trainchat/app/MediaStoreBridge";
/// B02: хост-представление виртуального дерева доступности.
pub(crate) const ACCESSIBILITY: &str = "dev/trainchat/app/AccessibilityBridge";

static JAVA_CLASSES: OnceLock<Mutex<HashMap<&'static str, GlobalRef>>> = OnceLock::new();

/// Keeps application classes resolved on Java's Activity thread. `FindClass`
/// on an attached Rust worker uses the bootstrap loader on Android and cannot
/// see classes from the app APK.
pub(crate) fn register_java_classes(
    env: &mut JNIEnv<'_>,
    bridge: JClass<'_>,
    player: JClass<'_>,
    wifi: JClass<'_>,
    media: JClass<'_>,
    accessibility: JClass<'_>,
) -> jni::errors::Result<()> {
    let classes = [
        (BRIDGE, env.new_global_ref(bridge)?),
        (PLAYER, env.new_global_ref(player)?),
        (WIFI, env.new_global_ref(wifi)?),
        (MEDIA, env.new_global_ref(media)?),
        (ACCESSIBILITY, env.new_global_ref(accessibility)?),
    ];
    let registry = JAVA_CLASSES.get_or_init(|| Mutex::new(HashMap::new()));
    let mut registry = registry.lock().unwrap_or_else(|poison| poison.into_inner());
    for (name, class) in classes {
        registry.insert(name, class);
    }
    Ok(())
}

pub(crate) fn java_class<'local>(
    env: &mut JNIEnv<'local>,
    name: &str,
) -> jni::errors::Result<JClass<'local>> {
    let global = JAVA_CLASSES.get().and_then(|registry| {
        registry
            .lock()
            .unwrap_or_else(|poison| poison.into_inner())
            .get(name)
            .cloned()
    });
    match global {
        Some(class) => Ok(JClass::from(env.new_local_ref(class.as_obj())?)),
        None => env.find_class(name),
    }
}

fn call_static_method<'local, 'obj_ref>(
    env: &mut JNIEnv<'local>,
    class: &str,
    name: &str,
    signature: &str,
    arguments: &[JValue<'local, 'obj_ref>],
) -> jni::errors::Result<JValueOwned<'local>> {
    let class = java_class(env, class)?;
    env.call_static_method(class, name, signature, arguments)
}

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
        f: impl FnOnce(&mut JNIEnv) -> std::result::Result<T, jni::errors::Error>,
    ) -> Option<T> {
        // attach_current_thread_permanently — no-op для уже подключённого
        // потока; при первом вызове подключает поток и автоматически
        // отцепляет его при завершении (без attach/detach на каждый вызов).
        let mut env = self.vm.attach_current_thread_permanently().ok()?;
        // На постоянно подключённом потоке JNI не освобождает локальные
        // ссылки автоматически. Каждый вызов получает собственный local frame,
        // иначе высокочастотный опрос плеера (несколько вызовов в секунду) переполнит
        // local reference table.
        //
        // Единая точка обработки исключений для всех call_*: после f(env)
        // проверяем pending-исключение, логируем его, очищаем и возвращаем
        // пустое значение. Иначе исключение останется на потоке и сломает
        // последующие вызовы, в том числе криптографические.
        env.with_local_frame(
            32,
            |env| -> std::result::Result<Option<T>, jni::errors::Error> {
                let result = f(env);
                if clear_pending_exception(env) {
                    return Ok(None);
                }
                Ok(result.ok())
            },
        )
        .ok()
        .flatten()
    }

    fn call_void(&self, class: &str, name: &str, sig: &str) {
        let _ = self.with_env(|env| {
            call_static_method(env, class, name, sig, &[])?;
            Ok(())
        });
    }

    fn call_bool(&self, class: &str, name: &str, sig: &str) -> bool {
        self.with_env(|env| {
            let value: JValueOwned = call_static_method(env, class, name, sig, &[])?;
            value.z()
        })
        .unwrap_or(false)
    }

    fn call_i64(&self, class: &str, name: &str, sig: &str) -> i64 {
        self.with_env(|env| {
            let value: JValueOwned = call_static_method(env, class, name, sig, &[])?;
            value.j()
        })
        .unwrap_or(0)
    }

    fn call_int_int(&self, class: &str, name: &str, sig: &str, value: i32) -> Option<i32> {
        self.with_env(|env| {
            let result: JValueOwned = call_static_method(
                env,
                class,
                name,
                sig,
                &[JValue::Int(value as jni::sys::jint)],
            )?;
            result.i()
        })
    }

    fn call_bool_str2(
        &self,
        class: &str,
        name: &str,
        sig: &str,
        first: &str,
        second: &str,
    ) -> bool {
        self.with_env(|env| {
            let a = env.new_string(first)?;
            let b = env.new_string(second)?;
            let result: JValueOwned = call_static_method(
                env,
                class,
                name,
                sig,
                &[JValue::Object(&a), JValue::Object(&b)],
            )?;
            result.z()
        })
        .unwrap_or(false)
    }

    fn call_string(&self, class: &str, name: &str, sig: &str) -> Option<String> {
        self.with_env(|env| {
            let value: JValueOwned = call_static_method(env, class, name, sig, &[])?;
            let object = value.l()?;
            let text = JString::from(object);
            let java_str = env.get_string(&text)?;
            Ok(String::from(java_str))
        })
    }

    fn call_void_str(&self, class: &str, name: &str, sig: &str, value: &str) {
        let _ = self.with_env(|env| {
            let arg = env.new_string(value)?;
            call_static_method(env, class, name, sig, &[JValue::Object(&arg)])?;
            Ok(())
        });
    }

    fn call_void_str2(&self, class: &str, name: &str, sig: &str, first: &str, second: &str) {
        let _ = self.with_env(|env| {
            let a = env.new_string(first)?;
            let b = env.new_string(second)?;
            call_static_method(
                env,
                class,
                name,
                sig,
                &[JValue::Object(&a), JValue::Object(&b)],
            )?;
            Ok(())
        });
    }

    fn call_void_str4(&self, class: &str, name: &str, sig: &str, values: [&str; 4]) {
        let _ = self.with_env(|env| {
            let a = env.new_string(values[0])?;
            let b = env.new_string(values[1])?;
            let c = env.new_string(values[2])?;
            let d = env.new_string(values[3])?;
            call_static_method(
                env,
                class,
                name,
                sig,
                &[
                    JValue::Object(&a),
                    JValue::Object(&b),
                    JValue::Object(&c),
                    JValue::Object(&d),
                ],
            )?;
            Ok(())
        });
    }

    fn call_void_bool(&self, class: &str, name: &str, sig: &str, value: bool) {
        let _ = self.with_env(|env| {
            call_static_method(env, class, name, sig, &[JValue::Bool(u8::from(value))])?;
            Ok(())
        });
    }

    fn call_void_long(&self, class: &str, name: &str, sig: &str, value: i64) {
        let _ = self.with_env(|env| {
            call_static_method(
                env,
                class,
                name,
                sig,
                &[JValue::Long(value as jni::sys::jlong)],
            )?;
            Ok(())
        });
    }

    fn call_void_float(&self, class: &str, name: &str, sig: &str, value: f32) {
        let _ = self.with_env(|env| {
            call_static_method(
                env,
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
            call_static_method(
                env,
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
            let value: JValueOwned = call_static_method(env, class, name, sig, &[])?;
            let object = value.l()?;
            let array = JByteArray::from(object);
            env.convert_byte_array(array)
        })
    }

    fn call_bytes_bytes(&self, class: &str, name: &str, sig: &str, data: &[u8]) -> Option<Vec<u8>> {
        self.with_env(|env| {
            let input = env.byte_array_from_slice(data)?;
            let value: JValueOwned =
                call_static_method(env, class, name, sig, &[JValue::Object(&input)])?;
            let object = value.l()?;
            let array = JByteArray::from(object);
            env.convert_byte_array(array)
        })
    }

    /// Сообщает пользователю и логкату о фатальной ошибке Keystore.
    ///
    /// Не добавляет новых Slint-callback'ов: использует существующий Java-мост
    /// (`NativeBridge.reportFatalKeyError`) и stderr/logcat. Возвращает текст,
    /// который затем попадает в `eprintln!` в `android_main`.
    fn report_fatal_key_error(&self, reason: &str) -> String {
        let detail = self
            .call_string(BRIDGE, "lastKeyError", "()Ljava/lang/String;")
            .filter(|text| !text.trim().is_empty())
            .unwrap_or_default();
        let message = if detail.is_empty() {
            reason.to_string()
        } else {
            format!("{reason}: {detail}")
        };
        self.call_void_str(
            BRIDGE,
            "reportFatalKeyError",
            "(Ljava/lang/String;)V",
            &message,
        );
        message
    }
}

/// Проверяет, очищает и логирует pending-исключение Java на текущем потоке.
///
/// Вызывается в `with_env` после каждого JNI-вызова и в JNI-колбэках из Java.
/// Исключение очищается без `exception_describe`: Android пишет его текст
/// и стек в logcat, где могут оказаться пользовательские пути/параметры.
/// Возвращает `true`, если исключение было найдено: результат вызова следует
/// считать недостоверным.
pub(crate) fn clear_pending_exception(env: &mut JNIEnv<'_>) -> bool {
    if jni_call_failed(env.exception_check()) {
        eprintln!("[TrainChat][JNI] Java-исключение после вызова; очищаем");
        if env.exception_clear().is_err() {
            eprintln!("[TrainChat][JNI] не удалось очистить Java-исключение");
        }
        true
    } else {
        false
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
    /// R09: поколение хоста, которому принадлежит текущий reservation AP;
    /// stop_hotspot_for чужого поколения не освобождает новую сеть.
    hotspot_owner: Mutex<Option<u64>>,
}

impl AndroidPlatform {
    /// # Safety
    /// `vm_ptr` — указатель на JavaVM из `AndroidApp::vm_as_ptr()`.
    ///
    /// Возвращает `Err` с причиной, если Keystore недоступен/инвалидирован:
    /// приложение обязано отказаться запускаться (fail closed), а не писать
    /// приватный ключ или at-rest ключ открытым файлом.
    pub unsafe fn new(
        vm_ptr: *mut c_void,
        data_dir: PathBuf,
    ) -> std::result::Result<Arc<Self>, String> {
        let jni = unsafe { AndroidJni::new(vm_ptr) }
            .ok_or_else(|| "не удалось подключиться к JavaVM".to_string())?;
        // Используем ту же очередь, что и JNI-колбэки: события, пришедшие до
        // создания платформы, остаются в ней и будут обработаны в UI-тике.
        let events = android_events().clone();
        std::fs::create_dir_all(&data_dir).map_err(|error| {
            jni.report_fatal_key_error(&format!("не удалось создать data_dir: {error}"))
        })?;

        let device_id = std::fs::read_to_string(data_dir.join("device_id.txt"))
            .ok()
            .map(|value| value.trim().to_string())
            .filter(|value| !value.is_empty())
            .unwrap_or_else(|| {
                let id = random_hex(8);
                let _ = std::fs::write(data_dir.join("device_id.txt"), &id);
                id
            });

        // FAIL CLOSED: раньше здесь был fallback на `identity.key` — открытый
        // файл с приватным ключом ECDSA. На Android его нет: если Keystore не
        // отдаёт публичный ключ, приложение не запускается.
        let identity: Arc<dyn DeviceSigner> =
            Arc::new(KeystoreSigner::new(jni.clone()).ok_or_else(|| {
                jni.report_fatal_key_error(
                    "Android Keystore недоступен: ключ подписи не может быть создан или прочитан",
                )
            })?);

        // FAIL CLOSED: at-rest ключ никогда не пишется в открытый `attachments.key`.
        // `load_wrapped_key` либо возвращает ключ из Keystore-обёртки, либо
        // мигрирует унаследованный открытый ключ в Keystore, либо отказывает.
        let attachment_key = load_wrapped_key(&jni, &data_dir).ok_or_else(|| {
            jni.report_fatal_key_error(
                "Android Keystore недоступен: ключ шифрования вложений не может быть развёрнут",
            )
        })?;

        let device_name = jni
            .call_string(BRIDGE, "deviceName", "()Ljava/lang/String;")
            .filter(|name| !name.trim().is_empty())
            .unwrap_or_else(|| "Android".into());

        Ok(Arc::new(Self {
            jni,
            data_dir,
            device_name,
            device_id,
            identity,
            attachment_key,
            events,
            hotspot_owner: Mutex::new(None),
        }))
    }
}

/// Возвращает at-rest ключ вложений **только** из Keystore-обёртки.
///
/// Fail closed: если `unwrapSecret` не смог развернуть ключ (Keystore
/// недоступен или ключ инвалидирован), возвращается `None` — открытый файл
/// `attachments.key` при этом не читается и не создаётся. Единственное
/// исключение — одноразовая миграция унаследованного открытого ключа в
/// Keystore, и только если `wrapSecret` действительно удался: после этого
/// открытая копия удаляется.
fn load_wrapped_key(jni: &AndroidJni, data_dir: &std::path::Path) -> Option<[u8; 32]> {
    let wrapped_path = data_dir.join("attachments.key.wrapped");
    let plain_path = data_dir.join("attachments.key");

    if let Ok(wrapped) = std::fs::read(&wrapped_path) {
        let key = unwrap_key(jni, &wrapped)?;
        // Миграция могла прерваться между записью wrapped-файла и удалением
        // открытой копии. Убираем её и здесь, при успешном разворачивании,
        // чтобы открытый ключ не остался на диске навсегда.
        remove_plaintext_key(&plain_path);
        return Some(key);
    }
    // Ошибка чтения, отличная от «файла нет» (например, EACCES), не должна
    // приводить к генерации нового ключа: иначе старые вложения станут
    // нечитаемыми и данные будут потеряны.
    if !matches!(
        std::fs::metadata(&wrapped_path),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound
    ) {
        return None;
    }

    // wrapped-файла нет. Если унаследованного ключа нет, генерируем новый и
    // сразу оборачиваем в Keystore. Если есть — переносим его в Keystore и
    // удаляем открытую копию.
    //
    // Сначала убеждаемся, что Keystore-ключ хранения реально доступен: только
    // после этого допустимо даже читать открытый файл с ключом. При отказе
    // Keystore не читаем и не пишем открытые ключи (fail closed).
    if !jni.call_bool(BRIDGE, "storageKeyAvailable", "()Z") {
        return None;
    }

    let inherited = match std::fs::read(&plain_path) {
        Ok(bytes) if bytes.len() == 32 => Some(bytes),
        Ok(_) => return None, // повреждённый файл: молча генерировать новый нельзя
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
        Err(_) => return None,
    };

    let mut key = [0u8; 32];
    match &inherited {
        Some(bytes) => key.copy_from_slice(bytes),
        None => OsRng.fill_bytes(&mut key),
    }

    let wrapped = jni.call_bytes_bytes(BRIDGE, "wrapSecret", "([B)[B", &key)?;
    if wrapped.is_empty() {
        return None;
    }
    write_key_file_atomic(&wrapped_path, &wrapped)?;

    if inherited.is_some() {
        // Открытая копия больше не нужна и является утечкой ключа.
        remove_plaintext_key(&plain_path);
    }
    Some(key)
}

/// Best-effort удаление унаследованного открытого ключа. Отсутствие файла —
/// норма (ключ уже переносили), остальные ошибки только логируем: блокировать
/// запуск из-за неудачи chmod/remove было бы избыточно, но ключ при этом
/// остаётся на диске — это зафиксировано как остаточный риск.
fn remove_plaintext_key(path: &std::path::Path) {
    if let Err(error) = std::fs::remove_file(path)
        && error.kind() != std::io::ErrorKind::NotFound
    {
        eprintln!("[TrainChat][Keystore] не удалось удалить старую копию ключа");
    }
}

fn unwrap_key(jni: &AndroidJni, wrapped: &[u8]) -> Option<[u8; 32]> {
    let raw = jni.call_bytes_bytes(BRIDGE, "unwrapSecret", "([B)[B", wrapped)?;
    if raw.len() != 32 {
        return None;
    }
    let mut key = [0u8; 32];
    key.copy_from_slice(&raw);
    Some(key)
}

/// Атомарная запись обёртки: temp-файл + rename. Обрыв записи не оставит
/// усечённый `attachments.key.wrapped`, который было бы невозможно развернуть.
fn write_key_file_atomic(path: &std::path::Path, bytes: &[u8]) -> Option<()> {
    let temp = path.with_extension("wrapped.tmp");
    std::fs::write(&temp, bytes).ok()?;
    std::fs::rename(&temp, path).ok()?;
    Some(())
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

    fn start_hotspot(&self) -> std::result::Result<WifiCredentials, String> {
        if !self.jni.call_bool(WIFI, "startHotspot", "()Z") {
            let detail = self
                .jni
                .call_string(WIFI, "lastHotspotError", "()Ljava/lang/String;")
                .filter(|text| !text.trim().is_empty())
                .unwrap_or_else(|| "не удалось запустить точку доступа Wi-Fi".into());
            return Err(detail);
        }
        let ssid = self
            .jni
            .call_string(WIFI, "hotspotSsid", "()Ljava/lang/String;")
            // R02: пробелы в исходном имени сети — часть SSID, не обрезаем.
            .filter(|value| !value.trim().is_empty())
            .ok_or_else(|| "точка доступа не сообщила SSID".to_string())?;
        let passphrase = self
            .jni
            .call_string(WIFI, "hotspotPassphrase", "()Ljava/lang/String;")
            .filter(|value| !value.trim().is_empty())
            .ok_or_else(|| "точка доступа не сообщила пароль".to_string())?;
        Ok(WifiCredentials { ssid, passphrase })
    }

    fn stop_hotspot(&self) {
        self.jni.call_void(WIFI, "stopHotspot", "()V");
    }

    fn start_hotspot_for(&self, generation: u64) -> std::result::Result<WifiCredentials, String> {
        let result = self.start_hotspot();
        if result.is_ok() {
            *self
                .hotspot_owner
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(generation);
        }
        result
    }

    fn stop_hotspot_for(&self, generation: u64) {
        let mut owner = self
            .hotspot_owner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        // Освобождаем reservation только если он принадлежит этому запуску.
        if *owner == Some(generation) {
            self.stop_hotspot();
            *owner = None;
        }
    }

    fn connect_wifi(&self, ssid: &str, passphrase: &str) -> std::result::Result<(), String> {
        if self.jni.call_bool_str2(
            WIFI,
            "connectToWifi",
            "(Ljava/lang/String;Ljava/lang/String;)Z",
            ssid,
            passphrase,
        ) {
            return Ok(());
        }
        let detail = self
            .jni
            .call_string(WIFI, "lastWifiError", "()Ljava/lang/String;")
            .filter(|text| !text.trim().is_empty())
            .unwrap_or_else(|| "не удалось подключиться к Wi-Fi сети хоста".into());
        Err(detail)
    }

    fn disconnect_wifi(&self) {
        self.jni.call_void(WIFI, "disconnectWifi", "()V");
    }

    fn bind_socket_to_wifi(&self, fd: i32) -> BindOutcome {
        // R13.2: WifiBridge.bindSocket больше не смешивает «сеть не выбрана»
        // и «привязано» в boolean. Ошибка JNI/неизвестный код — Failed, а не
        // разрешение молча идти маршрутом по умолчанию.
        match self.jni.call_int_int(WIFI, "bindSocket", "(I)I", fd) {
            Some(0) => BindOutcome::NotRequired,
            Some(1) => BindOutcome::Bound,
            _ => BindOutcome::Failed,
        }
    }

    fn local_addresses(&self) -> Vec<LocalIfaceAddress> {
        self.jni
            .call_string(WIFI, "localAddressEntries", "()Ljava/lang/String;")
            .map(|text| parse_local_addresses(&text))
            .unwrap_or_default()
    }

    fn discovery_target(&self, port: u16) -> std::net::SocketAddr {
        // На Android адресная рассылка 255.255.255.255 через сеть из
        // WifiNetworkSpecifier может не попасть в подсеть точки доступа:
        // используем directed broadcast интерфейса гостя (wlan*, выдан
        // точкой доступа хоста). Нет интерфейса — общий broadcast.
        // R04: общий помощник вызывается напрямую, без виртуального
        // самовызова `<Self as Platform>::discovery_target`.
        let entries = self.local_addresses();
        super::discovery_target_for(&entries, port)
    }

    fn host_bind_address(&self) -> Option<String> {
        let entries = self.local_addresses();
        let hotspot = self.jni.call_bool(WIFI, "hotspotActive", "()Z");
        if let Some(entry) = select_room_interface(&entries, hotspot) {
            return Some(entry.address.to_string());
        }
        // Запасной вариант — прежний выбор Wi-Fi/Ethernet через ConnectivityManager
        // и эвристику UDP-маршрута; если адрес не найден, движок привяжет 0.0.0.0.
        self.local_address()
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

    fn notify_message(&self, room_id: &str, action_id: &str, sender: &str, text: &str) {
        // R07: room_id + action_id уходят в Intent быстрого ответа и
        // возвращаются в PlatformEvent::NotificationReply без изменений.
        self.jni.call_void_str4(
            BRIDGE,
            "notifyMessage",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
            [sender, text, room_id, action_id],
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

    fn scan_media_store(&self) -> std::result::Result<MediaScanResult, MediaScanFailure> {
        // Блокирующий запрос к ContentResolver — вызывающий обязан быть
        // фоновым потоком (см. start_media_scan в lib.rs). При отсутствии
        // разрешения Java-мост сам запрашивает его через Activity и
        // возвращает заголовок `none` → AccessDenied.
        let text = self
            .jni
            .call_string(MEDIA, "scanVideos", "()Ljava/lang/String;")
            .ok_or_else(|| {
                MediaScanFailure::Failed("MediaStoreBridge.scanVideos недоступен".into())
            })?;
        parse_media_scan(&text)
    }

    fn push_event(&self, event: PlatformEvent) {
        self.events.push(event);
    }

    fn copy_text(&self, text: &str) {
        self.jni
            .call_void_str(BRIDGE, "copyText", "(Ljava/lang/String;)V", text);
    }

    fn copy_sensitive_text(&self, text: &str) {
        self.jni
            .call_void_str(BRIDGE, "copySensitiveText", "(Ljava/lang/String;)V", text);
    }

    fn share_text(&self, title: &str, text: &str) -> bool {
        // PLAT-04: NativeBridge.shareText открывает ACTION_SEND chooser.
        self.jni.call_void_str2(
            BRIDGE,
            "shareText",
            "(Ljava/lang/String;Ljava/lang/String;)V",
            title,
            text,
        );
        true
    }

    fn open_url(&self, url: &str) -> bool {
        // PLAT-05: NativeBridge.openUrl открывает страницу релиза (ACTION_VIEW).
        self.jni
            .call_void_str(BRIDGE, "openUrl", "(Ljava/lang/String;)V", url);
        true
    }

    fn fetch_latest_release(&self) -> std::result::Result<String, String> {
        // PLAT-05: HTTPS делает Java-мост (HttpsURLConnection, TLS платформы);
        // std::net без TLS к api.github.com подключиться не сможет.
        self.jni
            .call_string(BRIDGE, "fetchLatestRelease", "()Ljava/lang/String;")
            .filter(|raw| !raw.is_empty())
            .ok_or_else(|| "пустой ответ проверки обновлений".to_string())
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

    fn player_set_fullscreen(&self, on: bool) {
        self.jni.call_void_bool(PLAYER, "setFullscreen", "(Z)V", on);
    }
}

/// JNI-колбэк медиа-команд из Java (`PlayerBridge.nativeMediaCommand`):
/// шторка/экран блокировки (MEDIA-04) и жесты по `PlayerView` (MEDIA-06).
/// Команда только кладётся в очередь событий — исполняет её `AppController`
/// тем же путём синхронизации, что и кнопки UI.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_PlayerBridge_nativeMediaCommand<'local>(
    mut env: JNIEnv<'local>,
    _class: jni::objects::JClass<'local>,
    command: jni::sys::jint,
    value: jni::sys::jlong,
) {
    if let Some(command) = super::media_command_from_jni(command, value) {
        push_android_event(PlatformEvent::MediaCommand(command));
    }
    clear_pending_exception(&mut env);
}
