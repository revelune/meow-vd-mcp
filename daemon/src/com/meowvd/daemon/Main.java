package com.meowvd.daemon;

import android.content.Context;
import android.os.Looper;
import java.lang.reflect.Method;

/**
 * Entry point for `app_process / com.meowvd.daemon.Main --listen 127.0.0.1:18765`.
 */
public final class Main {
    public static void main(String[] args) {
        FakeContext.assertShellUid();
        String host = "127.0.0.1";
        int port = 18765;
        for (int i = 0; i < args.length; i++) {
            if ("--listen".equals(args[i]) && i + 1 < args.length) {
                String ep = args[++i].replace("tcp://", "");
                int idx = ep.lastIndexOf(':');
                if (idx > 0) {
                    host = ep.substring(0, idx);
                    port = Integer.parseInt(ep.substring(idx + 1));
                }
            }
        }

        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
        Context baseCtx = createSystemContext();
        FakeContext ctx = new FakeContext(baseCtx);

        VirtualDisplayController vd = new VirtualDisplayController(ctx);
        FrameCapturer capturer = new FrameCapturer();
        InputController input = new InputController(ctx);
        AppAndUiController apps = new AppAndUiController(ctx);
        IpcServer server = new IpcServer(host, port, vd, capturer, input, apps);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            vd.close();
            capturer.close();
        }, "meow-vd-shutdown"));

        Thread serverThread = new Thread(() -> {
            try {
                server.serveForever();
            } catch (Throwable t) {
                t.printStackTrace(System.err);
                System.exit(1);
            }
        }, "meow-vd-ipc");
        serverThread.start();

        Looper.loop();
    }

    private static Context createSystemContext() {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Method sysMain = atCls.getMethod("systemMain");
            Object at = sysMain.invoke(null);
            Method getSysCtx = atCls.getMethod("getSystemContext");
            return (Context) getSysCtx.invoke(at);
        } catch (Throwable t) {
            System.err.println("[meow-vd] ActivityThread.systemMain failed: " + t.getMessage());
            return null;
        }
    }
}
