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
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Manages app discovery, fullscreen launch on virtual display, active task-escape prevention
 * (pre-launch migration + post-launch escort + continuous pin watchdog),
 * and multi-display accessibility UI hierarchy dumping.
 */
public final class AppAndUiController {
    private static final long LAUNCH_ESCORT_WINDOW_MS = 4_000L;
    private static final long PASSWORD_SCAN_TIMEOUT_MS = 800L;
    private static final int MAX_PASSWORD_SCAN_DEPTH = 12;
    private static final int MAX_PASSWORD_SCAN_NODES = 250;

    private final Context context;
    private final Set<String> pinnedPackages = new HashSet<>();
    private final Map<String, Long> launchingEscortUntil = new ConcurrentHashMap<>();
    private final ScheduledExecutorService watchdogExec;
    private final ExecutorService uiScanExec;
    private final Object uiAutoLock = new Object();
    private volatile int activeVirtualDisplayId = -1;

    public AppAndUiController(Context context) {
        this.context = context;
        this.watchdogExec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "meow-vd-pin-watchdog");
            t.setDaemon(true);
            return t;
        });
        this.uiScanExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "meow-vd-sensitive-scan");
            t.setDaemon(true);
            return t;
        });
        this.watchdogExec.scheduleAtFixedRate(this::enforceTaskContainment, 1200, 1200, TimeUnit.MILLISECONDS);
    }

    public void setActiveDisplayId(int displayId) {
        this.activeVirtualDisplayId = displayId;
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
        this.activeVirtualDisplayId = displayId;

        if (forceStopFirst) {
            HiddenApi.runShellCmd("am", "force-stop", packageName);
        } else {
            // Pull any existing task of this package off the main display BEFORE launching
            // so singleTask/affinity-reusing apps do not pop up on display 0.
            pullPackageTasksToDisplay(packageName, displayId);
        }

        // Guard against Splash->Main Activity escapes during startup.
        launchingEscortUntil.put(packageName, System.currentTimeMillis() + LAUNCH_ESCORT_WINDOW_MS);

        String resolvedActivity = activity;
        if (resolvedActivity == null || resolvedActivity.isEmpty()) {
            resolvedActivity = resolveLauncherActivity(packageName);
        }

        boolean launched = false;
        try {
            PackageManager pm = context.getPackageManager();
            Intent launch = null;
            if (resolvedActivity != null && !resolvedActivity.isEmpty()) {
                launch = new Intent(Intent.ACTION_MAIN);
                launch.addCategory(Intent.CATEGORY_LAUNCHER);
                launch.setClassName(packageName, resolvedActivity);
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
                launched = true;
            }
        } catch (Throwable ignored) {}

        if (!launched) {
            // Reliable shell fallback: always resolve explicit component (-n pkg/cls) for Android 14-17.
            String comp = null;
            if (resolvedActivity != null && !resolvedActivity.isEmpty()) {
                comp = packageName + "/" + resolvedActivity;
            } else {
                String resolved = HiddenApi.runShellCmd(
                    "cmd", "package", "resolve-activity", "--brief",
                    "-a", Intent.ACTION_MAIN,
                    "-c", Intent.CATEGORY_LAUNCHER,
                    packageName
                );
                String[] lines = resolved.split("\n");
                for (int i = lines.length - 1; i >= 0; i--) {
                    String line = lines[i].trim();
                    if (line.contains("/") && !line.contains(" ")) {
                        comp = line;
                        break;
                    }
                }
            }
            String out;
            if (comp != null && !comp.isEmpty()) {
                out = HiddenApi.runShellCmd(
                    "am", "start", "--display", String.valueOf(displayId),
                    "--windowingMode", "1", "-n", comp
                );
            } else {
                out = HiddenApi.runShellCmd(
                    "am", "start", "--display", String.valueOf(displayId),
                    "--windowingMode", "1",
                    "-a", Intent.ACTION_MAIN,
                    "-c", Intent.CATEGORY_LAUNCHER,
                    "-p", packageName
                );
            }
            launched = !out.contains("Error") && !out.contains("Exception");
        }

        if (launched) {
            // Fast follow-up pulls right after launch (handles Splash -> Main jumps).
            schedulePostLaunchEscort(packageName, displayId);
        }
        return launched;
    }

    private String resolveLauncherActivity(String packageName) {
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) return null;
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            intent.setPackage(packageName);
            List<ResolveInfo> list = pm.queryIntentActivities(intent, 0);
            if (list != null && !list.isEmpty() && list.get(0).activityInfo != null) {
                return list.get(0).activityInfo.name;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void schedulePostLaunchEscort(String packageName, int displayId) {
        long[] delaysMs = new long[]{250L, 750L, 1500L};
        for (long d : delaysMs) {
            try {
                watchdogExec.schedule(() -> pullPackageTasksToDisplay(packageName, displayId), d, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {}
        }
    }

    private void enforceTaskContainment() {
        int displayId = this.activeVirtualDisplayId;
        if (displayId <= 0) return;
        long now = System.currentTimeMillis();
        Set<String> targets = new HashSet<>();
        synchronized (pinnedPackages) {
            targets.addAll(pinnedPackages);
        }
        for (Map.Entry<String, Long> e : launchingEscortUntil.entrySet()) {
            if (e.getValue() >= now) {
                targets.add(e.getKey());
            } else {
                launchingEscortUntil.remove(e.getKey());
            }
        }
        if (targets.isEmpty()) return;
        for (String pkg : targets) {
            pullPackageTasksToDisplay(pkg, displayId);
        }
    }

    /**
     * Moves any root task belonging to packageName that escaped to another display back onto targetDisplayId.
     * Uses IActivityTaskManager reflection (Android 10-17) with shell fallback.
     */
    public int pullPackageTasksToDisplay(String packageName, int targetDisplayId) {
        if (packageName == null || packageName.isEmpty() || targetDisplayId <= 0) return 0;
        int moved = 0;
        try {
            Object atm = getActivityTaskManager();
            if (atm == null) return 0;
            List<?> tasks = getAllRootTaskInfos(atm);
            if (tasks == null) return 0;
            Method moveMethod = findMoveRootTaskMethod(atm.getClass());
            if (moveMethod == null) return 0;

            for (Object info : tasks) {
                if (info == null) continue;
                int taskDisplayId = readIntField(info, "displayId", -1);
                if (taskDisplayId == targetDisplayId || taskDisplayId < 0) continue;
                String pkg = extractTaskPackage(info);
                if (!packageName.equals(pkg)) continue;
                int taskId = readIntField(info, "taskId", -1);
                if (taskId <= 0) continue;
                try {
                    moveMethod.invoke(atm, taskId, targetDisplayId);
                    moved++;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return moved;
    }

    private Object getActivityTaskManager() {
        try {
            Class<?> atmCls = Class.forName("android.app.ActivityTaskManager");
            return atmCls.getMethod("getService").invoke(null);
        } catch (Throwable ignored) {
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                Object binder = sm.getMethod("getService", String.class).invoke(null, "activity_task");
                Class<?> stub = Class.forName("android.app.IActivityTaskManager$Stub");
                return stub.getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
            } catch (Throwable ignored2) {
                return null;
            }
        }
    }

    private List<?> getAllRootTaskInfos(Object atm) {
        String[] candidates = new String[]{"getAllRootTaskInfos", "getAllStackInfos"};
        for (String name : candidates) {
            try {
                Object res = atm.getClass().getMethod(name).invoke(atm);
                if (res instanceof List<?>) return (List<?>) res;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private Method findMoveRootTaskMethod(Class<?> cls) {
        String[] candidates = new String[]{"moveRootTaskToDisplay", "moveStackToDisplay"};
        for (String name : candidates) {
            try {
                return cls.getMethod(name, int.class, int.class);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private String extractTaskPackage(Object taskInfo) {
        try {
            Object top = readObjectField(taskInfo, "topActivity");
            if (top != null) {
                Object pkg = top.getClass().getMethod("getPackageName").invoke(top);
                if (pkg instanceof String && !((String) pkg).isEmpty()) return (String) pkg;
            }
            Object base = readObjectField(taskInfo, "baseActivity");
            if (base != null) {
                Object pkg = base.getClass().getMethod("getPackageName").invoke(base);
                if (pkg instanceof String && !((String) pkg).isEmpty()) return (String) pkg;
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private int readIntField(Object obj, String fieldName, int def) {
        try {
            Field f = obj.getClass().getField(fieldName);
            return f.getInt(obj);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private Object readObjectField(Object obj, String fieldName) {
        try {
            Field f = obj.getClass().getField(fieldName);
            return f.get(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Returns the top activity on the given display as {packageName, activityClassName}.
     * Uses IActivityTaskManager.getAllRootTaskInfos() reflection (zero hidden-API stubs).
     */
    public String[] getTopActivityOnDisplay(int displayId) {
        String[] empty = new String[]{"", ""};
        if (displayId <= 0) return empty;
        try {
            Object atm = getActivityTaskManager();
            if (atm == null) return empty;
            List<?> tasks = getAllRootTaskInfos(atm);
            if (tasks == null) return empty;

            String[] firstVisible = null;
            String[] firstUnknownVisibility = null;
            for (Object info : tasks) {
                if (info == null) continue;
                int taskDisplayId = readIntField(info, "displayId", -1);
                if (taskDisplayId != displayId) continue;

                String[] comp = extractTopComponent(info);
                if (comp[0].isEmpty() && comp[1].isEmpty()) continue;

                Boolean visible = readVisibility(info);
                if (Boolean.TRUE.equals(visible)) {
                    if (Boolean.TRUE.equals(readFocused(info))) {
                        return comp;
                    }
                    if (firstVisible == null) {
                        firstVisible = comp;
                    }
                } else if (visible == null && firstUnknownVisibility == null) {
                    firstUnknownVisibility = comp;
                }
            }
            if (firstVisible != null) return firstVisible;
            if (firstUnknownVisibility != null) return firstUnknownVisibility;
        } catch (Throwable ignored) {}
        return empty;
    }

    /**
     * Inspects whether the given virtual display is currently showing a sensitive screen.
     * Enforces package/activity heuristics immediately; optionally scans visible accessibility
     * nodes for password inputs with bounded depth, node count, and timeout (fail-open with warning).
     */
    public JSONObject inspectSensitiveScreen(int displayId, boolean scanPasswordNodes) {
        JSONObject out = new JSONObject();
        String[] top = getTopActivityOnDisplay(displayId);
        String pkg = top[0];
        String act = top[1];
        boolean hasPasswordField = false;
        String warning = null;

        SensitiveScreenDetector.Result heuristic = SensitiveScreenDetector.check(pkg, act, false);
        if (!heuristic.sensitive && scanPasswordNodes && displayId > 0) {
            if (Build.VERSION.SDK_INT < 30) {
                warning = "UiAutomation multi-display password scan requires API 30+";
            } else {
                PasswordScanOutcome scan = scanForPasswordFieldBounded(displayId);
                hasPasswordField = scan.hasPassword;
                warning = scan.warning;
            }
        }

        SensitiveScreenDetector.Result finalResult = hasPasswordField
            ? SensitiveScreenDetector.check(pkg, act, true)
            : heuristic;

        try {
            out.put("sensitive", finalResult.sensitive);
            out.put("reason", finalResult.reason);
            out.put("package_name", pkg);
            out.put("activity", act);
            out.put("has_password_field", finalResult.hasPasswordField);
            if (warning != null && !warning.isEmpty()) {
                out.put("warning", warning);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private String[] extractTopComponent(Object taskInfo) {
        try {
            Object top = readObjectField(taskInfo, "topActivity");
            if (top == null) {
                top = readObjectField(taskInfo, "baseActivity");
            }
            if (top != null) {
                Object pkgObj = top.getClass().getMethod("getPackageName").invoke(top);
                Object clsObj = top.getClass().getMethod("getClassName").invoke(top);
                String pkg = pkgObj instanceof String ? (String) pkgObj : "";
                String cls = clsObj instanceof String ? (String) clsObj : "";
                return new String[]{pkg, cls};
            }
        } catch (Throwable ignored) {}
        return new String[]{"", ""};
    }

    private Boolean readVisibility(Object taskInfo) {
        Boolean v = readOptionalBooleanField(taskInfo, "isVisible");
        if (v != null) return v;
        v = readOptionalBooleanField(taskInfo, "visible");
        if (v != null) return v;
        try {
            Object res = taskInfo.getClass().getMethod("isVisible").invoke(taskInfo);
            if (res instanceof Boolean) return (Boolean) res;
        } catch (Throwable ignored) {}
        return null;
    }

    private Boolean readFocused(Object taskInfo) {
        Boolean f = readOptionalBooleanField(taskInfo, "isFocused");
        if (f != null) return f;
        try {
            Object res = taskInfo.getClass().getMethod("isFocused").invoke(taskInfo);
            if (res instanceof Boolean) return (Boolean) res;
        } catch (Throwable ignored) {}
        return null;
    }

    private Boolean readOptionalBooleanField(Object obj, String fieldName) {
        try {
            Field f = obj.getClass().getField(fieldName);
            return f.getBoolean(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class PasswordScanOutcome {
        final boolean hasPassword;
        final String warning;

        PasswordScanOutcome(boolean hasPassword, String warning) {
            this.hasPassword = hasPassword;
            this.warning = warning;
        }
    }

    private PasswordScanOutcome scanForPasswordFieldBounded(int displayId) {
        Callable<PasswordScanOutcome> task = () -> scanForPasswordFieldWithUiAutomation(displayId);
        Future<PasswordScanOutcome> future = null;
        try {
            future = uiScanExec.submit(task);
            return future.get(PASSWORD_SCAN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            if (future != null) future.cancel(true);
            return new PasswordScanOutcome(false, "UiAutomation password scan timed out after " + PASSWORD_SCAN_TIMEOUT_MS + "ms");
        } catch (Throwable t) {
            return new PasswordScanOutcome(false, "UiAutomation unavailable: " + t.getMessage());
        }
    }

    private PasswordScanOutcome scanForPasswordFieldWithUiAutomation(int displayId) {
        synchronized (uiAutoLock) {
            Object uiAuto = null;
            Class<?> uiAutoCls = null;
            try {
                Class<?> connCls = Class.forName("android.app.UiAutomationConnection");
                Object conn = connCls.getDeclaredConstructor().newInstance();
                uiAutoCls = Class.forName("android.app.UiAutomation");
                uiAuto = uiAutoCls
                    .getDeclaredConstructor(android.os.Looper.class, Class.forName("android.app.IUiAutomationConnection"))
                    .newInstance(android.os.Looper.getMainLooper(), conn);
                uiAutoCls.getMethod("connect", int.class).invoke(uiAuto, 1);

                @SuppressWarnings("unchecked")
                SparseArray<List<AccessibilityWindowInfo>> all =
                    (SparseArray<List<AccessibilityWindowInfo>>) uiAutoCls.getMethod("getWindowsOnAllDisplays").invoke(uiAuto);
                List<AccessibilityWindowInfo> wins = all != null ? all.get(displayId) : null;
                if (wins != null) {
                    int[] visited = new int[]{0};
                    for (AccessibilityWindowInfo w : wins) {
                        if (w == null) continue;
                        AccessibilityNodeInfo root = w.getRoot();
                        if (root != null) {
                            try {
                                if (containsVisiblePasswordNode(root, 0, visited)) {
                                    return new PasswordScanOutcome(true, null);
                                }
                            } finally {
                                root.recycle();
                            }
                        }
                        if (visited[0] >= MAX_PASSWORD_SCAN_NODES) break;
                    }
                }
                return new PasswordScanOutcome(false, null);
            } catch (Throwable t) {
                return new PasswordScanOutcome(false, "UiAutomation unavailable: " + t.getMessage());
            } finally {
                if (uiAuto != null && uiAutoCls != null) {
                    try { uiAutoCls.getMethod("disconnect").invoke(uiAuto); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private boolean containsVisiblePasswordNode(AccessibilityNodeInfo node, int depth, int[] visited) {
        if (node == null || visited[0] >= MAX_PASSWORD_SCAN_NODES || Thread.currentThread().isInterrupted()) {
            return false;
        }
        visited[0]++;
        try {
            boolean visible = node.isVisibleToUser();
            if (visible && node.isPassword()) {
                return true;
            }
            if (!visible || depth >= MAX_PASSWORD_SCAN_DEPTH) {
                return false;
            }
            int count = node.getChildCount();
            for (int i = 0; i < count && visited[0] < MAX_PASSWORD_SCAN_NODES; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    try {
                        if (containsVisiblePasswordNode(child, depth + 1, visited)) {
                            return true;
                        }
                    } finally {
                        child.recycle();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public void close() {
        watchdogExec.shutdownNow();
        uiScanExec.shutdownNow();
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
                synchronized (uiAutoLock) {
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
