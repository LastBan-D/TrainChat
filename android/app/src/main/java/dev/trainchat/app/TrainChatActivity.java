package dev.trainchat.app;

import android.app.NativeActivity;
import android.content.Intent;
import android.os.Bundle;

import java.lang.ref.WeakReference;

/**
 * Activity приложения: обычный android.app.NativeActivity, дополненный
 * обработкой результатов диалогов и жизненного цикла. Slint рисует интерфейс
 * из Rust-библиотеки libtrainchat_app.so (точка входа android_main).
 */
public class TrainChatActivity extends NativeActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        NativeBridge.init(this);
        super.onCreate(savedInstanceState);
        NativeBridge.handleIntent(getIntent());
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
