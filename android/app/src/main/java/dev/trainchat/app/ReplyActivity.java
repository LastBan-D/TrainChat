package dev.trainchat.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Неэкспортированная точка приёма быстрого ответа из уведомления.
 *
 * Её может запустить только PendingIntent нашего уведомления, поэтому
 * стороннее приложение не сможет подделать RemoteInput и отправить сообщение
 * в активную комнату. После передачи текста в Rust открываем обычный UI.
 */
public class ReplyActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        NativeBridge.handleReplyIntent(getIntent());
        Intent open = new Intent(this, TrainChatActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(open);
        finish();
    }
}
