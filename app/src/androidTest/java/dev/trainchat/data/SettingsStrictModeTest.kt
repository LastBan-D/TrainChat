package dev.trainchat.data

import android.content.Context
import android.content.ContextWrapper
import android.os.StrictMode
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.TrainChatApplication
import dev.trainchat.prepareSettings
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsStrictModeTest {
    @Test
    fun coldPreferencesAndMovieSwitchAvoidMainThreadDiskAccess() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as TrainChatApplication
        val file = "cold-settings-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(file, mode)
        }
        try {
            withContext(Dispatchers.Main) {
                check(app.ensureStarted())
                val previous = StrictMode.getThreadPolicy()
                StrictMode.setThreadPolicy(
                    StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().penaltyDeath().build(),
                )
                try {
                    prepareSettings(isolated)
                    val first = "content://test/movie/1"
                    val second = "content://test/movie/2"
                    assertEquals(null, SettingsStore.movieUri)
                    SettingsStore.saveMovie(first, "one")
                    SettingsStore.setResumePosition(first, 12345L)
                    SettingsStore.saveMovie(second, "two")
                    assertEquals(second, SettingsStore.movieUri)
                    assertEquals(0L, SettingsStore.resumePosition(second))
                    SettingsStore.saveMovie(first, "one")
                    assertEquals(12345L, SettingsStore.resumePosition(first))
                } finally {
                    StrictMode.setThreadPolicy(previous)
                }
            }
        } finally {
            SettingsStore.init(app)
            app.deleteSharedPreferences(file)
        }
    }
}
