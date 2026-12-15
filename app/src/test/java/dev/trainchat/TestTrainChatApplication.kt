package dev.trainchat

import android.app.Application
import dev.trainchat.data.InstallTokenCipher
import javax.crypto.spec.SecretKeySpec

/** Robolectric tests build their own dependencies and do not start the production graph. */
class TestTrainChatApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
    }
}
