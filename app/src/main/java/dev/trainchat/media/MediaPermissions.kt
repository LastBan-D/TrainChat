package dev.trainchat.media

import android.Manifest
import android.annotation.SuppressLint
import android.os.Build

/**
 * Матрица доступа к видео для сканера библиотеки.
 *
 * На Android 14+ частичный доступ приходит как
 * `READ_MEDIA_VISUAL_USER_SELECTED`, а `READ_MEDIA_VIDEO` остаётся DENIED.
 * Поэтому проверять нужно оба разрешения, а чистить библиотеку можно только
 * при полном доступе.
 */
@SuppressLint("InlinedApi") // строковые константы разрешений, не API-вызовы
object MediaPermissions {

    fun required(sdk: Int = Build.VERSION.SDK_INT): Array<String> = when {
        sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )
        sdk >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** Полный или частичный доступ: хватит для сканирования. */
    fun hasAccess(sdk: Int, granted: (String) -> Boolean): Boolean = when {
        sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            granted(Manifest.permission.READ_MEDIA_VIDEO) ||
                granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        sdk >= Build.VERSION_CODES.TIRAMISU ->
            granted(Manifest.permission.READ_MEDIA_VIDEO)
        else -> granted(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** Только полный доступ: при частичном видимы не все записи библиотеки. */
    fun hasFullAccess(sdk: Int, granted: (String) -> Boolean): Boolean =
        if (sdk >= Build.VERSION_CODES.TIRAMISU) {
            granted(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
}
