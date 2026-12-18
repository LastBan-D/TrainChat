//! Точка входа Android: `android_main` и JNI-колбэки из Java-оболочки.

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jlong};

use crate::platform::android::{
    AndroidPlatform, clear_pending_exception, push_android_event, register_java_classes,
};
use crate::platform::{PickedVideo, PlatformEvent};

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_NativeBridge_nativeInitClasses<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    bridge: JClass<'local>,
    player: JClass<'local>,
    wifi: JClass<'local>,
    media: JClass<'local>,
    accessibility: JClass<'local>,
) {
    let result = register_java_classes(&mut env, bridge, player, wifi, media, accessibility);
    if result.is_err() {
        clear_pending_exception(&mut env);
        eprintln!("[TrainChat][JNI] не удалось зарегистрировать классы Android-моста");
    }
}

#[unsafe(no_mangle)]
pub fn android_main(app: slint::android::AndroidApp) {
    let data_dir = app
        .internal_data_path()
        .unwrap_or_else(|| std::path::PathBuf::from("."));
    let vm_ptr = app.vm_as_ptr();

    crate::android_a11y::set_vm(vm_ptr);
    if let Err(_error) = slint::android::init(app) {
        eprintln!("TrainChat: ошибка инициализации Slint");
        return;
    }
    let platform = match unsafe { AndroidPlatform::new(vm_ptr, data_dir) } {
        Ok(platform) => platform,
        Err(_reason) => {
            // Fail closed: без Keystore мы сознательно не запускаем UI и не
            // создаём файлы с ключами. Причина уже показана пользователю через
            // Java-мост (Toast + Log.e) и продублирована в logcat здесь.
            eprintln!("TrainChat: Android-платформа не инициализирована");
            return;
        }
    };
    if let Err(_error) = crate::run_with_platform(platform) {
        eprintln!("TrainChat: ошибка запуска приложения");
    }
}

fn java_string(env: &mut JNIEnv, value: &JString) -> Option<String> {
    env.get_string(value).ok().map(String::from)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_NativeBridge_nativeOnQrScanned<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    code: JString<'local>,
) {
    if let Some(code) = java_string(&mut env, &code) {
        push_android_event(PlatformEvent::QrScanned(code));
    }
    clear_pending_exception(&mut env);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_NativeBridge_nativeOnImagePicked<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    data: JByteArray<'local>,
) {
    if let Ok(bytes) = env.convert_byte_array(data) {
        push_android_event(PlatformEvent::ImagePicked(bytes));
    }
    clear_pending_exception(&mut env);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_NativeBridge_nativeOnVideoPicked<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    name: JString<'local>,
    uri: JString<'local>,
    size: jlong,
    duration_ms: jlong,
) {
    let (Some(name), Some(uri)) = (java_string(&mut env, &name), java_string(&mut env, &uri))
    else {
        // Не возвращаемся с pending-исключением: оно улетело бы в Java и
        // вызвало бы uncaught exception на главном потоке (вызов через MAIN.post).
        clear_pending_exception(&mut env);
        return;
    };
    push_android_event(PlatformEvent::VideoPicked(PickedVideo {
        name,
        path: uri,
        size_bytes: (size >= 0).then_some(size),
        duration_ms: (duration_ms > 0).then_some(duration_ms),
    }));
    clear_pending_exception(&mut env);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_NativeBridge_nativeOnNotificationReply<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    text: JString<'local>,
    room_id: JString<'local>,
    action_id: JString<'local>,
) {
    if let Some(text) = java_string(&mut env, &text) {
        // R07: привязка к комнате/действию идёт по цепочке без изменений;
        // пустые значения (старый Intent без extras) отклоняет контроллер.
        let room_id = java_string(&mut env, &room_id).unwrap_or_default();
        let action_id = java_string(&mut env, &action_id).unwrap_or_default();
        push_android_event(PlatformEvent::NotificationReply {
            text,
            room_id,
            action_id,
        });
    }
    clear_pending_exception(&mut env);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_NativeBridge_nativeOnOpenChat<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    push_android_event(PlatformEvent::OpenChat);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_NativeBridge_nativeOnForeground<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    foreground: jni::sys::jboolean,
) {
    push_android_event(PlatformEvent::Foreground(foreground == JNI_TRUE));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_NativeBridge_nativeOnBackPressed<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jboolean {
    push_android_event(PlatformEvent::BackPressed);
    JNI_TRUE
}

/// B02: последний JSON-снимок дерева доступности для Java-провайдера.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_AccessibilityBridge_nativeSnapshot<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jstring {
    let snapshot = crate::android_a11y::snapshot_json();
    match env.new_string(snapshot) {
        Ok(value) => value.into_raw(),
        Err(_) => {
            clear_pending_exception(&mut env);
            std::ptr::null_mut()
        }
    }
}

/// B02: действие доступности над виртуальным узлом (выполняется в очереди
/// событий Slint). Возвращает `true`, если действие известно и принято.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_AccessibilityBridge_nativeAction<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    virtual_view_id: jni::sys::jint,
    action: JString<'local>,
    argument: JString<'local>,
) -> jni::sys::jboolean {
    let Some(action) = java_string(&mut env, &action) else {
        clear_pending_exception(&mut env);
        return JNI_FALSE;
    };
    let argument = java_string(&mut env, &argument).unwrap_or_default();
    clear_pending_exception(&mut env);
    if crate::android_a11y::perform_action(virtual_view_id, &action, &argument) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[cfg(debug_assertions)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_DebugStateBridge_readState<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jstring {
    let json = crate::debug_state::snapshot();
    match env.new_string(json) {
        Ok(value) => value.into_raw(),
        Err(_) => {
            clear_pending_exception(&mut env);
            std::ptr::null_mut()
        }
    }
}

#[allow(dead_code)]
fn _keep(_: jni::sys::jboolean) -> jni::sys::jboolean {
    JNI_FALSE
}
