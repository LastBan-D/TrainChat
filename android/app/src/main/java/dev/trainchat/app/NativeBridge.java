package dev.trainchat.app;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.app.RemoteInput;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.provider.OpenableColumns;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;
import android.view.WindowManager;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Deque;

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
    // R07: привязка быстрого ответа к исходной комнате и действию уведомления.
    public static final String REPLY_EXTRA_ROOM_ID = "dev.trainchat.app.REPLY_ROOM_ID";
    public static final String REPLY_EXTRA_ACTION_ID = "dev.trainchat.app.REPLY_ACTION_ID";

    static final int REQ_QR = 3001;
    static final int REQ_IMAGE = 3002;
    static final int REQ_VIDEO = 3003;

    private static final String IDENTITY_ALIAS = "trainchat_identity_v1";
    private static final String STORAGE_ALIAS = "trainchat_storage_v1";
    private static final String KEY_TAG = "TrainChatKeystore";
    private static final Object KEY_LOCK = new Object();

    /** Последняя ошибка Keystore: передаётся в Rust для диагностики (fail closed). */
    private static volatile String lastKeyError;

    private static void rememberKeyError(String operation, Throwable error) {
        String message = operation + ":" + error.getClass().getSimpleName();
        lastKeyError = message;
        Log.e(KEY_TAG, message);
    }

    /** Вызывается из Rust: возвращает пустую строку, если ошибок не было. */
    public static String lastKeyError() {
        String error = lastKeyError;
        return error == null ? "" : error;
    }

    /** Вызывается из Rust при фатальной ошибке ключей: лог + видимый пользователю Toast. */
    public static void reportFatalKeyError(String message) {
        Log.e(KEY_TAG, "Keystore operation failed");
        Context context = appContext();
        if (context != null) {
            toast(context, "TrainChat: недоступно хранилище ключей.");
        }
    }

    private static WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static volatile Context appContext;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static {
        // JNI-методы могут понадобиться до того, как NativeActivity загрузит
        // библиотеку (например, при холодном старте из уведомления).
        System.loadLibrary("trainchat_app");
    }

    private NativeBridge() {}

    public static void init(Activity activity) {
        activityRef = new WeakReference<>(activity);
        appContext = activity.getApplicationContext();
        nativeInitClasses(
                NativeBridge.class,
                PlayerBridge.class,
                WifiBridge.class,
                MediaStoreBridge.class);
        createNotificationChannels(activity);
        // NOTIF-02: POST_NOTIFICATIONS запрашиваем только после подключения
        // (см. ensureNotificationPermission в startForegroundService), а не при старте.
    }

    /** Запрашивает разрешение на уведомления, если ещё не выдано (вызывается при активной комнате). */
    private static void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return;
        Activity activity = activity();
        if (activity == null) return;
        if (activity.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return;
        }
        activity.requestPermissions(
                new String[] {"android.permission.POST_NOTIFICATIONS"}, 2001);
    }

    // NOTIF-01: последние входящие сообщения для MessagingStyle (как в Kotlin 2.4.x).
    private static final Deque<String[]> CHAT_HISTORY = new ArrayDeque<>();

    private static void rememberChatMessage(String sender, String text) {
        synchronized (CHAT_HISTORY) {
            CHAT_HISTORY.addLast(new String[] {sender, text});
            while (CHAT_HISTORY.size() > 5) {
                CHAT_HISTORY.removeFirst();
            }
        }
    }

    private static void clearChatHistory() {
        synchronized (CHAT_HISTORY) {
            CHAT_HISTORY.clear();
        }
    }

    static Activity activity() {
        return activityRef.get();
    }

    static Context appContext() {
        Activity activity = activityRef.get();
        if (activity != null) {
            Context context = activity.getApplicationContext();
            if (context != null) {
                appContext = context;
                return context;
            }
        }
        return appContext;
    }

    static void onForegroundChanged(boolean foreground) {
        nativeOnForeground(foreground);
    }

    static void handleIntent(Intent intent) {
        if (intent == null) return;
        if (ACTION_OPEN_CHAT.equals(intent.getAction())) {
            intent.setAction(null);
            nativeOnOpenChat();
        }
    }

    /**
     * Принимает RemoteInput только из неэкспортированной ReplyActivity:
     * launcher-Activity экспортирована, поэтому не должна принимать
     * быстрый ответ (иначе любое приложение могло бы отправить сообщение).
     */
    static void handleReplyIntent(Intent intent) {
        if (intent == null) return;
        Bundle results = RemoteInput.getResultsFromIntent(intent);
        if (results == null) return;
        CharSequence reply = results.getCharSequence(REPLY_KEY);
        if (reply == null || reply.length() == 0) return;
        // R07: комната и действие уведомления передаются без изменений.
        // Старый Intent без extras даёт пустые строки — Rust явно откажет
        // в автоматической отправке, а не отправит текст в текущую комнату.
        String roomId = intent.getStringExtra(REPLY_EXTRA_ROOM_ID);
        String actionId = intent.getStringExtra(REPLY_EXTRA_ACTION_ID);
        nativeOnNotificationReply(
                reply.toString(),
                roomId == null ? "" : roomId,
                actionId == null ? "" : actionId);
    }

    /** Вызывается из Rust после того, как ответ поставлен в очередь отправки. */
    public static void cancelChatNotification() {
        Context context = appContext();
        if (context == null) return;
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(NOTIFICATION_CHAT_ID);
        }
        clearChatHistory();
    }

    static void onActivityResult(int requestCode, int resultCode, Intent data) {
        Activity activity = activity();
        if (activity == null || resultCode != Activity.RESULT_OK || data == null) {
            return;
        }
        final Context context = activity.getApplicationContext();
        if (requestCode == REQ_QR) {
            String code = data.getStringExtra(QrScanActivity.EXTRA_CODE);
            if (code != null && !code.isEmpty()) {
                nativeOnQrScanned(code);
            }
        } else if (requestCode == REQ_IMAGE) {
            final Uri uri = data.getData();
            if (uri == null) return;
            // Чтение файла — в фоновом потоке, чтобы не подвешивать UI.
            new Thread(() -> {
                try (InputStream input = context.getContentResolver().openInputStream(uri)) {
                    if (input == null) return;
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buffer = new byte[16 * 1024];
                    int read;
                    int total = 0;
                    while ((read = input.read(buffer)) > 0) {
                        total += read;
                        if (total > 25 * 1024 * 1024) {
                            toast(context, "Файл изображения слишком большой");
                            return;
                        }
                        out.write(buffer, 0, read);
                    }
                    final byte[] bytes = out.toByteArray();
                    MAIN.post(() -> nativeOnImagePicked(bytes));
                } catch (Exception error) {
                    toast(context, "Не удалось открыть изображение: " + error.getMessage());
                }
            }, "trainchat-image-read").start();
        } else if (requestCode == REQ_VIDEO) {
            final Uri uri = data.getData();
            if (uri == null) return;
            try {
                context.getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
            }
            // Метаданные видео (размер, длительность) читаем в фоне.
            new Thread(() -> {
                String name = "video";
                long size = -1;
                try (Cursor cursor = context.getContentResolver()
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
                    retriever.setDataSource(context, uri);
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
                final String finalName = name;
                final long finalSize = size;
                final long finalDuration = durationMs;
                MAIN.post(() -> nativeOnVideoPicked(
                        finalName, uri.toString(), finalSize, finalDuration));
            }, "trainchat-video-meta").start();
        }
    }

    static void toast(Context context, String text) {
        MAIN.post(() -> Toast.makeText(
                context.getApplicationContext(), text, Toast.LENGTH_SHORT).show());
    }

    static void toast(Activity activity, String text) {
        toast((Context) activity, text);
    }

    // ── Вызывается из Rust через JNI ────────────────────────────────────

    public static String deviceName() {
        String model = Build.MODEL;
        if (model == null || model.trim().isEmpty()) {
            return "Android";
        }
        return model.trim();
    }

    /**
     * Локальный IPv4-адрес Wi-Fi/Ethernet-сети (не сотового интерфейса).
     * Нужен хосту для QR-кода: маршрут по умолчанию на телефоне может идти
     * через мобильный интернет, поэтому обычный UDP-connect не подходит.
     */
    public static String localIpAddress() {
        Context context = appContext();
        if (context != null) {
            try {
                ConnectivityManager manager = (ConnectivityManager)
                        context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (manager != null) {
                    Network[] networks = manager.getAllNetworks();
                    if (networks != null) {
                        // Сначала Wi-Fi, затем Ethernet/USB — локальные транспорты.
                        int[] transports = new int[] {
                                NetworkCapabilities.TRANSPORT_WIFI,
                                NetworkCapabilities.TRANSPORT_ETHERNET,
                                NetworkCapabilities.TRANSPORT_USB
                        };
                        for (int transport : transports) {
                            for (Network network : networks) {
                                NetworkCapabilities caps =
                                        manager.getNetworkCapabilities(network);
                                if (caps == null || !caps.hasTransport(transport)) {
                                    continue;
                                }
                                String ip = pickIpv4(manager.getLinkProperties(network));
                                if (ip != null) {
                                    return ip;
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        // Запасной вариант: перебор интерфейсов, исключая сотовые и loopback.
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                for (NetworkInterface iface : Collections.list(interfaces)) {
                    if (!iface.isUp() || iface.isLoopback()) continue;
                    String name = iface.getName();
                    if (name == null || name.startsWith("rmnet") || name.startsWith("ccmni")
                            || name.startsWith("pdp") || name.startsWith("tun")
                            || name.startsWith("dummy")) {
                        continue;
                    }
                    for (InetAddress address : Collections.list(iface.getInetAddresses())) {
                        if (address instanceof Inet4Address
                                && address.isSiteLocalAddress()
                                && !address.isLoopbackAddress()) {
                            return address.getHostAddress();
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String pickIpv4(LinkProperties properties) {
        if (properties == null) return null;
        // Сначала приватные адреса (site-local), затем любой не-loopback IPv4.
        List<InetAddress> addresses = properties.getLinkAddresses().stream()
                .map(link -> link.getAddress())
                .collect(java.util.stream.Collectors.toList());
        for (InetAddress address : addresses) {
            if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                return address.getHostAddress();
            }
        }
        for (InetAddress address : addresses) {
            if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                return address.getHostAddress();
            }
        }
        return null;
    }

    public static synchronized byte[] publicKey() {
        lastKeyError = null;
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
            if (certificate == null) {
                rememberKeyError("publicKey", new IllegalStateException("нет сертификата ключа подписи"));
                return null;
            }
            PublicKey publicKey = certificate.getPublicKey();
            if (!(publicKey instanceof ECPublicKey)) {
                rememberKeyError("publicKey", new IllegalStateException("ключ подписи не EC"));
                return null;
            }
            ECPoint point = ((ECPublicKey) publicKey).getW();
            byte[] encoded = new byte[65];
            encoded[0] = 0x04;
            writeFixed(point.getAffineX(), encoded, 1, 32);
            writeFixed(point.getAffineY(), encoded, 33, 32);
            return encoded;
        } catch (Exception error) {
            rememberKeyError("publicKey", error);
            return null;
        }
    }

    public static synchronized byte[] sign(byte[] data) {
        lastKeyError = null;
        try {
            KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            PrivateKey key = (PrivateKey) keyStore.getKey(IDENTITY_ALIAS, null);
            if (key == null) {
                rememberKeyError("sign", new IllegalStateException("приватный ключ подписи недоступен"));
                return null;
            }
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initSign(key);
            signature.update(data);
            return signature.sign();
        } catch (Exception error) {
            rememberKeyError("sign", error);
            return null;
        }
    }

    public static synchronized byte[] wrapSecret(byte[] raw) {
        lastKeyError = null;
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
            rememberKeyError("wrapSecret", error);
            return null;
        }
    }

    public static synchronized byte[] unwrapSecret(byte[] wrapped) {
        lastKeyError = null;
        try {
            if (wrapped == null || wrapped.length < 12 + 16) {
                rememberKeyError("unwrapSecret", new IllegalArgumentException("некорректная обёртка ключа"));
                return null;
            }
            SecretKey key = getOrCreateStorageKeyIfExists();
            if (key == null) {
                rememberKeyError("unwrapSecret", new IllegalStateException("Keystore-ключ хранения не найден"));
                return null;
            }
            byte[] iv = new byte[12];
            System.arraycopy(wrapped, 0, iv, 0, 12);
            byte[] ciphertext = new byte[wrapped.length - 12];
            System.arraycopy(wrapped, 12, ciphertext, 0, ciphertext.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            return cipher.doFinal(ciphertext);
        } catch (Exception error) {
            rememberKeyError("unwrapSecret", error);
            return null;
        }
    }

    /**
     * Проверка доступности Keystore-ключа хранения перед миграцией унаследованного
     * открытого ключа: Rust не должен даже читать открытый файл, если Keystore
     * не работает (fail closed).
     */
    public static synchronized boolean storageKeyAvailable() {
        lastKeyError = null;
        try {
            return getOrCreateStorageKey() != null;
        } catch (Exception error) {
            rememberKeyError("storageKeyAvailable", error);
            return false;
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
        copyToClipboard(text, false);
    }

    /** Приватный текст: помечаем клип sensitive и пытаемся очистить через минуту. */
    public static void copySensitiveText(String text) {
        copyToClipboard(text, true);
    }

    /** PLAT-04: системный chooser «Поделиться» (ACTION_SEND, text/plain). */
    public static void shareText(String title, String text) {
        Activity activity = activity();
        Runnable show = () -> {
            Context context = activity != null ? activity : appContext();
            if (context == null) return;
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            if (title != null && !title.isEmpty()) {
                send.putExtra(Intent.EXTRA_SUBJECT, title);
            }
            send.putExtra(Intent.EXTRA_TEXT, text == null ? "" : text);
            Intent chooser = Intent.createChooser(send, title);
            if (activity == null) {
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            try {
                context.startActivity(chooser);
            } catch (Exception error) {
                Log.e(KEY_TAG, "shareText: unable to open chooser ("
                        + error.getClass().getSimpleName() + ")");
            }
        };
        if (activity != null) {
            activity.runOnUiThread(show);
        } else {
            MAIN.post(show);
        }
    }

    /** PLAT-04: алиас shareText для журнала диагностики. */
    public static void shareLogText(String title, String text) {
        shareText(title, text);
    }

    /** PLAT-05: открывает URL страницы релиза в браузере (ACTION_VIEW). */
    public static void openUrl(String url) {
        Activity activity = activity();
        Runnable open = () -> {
            Context context = activity != null ? activity : appContext();
            if (context == null || url == null || url.isEmpty()) return;
            Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            if (activity == null) {
                view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            try {
                context.startActivity(view);
            } catch (Exception error) {
                Log.e(KEY_TAG, "openUrl: unable to open release link ("
                        + error.getClass().getSimpleName() + ")");
            }
        };
        if (activity != null) {
            activity.runOnUiThread(open);
        } else {
            MAIN.post(open);
        }
    }

    /**
     * PLAT-05: HTTPS GET последнего релиза GitHub. Возвращает строку
     * {@code "<код>\n<тело>"} при любом HTTP-ответе (тело ограничено 256 КБ)
     * или пустую строку при сетевой ошибке. Вызывать только из фонового потока.
     */
    public static String fetchLatestRelease() {
        java.net.HttpURLConnection connection = null;
        try {
            java.net.URL url = new java.net.URL(
                    "https://api.github.com/repos/LastBan-D/TrainChat/releases/latest");
            connection = (java.net.HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(10_000);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("User-Agent", "TrainChat-Android");
            int code = connection.getResponseCode();
            java.io.InputStream stream = code >= 200 && code < 300
                    ? connection.getInputStream()
                    : connection.getErrorStream();
            String body = "";
            if (stream != null) {
                java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int total = 0;
                int read;
                while ((read = stream.read(chunk)) != -1) {
                    total += read;
                    if (total > 256 * 1024) break;
                    buffer.write(chunk, 0, read);
                }
                stream.close();
                body = buffer.toString("UTF-8");
            }
            return code + "\n" + body;
        } catch (Exception error) {
            Log.e(KEY_TAG, "fetchLatestRelease failed ("
                    + error.getClass().getSimpleName() + ")");
            return "";
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static void copyToClipboard(final String text, final boolean sensitive) {
        Activity activity = activity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            ClipboardManager manager = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager == null) return;
            ClipData clip = ClipData.newPlainText("TrainChat", text);
            if (sensitive) {
                lastSensitiveText = text;
                if (Build.VERSION.SDK_INT >= 33) {
                    PersistableBundle extras = new PersistableBundle();
                    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                    clip.getDescription().setExtras(extras);
                }
                final ClipboardManager target = manager;
                MAIN.postDelayed(
                        () -> clearSensitiveClipboard(target, text), 60_000L);
            }
            manager.setPrimaryClip(clip);
        });
    }

    private static volatile String lastSensitiveText = null;

    /**
     * SEC-04: очищает sensitive-код из буфера при уходе приложения в фон
     * (паритет с Kotlin `SecureUi`); Android 10+ может запретить чтение —
     * тогда остаётся только 60-секундный таймер и sensitive-флаг.
     */
    public static void clearSensitiveClipboardNow() {
        String expected = lastSensitiveText;
        if (expected == null) return;
        Activity activity = activity();
        if (activity == null) {
            lastSensitiveText = null;
            return;
        }
        ClipboardManager manager = (ClipboardManager)
                activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager != null) {
            clearSensitiveClipboard(manager, expected);
        }
        lastSensitiveText = null;
    }

    /** Очищает буфер, только если пользователь не скопировал что-то другое. */
    private static void clearSensitiveClipboard(final ClipboardManager manager, final String expected) {
        Activity activity = activity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            try {
                ClipData current = manager.getPrimaryClip();
                if (current == null || current.getItemCount() == 0) return;
                CharSequence text = current.getItemAt(0).getText();
                if (text == null || !expected.contentEquals(text)) return;
                // minSdk 31: clearPrimaryClip доступен всегда (API 28+).
                manager.clearPrimaryClip();
            } catch (Exception ignored) {
                // Android 10+ ограничивает чтение буфера в фоне; очистка
                // остаётся best-effort, но флаг sensitive уже скрывает превью.
            }
        });
    }

    /** FLAG_SECURE для экранов QR/кода комнаты: без скриншотов и превью в задачах. */
    public static void setSecureScreen(final boolean secure) {
        Activity activity = activity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            if (secure) {
                activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            } else {
                activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
            }
        });
    }

    public static void finishActivity() {
        Activity activity = activity();
        if (activity == null) return;
        activity.runOnUiThread(activity::finish);
    }

    public static void startForegroundService(String title, String text) {
        ensureNotificationPermission();
        Context context = appContext();
        if (context == null) return;
        Intent intent = new Intent(context, TrainChatService.class);
        intent.setAction(TrainChatService.ACTION_START);
        intent.putExtra(TrainChatService.EXTRA_TITLE, title);
        intent.putExtra(TrainChatService.EXTRA_TEXT, text);
        context.startForegroundService(intent);
    }

    public static void stopForegroundService() {
        Context context = appContext();
        if (context == null) return;
        context.stopService(new Intent(context, TrainChatService.class));
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(NOTIFICATION_SERVICE_ID);
        }
    }

    public static void notifyMessage(
            String sender, String text, String roomId, String actionId) {
        final Context context = appContext();
        if (context == null) return;
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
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

        // Быстрый ответ принимает отдельная неэкспортированная Activity:
        // экспортированная launcher-Activity не должна доверять RemoteInput.
        Intent replyIntent = new Intent(context, ReplyActivity.class);
        replyIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        // R07: неизменяемая привязка к комнате исходного уведомления и его
        // действию; ReplyActivity/RemoteInput вернут её в Rust без изменений.
        replyIntent.putExtra(REPLY_EXTRA_ROOM_ID, roomId == null ? "" : roomId);
        replyIntent.putExtra(REPLY_EXTRA_ACTION_ID, actionId == null ? "" : actionId);
        PendingIntent replyPending = PendingIntent.getActivity(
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

        rememberChatMessage(sender, text);
        Notification.MessagingStyle style = new Notification.MessagingStyle(
                new Person.Builder().setName("TrainChat").build())
                .setConversationTitle(sender);
        synchronized (CHAT_HISTORY) {
            long now = System.currentTimeMillis();
            for (String[] entry : CHAT_HISTORY) {
                style.addMessage(entry[1], now,
                        new Person.Builder().setName(entry[0]).build());
            }
        }

        Notification.Builder builder = new Notification.Builder(context, CHAT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(sender)
                .setContentText(text)
                .setStyle(style)
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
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
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build();
    }

    static void createNotificationChannels(Context context) {
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel chat = new NotificationChannel(
                CHAT_CHANNEL_ID, "Сообщения чата", NotificationManager.IMPORTANCE_HIGH);
        chat.setDescription("Новые сообщения TrainChat");
        chat.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        NotificationChannel service = new NotificationChannel(
                SERVICE_CHANNEL_ID, "Активная комната", NotificationManager.IMPORTANCE_LOW);
        service.setDescription("Поддержка соединения, пока открыта комната");
        service.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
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

    private static native void nativeInitClasses(
            Class<?> bridge,
            Class<?> player,
            Class<?> wifi,
            Class<?> media);
    public static native void nativeOnQrScanned(String code);
    public static native void nativeOnImagePicked(byte[] data);
    public static native void nativeOnVideoPicked(
            String name, String uri, long size, long durationMs);
    public static native void nativeOnNotificationReply(
            String text, String roomId, String actionId);
    public static native void nativeOnOpenChat();
    public static native void nativeOnForeground(boolean foreground);
    public static native boolean nativeOnBackPressed();
}
