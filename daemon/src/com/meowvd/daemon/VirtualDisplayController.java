package com.meowvd.daemon;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.PowerManager;
import android.view.Display;
import android.view.Surface;
import java.lang.reflect.Method;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Dual-backend (Legacy + VDM + AUTO) Android VirtualDisplay lifecycle manager.
 * Enforces HyperOS 4.0 / Android 15-17 guardrails:
 * - Never sets VIRTUAL_DISPLAY_FLAG_ALLOWS_CONTENT_MODE_SWITCH (HyperOS SafeActivityOptions crash).
 * - Never sets VIRTUAL_DISPLAY_FLAG_PRESENTATION.
 * - Falls back gracefully across Legacy Tier 0 -> Tier 1 -> VDM 4-tier matrix.
 */
public final class VirtualDisplayController {
    // Public DisplayManager flags
    private static final int FLAG_PUBLIC = 1 << 0;
    private static final int FLAG_OWN_CONTENT_ONLY = 1 << 3;
    // Hidden DisplayManager flags
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int FLAG_TRUSTED = 1 << 10;
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    private static final int FLAG_OWN_FOCUS = 1 << 14;
    private static final int FLAG_DEVICE_DISPLAY_GROUP = 1 << 15;
    private static final int FLAG_STEAL_TOP_FOCUS_DISABLED = 1 << 16;

    private final Context context;
    private final PowerManager powerManager;
    private VirtualDisplay virtualDisplay;
    private Object activeVirtualDevice;
    private int androidDisplayId = -1;
    private int width = 720;
    private int height = 1280;
    private int dpi = 240;
    private int rotation = 0;
    private String activeBackend = "none";
    private int activeTier = -1;
    private boolean screenOff = false;
    private boolean keepAwake = true;
    private volatile boolean autoVdmFailed = false;
    private ScheduledExecutorService keepAliveExec;
    private long lastAntiDimMs = 0L;

    public VirtualDisplayController(Context context) {
        this.context = context;
        this.powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        startKeepAlive();
    }

    private void startKeepAlive() {
        keepAliveExec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "meow-vd-keepalive");
            t.setDaemon(true);
            return t;
        });
        keepAliveExec.scheduleAtFixedRate(() -> {
            if (!keepAwake || androidDisplayId <= 0) return;
            HiddenApi.pokeUserActivity(powerManager, androidDisplayId);
            // HyperOS POLICY_DIM anti-dim poke every 32s on display 0
            long now = System.currentTimeMillis();
            if (HiddenApi.isHyperOsOrMiui() && (now - lastAntiDimMs) >= 32000L) {
                lastAntiDimMs = now;
                HiddenApi.pokeUserActivity(powerManager, 0);
            }
        }, 4, 4, TimeUnit.SECONDS);
    }

    public synchronized boolean createOrResize(int w, int h, int d, String backend, Surface surface, boolean recreate) {
        if (virtualDisplay != null && !recreate) {
            if (w == width && h == height && d == dpi) {
                if (surface != null) virtualDisplay.setSurface(surface);
                return true;
            }
            // Prefer in-place resize so running apps inside the virtual display survive!
            if (resizeInPlace(w, h, d, surface)) {
                return true;
            }
        }
        releaseDisplayOnly();
        this.width = w;
        this.height = h;
        this.dpi = d;

        String mode = (backend == null || backend.isEmpty()) ? "auto" : backend.toLowerCase();
        if ("vdm".equals(mode)) {
            return createVdm(w, h, d, surface);
        }
        if ("legacy".equals(mode)) {
            return createLegacy(w, h, d, surface);
        }
        // AUTO mode: try Legacy first; upgrade to VDM if legacy failed or degraded to tier > 0
        boolean ok = createLegacy(w, h, d, surface);
        if ((!ok || activeTier > 0) && Build.VERSION.SDK_INT >= 34 && !autoVdmFailed) {
            VirtualDisplay prevVd = virtualDisplay;
            int prevId = androidDisplayId;
            if (createVdm(w, h, d, surface)) {
                if (prevVd != null) try { prevVd.release(); } catch (Throwable ignored) {}
                return true;
            } else {
                autoVdmFailed = true;
                virtualDisplay = prevVd;
                androidDisplayId = prevId;
            }
        }
        return ok;
    }

    private boolean createLegacy(int w, int h, int d, Surface surface) {
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return false;

        int baseFlags = FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH | FLAG_DESTROY_CONTENT_ON_REMOVAL;
        int tier0Flags = baseFlags;
        if (Build.VERSION.SDK_INT >= 34) {
            tier0Flags |= FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED
                | FLAG_TOUCH_FEEDBACK_DISABLED | FLAG_OWN_FOCUS
                | FLAG_DEVICE_DISPLAY_GROUP | FLAG_STEAL_TOP_FOCUS_DISABLED;
        }
        int tier1Flags = baseFlags | FLAG_TOUCH_FEEDBACK_DISABLED;

        int[] tiers = Build.VERSION.SDK_INT >= 34 ? new int[]{tier0Flags, tier1Flags, baseFlags} : new int[]{baseFlags};
        for (int i = 0; i < tiers.length; i++) {
            try {
                VirtualDisplay vd = dm.createVirtualDisplay("meow-vd", w, h, d, surface, tiers[i]);
                if (vd != null && vd.getDisplay() != null) {
                    this.virtualDisplay = vd;
                    this.androidDisplayId = vd.getDisplay().getDisplayId();
                    this.activeBackend = "legacy";
                    this.activeTier = i;
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private boolean createVdm(int w, int h, int d, Surface surface) {
        if (Build.VERSION.SDK_INT < 34) return false;
        try {
            // Ensure companion device association for com.android.shell
            String mac = "02:4d:65:6f:77:01";
            HiddenApi.runShellCmd("cmd", "companiondevice", "associate", "0", FakeContext.SHELL_PACKAGE, mac);
            if (Build.VERSION.SDK_INT >= 35) {
                HiddenApi.runShellCmd(
                    "cmd", "role", "add-role-holder", "--user", "0",
                    "android.app.role.COMPANION_DEVICE_APP_STREAMING", FakeContext.SHELL_PACKAGE
                );
            }
            Object vdm = context.getSystemService("virtualdevice");
            if (vdm == null) return false;
            // Reflection creation of VirtualDeviceParams + VirtualDevice
            Class<?> paramsBuilderCls = Class.forName("android.companion.virtual.VirtualDeviceParams$Builder");
            Object builder = paramsBuilderCls.getDeclaredConstructor().newInstance();
            try {
                paramsBuilderCls.getMethod("setName", String.class).invoke(builder, "meow-vd-vdm");
            } catch (Throwable ignored) {}
            Object params = paramsBuilderCls.getMethod("build").invoke(builder);

            // Find association ID via reflection or fallback
            Method createVd = vdm.getClass().getMethod("createVirtualDevice", int.class, params.getClass());
            Object vdObj = createVd.invoke(vdm, 1, params);
            if (vdObj == null) return false;

            // 4-tier (alwaysUnlocked, trusted) flags
            int base = FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH | FLAG_DESTROY_CONTENT_ON_REMOVAL;
            int[] tiers = new int[]{
                base | FLAG_TRUSTED | FLAG_ALWAYS_UNLOCKED | FLAG_TOUCH_FEEDBACK_DISABLED,
                base | FLAG_TRUSTED | FLAG_TOUCH_FEEDBACK_DISABLED,
                base | FLAG_ALWAYS_UNLOCKED | FLAG_TOUCH_FEEDBACK_DISABLED,
                base
            };
            Method createDisp = vdObj.getClass().getMethod(
                "createVirtualDisplay",
                int.class, int.class, int.class, Surface.class, int.class,
                java.util.concurrent.Executor.class, VirtualDisplay.Callback.class
            );
            for (int i = 0; i < tiers.length; i++) {
                try {
                    VirtualDisplay vd = (VirtualDisplay) createDisp.invoke(vdObj, w, h, d, surface, tiers[i], null, null);
                    if (vd != null && vd.getDisplay() != null) {
                        this.activeVirtualDevice = vdObj;
                        this.virtualDisplay = vd;
                        this.androidDisplayId = vd.getDisplay().getDisplayId();
                        this.activeBackend = "vdm";
                        this.activeTier = i;
                        return true;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public synchronized boolean resizeInPlace(int w, int h, int d, Surface surface) {
        if (virtualDisplay == null || w <= 0 || h <= 0 || d <= 0) return false;
        try {
            if (surface != null) {
                virtualDisplay.setSurface(surface);
            }
            virtualDisplay.resize(w, h, d);
            this.width = w;
            this.height = h;
            this.dpi = d;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public synchronized void setSurface(Surface surface) {
        if (virtualDisplay != null) {
            virtualDisplay.setSurface(surface);
        }
    }

    public synchronized boolean setMode(Integer rot, Boolean scrOff, Boolean awake) {
        boolean resized = false;
        if (rot != null) {
            int normalizedRot = ((rot % 360) + 360) % 360;
            boolean oldLandscape = (this.rotation == 90 || this.rotation == 270);
            boolean newLandscape = (normalizedRot == 90 || normalizedRot == 270);
            this.rotation = normalizedRot;
            if (oldLandscape != newLandscape && virtualDisplay != null) {
                int targetW = this.height;
                int targetH = this.width;
                this.width = targetW;
                this.height = targetH;
                resized = true;
            }
        }
        if (awake != null) this.keepAwake = awake;
        if (scrOff != null) {
            this.screenOff = scrOff;
            HiddenApi.setPhysicalDisplayPowerMode(scrOff);
        }
        return resized;
    }

    public synchronized void tryFreezeDisplayRotation(int rotDegrees) {
        if (androidDisplayId <= 0) return;
        int surfaceRot = ((rotDegrees % 360) + 360) / 90;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object binder = sm.getMethod("getService", String.class).invoke(null, "window");
            Class<?> stub = Class.forName("android.view.IWindowManager$Stub");
            Object iwm = stub.getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
            iwm.getClass().getMethod("freezeDisplayRotation", int.class, int.class).invoke(iwm, androidDisplayId, surfaceRot);
        } catch (Throwable ignored) {}
    }

    public int getAndroidDisplayId() { return androidDisplayId; }
    public int getWidth() { return width; }
    public int getHeight() { return height; }
    public int getDpi() { return dpi; }
    public int getRotation() { return rotation; }
    public String getActiveBackend() { return activeBackend; }
    public int getActiveTier() { return activeTier; }
    public boolean isScreenOff() { return screenOff; }
    public boolean isKeepAwake() { return keepAwake; }
    public Display getDisplay() { return virtualDisplay != null ? virtualDisplay.getDisplay() : null; }

    private void releaseDisplayOnly() {
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Throwable ignored) {}
            virtualDisplay = null;
        }
        if (activeVirtualDevice != null) {
            try { activeVirtualDevice.getClass().getMethod("close").invoke(activeVirtualDevice); } catch (Throwable ignored) {}
            activeVirtualDevice = null;
        }
        androidDisplayId = -1;
    }

    public synchronized void close() {
        if (keepAliveExec != null) keepAliveExec.shutdownNow();
        if (screenOff) {
            HiddenApi.setPhysicalDisplayPowerMode(false);
            screenOff = false;
        }
        releaseDisplayOnly();
    }
}
