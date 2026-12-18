package dev.trainchat.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.UiAutomation;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * B02.1: дерево доступности Slint видно через Accessibility Framework:
 * кнопки/поля находятся по стабильному resource-id (не зависит от локали),
 * имеют роль и непустую подпись, а ACTION_CLICK управляет навигацией.
 */
@RunWith(AndroidJUnit4.class)
public final class TrainChatAccessibilityTest {
    private static final String PKG = "dev.trainchat.app:id/";

    @Test
    public void accessibilityTreeExposesHomeCreateJoinAndComposer() throws Exception {
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        grant(automation, "android.permission.NEARBY_WIFI_DEVICES");
        grant(automation, "android.permission.ACCESS_FINE_LOCATION");
        grant(automation, "android.permission.ACCESS_COARSE_LOCATION");
        grant(automation, "android.permission.POST_NOTIFICATIONS");

        ActivityScenario<TrainChatActivity> scenario =
                ActivityScenario.launch(TrainChatActivity.class);
        try {
            AccessibilityNodeInfo start = waitForNode(automation, PKG + "home_start", 15000);
            assertNotNull("кнопка Start на Home не найдена в дереве доступности", start);
            assertEquals("android.widget.Button", start.getClassName().toString());
            assertNotNull(start.getContentDescription());
            assertFalse(start.getContentDescription().toString().isEmpty());
            assertTrue(start.isClickable());
            assertTrue(start.performAction(AccessibilityNodeInfo.ACTION_CLICK));

            AccessibilityNodeInfo createRoom = waitForNode(automation, PKG + "sheet_create_room", 5000);
            assertNotNull("кнопка Create room в sheet не найдена", createRoom);
            assertEquals("android.widget.Button", createRoom.getClassName().toString());
            assertFalse(createRoom.getContentDescription().toString().isEmpty());
            assertTrue(createRoom.performAction(AccessibilityNodeInfo.ACTION_CLICK));

            AccessibilityNodeInfo join = waitForNode(automation, PKG + "create_join", 5000);
            assertNotNull("кнопка Join на экране Create не найдена", join);
            assertTrue(join.performAction(AccessibilityNodeInfo.ACTION_CLICK));

            AccessibilityNodeInfo toggle = waitForNode(automation, PKG + "join_toggle_methods", 5000);
            assertNotNull("кнопка других способов на экране Join не найдена", toggle);
            assertTrue(toggle.performAction(AccessibilityNodeInfo.ACTION_CLICK));

            AccessibilityNodeInfo code = waitForNode(automation, PKG + "join_code", 5000);
            assertNotNull("поле кода комнаты на экране Join не найдено", code);
            assertEquals("android.widget.EditText", code.getClassName().toString());
            assertNotNull(code.getContentDescription());
            assertFalse(code.getContentDescription().toString().isEmpty());
            assertTrue(code.isClickable());

            String state = waitForState("\"screen\":\"join\"", 5000);
            assertTrue(state.contains("\"screen\":\"join\""));
            assertTrue(state.contains("\"phase\":\"Idle\""));

            // Host: Create room → экран комнаты → чат с полем сообщения.
            AccessibilityNodeInfo back = waitForNode(automation, PKG + "back", 5000);
            assertNotNull("кнопка Back не найдена", back);
            assertTrue(back.performAction(AccessibilityNodeInfo.ACTION_CLICK));
            AccessibilityNodeInfo create = waitForNode(automation, PKG + "create_room", 5000);
            assertNotNull("кнопка Create room на экране Create не найдена", create);
            assertTrue(create.performAction(AccessibilityNodeInfo.ACTION_CLICK));

            AccessibilityNodeInfo closeRoom = waitForNode(automation, PKG + "create_close_room", 8000);
            assertNotNull("экран открытой комнаты не появился", closeRoom);
            String hostingState = waitForState("\"phase\":\"Hosting\"", 5000);
            assertTrue(hostingState.contains("\"role\":\"host\""));
            assertTrue(hostingState.contains("\"has_session\":true"));

            Intent openChat = new Intent("dev.trainchat.app.OPEN_CHAT")
                    .setClass(InstrumentationRegistry.getInstrumentation().getTargetContext(),
                            TrainChatActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
            InstrumentationRegistry.getInstrumentation().getTargetContext().startActivity(openChat);

            AccessibilityNodeInfo message = waitForNode(automation, PKG + "chat_message", 5000);
            assertNotNull("поле сообщения в чате не найдено", message);
            assertEquals("android.widget.EditText", message.getClassName().toString());
            assertFalse(message.getContentDescription().toString().isEmpty());
            AccessibilityNodeInfo send = waitForNode(automation, PKG + "chat_send", 5000);
            assertNotNull("кнопка отправки сообщения не найдена", send);
            assertEquals("android.widget.Button", send.getClassName().toString());
            assertFalse("пустой чат: отправка должна быть disabled", send.isEnabled());
            assertFalse("disabled-кнопка не должна принимать ACTION_CLICK",
                    send.performAction(AccessibilityNodeInfo.ACTION_CLICK));
            String chatState = waitForState("\"screen\":\"chat\"", 5000);
            assertTrue(chatState.contains("\"screen\":\"chat\""));

            // Завершаем сессию, чтобы не оставлять сохранённую комнату для
            // следующих запусков на том же AVD.
            AccessibilityNodeInfo disconnect = waitForNode(automation, PKG + "chat_disconnect", 5000);
            assertNotNull("кнопка отключения в чате не найдена", disconnect);
            assertTrue(disconnect.performAction(AccessibilityNodeInfo.ACTION_CLICK));
            AccessibilityNodeInfo confirm = waitForNode(automation, PKG + "dialog_confirm", 5000);
            assertNotNull("кнопка подтверждения отключения не найдена", confirm);
            assertTrue(confirm.performAction(AccessibilityNodeInfo.ACTION_CLICK));
            String finalState = waitForState("\"has_session\":false", 5000);
            assertTrue(finalState.contains("\"has_session\":false"));
        } finally {
            // Best-effort уборка сохранённой сессии, если тест упал до
            // штатного отключения: иначе следующий запуск на том же AVD
            // восстановит комнату и не покажет Home.
            try {
                String state = DebugStateBridge.readState();
                if (state != null && state.contains("\"has_session\":true")) {
                    Intent openChat = new Intent("dev.trainchat.app.OPEN_CHAT")
                            .setClass(InstrumentationRegistry.getInstrumentation()
                                            .getTargetContext(),
                                    TrainChatActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                    InstrumentationRegistry.getInstrumentation()
                            .getTargetContext().startActivity(openChat);
                    AccessibilityNodeInfo disconnect =
                            waitForNode(automation, PKG + "chat_disconnect", 3000);
                    if (disconnect != null
                            && disconnect.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        AccessibilityNodeInfo confirm =
                                waitForNode(automation, PKG + "dialog_confirm", 3000);
                        if (confirm != null) {
                            confirm.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        }
                        waitForState("\"has_session\":false", 3000);
                    }
                }
            } catch (Throwable ignored) {
                // уборка состояния не должна маскировать исходный сбой
            }
            // NativeActivity после OPEN_CHAT может не дойти до DESTROYED в
            // ActivityScenario.close(); завершаем задачу и не ждём таймаут.
            try {
                scenario.onActivity(activity -> activity.finishAndRemoveTask());
            } catch (Throwable ignored) {
                // процесс instrumentation завершится вместе с тестом
            }
        }
    }

    private static void grant(UiAutomation automation, String permission) {
        try {
            ParcelFileDescriptor pfd = automation.executeShellCommand(
                    "pm grant " + "dev.trainchat.app" + " " + permission);
            try (ParcelFileDescriptor.AutoCloseInputStream in =
                         new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
                while (in.read() != -1) {
                    // drain
                }
            }
        } catch (Exception ignored) {
            // разрешение может отсутствовать на другой версии API
        }
    }

    private static AccessibilityNodeInfo waitForNode(
            UiAutomation automation, String resourceId, long timeoutMs) throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        do {
            AccessibilityNodeInfo root = automation.getRootInActiveWindow();
            AccessibilityNodeInfo found = findById(root, resourceId);
            if (found != null) {
                return found;
            }
            Thread.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        return null;
    }

    private static AccessibilityNodeInfo findById(AccessibilityNodeInfo node, String resourceId) {
        if (node == null) {
            return null;
        }
        String id = node.getViewIdResourceName();
        if (resourceId.equals(id)) {
            return node;
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            AccessibilityNodeInfo found = findById(child, resourceId);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static String waitForState(String needle, long timeoutMs) throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        String state = "";
        do {
            state = DebugStateBridge.readState();
            if (state != null && state.contains(needle)) {
                return state;
            }
            Thread.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        return state == null ? "" : state;
    }
}
