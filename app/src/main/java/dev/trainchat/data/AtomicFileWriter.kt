package dev.trainchat.data

import java.io.File
import java.io.FileOutputStream

/**
 * Атомарная замена файла: запись во временный файл рядом и rename.
 *
 * Прямая запись в основной файл запрещена: сбой посередине оставил бы
 * битый файл поверх старого — история комнат, PSK и Wi-Fi-пароли потерялись
 * бы насовсем. Пока rename не прошёл, целевой файл не трогается, а данные
 * лежат в `<имя>.tmp` рядом с ним.
 *
 * Жизнь tmp:
 *  - запись tmp упала — tmp неполный и удаляется, целевой файл цел;
 *  - rename прошёл — данные в целевом файле, tmp подчищается;
 *  - rename не прошёл — tmp НЕ удаляется: после удаления старого файла
 *    (см. [renameOverTarget]) он может быть единственной копией данных.
 *
 * @param write шов для записи tmp: тесты подменяют сбой ввода-вывода.
 * @param rename шов для renameTo: на разных ФС rename ведёт себя
 *   по-разному, тесты подменяют его, чтобы не зависеть от реальной ФС.
 * @param delete шов для удаления: тесты подменяют сбой удаления.
 */
internal class AtomicFileWriter(
    private val write: (File, ByteArray) -> Unit = { target, bytes ->
        FileOutputStream(target).use { out ->
            out.write(bytes)
            // fsync: rename фиксирует метаданные, но не гарантирует досылку
            // данных на диск — без сброса после сброса питания файл мог бы
            // оказаться пустым или обрезанным.
            out.fd.sync()
        }
    },
    private val rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    private val delete: (File) -> Boolean = { it.delete() },
) {

    /**
     * Записать [bytes] в [target] так, чтобы читатель увидел либо старую,
     * либо новую версию файла, но никогда — полусписанную.
     *
     * @return true — файл заменён; false — основной файл не заменён,
     *   прямой записи в него не было, а новые данные сохранены в `*.tmp`.
     */
    fun writeAtomic(target: File, bytes: ByteArray): Boolean {
        val tmp = File(target.parentFile, "${target.name}.tmp")

        try {
            write(tmp, bytes)
        } catch (_: Exception) {
            // Запись оборвалась: tmp неполный, в нём нет смысла, а целевой
            // файл мы не трогали — старые данные целы.
            runCatching { delete(tmp) }
            return false
        }

        val committed = try {
            renameOverTarget(tmp, target)
        } catch (_: Exception) {
            // Сбой rename — не повод писать в target напрямую.
            false
        }

        if (!committed) {
            // Rename не удался: в target писать нельзя, а tmp содержит новые
            // данные и может быть их единственной копией — оставляем его.
            return false
        }
        // После успешного rename tmp обычно уже не существует; подчищаем,
        // только если данные действительно доехали до целевого файла.
        if (target.exists() && tmp.exists()) runCatching { delete(tmp) }
        return true
    }

    /**
     * Замена целевого файла временным через rename.
     *
     * Повторяем после удаления: rename поверх существующего файла работает
     * не на всех файловых системах (см. `EncryptedMessageStore.commit`).
     * @return true — целевой файл содержит новые данные.
     */
    private fun renameOverTarget(tmp: File, target: File): Boolean {
        if (rename(tmp, target)) return true
        if (target.exists()) delete(target)
        return rename(tmp, target)
    }
}
