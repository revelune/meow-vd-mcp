package com.meowvd.daemon;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Rect;
import android.os.Build;
import android.util.SparseArray;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Manages app discovery, fullscreen launch on virtual display, 3-tier app pinning,
 * and multi-display accessibility UI hierarchy dumping.
 */
public final class AppAndUiController {
    private final Context context;
    private final Set<String> pinnedPackages = new HashSet<>();

    public AppAndUiController(Context context) {
        this.context = context;
    }

    public JSONArray listApps(String query, boolean includeSystem, int limit) {
        JSONArray arr = new JSONArray();
        PackageManager pm = context.getPackageManager();
        if (pm == null) return arr;

        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> list = pm.queryIntentActivities(intent, 0);
        String q = query != null ? query.toLowerCase().trim() : "";

        for (ResolveInfo ri : list) {
            if (arr.length() >= limit) break;
            String pkg = ri.activityInfo.packageName;
            boolean isSys = (ri.activityInfo.applicationInfo.flags & 1) != 0;
            if (!includeSystem && isSys) continue;
            String label = String.valueOf(ri.loadLabel(pm));
            if (!q.isEmpty() && !pkg.toLowerCase().contains(q) && !label.toLowerCase().contains(q)) {
                continue;
            }
            try {
                JSONObject o = new JSONObject();
                o.put("package_name", pkg);
                o.put("label", label);
                o.put("activity", ri.activityInfo.name);
                o.put("system", isSys);
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    public boolean launchApp(int displayId, String packageName, String activity, boolean forceStopFirst, boolean excludeFromRecents) {
        if (displayId <= 0 || packageName == null || packageName.isEmpty()) return false;
        if (forceStopFirst) {
            HiddenApi.runShellCmd("am", "force-stop", packageName);
        }
        try {
            PackageManager pm = context.getPackageManager();
            Intent launch = null;
            if (activity != null && !activity.isEmpty()) {
                launch = new Intent();
                launch.setClassName(packageName, activity);
            } else if (pm != null) {
                launch = pm.getLaunchIntentForPackage(packageName);
            }
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (excludeFromRecents) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
                }
                ActivityOptions opts = ActivityOptions.makeBasic();
                opts.setLaunchDisplayId(displayId);
                HiddenApi.setLaunchWindowingModeFullscreen(opts);
                context.startActivity(launch, opts.toBundle());
                return true;
            }
        } catch (Throwable ignored) {}
        // Reliable shell fallback: am start --display <id> --windowingMode 1
        String comp = (activity != null && !activity.isEmpty()) ? (packageName + "/" + activity) : packageName;
        String out = HiddenApi.runShellCmd(
            "am", "start", "--display", String.valueOf(displayId),
            "--windowingMode", "1", "-n", comp
        );
        return !out.contains("Error");
    }

    public void setPinned(String packageName, boolean pinned) {
        synchronized (pinnedPackages) {
            if (pinned) pinnedPackages.add(packageName);
            else pinnedPackages.remove(packageName);
        }
    }

    public List<String> getPinnedPackages() {
        synchronized (pinnedPackages) {
            return new ArrayList<>(pinnedPackages);
        }
    }

    public JSONObject dumpUiTree(int displayId, int maxDepth, boolean includeInvisible) {
        JSONObject root = new JSONObject();
        try {
            root.put("display_id", displayId);
            JSONArray windowsArr = new JSONArray();
            // Reflection lookup of UiAutomationConnection + UiAutomation for multi-display API 30+
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    Class<?> connCls = Class.forName("android.app.UiAutomationConnection");
                    Object conn = connCls.getDeclaredConstructor().newInstance();
                    Class<?> uiAutoCls = Class.forName("android.app.UiAutomation");
                    Object uiAuto = uiAutoCls
                        .getDeclaredConstructor(android.os.Looper.class, Class.forName("android.app.IUiAutomationConnection"))
                        .newInstance(android.os.Looper.getMainLooper(), conn);
                    // connect(FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1)
                    uiAutoCls.getMethod("connect", int.class).invoke(uiAuto, 1);
                    try {
                        @SuppressWarnings("unchecked")
                        SparseArray<List<AccessibilityWindowInfo>> all =
                            (SparseArray<List<AccessibilityWindowInfo>>) uiAutoCls.getMethod("getWindowsOnAllDisplays").invoke(uiAuto);
                        List<AccessibilityWindowInfo> wins = all != null ? all.get(displayId) : null;
                        if (wins != null) {
                            for (AccessibilityWindowInfo w : wins) {
                                AccessibilityNodeInfo node = w.getRoot();
                                if (node != null) {
                                    windowsArr.put(serializeNode(node, 0, maxDepth, includeInvisible));
                                    node.recycle();
                                }
                            }
                        }
                    } finally {
                        try { uiAutoCls.getMethod("disconnect").invoke(uiAuto); } catch (Throwable ignored) {}
                    }
                } catch (Throwable t) {
                    root.put("warning", "UiAutomation unavailable: " + t.getMessage());
                }
            }
            root.put("windows", windowsArr);
        } catch (Throwable ignored) {}
        return root;
    }

    private JSONObject serializeNode(AccessibilityNodeInfo node, int depth, int maxDepth, boolean includeInvisible) {
        JSONObject o = new JSONObject();
        try {
            if (!includeInvisible && !node.isVisibleToUser()) return o;
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            o.put("class", node.getClassName() != null ? node.getClassName().toString() : "");
            o.put("text", node.getText() != null ? node.getText().toString() : "");
            o.put("desc", node.getContentDescription() != null ? node.getContentDescription().toString() : "");
            o.put("res_id", node.getViewIdResourceName() != null ? node.getViewIdResourceName() : "");
            o.put("clickable", node.isClickable());
            o.put("bounds", new JSONArray(new int[]{r.left, r.top, r.right, r.bottom}));
            if (depth < maxDepth && node.getChildCount() > 0) {
                JSONArray children = new JSONArray();
                for (int i = 0; i < node.getChildCount(); i++) {
                    AccessibilityNodeInfo c = node.getChild(i);
                    if (c != null) {
                        JSONObject cj = serializeNode(c, depth + 1, maxDepth, includeInvisible);
                        if (cj.length() > 0) children.put(cj);
                        c.recycle();
                    }
                }
                if (children.length() > 0) o.put("children", children);
            }
        } catch (Throwable ignored) {}
        return o;
    }
}
