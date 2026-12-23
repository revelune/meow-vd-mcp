package com.meowvd.daemon;

import android.app.ActivityOptions;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.InputEvent;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * Pure-reflection Android hidden API helpers (zero compile-time stubs required).
 */
public final class HiddenApi {
    private HiddenApi() {}

    public static String getSystemProperty(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            String val = (String) get.invoke(null, key, def);
            return val != null ? val : def;
        } catch (Throwable t) {
            return def;
        }
    }

    public static boolean isHyperOsOrMiui() {
        String miui = getSystemProperty("ro.miui.ui.version.name", "");
        String hyper = getSystemProperty("ro.mi.os.version.name", "");
        return !miui.isEmpty() || !hyper.isEmpty();
    }

    public static boolean isAdbInputEnabled() {
        if (!isHyperOsOrMiui()) return true;
        return "1".equals(getSystemProperty("persist.security.adbinput", "0"));
    }

    public static void setLaunchWindowingModeFullscreen(ActivityOptions opts) {
        try {
            // WINDOWING_MODE_FULLSCREEN = 1 (prevents HyperOS freeform shrink on virtual displays)
            Method m = ActivityOptions.class.getMethod("setLaunchWindowingMode", int.class);
            m.invoke(opts, 1);
        } catch (Throwable ignored) {}
    }

    public static boolean setInputEventDisplayId(InputEvent event, int displayId) {
        try {
            Method m = InputEvent.class.getMethod("setDisplayId", int.class);
            m.invoke(event, displayId);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean injectInputEvent(InputEvent event, int mode) {
        // mode: 0 = ASYNC, 2 = WAIT_FOR_FINISH
        try {
            Class<?> img = Class.forName("android.hardware.input.InputManagerGlobal");
            Object instance = img.getMethod("getInstance").invoke(null);
            Method inject = img.getMethod("injectInputEvent", InputEvent.class, int.class);
            return Boolean.TRUE.equals(inject.invoke(instance, event, mode));
        } catch (Throwable ignored) {
            try {
                Class<?> im = Class.forName("android.hardware.input.InputManager");
                Object instance = im.getMethod("getInstance").invoke(null);
                Method inject = im.getMethod("injectInputEvent", InputEvent.class, int.class);
                return Boolean.TRUE.equals(inject.invoke(instance, event, mode));
            } catch (Throwable t2) {
                return false;
            }
        }
    }

    public static void pokeUserActivity(PowerManager pm, int displayId) {
        long now = SystemClock.uptimeMillis();
        try {
            // API 33+ hidden overload: userActivity(long when, int event, int flags)
            // or IServiceManager IPowerManager.userActivity
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "power");
            Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
            Object ipm = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            for (Method m : ipm.getClass().getMethods()) {
                if ("userActivity".equals(m.getName()) && m.getParameterTypes().length == 4) {
                    // userActivity(int displayId, long time, int event, int flags)
                    m.invoke(ipm, displayId, now, 0, 0);
                    return;
                }
            }
        } catch (Throwable ignored) {}
        if (pm != null) {
            try {
                Method m = PowerManager.class.getMethod("userActivity", long.class, boolean.class);
                m.invoke(pm, now, false);
            } catch (Throwable ignored) {}
        }
    }

    public static boolean setPhysicalDisplayPowerMode(boolean screenOff) {
        int mode = screenOff ? 0 : 2; // POWER_MODE_OFF=0, POWER_MODE_NORMAL=2
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            IBinder token = null;
            try {
                // Android 14/15/16/17: DisplayControl.getPhysicalDisplayIds()
                Class<?> dc = Class.forName("com.android.server.display.DisplayControl");
                long[] ids = (long[]) dc.getMethod("getPhysicalDisplayIds").invoke(null);
                if (ids != null && ids.length > 0) {
                    token = (IBinder) dc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
                }
            } catch (Throwable ignored) {
                try {
                    long[] ids = (long[]) sc.getMethod("getPhysicalDisplayIds").invoke(null);
                    if (ids != null && ids.length > 0) {
                        token = (IBinder) sc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
                    }
                } catch (Throwable ignored2) {}
            }
            if (token != null) {
                sc.getMethod("setDisplayPowerMode", IBinder.class, int.class).invoke(null, token, mode);
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static String runShellCmd(String... cmd) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            p.waitFor();
        } catch (Throwable t) {
            sb.append("ERR: ").append(t.getMessage());
        }
        return sb.toString().trim();
    }
}
