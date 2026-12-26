package dev.trainchat

import android.os.Bundle
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.ui.qr.QrCode
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PairingQrAcceptanceTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun renderedRoomCodeDecodesToTheSamePairingPayload() {
        val payload = PairingPayload(
            port = PairingPayload.DEFAULT_PORT,
            pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }),
            displayName = "Synthetic acceptance room",
            hostAddress = "192.0.2.1",
        )
        compose.setContent { QrCode(payload.encode(), modifier = Modifier.size(240.dp)) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val qr = hasContentDescription(context.getString(R.string.lib_qr_description))
        compose.waitUntil(timeoutMillis = 10_000) { compose.onAllNodes(qr).fetchSemanticsNodes().size == 1 }
        val bitmap = compose.onNode(qr).captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        val decoded = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source))).text
        assertEquals(payload, PairingPayload.decode(decoded))
        InstrumentationRegistry.getInstrumentation().sendStatus(
            0,
            Bundle().apply {
                putString("trainchat_qr_payload", payload.encode())
                putString("trainchat_qr_decoded", decoded)
            },
        )
    }
}
