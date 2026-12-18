package dev.trainchat.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import android.app.Instrumentation;
import android.content.Context;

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
}
