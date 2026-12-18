package dev.trainchat.app;

import android.annotation.SuppressLint;
import android.app.NativeActivity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * Activity приложения: обычный android.app.NativeActivity, дополненный
 * обработкой результатов диалогов и жизненного цикла. Slint рисует интерфейс
 * из Rust-библиотеки libtrainchat_app.so (точка входа android_main).
 */
@SuppressLint("GestureBackNavigation")
public class TrainChatActivity extends NativeActivity {
    private OnBackInvokedCallback backCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        NativeBridge.init(this);
        super.onCreate(savedInstanceState);
        AccessibilityBridge.install(this);
        // С targetSdk 36 системный жест «Назад» на Android 16+ не вызывает
        // onBackPressed: регистрируем современный callback. Для старых API
        // остаётся переопределённый onBackPressed ниже.
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = () -> NativeBridge.nativeOnBackPressed();
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        NativeBridge.handleIntent(getIntent());
    }

    @Override
    protected void onDestroy() {
        AccessibilityBridge.uninstall(this);
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallback = null;
        }
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        NativeBridge.handleIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        NativeBridge.onForegroundChanged(true);
    }

    @Override
    protected void onStop() {
        super.onStop();
        NativeBridge.clearSensitiveClipboardNow();
        NativeBridge.onForegroundChanged(false);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        NativeBridge.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        NativeBridge.nativeOnBackPressed();
    }
}
