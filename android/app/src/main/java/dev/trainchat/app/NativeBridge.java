package dev.trainchat.app;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.view.WindowManager;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.math.BigInteger;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Тонкая Java-обёртка над Android API, которые нельзя вызвать из Rust напрямую:
 * Keystore, уведомления, foreground service, выбор файлов, камера, буфер обмена.
 * Вся логика приложения — в Rust (trainchat-app).
 */
public final class NativeBridge {
    public static final int NOTIFICATION_CHAT_ID = 1001;
    public static final int NOTIFICATION_SERVICE_ID = 1002;
    public static final String CHAT_CHANNEL_ID = "trainchat_chat";
    public static final String SERVICE_CHANNEL_ID = "trainchat_service";
    public static final String ACTION_OPEN_CHAT = "dev.trainchat.app.OPEN_CHAT";
    public static final String REPLY_KEY = "reply_text";

    static final int REQ_QR = 3001;
    static final int REQ_IMAGE = 3002;
    static final int REQ_VIDEO = 3003;

    private static final String IDENTITY_ALIAS = "trainchat_identity_v1";
    private static final String STORAGE_ALIAS = "trainchat_storage_v1";
    private static final Object KEY_LOCK = new Object();

    private static WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private NativeBridge() {}

    public static void init(Activity activity) {
        activityRef = new WeakReference<>(activity);
        createNotificationChannels(activity);
        if (Build.VERSION.SDK_INT >= 33
                && activity.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(
                    new String[] {"android.permission.POST_NOTIFICATIONS"}, 2001);
        }
    }

    static Activity activity() {
        return activityRef.get();
    }

    static void onForegroundChanged(boolean foreground) {
        nativeOnForeground(foreground);
    }

    static void handleIntent(Intent intent) {
        if (intent != null && ACTION_OPEN_CHAT.equals(intent.getAction())) {
            intent.setAction(null);
            nativeOnOpenChat();
        }
    }

    static void onActivityResult(int requestCode, int resultCode, Intent data) {
        Activity activity = activity();
        if (activity == null || resultCode != Activity.RESULT_OK || data == null) {
            return;
        }
        if (requestCode == REQ_QR) {
            String code = data.getStringExtra(QrScanActivity.EXTRA_CODE);
            if (code != null && !code.isEmpty()) {
                nativeOnQrScanned(code);
            }
        } else if (requestCode == REQ_IMAGE) {
            Uri uri = data.getData();
            if (uri == null) return;
            try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
                if (input == null) return;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[16 * 1024];
                int read;
                int total = 0;
                while ((read = input.read(buffer)) > 0) {
                    total += read;
                    if (total > 25 * 1024 * 1024) {
                        toast(activity, "Файл изображения слишком большой");
                        return;
                    }
                    out.write(buffer, 0, read);
                }
                nativeOnImagePicked(out.toByteArray());
            } catch (Exception error) {
                toast(activity, "Не удалось открыть изображение: " + error.getMessage());
            }
        } else if (requestCode == REQ_VIDEO) {
            Uri uri = data.getData();
            if (uri == null) return;
            try {
                activity.getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
            }
            String name = "video";
            long size = -1;
            try (Cursor cursor = activity.getContentResolver()
                    .query(uri, new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                            null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        name = cursor.getString(nameIndex);
                    }
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex);
                    }
                }
            } catch (Exception ignored) {
            }
            long durationMs = -1;
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(activity, uri);
                String duration = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (duration != null) {
                    durationMs = Long.parseLong(duration);
                }
            } catch (Exception ignored) {
            } finally {
                try {
                    retriever.release();
                } catch (Exception ignored) {
                }
            }
            nativeOnVideoPicked(name, uri.toString(), size, durationMs);
        }
    }

    static void toast(Activity activity, String text) {
        MAIN.post(() -> Toast.makeText(activity, text, Toast.LENGTH_SHORT).show());
    }

    // ── Вызывается из Rust через JNI ────────────────────────────────────

    public static String deviceName() {
        String model = Build.MODEL;
        if (model == null || model.trim().isEmpty()) {
            return "Android";
        }
        return model.trim();
    }

    public static synchronized byte[] publicKey() {
        try {
            KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            if (!keyStore.containsAlias(IDENTITY_ALIAS)) {
                KeyPairGenerator generator = KeyPairGenerator.getInstance(
                        KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
                KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                        IDENTITY_ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build();
                generator.initialize(spec);
                generator.generateKeyPair();
            }
            java.security.cert.Certificate certificate = keyStore.getCertificate(IDENTITY_ALIAS);
            if (certificate == null) return null;
            PublicKey publicKey = certificate.getPublicKey();
            if (!(publicKey instanceof ECPublicKey)) return null;
            ECPoint point = ((ECPublicKey) publicKey).getW();
            byte[] encoded = new byte[65];
            encoded[0] = 0x04;
            writeFixed(point.getAffineX(), encoded, 1, 32);
            writeFixed(point.getAffineY(), encoded, 33, 32);
            return encoded;
        } catch (Exception error) {
            return null;
        }
    }

    public static synchronized byte[] sign(byte[] data) {
        try {
            KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            PrivateKey key = (PrivateKey) keyStore.getKey(IDENTITY_ALIAS, null);
            if (key == null) return null;
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initSign(key);
            signature.update(data);
            return signature.sign();
        } catch (Exception error) {
            return null;
        }
    }

    public static synchronized byte[] wrapSecret(byte[] raw) {
        try {
            SecretKey key = getOrCreateStorageKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            byte[] ciphertext = cipher.doFinal(raw);
            byte[] out = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ciphertext, 0, out, iv.length, ciphertext.length);
            return out;
        } catch (Exception error) {
            return null;
        }
    }

    public static synchronized byte[] unwrapSecret(byte[] wrapped) {
        try {
            if (wrapped == null || wrapped.length < 12 + 16) return null;
            SecretKey key = getOrCreateStorageKeyIfExists();
            if (key == null) return null;
            byte[] iv = new byte[12];
            System.arraycopy(wrapped, 0, iv, 0, 12);
            byte[] ciphertext = new byte[wrapped.length - 12];
            System.arraycopy(wrapped, 12, ciphertext, 0, ciphertext.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            return cipher.doFinal(ciphertext);
        } catch (Exception error) {
            return null;
        }
    }

    public static void setKeepScreenOn(boolean on) {
        Activity activity = activity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            if (on) {
                activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        });
    }

    public static void startQrScanner() {
        Activity activity = activity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(activity, QrScanActivity.class);
            activity.startActivityForResult(intent, REQ_QR);
        });
    }

    public static void pickImage() {
        Activity activity = activity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("image/*");
            activity.startActivityForResult(intent, REQ_IMAGE);
        });
    }

    public static void pickVideo() {
        Activity activity = activity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("video/*");
            activity.startActivityForResult(intent, REQ_VIDEO);
        });
    }

    public static void copyText(String text) {
        Activity activity = activity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            ClipboardManager manager = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager != null) {
                manager.setPrimaryClip(ClipData.newPlainText("TrainChat", text));
            }
        });
    }

    public static void finishActivity() {
        Activity activity = activity();
        if (activity == null) return;
        activity.runOnUiThread(activity::finish);
    }

    public static void startForegroundService(String title, String text) {
        Activity activity = activity();
        if (activity == null) return;
        Context context = activity.getApplicationContext();
        Intent intent = new Intent(context, TrainChatService.class);
        intent.setAction(TrainChatService.ACTION_START);
        intent.putExtra(TrainChatService.EXTRA_TITLE, title);
        intent.putExtra(TrainChatService.EXTRA_TEXT, text);
        context.startForegroundService(intent);
    }

    public static void stopForegroundService() {
        Activity activity = activity();
        if (activity == null) return;
        Context context = activity.getApplicationContext();
        context.stopService(new Intent(context, TrainChatService.class));
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(NOTIFICATION_SERVICE_ID);
        }
    }

    public static void notifyMessage(String sender, String text) {
        Activity activity = activity();
        if (activity == null) return;
        final Context context = activity.getApplicationContext();
        if (Build.VERSION.SDK_INT >= 33
                && activity.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return;
        }
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;

        Intent openIntent = new Intent(context, TrainChatActivity.class);
        openIntent.setAction(ACTION_OPEN_CHAT);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                context, 10, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent replyIntent = new Intent(context, ReplyReceiver.class);
        replyIntent.setAction("dev.trainchat.app.REPLY");
        PendingIntent replyPending = PendingIntent.getBroadcast(
                context, 11, replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
        RemoteInput remoteInput = new RemoteInput.Builder(REPLY_KEY)
                .setLabel("Ответить")
                .build();
        Notification.Action replyAction = new Notification.Action.Builder(
                android.R.drawable.ic_menu_send, "Ответить", replyPending)
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(true)
                .build();

        Notification.Builder builder = new Notification.Builder(context, CHAT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(sender)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .addAction(replyAction);
        manager.notify(NOTIFICATION_CHAT_ID, builder.build());
    }

    static Notification buildServiceNotification(Context context, String title, String text) {
        Intent openIntent = new Intent(context, TrainChatActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                context, 12, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(context, SERVICE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_send)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .build();
    }

    static void createNotificationChannels(Context context) {
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel chat = new NotificationChannel(
                CHAT_CHANNEL_ID, "Сообщения чата", NotificationManager.IMPORTANCE_HIGH);
        chat.setDescription("Новые сообщения TrainChat");
        NotificationChannel service = new NotificationChannel(
                SERVICE_CHANNEL_ID, "Активная комната", NotificationManager.IMPORTANCE_LOW);
        service.setDescription("Поддержка соединения, пока открыта комната");
        manager.createNotificationChannel(chat);
        manager.createNotificationChannel(service);
    }

    private static SecretKey getOrCreateStorageKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (!keyStore.containsAlias(STORAGE_ALIAS)) {
            KeyGenerator generator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    STORAGE_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build();
            generator.init(spec);
            generator.generateKey();
        }
        return (SecretKey) keyStore.getKey(STORAGE_ALIAS, null);
    }

    private static SecretKey getOrCreateStorageKeyIfExists() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (!keyStore.containsAlias(STORAGE_ALIAS)) return null;
        return (SecretKey) keyStore.getKey(STORAGE_ALIAS, null);
    }

    private static void writeFixed(BigInteger value, byte[] out, int offset, int length) {
        byte[] raw = value.toByteArray();
        int copy = Math.min(raw.length, length);
        int rawOffset = raw.length - copy;
        int outOffset = offset + length - copy;
        for (int i = 0; i < copy; i++) {
            out[outOffset + i] = raw[rawOffset + i];
        }
    }

    // ── Native (Rust) ───────────────────────────────────────────────────

    public static native void nativeOnQrScanned(String code);
    public static native void nativeOnImagePicked(byte[] data);
    public static native void nativeOnVideoPicked(
            String name, String uri, long size, long durationMs);
    public static native void nativeOnNotificationReply(String text);
    public static native void nativeOnOpenChat();
    public static native void nativeOnForeground(boolean foreground);
    public static native boolean nativeOnBackPressed();
}
