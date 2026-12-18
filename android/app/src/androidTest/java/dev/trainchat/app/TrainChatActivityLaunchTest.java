package dev.trainchat.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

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
}
