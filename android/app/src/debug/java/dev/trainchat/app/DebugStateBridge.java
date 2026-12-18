package dev.trainchat.app;

/**
 * B02.2: debug-only канал чтения тестового состояния.
 *
 * Класс лежит только в debug-наборе исходников (src/debug) и отсутствует в
 * release-APK. Это чтение снимка состояния контроллера без команд изменения;
 * интерфейс не экспортируется за пределы приложения (нет Android-компонентов,
 * Intent-фильтров или широковещательных действий).
 */
public final class DebugStateBridge {
    static {
        System.loadLibrary("trainchat_app");
    }

    private DebugStateBridge() {}

    /** Последний снимок состояния в JSON; пустая строка, пока UI не запущен. */
    public static native String readState();
}
