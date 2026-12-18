package dev.trainchat.app;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/**
 * B02: хост-представление и виртуальное дерево доступности Slint.
 *
 * Slint рисует интерфейс в NativeActivity без обычных Android-виджетов, поэтому
 * дерево accessibility строится в Rust (Slint items → JSON-снимок) и отдаётся
 * здесь через {@code AccessibilityNodeProvider}: узлы видны UI Automator и
 * TalkBack. Стабильный {@code resource-id} берётся из Slint {@code accessible-id}
 * и не зависит от локали, подпись ({@code content-desc}) локализуется.
 * Представление прозрачно для касаний: NativeActivity получает ввод из
 * нативной очереди.
 */
final class AccessibilityBridge {
    /** Хост текущей Activity; читается также из потока Rust (JNI). */
    private static volatile HostView sHostView;

    private static native String nativeSnapshot();

    private static native boolean nativeAction(int virtualViewId, String action, String argument);

    private AccessibilityBridge() {}

    static void install(Activity activity) {
        HostView previous = sHostView;
        if (previous != null) {
            removeFromParent(previous);
        }
        HostView host = new HostView(activity);
        host.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        host.setFocusable(false);
        host.setClickable(false);
        host.setContentDescription(null);
        activity.addContentView(host, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        sHostView = host;
    }

    /**
     * Снимает хост при завершении Activity, чтобы следующий запуск в том же
     * процессе получил новое представление, а старое не удерживало Activity.
     */
    static void uninstall(Activity activity) {
        HostView host = sHostView;
        if (host == null || host.getContext() != activity) {
            return;
        }
        sHostView = null;
        removeFromParent(host);
    }

    private static void removeFromParent(View view) {
        ViewParent parent = view.getParent();
        if (parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(view);
        }
    }

    public static View hostView() {
        return sHostView;
    }

    /**
     * Смещение начала окна (DecorView) относительно хост-представления, в
     * физических пикселях. Границы узлов в снимке заданы относительно хоста,
     * а координаты Slint — относительно окна.
     */
    public static int[] windowOriginInHost(View host) {
        int[] hostLocation = new int[2];
        host.getLocationOnScreen(hostLocation);
        int[] windowLocation = new int[2];
        host.getRootView().getLocationOnScreen(windowLocation);
        return new int[] {
                windowLocation[0] - hostLocation[0],
                windowLocation[1] - hostLocation[1]
        };
    }

    /** Уведомляет Accessibility Framework об изменении дерева (с потока Rust). */
    public static void notifyTreeChanged() {
        HostView host = sHostView;
        if (host != null) {
            host.post(host::sendContentChanged);
        }
    }

    private static final class HostView extends View {
        private final Provider provider = new Provider();

        HostView(Activity activity) {
            super(activity);
        }

        @Override
        public AccessibilityNodeProvider getAccessibilityNodeProvider() {
            return provider;
        }

        void sendContentChanged() {
            sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        }
    }

    private static final class Provider extends AccessibilityNodeProvider {
        @Override
        public AccessibilityNodeInfo createAccessibilityNodeInfo(int virtualViewId) {
            HostView host = sHostView;
            if (host == null) {
                return null;
            }
            Snapshot snapshot = readSnapshot();
            if (snapshot == null) {
                return null;
            }
            if (virtualViewId == HOST_VIEW_ID) {
                AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(host, HOST_VIEW_ID);
                info.setPackageName(host.getContext().getPackageName());
                info.setClassName("android.view.ViewGroup");
                info.setContentDescription("TrainChat");
                info.setVisibleToUser(true);
                int[] location = new int[2];
                host.getLocationOnScreen(location);
                info.setBoundsInScreen(new Rect(
                        location[0], location[1],
                        location[0] + host.getWidth(), location[1] + host.getHeight()));
                int root = snapshot.json.optInt("root", 0);
                if (root != 0) {
                    info.addChild(host, root);
                }
                return info;
            }
            JSONObject node = snapshot.nodes.get(virtualViewId);
            if (node == null) {
                return null;
            }
            return buildNode(host, node);
        }

        @Override
        public boolean performAction(int virtualViewId, int action, Bundle arguments) {
            String name;
            switch (action) {
                case AccessibilityNodeInfo.ACTION_CLICK:
                    name = "click";
                    break;
                case AccessibilityNodeInfo.ACTION_FOCUS:
                    name = "focus";
                    break;
                case AccessibilityNodeInfo.ACTION_SET_TEXT:
                    name = "setText";
                    break;
                case AccessibilityNodeInfo.ACTION_SCROLL_FORWARD:
                    name = "increment";
                    break;
                case AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD:
                    name = "decrement";
                    break;
                case AccessibilityNodeInfo.ACTION_EXPAND:
                    name = "expand";
                    break;
                default:
                    return false;
            }
            HostView host = sHostView;
            if (host == null) {
                return false;
            }
            Snapshot snapshot = readSnapshot();
            if (snapshot == null) {
                return false;
            }
            JSONObject node = snapshot.nodes.get(virtualViewId);
            if (node == null) {
                return false;
            }
            if (!node.optBoolean("enabled", false)) {
                return false;
            }
            if (!hasAction(node, name)) {
                return false;
            }
            String argument = "";
            if ("setText".equals(name) && arguments != null) {
                CharSequence text = arguments.getCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE);
                if (text != null) {
                    argument = text.toString();
                }
            }
            return nativeAction(virtualViewId, name, argument);
        }

        @Override
        public AccessibilityNodeInfo findFocus(int focus) {
            HostView host = sHostView;
            if (host == null) {
                return null;
            }
            Snapshot snapshot = readSnapshot();
            if (snapshot == null) {
                return null;
            }
            int focused = snapshot.json.optInt("focus", 0);
            if (focused == 0) {
                return null;
            }
            JSONObject node = snapshot.nodes.get(focused);
            if (node == null) {
                return null;
            }
            AccessibilityNodeInfo info = buildNode(host, node);
            if (info != null) {
                info.setFocused(true);
            }
            return info;
        }
    }

    /** Разобранный снимок: дерево и индекс узлов по виртуальному id. */
    private static final class Snapshot {
        final JSONObject json;
        final Map<Integer, JSONObject> nodes;

        Snapshot(JSONObject json, Map<Integer, JSONObject> nodes) {
            this.json = json;
            this.nodes = nodes;
        }
    }

    private static final Object SNAPSHOT_LOCK = new Object();
    private static String sSnapshotRaw = "";
    private static Snapshot sSnapshot;

    private static Snapshot readSnapshot() {
        String raw;
        try {
            raw = nativeSnapshot();
        } catch (Exception e) {
            return null;
        }
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        synchronized (SNAPSHOT_LOCK) {
            if (raw.equals(sSnapshotRaw) && sSnapshot != null) {
                return sSnapshot;
            }
            try {
                JSONObject json = new JSONObject(raw);
                Map<Integer, JSONObject> nodes = new HashMap<>();
                JSONArray array = json.optJSONArray("nodes");
                if (array != null) {
                    for (int i = 0; i < array.length(); i++) {
                        JSONObject node = array.optJSONObject(i);
                        if (node != null) {
                            nodes.put(node.optInt("id", 0), node);
                        }
                    }
                }
                Snapshot snapshot = new Snapshot(json, nodes);
                sSnapshotRaw = raw;
                sSnapshot = snapshot;
                return snapshot;
            } catch (Exception e) {
                return null;
            }
        }
    }

    private static boolean hasAction(JSONObject node, String name) {
        JSONArray actions = node.optJSONArray("actions");
        if (actions == null) {
            return false;
        }
        for (int i = 0; i < actions.length(); i++) {
            if (name.equals(actions.optString(i, ""))) {
                return true;
            }
        }
        return false;
    }

    private static AccessibilityNodeInfo buildNode(HostView host, JSONObject node) {
        int id = node.optInt("id", 0);
        int[] hostLocation = new int[2];
        host.getLocationOnScreen(hostLocation);
        String packageName = host.getContext().getPackageName();
        AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(host, id);
        info.setPackageName(packageName);
        info.setClassName(node.optString("className", "android.view.View"));

        JSONArray bounds = node.optJSONArray("bounds");
        if (bounds != null && bounds.length() == 4) {
            info.setBoundsInScreen(new Rect(
                    hostLocation[0] + bounds.optInt(0, 0),
                    hostLocation[1] + bounds.optInt(1, 0),
                    hostLocation[0] + bounds.optInt(2, 0),
                    hostLocation[1] + bounds.optInt(3, 0)));
        }

        String label = node.optString("label", "");
        if (!label.isEmpty()) {
            info.setContentDescription(label);
        }
        String text = node.optString("text", "");
        if (!text.isEmpty()) {
            info.setText(text);
        }
        String hint = node.optString("hint", "");
        if (!hint.isEmpty()) {
            info.setHintText(hint);
        }
        info.setEnabled(node.optBoolean("enabled", true));
        info.setClickable(node.optBoolean("clickable", false));
        info.setFocusable(node.optBoolean("focusable", false));
        info.setCheckable(node.optBoolean("checkable", false));
        info.setChecked(node.optBoolean("checked", false));
        info.setEditable(node.optBoolean("editable", false));
        info.setPassword(node.optBoolean("password", false));
        info.setSelected(node.optBoolean("selected", false));
        info.setVisibleToUser(node.optBoolean("visible", true));

        String resourceId = node.optString("resourceId", "");
        if (!resourceId.isEmpty()) {
            info.setViewIdResourceName(packageName + ":id/" + resourceId);
        }

        int parent = node.optInt("parent", -1);
        if (parent == -1) {
            info.setParent(host);
        } else {
            info.setParent(host, parent);
        }
        JSONArray children = node.optJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.length(); i++) {
                int child = children.optInt(i, 0);
                if (child != 0) {
                    info.addChild(host, child);
                }
            }
        }

        JSONArray actions = node.optJSONArray("actions");
        if (actions != null) {
            for (int i = 0; i < actions.length(); i++) {
                String action = actions.optString(i, "");
                switch (action) {
                    case "click":
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
                        break;
                    case "focus":
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_FOCUS);
                        break;
                    case "setText":
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT);
                        break;
                    case "increment":
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
                        break;
                    case "decrement":
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
                        break;
                    case "expand":
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND);
                        break;
                    default:
                        break;
                }
            }
        }
        return info;
    }
}
