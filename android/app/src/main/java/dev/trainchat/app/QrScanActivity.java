package dev.trainchat.app;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.Image;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.annotation.OptIn;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ExperimentalGetImage;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Сканирование QR-кода камерой (CameraX + ZXing core). */
public class QrScanActivity extends ComponentActivity {
    public static final String EXTRA_CODE = "code";
    private static final int REQUEST_CAMERA = 4101;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private PreviewView previewView;
    private ProcessCameraProvider cameraProvider;
    private ExecutorService analysisExecutor;
    private volatile boolean finished = false;
    private long lastScanAt = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        previewView = new PreviewView(this);
        root.addView(previewView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        TextView hint = new TextView(this);
        hint.setText("Наведите камеру на QR-код TrainChat");
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        hint.setGravity(Gravity.CENTER);
        hint.setBackgroundColor(0x99000000);
        int pad = Math.round(16 * getResources().getDisplayMetrics().density);
        hint.setPadding(pad, pad, pad, pad * 2);
        FrameLayout.LayoutParams hintParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        hintParams.gravity = Gravity.BOTTOM;
        root.addView(hint, hintParams);
        setContentView(root);

        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, REQUEST_CAMERA);
        } else {
            startCamera();
        }
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CAMERA) {
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startCamera();
            } else {
                Toast.makeText(this, "Нужно разрешение камеры", Toast.LENGTH_SHORT).show();
                finish();
            }
        }
    }

    private void startCamera() {
        final android.content.Context context = this;
        android.os.Handler handler = mainHandler;
        ProcessCameraProvider.getInstance(this).addListener(() -> {
            try {
                cameraProvider = ProcessCameraProvider.getInstance(context).get();
                Preview preview = new Preview.Builder().build();
                preview.setSurfaceProvider(previewView.getSurfaceProvider());
                ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build();
                analysisExecutor = Executors.newSingleThreadExecutor();
                analysis.setAnalyzer(analysisExecutor, this::analyze);
                cameraProvider.unbindAll();
                cameraProvider.bindToLifecycle(
                        this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis);
            } catch (Exception error) {
                Toast.makeText(
                        this, "Камера недоступна: " + error.getMessage(), Toast.LENGTH_SHORT).show();
                finish();
            }
        }, command -> handler.post(command));
    }

    @OptIn(markerClass = ExperimentalGetImage.class)
    private void analyze(ImageProxy imageProxy) {
        if (finished) {
            imageProxy.close();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastScanAt < 140) {
            imageProxy.close();
            return;
        }
        lastScanAt = now;
        try {
            Image image = imageProxy.getImage();
            if (image == null) return;
            ImageProxy.PlaneProxy plane = imageProxy.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int width = imageProxy.getWidth();
            int height = imageProxy.getHeight();
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();
            if (width <= 0 || height <= 0) return;
            byte[] data = new byte[width * height];
            if (pixelStride == 1 && rowStride == width && buffer.limit() >= width * height) {
                buffer.position(0);
                buffer.get(data, 0, width * height);
            } else {
                int limit = buffer.limit();
                for (int y = 0; y < height; y++) {
                    int rowStart = y * rowStride;
                    if (rowStart + (width - 1) * pixelStride >= limit) break;
                    int dest = y * width;
                    for (int x = 0; x < width; x++) {
                        data[dest + x] = buffer.get(rowStart + x * pixelStride);
                    }
                }
            }
            PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(
                    data, width, height, 0, 0, width, height, false);
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
            MultiFormatReader reader = new MultiFormatReader();
            Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
            hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
            reader.setHints(hints);
            Result result = reader.decodeWithState(bitmap);
            String text = result.getText();
            if (text != null && !text.isEmpty()) {
                finished = true;
                runOnUiThread(() -> {
                    Intent resultIntent = new Intent();
                    resultIntent.putExtra(EXTRA_CODE, text);
                    setResult(RESULT_OK, resultIntent);
                    finish();
                });
            }
        } catch (NotFoundException ignored) {
        } catch (Exception ignored) {
        } finally {
            imageProxy.close();
        }
    }

    @Override
    protected void onDestroy() {
        finished = true;
        if (cameraProvider != null) {
            try {
                cameraProvider.unbindAll();
            } catch (Exception ignored) {
            }
            cameraProvider = null;
        }
        if (analysisExecutor != null) {
            analysisExecutor.shutdownNow();
            analysisExecutor = null;
        }
        super.onDestroy();
    }
}
