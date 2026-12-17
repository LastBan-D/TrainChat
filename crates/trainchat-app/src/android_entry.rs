//! Точка входа Android: `android_main` и JNI-колбэки из Java-оболочки.

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use crate::platform::android::{push_android_event, AndroidPlatform};
use crate::platform::{PickedVideo, PlatformEvent};

#[unsafe(no_mangle)]
pub fn android_main(app: slint::android::AndroidApp) {
    let data_dir = app
        .internal_data_path()
        .unwrap_or_else(|| std::path::PathBuf::from("."));
    let vm_ptr = app.vm_as_ptr();

    if let Err(error) = slint::android::init(app) {
        eprintln!("TrainChat: ошибка инициализации Slint: {error}");
        return;
    }
    let Some(platform) = (unsafe { AndroidPlatform::new(vm_ptr, data_dir) }) else {
        eprintln!("TrainChat: не удалось инициализировать Android-платформу");
        return;
    };
    if let Err(error) = crate::run_with_platform(platform) {
        eprintln!("TrainChat: ошибка запуска: {error}");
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
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_NativeBridge_nativeOnImagePicked<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    data: JByteArray<'local>,
) {
    if let Ok(bytes) = env.convert_byte_array(data) {
        push_android_event(PlatformEvent::ImagePicked(bytes));
    }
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
    let (Some(name), Some(uri)) = (
        java_string(&mut env, &name),
        java_string(&mut env, &uri),
    ) else {
        return;
    };
    push_android_event(PlatformEvent::VideoPicked(PickedVideo {
        name,
        path: uri,
        size_bytes: (size >= 0).then_some(size),
        duration_ms: (duration_ms > 0).then_some(duration_ms),
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_trainchat_app_NativeBridge_nativeOnNotificationReply<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    text: JString<'local>,
) {
    if let Some(text) = java_string(&mut env, &text) {
        push_android_event(PlatformEvent::NotificationReply(text));
    }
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

#[allow(dead_code)]
fn _keep(_: jni::sys::jboolean) -> jni::sys::jboolean {
    JNI_FALSE
}
