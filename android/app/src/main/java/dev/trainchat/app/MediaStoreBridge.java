package dev.trainchat.app;

import android.Manifest;
import android.app.Activity;
import android.content.ContentUris;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;

/**
 * Автосканирование медиатеки через MediaStore (MEDIA-01, аналог Kotlin
 * {@code MediaStoreScanner}).
 *
 * Вызывается из Rust через JNI (класс MediaStoreBridge). {@link #scanVideos()}
 * — блокирующий запрос к ContentResolver и рассчитан на вызов из фонового
 * потока (не с главного), как блокирующие методы WifiBridge.
 *
 * Формат ответа (разбирает {@code platform::parse_media_scan} в Rust):
 * первая строка — заголовок {@code v1\t<full|partial|none|error>\t<complete>},
 * далее по строке на видео: {@code path\tname\tsize\tduration} ({@code -1} —
 * неизвестно). Поля экранируются: backslash, переводы строки, табы и CR.
 * {@code complete=0} означает, что список обрезан лимитом скана.
 *
 * Разрешения (матрица как в Kotlin MediaPermissions): API 34+ —
 * READ_MEDIA_VIDEO (полный доступ) или READ_MEDIA_VISUAL_USER_SELECTED
 * (частичный, только выбранные пользователем видео); API 33 —
 * READ_MEDIA_VIDEO; API ≤32 — READ_EXTERNAL_STORAGE. Если доступа нет,
 * мост асинхронно запрашивает его через Activity (как WifiBridge) и
 * возвращает заголовок {@code none}: текущий скан пуст, следующий после
 * выдачи разрешения увидит файлы.
 */
public final class MediaStoreBridge {
    private static final String TAG = "TrainChatMedia";
    /** Потолок скана, как в Kotlin MediaStoreScanner (200 на обе коллекции). */
    private static final int LIMIT = 200;
    private static final int PERMISSION_REQUEST_CODE = 2003;

    private static final int FULL = 2;
    private static final int PARTIAL = 1;
    private static final int NONE = 0;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final String[] PROJECTION = {
            MediaStore.Video.Media._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.MediaColumns.TITLE,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.MediaColumns.DATE_ADDED,
    };

    private MediaStoreBridge() {}

    /**
     * Сканирует видео с внешнего и внутреннего хранилища (сначала external,
     * суммарно до {@link #LIMIT} строк, сортировка по дате добавления) и
     * возвращает результат в wire-формате выше. Не читает содержимое файлов.
     */
    public static String scanVideos() {
        // Запрос ContentResolver на главном потоке заблокировал бы UI:
        // Rust обязан вызывать метод из фонового потока (см. комментарий в
        // AndroidPlatform::scan_media_store).
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return error("сканирование медиатеки должно выполняться в фоне");
        }
        Context context = NativeBridge.appContext();
        if (context == null) {
            return error("нет контекста приложения");
        }
        int access = mediaAccessLevel(context);
        if (access == NONE) {
            requestMediaPermissions();
            return header("none", false);
        }

        String level = access == FULL ? "full" : "partial";
        StringBuilder rows = new StringBuilder();
        boolean truncated = false;
        int found = 0;
        Uri[] collections = {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Video.Media.INTERNAL_CONTENT_URI,
        };
        for (Uri collection : collections) {
            if (truncated) {
                break;
            }
            Cursor cursor = null;
            try {
                cursor = context.getContentResolver().query(
                        collection,
                        PROJECTION,
                        null,
                        null,
                        MediaStore.MediaColumns.DATE_ADDED + " DESC");
                if (cursor == null) {
                    continue;
                }
                int idIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID);
                int dataIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATA);
                int nameIndex =
                        cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME);
                int titleIndex = cursor.getColumnIndex(MediaStore.MediaColumns.TITLE);
                int sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE);
                int durationIndex =
                        cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION);
                while (cursor.moveToNext()) {
                    if (found >= LIMIT) {
                        truncated = true;
                        break;
                    }
                    String path = stringAt(cursor, dataIndex);
                    if (path == null || path.isEmpty()) {
                        // DATA недоступна (OEM/облачные строки): стабильный
                        // идентификатор строки — content URI коллекции.
                        path = ContentUris.withAppendedId(collection, cursor.getLong(idIndex))
                                .toString();
                    }
                    String name = stringAt(cursor, nameIndex);
                    if (name == null || name.isEmpty()) {
                        name = stringAt(cursor, titleIndex);
                    }
                    if (name == null || name.isEmpty()) {
                        int slash = path.lastIndexOf('/');
                        name = slash >= 0 && slash + 1 < path.length()
                                ? path.substring(slash + 1)
                                : "Видео";
                    }
                    long size = cursor.isNull(sizeIndex) ? -1 : cursor.getLong(sizeIndex);
                    long duration =
                            cursor.isNull(durationIndex) ? -1 : cursor.getLong(durationIndex);
                    rows.append(escape(path)).append('\t')
                            .append(escape(name)).append('\t')
                            .append(size > 0 ? size : -1).append('\t')
                            .append(duration > 0 ? duration : -1).append('\n');
                    found++;
                }
            } catch (SecurityException exception) {
                // Разрешение отозвано между проверкой и запросом.
                Log.e(TAG, "MediaStore query failed (SecurityException)");
                requestMediaPermissions();
                if (found == 0) {
                    return header("none", false);
                }
                // Что успели собрать — частичный результат, полных удалений
                // по нему Rust делать не будет.
                level = "partial";
                truncated = true;
            } catch (Exception exception) {
                // Одна коллекция недоступна — пробуем следующую.
                Log.e(TAG, "MediaStore query failed ("
                        + exception.getClass().getSimpleName() + ")");
            } finally {
                if (cursor != null) {
                    cursor.close();
                }
            }
        }
        return header(level, !truncated) + rows.toString();
    }

    /** Уровень доступа к медиа: FULL / PARTIAL (только Android 14+) / NONE. */
    private static int mediaAccessLevel(Context context) {
        int sdk = Build.VERSION.SDK_INT;
        if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (isGranted(context, Manifest.permission.READ_MEDIA_VIDEO)) {
                return FULL;
            }
            if (isGranted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)) {
                return PARTIAL;
            }
            return NONE;
        }
        if (sdk >= Build.VERSION_CODES.TIRAMISU) {
            return isGranted(context, Manifest.permission.READ_MEDIA_VIDEO) ? FULL : NONE;
        }
        return isGranted(context, Manifest.permission.READ_EXTERNAL_STORAGE) ? FULL : NONE;
    }

    private static boolean isGranted(Context context, String permission) {
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Асинхронно запрашивает runtime-разрешения медиа через Activity
     * (паттерн WifiBridge): результат не ждём, пользователь повторяет скан
     * после выдачи. На API 34+ система сама предлагает выбор «все видео»
     * или «только выбранные» (partial).
     */
    private static void requestMediaPermissions() {
        Activity activity = NativeBridge.activity();
        if (activity == null) {
            return;
        }
        final String[] permissions;
        int sdk = Build.VERSION.SDK_INT;
        if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            permissions = new String[] {
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            };
        } else if (sdk >= Build.VERSION_CODES.TIRAMISU) {
            permissions = new String[] {Manifest.permission.READ_MEDIA_VIDEO};
        } else {
            permissions = new String[] {Manifest.permission.READ_EXTERNAL_STORAGE};
        }
        MAIN.post(() -> {
            try {
                activity.requestPermissions(permissions, PERMISSION_REQUEST_CODE);
            } catch (Exception ignored) {
                // Activity уже завершена.
            }
        });
    }

    private static String stringAt(Cursor cursor, int index) {
        if (index < 0 || cursor.isNull(index)) {
            return null;
        }
        return cursor.getString(index);
    }

    private static String header(String level, boolean complete) {
        return "v1\t" + level + "\t" + (complete ? "1" : "0") + "\n";
    }

    private static String error(String message) {
        return header("error", false) + escape(message) + "\n";
    }

    /** Экранирование полей wire-формата: {@code \}, LF, TAB, CR. */
    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                default:
                    out.append(c);
                    break;
            }
        }
        return out.toString();
    }
}
