package dev.trainchat.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.app.UiAutomation;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Method;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

@RunWith(AndroidJUnit4.class)
public final class TrainChatActivityLaunchTest {
    @Test
    public void launchesRustActivityInExpectedTargetPackage() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context targetContext = instrumentation.getTargetContext();
        assertEquals("dev.trainchat.app", targetContext.getPackageName());

        ActivityScenario<TrainChatActivity> scenario =
                ActivityScenario.launch(TrainChatActivity.class);
        try {
            scenario.onActivity(activity -> {
                assertEquals("dev.trainchat.app", activity.getPackageName());
                assertFalse(activity.isFinishing());
            });
        } finally {
            scenario.close();
        }
    }

    @Test
    public void diagnosticsShareIntentCarriesOnlySanitizedExportText() {
        String export = "[12:00:00] WARN operation: operation_failed\n"
                + "[12:00:01] INFO peer [redacted]:8988";
        Intent intent = NativeBridge.createShareIntent("TrainChat log", export);

        assertEquals(Intent.ACTION_SEND, intent.getAction());
        assertEquals("text/plain", intent.getType());
        assertEquals("TrainChat log", intent.getStringExtra(Intent.EXTRA_SUBJECT));
        String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
        assertNotNull(shared);
        assertEquals(export, shared);
        assertFalse(shared.contains("operation_failed_PRIVATE"));
        assertFalse(shared.contains("192.0.2.41"));
    }

    @Test
    public void repeatedActivityCreationReinitializesRustBridgeSafely() {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        for (int attempt = 0; attempt < 3; attempt++) {
            ActivityScenario<TrainChatActivity> scenario =
                    ActivityScenario.launch(TrainChatActivity.class);
            try {
                scenario.onActivity(activity -> {
                    assertEquals("dev.trainchat.app", activity.getPackageName());
                    assertFalse(activity.isFinishing());
                });
            } finally {
                scenario.close();
                instrumentation.waitForIdleSync();
            }
        }
    }

    @Test
    public void javaExceptionMarkerDoesNotReachKeyErrorOrLogcat() throws Exception {
        String marker = "JAVA_EXCEPTION_SYNTHETIC_9f7d";
        Method rememberKeyError = NativeBridge.class.getDeclaredMethod(
                "rememberKeyError", String.class, Throwable.class);
        rememberKeyError.setAccessible(true);
        rememberKeyError.invoke(
                null, "synthetic operation", new IllegalArgumentException(marker));

        String lastError = NativeBridge.lastKeyError();
        assertEquals("synthetic operation:IllegalArgumentException", lastError);
        assertFalse(lastError.contains(marker));

        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        ParcelFileDescriptor output = automation.executeShellCommand(
                "logcat -d -t 2000 -s TrainChatKeystore:E");
        StringBuilder logcat = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new ParcelFileDescriptor.AutoCloseInputStream(output), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                logcat.append(line).append('\n');
            }
        }
        assertFalse(logcat.toString().contains(marker));
        assertTrue(logcat.toString().contains("synthetic operation:IllegalArgumentException"));
    }
}
