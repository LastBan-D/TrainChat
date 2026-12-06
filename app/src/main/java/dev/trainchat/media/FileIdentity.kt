package dev.trainchat.media

import android.content.Context
import android.net.Uri
import java.security.MessageDigest

/** SHA-256 содержимого выбранного файла. */
object FileIdentity {

    fun sha256(context: Context, uri: Uri): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        } ?: return null

        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()
}
