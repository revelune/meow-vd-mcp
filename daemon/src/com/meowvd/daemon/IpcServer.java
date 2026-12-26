package com.meowvd.daemon;

import android.os.Build;
import android.os.Process;
import android.view.Surface;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Length-prefixed binary/JSON local TCP IPC server matching Python AndroidDaemonDriver.
 * Wire format: [4B big-endian length][1B type: 0x01=JSON, 0x02=BIN, 0x03=ERR][payload].
 */
public final class IpcServer {
    private static final byte TYPE_JSON = 0x01;
    private static final byte TYPE_BIN = 0x02;
    private static final byte TYPE_ERR = 0x03;

    private final String host;
    private final int port;
    private final VirtualDisplayController vd;
    private final FrameCapturer capturer;
    private final InputController input;
    private final AppAndUiController apps;
    private final Object displayLock = new Object();
    private volatile boolean protectSensitive = true;
    private volatile boolean running = true;
    private ServerSocket serverSocket;

    public IpcServer(
        String host,
        int port,
        VirtualDisplayController vd,
        FrameCapturer capturer,
        InputController input,
        AppAndUiController apps
    ) {
        this.host = host;
        this.port = port;
        this.vd = vd;
        this.capturer = capturer;
        this.input = input;
        this.apps = apps;
    }

    public void serveForever() throws IOException {
        serverSocket = new ServerSocket(port, 8, InetAddress.getByName(host));
        System.out.println("[meow-vd] IPC listening on tcp://" + host + ":" + port);
        while (running) {
            Socket client = serverSocket.accept();
            client.setTcpNoDelay(true);
            Thread t = new Thread(() -> handleClient(client), "meow-vd-client");
            t.setDaemon(true);
            t.start();
        }
    }

    private void handleClient(Socket sock) {
        try (DataInputStream in = new DataInputStream(sock.getInputStream());
             DataOutputStream out = new DataOutputStream(sock.getOutputStream())) {
            while (running) {
                int len;
                try {
                    len = in.readInt();
                } catch (EOFException eof) {
                    break;
                }
                if (len <= 0 || len > 16 * 1024 * 1024) break;
                byte type = in.readByte();
                byte[] body = new byte[len - 1];
                in.readFully(body);
                if (type != TYPE_JSON) continue;

                try {
                    JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    int reqId = req.optInt("id", 0);
                    String op = req.has("method") ? req.optString("method", "") : req.optString("op", "");
                    JSONObject params = req.has("params") ? req.optJSONObject("params") : req;
                    if (params == null) params = new JSONObject();
                    if ("screenshot".equals(op) || "display.screenshot".equals(op)) {
                        ensureDisplay();
                        enforceNotSensitive(params, true);
                        byte[] img;
                        JSONObject meta;
                        synchronized (displayLock) {
                            String fmt = params.optString("format", "jpeg");
                            int quality = params.optInt("quality", 80);
                            int maxDim = params.optInt("max_dimension", 1280);
                            img = capturer.capture(fmt, quality, maxDim);
                            meta = new JSONObject();
                            meta.put("width", capturer.getLastCapturedWidth());
                            meta.put("height", capturer.getLastCapturedHeight());
                            meta.put("display_width", vd.getWidth());
                            meta.put("display_height", vd.getHeight());
                            meta.put("rotation", vd.getRotation());
                            meta.put("format", fmt);
                        }
                        sendFrame(out, TYPE_JSON, meta.toString().getBytes(StandardCharsets.UTF_8));
                        sendFrame(out, TYPE_BIN, img);
                    } else {
                        JSONObject resp = dispatch(op, params);
                        JSONObject env = new JSONObject();
                        env.put("id", reqId);
                        env.put("result", resp);
                        sendFrame(out, TYPE_JSON, env.toString().getBytes(StandardCharsets.UTF_8));
                    }
                } catch (SecurityException se) {
                    JSONObject err = new JSONObject();
                    try {
                        String msg = se.getMessage();
                        if (msg != null && msg.startsWith("SENSITIVE_SCREEN_BLOCKED")) {
                            err.put("error", msg);
                            err.put("code", "SENSITIVE_SCREEN_BLOCKED");
                        } else {
                            err.put("error", se.getClass().getSimpleName() + ": " + msg);
                        }
                    } catch (Throwable ignored) {}
                    sendFrame(out, TYPE_ERR, err.toString().getBytes(StandardCharsets.UTF_8));
                } catch (Throwable t) {
                    JSONObject err = new JSONObject();
                    try { err.put("error", t.getClass().getSimpleName() + ": " + t.getMessage()); } catch (Throwable ignored) {}
                    sendFrame(out, TYPE_ERR, err.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private void ensureDisplay() {
        synchronized (displayLock) {
            if (vd.getAndroidDisplayId() <= 0) {
                Surface s = capturer.prepare(vd.getWidth(), vd.getHeight());
                vd.createOrResize(vd.getWidth(), vd.getHeight(), vd.getDpi(), "auto", s, false);
                apps.setActiveDisplayId(vd.getAndroidDisplayId());
            }
        }
    }

    private void enforceNotSensitive(JSONObject params, boolean scanPasswordNodes) {
        if (!protectSensitive) return;
        if (params != null && Boolean.TRUE.equals(params.opt("allow_sensitive"))) return;
        int displayId = vd.getAndroidDisplayId();
        if (displayId <= 0) return;
        JSONObject status = apps.inspectSensitiveScreen(displayId, scanPasswordNodes);
        if (status.optBoolean("sensitive", false)) {
            String reason = status.optString("reason", "sensitive_screen");
            if (reason.isEmpty()) reason = "sensitive_screen";
            String pkg = status.optString("package_name", "");
            if (pkg.isEmpty()) pkg = "unknown";
            throw new SecurityException("SENSITIVE_SCREEN_BLOCKED: " + reason + " (pkg=" + pkg + ")");
        }
    }

    private JSONObject dispatch(String op, JSONObject req) throws Exception {
        JSONObject res = new JSONObject();
        switch (op) {
            case "create_or_get":
            case "display.create_or_get": {
                int w = req.optInt("width", 720);
                int h = req.optInt("height", 1280);
                int dpi = req.optInt("dpi", 240);
                String backend = req.optString("backend", "auto");
                boolean recreate = req.optBoolean("recreate", false);
                boolean ok;
                synchronized (displayLock) {
                    Surface s = capturer.prepare(w, h);
                    ok = vd.createOrResize(w, h, dpi, backend, s, recreate);
                    apps.setActiveDisplayId(vd.getAndroidDisplayId());
                }
                res.put("ok", ok);
                res.put("android_display_id", vd.getAndroidDisplayId());
                res.put("backend", vd.getActiveBackend());
                res.put("tier", vd.getActiveTier());
                res.put("width", vd.getWidth());
                res.put("height", vd.getHeight());
                res.put("dpi", vd.getDpi());
                res.put("rotation", vd.getRotation());
                return res;
            }
            case "set_mode":
            case "display.set_mode": {
                Integer rot = req.has("rotation") ? req.getInt("rotation") : null;
                Boolean scrOff = req.has("screen_off") ? req.getBoolean("screen_off") : null;
                Boolean awake = req.has("keep_awake") ? req.getBoolean("keep_awake") : null;
                Integer reqW = req.has("width") ? req.getInt("width") : null;
                Integer reqH = req.has("height") ? req.getInt("height") : null;
                Integer reqDpi = req.has("dpi") ? req.getInt("dpi") : null;
                if (req.has("protect_sensitive")) {
                    protectSensitive = req.getBoolean("protect_sensitive");
                }
                boolean resized = false;
                synchronized (displayLock) {
                    boolean rotatedResize = vd.setMode(rot, scrOff, awake);
                    int targetW = (reqW != null && reqW >= 240) ? reqW : vd.getWidth();
                    int targetH = (reqH != null && reqH >= 240) ? reqH : vd.getHeight();
                    int targetDpi = (reqDpi != null && reqDpi >= 120) ? reqDpi : vd.getDpi();
                    boolean dimChanged = (targetW != vd.getWidth() || targetH != vd.getHeight() || targetDpi != vd.getDpi());
                    if ((rotatedResize || dimChanged) && vd.getAndroidDisplayId() > 0) {
                        Surface s = capturer.prepare(targetW, targetH);
                        resized = vd.resizeInPlace(targetW, targetH, targetDpi, s);
                        if (!resized) {
                            resized = vd.createOrResize(targetW, targetH, targetDpi, "auto", s, true);
                        }
                        apps.setActiveDisplayId(vd.getAndroidDisplayId());
                    }
                    if (rot != null) {
                        vd.tryFreezeDisplayRotation(vd.getRotation());
                    }
                }
                res.put("ok", true);
                res.put("resized", resized);
                res.put("width", vd.getWidth());
                res.put("height", vd.getHeight());
                res.put("dpi", vd.getDpi());
                res.put("rotation", vd.getRotation());
                res.put("screen_off", vd.isScreenOff());
                res.put("keep_awake", vd.isKeepAwake());
                res.put("protect_sensitive", protectSensitive);
                return res;
            }
            case "sensitive_status":
            case "display.sensitive_status": {
                return apps.inspectSensitiveScreen(vd.getAndroidDisplayId(), true);
            }
            case "tap":
            case "input.tap": {
                ensureDisplay();
                enforceNotSensitive(req, false);
                float x = (float) req.getDouble("x");
                float y = (float) req.getDouble("y");
                int dur = req.optInt("duration_ms", 50);
                int cnt = Math.max(1, Math.min(5, req.optInt("count", 1)));
                boolean ok = true;
                for (int i = 0; i < cnt; i++) {
                    ok &= input.tap(vd.getAndroidDisplayId(), x, y, dur);
                }
                res.put("ok", ok);
                return res;
            }
            case "swipe":
            case "input.swipe": {
                ensureDisplay();
                enforceNotSensitive(req, false);
                boolean ok = input.swipe(
                    vd.getAndroidDisplayId(),
                    (float) req.getDouble("start_x"),
                    (float) req.getDouble("start_y"),
                    (float) req.getDouble("end_x"),
                    (float) req.getDouble("end_y"),
                    req.optInt("duration_ms", 300),
                    req.optInt("steps", 15)
                );
                res.put("ok", ok);
                return res;
            }
            case "send_keys":
            case "input.keys": {
                ensureDisplay();
                JSONArray keys = req.optJSONArray("keys");
                int interval = req.optInt("interval_ms", 40);
                boolean ok = true;
                if (keys != null) {
                    for (int i = 0; i < keys.length(); i++) {
                        int kc = input.resolveKeyName(keys.getString(i));
                        if (kc != 0) ok &= input.sendKeyCode(vd.getAndroidDisplayId(), kc, 0);
                        if (interval > 0 && i + 1 < keys.length()) Thread.sleep(interval);
                    }
                }
                res.put("ok", ok);
                return res;
            }
            case "type_text":
            case "input.text": {
                ensureDisplay();
                enforceNotSensitive(req, true);
                boolean ok = input.typeText(
                    vd.getAndroidDisplayId(),
                    req.optString("text", ""),
                    req.optBoolean("submit", false),
                    req.optBoolean("clear_first", false)
                );
                res.put("ok", ok);
                return res;
            }
            case "list_apps":
            case "app.list": {
                res.put("apps", apps.listApps(
                    req.optString("query", ""),
                    req.optBoolean("include_system", false),
                    req.optInt("limit", 100)
                ));
                return res;
            }
            case "launch_app":
            case "app.launch": {
                ensureDisplay();
                boolean ok = apps.launchApp(
                    vd.getAndroidDisplayId(),
                    req.getString("package_name"),
                    req.optString("activity", null),
                    req.optBoolean("force_stop_first", false),
                    req.optBoolean("exclude_from_recents", true)
                );
                res.put("ok", ok);
                return res;
            }
            case "pin_app":
            case "app.pin": {
                apps.setPinned(req.getString("package_name"), req.optBoolean("pinned", true));
                res.put("ok", true);
                res.put("pinned_packages", new JSONArray(apps.getPinnedPackages()));
                return res;
            }
            case "ui_tree":
            case "display.ui_tree": {
                ensureDisplay();
                return apps.dumpUiTree(
                    vd.getAndroidDisplayId(),
                    req.optInt("max_depth", 12),
                    req.optBoolean("include_invisible", false)
                );
            }
            case "diagnostics":
            case "display.diagnostics": {
                res.put("driver", "android_daemon");
                res.put("uid", Process.myUid());
                res.put("sdk_int", Build.VERSION.SDK_INT);
                res.put("is_hyperos", HiddenApi.isHyperOsOrMiui());
                res.put("adb_input_enabled", HiddenApi.isAdbInputEnabled());
                res.put("android_display_id", vd.getAndroidDisplayId());
                res.put("backend", vd.getActiveBackend());
                res.put("tier", vd.getActiveTier());
                res.put("width", vd.getWidth());
                res.put("height", vd.getHeight());
                res.put("dpi", vd.getDpi());
                res.put("rotation", vd.getRotation());
                res.put("frames_captured", capturer.getFrameCount());
                res.put("protect_sensitive", protectSensitive);
                res.put("pinned_packages", new JSONArray(apps.getPinnedPackages()));
                return res;
            }
            default:
                throw new IllegalArgumentException("Unknown op: " + op);
        }
    }

    private void sendFrame(DataOutputStream out, byte type, byte[] payload) throws IOException {
        synchronized (out) {
            out.writeInt(1 + payload.length);
            out.writeByte(type);
            out.write(payload);
            out.flush();
        }
    }

    public void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Throwable ignored) {}
        }
    }
}
