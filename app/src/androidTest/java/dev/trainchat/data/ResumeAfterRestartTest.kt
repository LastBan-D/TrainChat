package dev.trainchat.data

import android.content.Context
import android.content.ContextWrapper
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.TrainChatApplication
import dev.trainchat.prepareSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Invoke twice with -e resumePhase save / verify, force-stopping the app in between. */
class ResumeAfterRestartTest {
    @Test
    fun restoresPositionInFreshProcess() = runBlocking {
        val phase = InstrumentationRegistry.getArguments().getString("resumePhase")
        assumeTrue(phase == "save" || phase == "verify")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as TrainChatApplication
        withContext(Dispatchers.Main) { check(app.ensureStarted()) }
        val file = "resume-process-test"
        val isolated = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(file, mode)
        }
        val uri = "content://test/movie/restart"
        try {
            if (phase == "save") app.deleteSharedPreferences(file)
            prepareSettings(isolated)
            val prefs = app.getSharedPreferences(file, Context.MODE_PRIVATE)
            if (phase == "save") {
                SettingsStore.saveMovie(uri, "restart")
                SettingsStore.setResumePosition(uri, 43210L, "v1")
                check(prefs.edit().putInt("writer", Process.myPid()).commit())
            } else {
                check(prefs.contains("writer"))
                assertNotEquals(Process.myPid(), prefs.getInt("writer", -1))
                assertEquals(uri, SettingsStore.movieUri)
                assertEquals(43210L, SettingsStore.resumePosition(uri, "v1"))
                assertEquals(0L, SettingsStore.resumePosition(uri, "v2"))
            }
        } finally {
            SettingsStore.init(app)
            if (phase == "verify") app.deleteSharedPreferences(file)
        }
    }
}
