package dev.dalapp.measure;

import android.app.Instrumentation;
import android.app.UiAutomation;
import android.os.Bundle;
import android.os.ParcelFileDescriptor.AutoCloseInputStream;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Disposable observer, outside both app processes. No screen text in the result. */
public final class HomeProbe extends Instrumentation {
    private Bundle args;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        this.args = args;
        start();
    }

    @Override public void onStart() {
        String app = args.getString("app");
        if (!"com.henry.dalapp".equals(app) && !"com.henry.dalapp.localcandidate".equals(app)) {
            throw new IllegalArgumentException();
        }
        UiAutomation ui = getUiAutomation();
        String command = "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "
                + app + "/com.henry.dalapp.MainActivity";
        long start = SystemClock.uptimeMillis();
        try (AutoCloseInputStream response = new AutoCloseInputStream(ui.executeShellCommand(command))) {
            String report = new String(response.readAllBytes(), StandardCharsets.UTF_8);
            if (!report.contains("LaunchState: COLD") || !report.contains(app)) {
                throw new IllegalStateException("Expected a cold start");
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        Bundle result = new Bundle();
        result.putLong("launch_ms", SystemClock.uptimeMillis() - start);
        AccessibilityNodeInfo button = await(ui, app, "action", start);
        result.putLong("ready_ms", SystemClock.uptimeMillis() - start);
        if (!button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            throw new IllegalStateException("Home action failed");
        }
        await(ui, app, "item", start);
        result.putLong("menu_ms", SystemClock.uptimeMillis() - start);
        finish(android.app.Activity.RESULT_OK, result);
    }

    private AccessibilityNodeInfo await(UiAutomation ui, String app, String key, long start) {
        String label = args.getString(key);
        while (SystemClock.uptimeMillis() - start < 20000) {
            ui.clearCache();
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            if (root != null && app.equals(String.valueOf(root.getPackageName()))) {
                AccessibilityNodeInfo target = find(root, label);
                if (target != null) return target;
            }
            SystemClock.sleep(32);
        }
        throw new IllegalStateException("No enabled " + key);
    }

    private AccessibilityNodeInfo find(AccessibilityNodeInfo node, String label) {
        if (node == null) return null;
        if (node.isVisibleToUser() && (label.equals(String.valueOf(node.getContentDescription()))
                || label.equals(String.valueOf(node.getText())))) {
            while (node != null && !node.isClickable()) node = node.getParent();
            return node != null && node.isEnabled() && node.isVisibleToUser() ? node : null;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = find(node.getChild(i), label);
            if (found != null) return found;
        }
        return null;
    }
}
