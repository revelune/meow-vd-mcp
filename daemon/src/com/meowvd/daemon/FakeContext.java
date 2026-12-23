package com.meowvd.daemon;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import android.os.Process;

/**
 * Minimal shell-identity Context (UID 2000 / com.android.shell) for app_process daemons.
 * Clean-room Apache-2.0 implementation.
 */
public final class FakeContext extends ContextWrapper {
    public static final String SHELL_PACKAGE = "com.android.shell";
    private final int displayId;

    public FakeContext(Context base) {
        this(base, 0);
    }

    public FakeContext(Context base, int displayId) {
        super(base);
        this.displayId = displayId;
    }

    @Override
    public String getPackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    public String getOpPackageName() {
        return SHELL_PACKAGE;
    }

    @Override
    public String getAttributionTag() {
        return null;
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    public int getDisplayId() {
        return displayId;
    }

    public int getDeviceId() {
        return 0;
    }

    @Override
    public PackageManager getPackageManager() {
        Context base = getBaseContext();
        return base != null ? base.getPackageManager() : null;
    }

    public static void assertShellUid() {
        int uid = Process.myUid();
        if (uid != 2000) {
            System.err.println(
                "[meow-vd] WARNING: running as UID " + uid +
                " instead of shell UID 2000. Android system services may throw " +
                "SecurityException (packageName must match calling uid). " +
                "Use vd-launcher, adb shell, Shizuku, or `su 2000`."
            );
        }
    }
}
