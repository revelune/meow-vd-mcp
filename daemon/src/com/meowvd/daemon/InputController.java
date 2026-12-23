package com.meowvd.daemon;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

/**
 * Multi-display input injector: tap, interpolated swipe, key events,
 * ASCII KeyCharacterMap typing, and Unicode/CJK Clipboard snapshot+paste+restore.
 */
public final class InputController {
    private final Context context;

    public InputController(Context context) {
        this.context = context;
    }

    public boolean tap(int displayId, float x, float y, int durationMs) {
        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = buildTouch(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 1.0f, displayId);
        boolean ok1 = HiddenApi.injectInputEvent(down, 0);
        down.recycle();

        if (durationMs > 15) {
            try { Thread.sleep(Math.min(durationMs, 5000)); } catch (InterruptedException ignored) {}
        }

        long upTime = SystemClock.uptimeMillis();
        MotionEvent up = buildTouch(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0.0f, displayId);
        boolean ok2 = HiddenApi.injectInputEvent(up, 0);
        up.recycle();
        return ok1 && ok2;
    }

    public boolean swipe(int displayId, float x1, float y1, float x2, float y2, int durationMs, int steps) {
        int n = Math.max(2, Math.min(steps, 120));
        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = buildTouch(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 1.0f, displayId);
        boolean ok = HiddenApi.injectInputEvent(down, 0);
        down.recycle();

        long stepSleep = Math.max(5, durationMs / n);
        for (int i = 1; i <= n; i++) {
            try { Thread.sleep(stepSleep); } catch (InterruptedException ignored) {}
            float t = (float) i / (float) n;
            float cx = x1 + (x2 - x1) * t;
            float cy = y1 + (y2 - y1) * t;
            MotionEvent move = buildTouch(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, cx, cy, 1.0f, displayId);
            ok &= HiddenApi.injectInputEvent(move, 0);
            move.recycle();
        }

        MotionEvent up = buildTouch(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2, 0.0f, displayId);
        ok &= HiddenApi.injectInputEvent(up, 0);
        up.recycle();
        return ok;
    }

    public boolean sendKeyCode(int displayId, int keyCode, int metaState) {
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = new KeyEvent(now, now + 20, KeyEvent.ACTION_UP, keyCode, 0, metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        HiddenApi.setInputEventDisplayId(down, displayId);
        HiddenApi.setInputEventDisplayId(up, displayId);
        return HiddenApi.injectInputEvent(down, 0) && HiddenApi.injectInputEvent(up, 0);
    }

    public int resolveKeyName(String key) {
        if (key == null) return KeyEvent.KEYCODE_UNKNOWN;
        String k = key.trim().toUpperCase();
        switch (k) {
            case "HOME": return KeyEvent.KEYCODE_HOME;
            case "BACK": return KeyEvent.KEYCODE_BACK;
            case "ENTER": return KeyEvent.KEYCODE_ENTER;
            case "DEL":
            case "BACKSPACE": return KeyEvent.KEYCODE_DEL;
            case "RECENTS":
            case "APP_SWITCH": return KeyEvent.KEYCODE_APP_SWITCH;
            case "VOLUME_UP": return KeyEvent.KEYCODE_VOLUME_UP;
            case "VOLUME_DOWN": return KeyEvent.KEYCODE_VOLUME_DOWN;
            case "POWER": return KeyEvent.KEYCODE_POWER;
            case "TAB": return KeyEvent.KEYCODE_TAB;
            case "ESCAPE":
            case "ESC": return KeyEvent.KEYCODE_ESCAPE;
            case "PASTE": return KeyEvent.KEYCODE_PASTE;
            default:
                try { return Integer.parseInt(k); } catch (NumberFormatException ignored) {}
                int kc = KeyEvent.keyCodeFromString(k.startsWith("KEYCODE_") ? k : "KEYCODE_" + k);
                return kc != KeyEvent.KEYCODE_UNKNOWN ? kc : KeyEvent.KEYCODE_UNKNOWN;
        }
    }

    public boolean typeText(int displayId, String text, boolean submit, boolean clearFirst) {
        if (clearFirst) {
            sendKeyCode(displayId, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON);
            sendKeyCode(displayId, KeyEvent.KEYCODE_DEL, 0);
        }
        boolean isAscii = true;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                isAscii = false;
                break;
            }
        }
        boolean ok;
        if (isAscii) {
            ok = typeAscii(displayId, text);
        } else {
            ok = typeViaClipboard(displayId, text);
        }
        if (submit) {
            sendKeyCode(displayId, KeyEvent.KEYCODE_ENTER, 0);
        }
        return ok;
    }

    private boolean typeAscii(int displayId, String text) {
        KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        KeyEvent[] events = kcm.getEvents(text.toCharArray());
        if (events == null) return typeViaClipboard(displayId, text);
        boolean ok = true;
        for (KeyEvent ev : events) {
            HiddenApi.setInputEventDisplayId(ev, displayId);
            ok &= HiddenApi.injectInputEvent(ev, 0);
        }
        return ok;
    }

    private boolean typeViaClipboard(int displayId, String text) {
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return false;
        ClipData previous = null;
        try { previous = cm.getPrimaryClip(); } catch (Throwable ignored) {}
        try {
            ClipData clip = ClipData.newPlainText("meow-vd", text);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            cm.setPrimaryClip(clip);
            try { Thread.sleep(40); } catch (InterruptedException ignored) {}
            boolean ok = sendKeyCode(displayId, KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON);
            if (!ok) ok = sendKeyCode(displayId, KeyEvent.KEYCODE_PASTE, 0);
            try { Thread.sleep(60); } catch (InterruptedException ignored) {}
            return ok;
        } finally {
            if (previous != null) {
                try { cm.setPrimaryClip(previous); } catch (Throwable ignored) {}
            }
        }
    }

    private MotionEvent buildTouch(long downTime, long eventTime, int action, float x, float y, float pressure, int displayId) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = pressure;
        coords[0].size = 1.0f;

        MotionEvent ev = MotionEvent.obtain(
            downTime, eventTime, action, 1, props, coords,
            0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        );
        HiddenApi.setInputEventDisplayId(ev, displayId);
        return ev;
    }
}
