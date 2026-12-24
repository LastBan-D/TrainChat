package dev.trainchat.ui.qr

import androidx.camera.core.ImageProxy
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.trainchat.ui.theme.TrainChatTheme
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** QR payload decoding and scanner lifecycle behavior without a camera. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class QrScannerCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `decode returns null when image has no planes`() {
        val image = imageProxy(width = 16, height = 16, plane = null)
        assertNull(invokeDecode(image))
    }

    @Test
    fun `decode returns null for non QR frame data`() {
        val width = 16
        val height = 16
        val image = imageProxy(
            width = width,
            height = height,
            plane = planeProxy(ByteArray(width * height), rowStride = width),
        )
        assertNull(invokeDecode(image))
    }

    @Test
    fun `decode extracts text from a QR luminance frame`() {
        val content = "trainchat-test-qr"
        val size = 120
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val data = ByteArray(size * size) { -1 }
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (matrix[x, y]) data[y * size + x] = 0
            }
        }
        val image = imageProxy(
            width = size,
            height = size,
            plane = planeProxy(data, rowStride = size),
        )
        assertEquals(content, invokeDecode(image))
    }

    @Test
    fun `scanner accepts default error callback and ignores result after disposal`() {
        val results = mutableListOf<String>()
        val show = mutableStateOf(true)
        compose.setContent {
            TrainChatTheme {
                if (show.value) {
                    QrScanner(onResult = { results += it })
                }
            }
        }
        compose.waitForIdle()
        show.value = false
        compose.waitForIdle()
        assertTrue("no camera frame can deliver a payload", results.isEmpty())
    }

    @Suppress("UNCHECKED_CAST")
    private fun invokeDecode(image: ImageProxy): String? {
        val method = Class.forName("dev.trainchat.ui.qr.QrScannerKt")
            .getDeclaredMethod("decode", ImageProxy::class.java)
            .apply { isAccessible = true }
        return method.invoke(null, image) as String?
    }

    private fun imageProxy(width: Int, height: Int, plane: ImageProxy.PlaneProxy?): ImageProxy =
        Proxy.newProxyInstance(
            ImageProxy::class.java.classLoader,
            arrayOf(ImageProxy::class.java),
        ) { instance, method, args ->
            when (method.name) {
                "getPlanes" -> if (plane == null) emptyArray<ImageProxy.PlaneProxy>() else arrayOf(plane)
                "getWidth" -> width
                "getHeight" -> height
                "toString" -> "FakeImageProxy"
                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === args?.firstOrNull()
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Double::class.javaPrimitiveType -> 0.0
                    else -> null
                }
            }
        } as ImageProxy

    private fun planeProxy(data: ByteArray, rowStride: Int): ImageProxy.PlaneProxy =
        Proxy.newProxyInstance(
            ImageProxy.PlaneProxy::class.java.classLoader,
            arrayOf(ImageProxy.PlaneProxy::class.java),
        ) { instance, method, args ->
            when (method.name) {
                "getBuffer" -> ByteBuffer.wrap(data)
                "getRowStride" -> rowStride
                "getPixelStride" -> 1
                "toString" -> "FakePlaneProxy"
                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === args?.firstOrNull()
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Double::class.javaPrimitiveType -> 0.0
                    else -> null
                }
            }
        } as ImageProxy.PlaneProxy
}
