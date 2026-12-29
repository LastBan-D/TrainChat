package dev.trainchat.ui.qr

import android.os.Handler
import android.os.Looper
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import dev.trainchat.diag.DiagnosticsLog
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Сканер QR-кодов на CameraX + ZXing.
 *
 * Никаких внешних «готовых активити»: только камера и декодер, чтобы поведение
 * не зависело от заброшенной библиотеки.
 */
@Composable
@Suppress("TooGenericExceptionCaught", "FunctionNaming") // provider/bind/decode failures degrade to manual entry
fun QrScanner(
    modifier: Modifier = Modifier,
    onResult: (String) -> Boolean,
    onError: (String?) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val acceptResult by rememberUpdatedState(onResult)
    val reportError by rememberUpdatedState(onError)
    val resultPending = remember { AtomicBoolean(false) }
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val decodeExecutor = remember { Executors.newSingleThreadExecutor() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    // Флаг «экран ушёл»: выставляется в onDispose (main thread), читается
    // в listener'е камеры и mainHandler.post (main), а также в analyzer'е —
    // тот работает на decodeExecutor, поэтому AtomicBoolean, а не var.
    val disposed = remember { AtomicBoolean(false) }

    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            cameraProvider?.unbindAll()
            cameraProvider = null
            decodeExecutor.shutdown()
        }
    }

    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            val providerFuture = ProcessCameraProvider.getInstance(ctx)

            providerFuture.addListener({
                // Экран мог уйти, пока резолвился provider — не привязываем камеру.
                if (disposed.get()) return@addListener
                val provider = try {
                    providerFuture.get()
                } catch (error: Exception) {
                    DiagnosticsLog.add("QR provider: ${error.javaClass.simpleName}")
                    if (!disposed.get()) reportError(null)
                    return@addListener
                }
                cameraProvider = provider
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                val lastReported = AtomicReference<String?>(null)
                analysis.setAnalyzer(decodeExecutor) { image ->
                    // Кадр закрываем всегда: исключение при декодировании иначе
                    // оставит ImageProxy открытым и анализ встанет навсегда.
                    try {
                        if (!disposed.get() && !resultPending.get()) {
                            val text = decode(image)
                            if (text != null && text != lastReported.get() && resultPending.compareAndSet(false, true)) {
                                lastReported.set(text)
                                mainHandler.post {
                                    var accepted = false
                                    try {
                                        accepted = !disposed.get() && acceptResult(text)
                                    } catch (error: Exception) {
                                        DiagnosticsLog.add("QR callback: ${error.javaClass.simpleName}")
                                        if (!disposed.get()) reportError(null)
                                    } finally {
                                        if (!accepted) {
                                            lastReported.compareAndSet(text, null)
                                            resultPending.set(false)
                                        }
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Битый кадр пропускаем; onError не дёргаем (спам на каждый кадр).
                    } finally {
                        image.close()
                    }
                }

                provider.unbindAll()
                try {
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis,
                    )
                } catch (error: Exception) {
                    DiagnosticsLog.add("QR bind: ${error.javaClass.simpleName}")
                    // Камера недоступна — экран непустой: вызывающий покажет ошибку
                    // и ручной ввод кода вместо пустой карточки.
                    if (!disposed.get()) reportError(null)
                }
                // Страховка на будущее: сегодня listener и dispose — один
                // main-поток (ранний return выше уже достаточен). Если
                // привязку перенесут на другой поток, проверка убережёт
                // от камеры без UI.
                if (disposed.get()) {
                    provider.unbindAll()
                }
            }, ContextCompat.getMainExecutor(ctx))

            previewView
        },
    )
}

private fun decode(image: ImageProxy): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val buffer = plane.buffer
    val data = ByteArray(buffer.remaining())
    buffer.get(data)

    val source = PlanarYUVLuminanceSource(
        data,
        plane.rowStride,
        image.height,
        0,
        0,
        image.width,
        image.height,
        false,
    )
    val bitmap = BinaryBitmap(HybridBinarizer(source))

    val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    return runCatching { reader.decode(bitmap).text }.getOrNull()
}
