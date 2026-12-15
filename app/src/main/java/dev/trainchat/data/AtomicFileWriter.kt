package dev.trainchat.data

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException

/** Запись с fsync и атомарной заменой без удаления предыдущего снимка. */
internal class AtomicFileWriter(
    private val write: (File, ByteArray) -> Unit = { target, bytes ->
        FileOutputStream(target).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
    },
    private val rename: (File, File) -> Boolean = { from, to -> atomicReplace(from, to) },
    private val delete: (File) -> Boolean = { it.delete() },
    private val syncDirectory: (File) -> Unit = ::fsyncDirectory,
) {
    fun pending(target: File): File = sibling(target, ".tmp")

    fun backup(target: File): File = sibling(target, ".bak")

    /** Основной снимок имеет приоритет; временный используется только после проверки чтением. */
    @Suppress("TooGenericExceptionCaught", "ThrowsCount") // Классификация ошибок провайдера шифрования.
    fun <T> readRecoverable(target: File, read: (File) -> T): T? {
        val pending = pending(target)
        val primaryError = if (Files.notExists(target.toPath())) {
            null
        } else {
            try {
                return read(target)
            } catch (error: Exception) {
                if (!error.isCorruptCiphertext()) throw error
                error
            }
        }
        if (!Files.notExists(pending.toPath())) {
            val snapshot = read(pending)
            check(move(pending, target)) { "не удалось восстановить историю" }
            return snapshot
        }
        if (primaryError != null) {
            if (Files.exists(backup(target).toPath()) || !move(target, backup(target))) {
                throw IOException("не удалось безопасно переместить историю в карантин", primaryError)
            }
            throw primaryError
        }
        check(Files.notExists(backup(target).toPath())) { "осталась копия истории в карантине" }
        return null
    }

    fun writeAtomic(target: File, bytes: ByteArray): Boolean {
        val pending = pending(target)
        val stage = if (Files.notExists(pending.toPath())) pending else staging(target)
        try {
            write(stage, bytes)
        } catch (cancelled: CancellationException) {
            remove(stage)
            throw cancelled
        } catch (_: Exception) {
            remove(stage)
            return false
        }
        // Готовый .tmp остаётся доступен, пока записывается следующая копия.
        if (stage != pending && !move(stage, pending)) return false
        return move(pending, target)
    }

    /** Сначала удаляем кандидатов восстановления, затем подтверждённый снимок. */
    fun clear(target: File): Boolean = clearCopies(target) && remove(target)

    fun clearCopies(target: File): Boolean = remove(staging(target)) &&
        remove(backup(target)) &&
        remove(pending(target))

    private fun staging(target: File): File = sibling(target, ".tmp.write")

    private fun sibling(target: File, suffix: String): File = File(target.parentFile, target.name + suffix)

    private fun move(from: File, to: File): Boolean = try {
        rename(from, to).also { moved ->
            if (moved) syncDirectory(to.parentFile ?: return@also)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun remove(file: File): Boolean = try {
        val existed = Files.exists(file.toPath())
        val removed = Files.notExists(file.toPath()) || delete(file) || Files.notExists(file.toPath())
        if (removed && existed) syncDirectory(file.parentFile ?: return true)
        removed
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    companion object {
        fun atomicReplace(from: File, to: File): Boolean {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return true
        }

        /** File contents are synced before rename; sync the directory entry too. */
        private fun fsyncDirectory(directory: File) {
            // Some filesystems (and the Windows JVM test runner) refuse to
            // open directory descriptors. The file itself was already fsynced.
            runCatching {
                val descriptor = Os.open(
                    directory.absolutePath,
                    OsConstants.O_RDONLY,
                    0,
                )
                try {
                    Os.fsync(descriptor)
                } finally {
                    Os.close(descriptor)
                }
            }
        }
    }
}
