package dev.trainchat.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.FileDescriptor;
import java.lang.reflect.Field;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Wi-Fi-мост для NET-02/NET-04: локальная точка доступа (LocalOnlyHotspot),
 * подключение гостя к сети хоста (WifiNetworkSpecifier, API 31+) и привязка
 * сокетов к выбранной сети. Вызывается из Rust через JNI (класс WifiBridge).
 *
 * Все блокирующие методы (startHotspot/connectToWifi) рассчитаны на вызов из
 * фонового потока: ожидание колбэка идёт на вызывающем потоке, а сам запрос
 * к системе и колбэки — на главном looper.
 */
public final class WifiBridge {
    private static final String TAG = "TrainChatWifi";
    private static final long HOTSPOT_TIMEOUT_MS = 15_000L;
    private static final int CONNECT_TIMEOUT_MS = 30_000;
    private static final long CONNECT_WAIT_MS = CONNECT_TIMEOUT_MS + 5_000L;
    private static final int PERMISSION_REQUEST_CODE = 2002;

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static WifiManager.LocalOnlyHotspotReservation hotspotReservation;
    private static String hotspotSsid = "";
    private static String hotspotPassphrase = "";
    private static volatile String lastHotspotError = "";

    private static ConnectivityManager.NetworkCallback networkCallback;
    private static volatile Network currentNetwork;
    private static volatile boolean networkAvailable;
    private static volatile String lastWifiError = "";

    private WifiBridge() {}

    // ── Точка доступа хоста (LocalOnlyHotspot) ──────────────────────────

    /**
     * Запускает локальную точку доступа и ждёт SSID/пароль не дольше 15 с.
     * Повторный вызов при уже запущенной точке возвращает true без перезапуска.
     */
    public static boolean startHotspot() {
        lastHotspotError = "";
        // Ожидание колбэка идёт на вызывающем потоке, а callbacks приходят
        // на главном looper: вызов с главного потока завис бы до таймаута.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            lastHotspotError = "запуск точки доступа должен выполняться в фоне";
            return false;
        }
        Context context = NativeBridge.appContext();
        if (context == null) {
            lastHotspotError = "нет контекста приложения";
            return false;
        }
        final WifiManager manager;
        synchronized (LOCK) {
            if (hotspotReservation != null && !hotspotSsid.isEmpty()) {
                return true;
            }
            if (!wifiPermissionsGranted(context)) {
                requestWifiPermissions();
                lastHotspotError = "нет разрешения на создание точки доступа Wi-Fi — разрешите доступ и повторите";
                return false;
            }
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
                LocationManager location =
                        (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
                if (location != null && !location.isLocationEnabled()) {
                    lastHotspotError = "включите службы определения местоположения для создания точки доступа";
                    return false;
                }
            }
            manager = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (manager == null) {
                lastHotspotError = "Wi-Fi недоступен на этом устройстве";
                return false;
            }
        }

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean ok = new AtomicBoolean(false);
        final AtomicBoolean timedOut = new AtomicBoolean(false);
        final AtomicReference<String> error = new AtomicReference<>("");

        MAIN.post(() -> {
            try {
                manager.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                    @Override
                    public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                        if (timedOut.get()) {
                            closeQuietly(reservation);
                            return;
                        }
                        String ssid = "";
                        String passphrase = "";
                        try {
                            SoftApConfiguration configuration =
                                    reservation.getSoftApConfiguration();
                            if (configuration != null) {
                                if (configuration.getWifiSsid() != null
                                        && configuration.getWifiSsid().getBytes() != null) {
                                    ssid = new String(
                                            configuration.getWifiSsid().getBytes(),
                                            StandardCharsets.UTF_8);
                                }
                                if (configuration.getPassphrase() != null) {
                                    passphrase = configuration.getPassphrase();
                                }
                            }
                        } catch (Exception exception) {
                            error.set("не удалось прочитать параметры точки доступа: "
                                    + exception.getMessage());
                            closeQuietly(reservation);
                            latch.countDown();
                            return;
                        }
                        if (ssid.trim().isEmpty() || passphrase == null
                                || passphrase.trim().isEmpty()) {
                            error.set("точка доступа не сообщила SSID или пароль");
                            closeQuietly(reservation);
                            latch.countDown();
                            return;
                        }
                        synchronized (LOCK) {
                            if (timedOut.get()) {
                                closeQuietly(reservation);
                                return;
                            }
                            hotspotReservation = reservation;
                            hotspotSsid = ssid;
                            hotspotPassphrase = passphrase;
                        }
                        ok.set(true);
                        latch.countDown();
                    }

                    @Override
                    public void onStopped() {
                        synchronized (LOCK) {
                            if (hotspotReservation != null) {
                                hotspotReservation = null;
                                hotspotSsid = "";
                                hotspotPassphrase = "";
                            } else {
                                error.compareAndSet("", "точка доступа была остановлена системой");
                            }
                        }
                        latch.countDown();
                    }

                    @Override
                    public void onFailed(int reason) {
                        error.compareAndSet("", "не удалось создать точку доступа (код " + reason + ")");
                        latch.countDown();
                    }
                }, MAIN);
            } catch (SecurityException exception) {
                requestWifiPermissions();
                error.compareAndSet("", "нет разрешения на создание точки доступа Wi-Fi");
                latch.countDown();
            } catch (Throwable throwable) {
                error.compareAndSet("", "не удалось запустить точку доступа: "
                        + throwable.getMessage());
                latch.countDown();
            }
        });

        try {
            if (!latch.await(HOTSPOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                timedOut.set(true);
                synchronized (LOCK) {
                    // Успел ли onStarted до таймаута — освобождаем reservation.
                    if (hotspotReservation != null) {
                        closeQuietly(hotspotReservation);
                        hotspotReservation = null;
                        hotspotSsid = "";
                        hotspotPassphrase = "";
                    }
                }
                lastHotspotError = "таймаут запуска точки доступа (15 с)";
                return false;
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            lastHotspotError = "запуск точки доступа прерван";
            return false;
        }
        if (!ok.get()) {
            String message = error.get();
            lastHotspotError = message.isEmpty() ? "не удалось создать точку доступа" : message;
            return false;
        }
        return true;
    }

    public static void stopHotspot() {
        WifiManager.LocalOnlyHotspotReservation reservation;
        synchronized (LOCK) {
            reservation = hotspotReservation;
            hotspotReservation = null;
            hotspotSsid = "";
            hotspotPassphrase = "";
        }
        closeQuietly(reservation);
    }

    public static boolean hotspotActive() {
        synchronized (LOCK) {
            return hotspotReservation != null && !hotspotSsid.isEmpty();
        }
    }

    public static String hotspotSsid() {
        synchronized (LOCK) {
            return hotspotSsid;
        }
    }

    public static String hotspotPassphrase() {
        synchronized (LOCK) {
            return hotspotPassphrase;
        }
    }

    public static String lastHotspotError() {
        String error = lastHotspotError;
        return error == null ? "" : error;
    }

    // ── Подключение гостя к точке доступа (WifiNetworkSpecifier) ───────

    /**
     * Запрашивает подключение к Wi-Fi сети хоста по SSID/паролю и ждёт
     * onAvailable (до 30 с). Колбэк остаётся зарегистрированным до вызова
     * {@link #disconnectWifi()}, чтобы через {@link #bindSocket(int)}
     * привязать сокеты к этой сети.
     */
    public static boolean connectToWifi(String ssid, String passphrase) {
        lastWifiError = "";
        if (Looper.myLooper() == Looper.getMainLooper()) {
            lastWifiError = "подключение к Wi-Fi должно выполняться в фоне";
            return false;
        }
        Context context = NativeBridge.appContext();
        if (context == null) {
            lastWifiError = "нет контекста приложения";
            return false;
        }
        if (ssid == null || ssid.isEmpty() || passphrase == null || passphrase.isEmpty()) {
            lastWifiError = "не заданы SSID или пароль Wi-Fi";
            return false;
        }
        if (!wifiPermissionsGranted(context)) {
            requestWifiPermissions();
            lastWifiError = "нет разрешения на подключение к Wi-Fi — разрешите доступ и повторите";
            return false;
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            LocationManager location =
                    (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (location != null && !location.isLocationEnabled()) {
                lastWifiError = "включите службы определения местоположения для подключения к Wi-Fi";
                return false;
            }
        }
        WifiManager wifiManager =
                (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifiManager != null && !wifiManager.isWifiEnabled()) {
            lastWifiError = "Wi-Fi выключен на устройстве";
            return false;
        }
        ConnectivityManager manager = connectivityManager();
        if (manager == null) {
            lastWifiError = "ConnectivityManager недоступен";
            return false;
        }
        final NetworkRequest request;
        try {
            request = buildWifiRequest(ssid, passphrase);
        } catch (IllegalArgumentException exception) {
            lastWifiError = "некорректные SSID или пароль Wi-Fi";
            return false;
        }

        disconnectWifi();

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean available = new AtomicBoolean(false);
        final AtomicBoolean timedOut = new AtomicBoolean(false);
        final AtomicReference<String> error = new AtomicReference<>("");
        final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                if (timedOut.get()) {
                    return;
                }
                currentNetwork = network;
                networkAvailable = true;
                available.set(true);
                latch.countDown();
            }

            @Override
            public void onUnavailable() {
                error.compareAndSet("", "устройство не смогло подключиться к точке доступа Wi-Fi");
                latch.countDown();
            }

            @Override
            public void onLost(Network network) {
                if (network != null && network.equals(currentNetwork)) {
                    networkAvailable = false;
                    currentNetwork = null;
                    unbindProcessFromNetwork(manager);
                }
                if (!available.get()) {
                    error.compareAndSet("", "сеть точки доступа потеряна");
                    latch.countDown();
                }
            }
        };
        synchronized (LOCK) {
            networkCallback = callback;
        }
        try {
            manager.requestNetwork(request, callback, MAIN, CONNECT_TIMEOUT_MS);
        } catch (SecurityException exception) {
            Log.e(TAG, "requestNetwork SecurityException", exception);
            clearNetworkCallback(manager);
            requestWifiPermissions();
            lastWifiError = "нет разрешения на подключение к Wi-Fi";
            return false;
        } catch (Throwable throwable) {
            Log.e(TAG, "requestNetwork failed", throwable);
            clearNetworkCallback(manager);
            lastWifiError = "не удалось запросить подключение к Wi-Fi: " + throwable.getMessage();
            return false;
        }

        try {
            if (!latch.await(CONNECT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                timedOut.set(true);
                disconnectWifi();
                lastWifiError = "таймаут подключения к точке доступа Wi-Fi";
                return false;
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            disconnectWifi();
            lastWifiError = "подключение к Wi-Fi прервано";
            return false;
        }
        if (!available.get()) {
            String message = error.get();
            disconnectWifi();
            lastWifiError = message.isEmpty()
                    ? "не удалось подключиться к точке доступа Wi-Fi"
                    : message;
            return false;
        }
        return true;
    }

    /**
     * Освобождает запрошенную сеть и снимает колбэк
     * (WifiNetworkSpecifier освобождается только при unregisterNetworkCallback).
     */
    public static void disconnectWifi() {
        ConnectivityManager manager = connectivityManager();
        clearNetworkCallback(manager);
    }

    private static void clearNetworkCallback(ConnectivityManager manager) {
        ConnectivityManager.NetworkCallback callback;
        synchronized (LOCK) {
            callback = networkCallback;
            networkCallback = null;
            currentNetwork = null;
            networkAvailable = false;
        }
        if (callback != null && manager != null) {
            try {
                manager.unregisterNetworkCallback(callback);
            } catch (Exception ignored) {
                // Колбэк уже снят системой.
            }
        }
        unbindProcessFromNetwork(manager);
    }

    private static void unbindProcessFromNetwork(ConnectivityManager manager) {
        if (manager == null) {
            return;
        }
        try {
            manager.bindProcessToNetwork(null);
        } catch (Exception ignored) {
            // Процесс и так не был привязан (привязка сокетов по fd).
        }
    }

    /** Есть ли сейчас выбранная Wi-Fi-сеть хоста (для диагностики). */
    public static boolean wifiAvailable() {
        return networkAvailable && currentNetwork != null;
    }

    public static String lastWifiError() {
        String error = lastWifiError;
        return error == null ? "" : error;
    }

    private static NetworkRequest buildWifiRequest(String ssid, String passphrase) {
        WifiNetworkSpecifier specifier = new WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(passphrase)
                .build();
        return new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build();
    }

    // ── Привязка сокетов Rust к выбранной сети (NET-04) ────────────────

    /**
     * Привязывает уже созданный в Rust сокет (файловый дескриптор) к текущей
     * Wi-Fi сети хоста. Если сеть не выбиралась — привязка не нужна (маршрут
     * по умолчанию), возвращает true.
     */
    public static boolean bindSocket(int fd) {
        Network network = currentNetwork;
        if (network == null) {
            return true;
        }
        if (fd < 0) {
            return false;
        }
        try {
            FileDescriptor descriptor = new FileDescriptor();
            Field field = FileDescriptor.class.getDeclaredField("descriptor");
            field.setAccessible(true);
            field.setInt(descriptor, fd);
            network.bindSocket(descriptor);
            return true;
        } catch (Exception error) {
            // FileDescriptor.descriptor — hidden API: на API 31+/targetSdk 36
            // рефлексия может быть запрещена. Тогда привязываем весь процесс
            // публичным API (гостевая сессия — единственный трафик через
            // эту сеть); сброс — в disconnectWifi()/onLost().
            Log.e(TAG, "bindSocket(fd) failed, fallback to bindProcessToNetwork", error);
            ConnectivityManager manager = connectivityManager();
            if (manager == null) {
                return false;
            }
            try {
                return manager.bindProcessToNetwork(network);
            } catch (Exception fallbackError) {
                Log.e(TAG, "bindProcessToNetwork failed", fallbackError);
                return false;
            }
        }
    }

    // ── Интерфейсы для NET-04 (аналог LocalAddresses в Kotlin) ─────────

    /**
     * Возвращает не-loopback IPv4 адреса интерфейсов с префиксами в формате
     * строк `iface|addr|prefix`, разделённых переводом строки. Сотовые и
     * туннельные интерфейсы пропускаются: комната живёт в Wi-Fi/Ethernet.
     */
    public static String localAddressEntries() {
        StringBuilder out = new StringBuilder();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return "";
            }
            for (NetworkInterface iface : Collections.list(interfaces)) {
                if (!iface.isUp() || iface.isLoopback()) {
                    continue;
                }
                String name = iface.getName();
                if (name == null
                        || name.startsWith("rmnet")
                        || name.startsWith("ccmni")
                        || name.startsWith("pdp")
                        || name.startsWith("tun")
                        || name.startsWith("dummy")) {
                    continue;
                }
                List<InterfaceAddress> addresses;
                try {
                    addresses = iface.getInterfaceAddresses();
                } catch (Exception ignored) {
                    continue;
                }
                if (addresses == null) {
                    continue;
                }
                for (InterfaceAddress interfaceAddress : addresses) {
                    InetAddress address = interfaceAddress.getAddress();
                    if (!(address instanceof Inet4Address) || address.isLoopbackAddress()) {
                        continue;
                    }
                    String host = address.getHostAddress();
                    if (host == null || host.isEmpty()) {
                        continue;
                    }
                    out.append(name)
                            .append('|')
                            .append(host)
                            .append('|')
                            .append(interfaceAddress.getNetworkPrefixLength())
                            .append('\n');
                }
            }
        } catch (Exception ignored) {
            // Список интерфейсов недоступен — движок использует fallback 0.0.0.0.
        }
        return out.toString();
    }

    // ── Разрешения и служебные хелперы ─────────────────────────────────

    private static boolean wifiPermissionsGranted(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Best-effort запрос runtime-разрешения на Wi-Fi. Результат асинхронный:
     * текущий вызов вернёт понятную ошибку, после выдачи разрешения
     * пользователь повторяет действие.
     */
    private static void requestWifiPermissions() {
        Activity activity = NativeBridge.activity();
        if (activity == null) {
            return;
        }
        final String[] permissions;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions = new String[] {Manifest.permission.NEARBY_WIFI_DEVICES};
        } else {
            permissions = new String[] {
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
            };
        }
        MAIN.post(() -> {
            try {
                activity.requestPermissions(permissions, PERMISSION_REQUEST_CODE);
            } catch (Exception ignored) {
                // Activity уже завершена.
            }
        });
    }

    private static ConnectivityManager connectivityManager() {
        Context context = NativeBridge.appContext();
        if (context == null) {
            return null;
        }
        return (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    private static void closeQuietly(WifiManager.LocalOnlyHotspotReservation reservation) {
        if (reservation == null) {
            return;
        }
        try {
            reservation.close();
        } catch (Exception ignored) {
            // Reservation уже освобождена системой.
        }
    }
}
