package com.aztab.host;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Shizuku user service: runs in a separate process with the shell (ADB) identity, which is allowed to
 * create trusted virtual displays, start any app on them and inject input into them — the same
 * privileges scrcpy's --new-display uses. The phone's own screen is left alone.
 */
public class VirtualScreenService extends IVirtualScreen.Stub {
    private static final String TAG = "AzTabVScreen";
    private static final String SHELL = "com.android.shell";

    // DisplayManager.VIRTUAL_DISPLAY_FLAG_* (several are @hide)
    private static final int PUBLIC = 1, PRESENTATION = 1 << 1, OWN_CONTENT_ONLY = 1 << 3,
            SUPPORTS_TOUCH = 1 << 6, TRUSTED = 1 << 10, OWN_DISPLAY_GROUP = 1 << 11,
            ALWAYS_UNLOCKED = 1 << 12, TOUCH_FEEDBACK_DISABLED = 1 << 13, OWN_FOCUS = 1 << 14;

    private final Context base;
    private VirtualDisplay vd;
    private int displayId = -1;
    /** Display that injected input goes to: the virtual display, or the phone screen (0) when mirroring. */
    private int inputDisplay = -1;
    private Object inputManager;
    private Method injectMethod, setDisplayIdMethod;

    public VirtualScreenService() { this(null); }

    public VirtualScreenService(Context context) {
        base = context;
        Log.i(TAG, "started, uid " + android.os.Process.myUid());
    }

    /** Context that presents itself as the shell package, matching our uid for permission checks. */
    private Context shellContext() {
        Context b = base != null ? base : systemContext();
        return new ContextWrapper(b) {
            @Override public String getPackageName() { return SHELL; }
            @Override public String getOpPackageName() { return SHELL; }
            @Override public AttributionSource getAttributionSource() {
                return new AttributionSource.Builder(android.os.Process.myUid()).setPackageName(SHELL).build();
            }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    private static Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            return (Context) at.getMethod("getSystemContext").invoke(thread);
        } catch (Exception e) {
            throw new RuntimeException("no system context", e);
        }
    }

    @Override public void destroy() {
        release();
        System.exit(0);
    }

    @Override public synchronized int create(String name, int width, int height, int dpi, Surface surface) {
        release();
        try {
            Constructor<DisplayManager> c = DisplayManager.class.getDeclaredConstructor(Context.class);
            c.setAccessible(true);
            DisplayManager dm = c.newInstance(shellContext());
            int flags = PUBLIC | PRESENTATION | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | TRUSTED
                    | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED | TOUCH_FEEDBACK_DISABLED | OWN_FOCUS;
            vd = dm.createVirtualDisplay(name, width, height, dpi, surface, flags);
            displayId = vd.getDisplay().getDisplayId();
            inputDisplay = displayId;
            Log.i(TAG, "virtual display " + displayId + " " + width + "x" + height + " @" + dpi + "dpi");
            return displayId;
        } catch (Throwable t) {
            Log.e(TAG, "create failed", t);
            throw new IllegalStateException("create virtual display failed: " + t);
        }
    }

    @Override public synchronized int createMirror(String name, int width, int height, Surface surface) {
        release();
        try {
            VirtualDisplay v = null;
            try {
                // Hidden API 34+: DisplayManager.createVirtualDisplay(name, w, h, displayIdToMirror, surface) (as scrcpy)
                Method m = DisplayManager.class.getMethod("createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class);
                v = (VirtualDisplay) m.invoke(null, name, width, height, 0, surface);
            } catch (Throwable t) {
                Log.w(TAG, "mirror API unavailable: " + t);
            }
            if (v == null) {
                Constructor<DisplayManager> c = DisplayManager.class.getDeclaredConstructor(Context.class);
                c.setAccessible(true);
                v = c.newInstance(shellContext()).createVirtualDisplay(name, width, height, 160, surface, PUBLIC | (1 << 4) /* AUTO_MIRROR */);
            }
            vd = v;
            displayId = v.getDisplay() != null ? v.getDisplay().getDisplayId() : 1;
            inputDisplay = 0;
            Log.i(TAG, "mirror display " + displayId + " " + width + "x" + height);
            return displayId;
        } catch (Throwable t) {
            Log.e(TAG, "mirror failed", t);
            throw new IllegalStateException("mirror display failed: " + t);
        }
    }

    @Override public synchronized void resize(int width, int height, int dpi) {
        if (vd != null) vd.resize(width, height, dpi);
    }

    @Override public synchronized void setSurface(Surface surface) {
        if (vd != null) vd.setSurface(surface);
    }

    @Override public synchronized void release() {
        if (vd != null) {
            // No DESTROY_CONTENT_ON_REMOVAL flag: apps on the display move back to the phone screen.
            vd.release();
            vd = null;
            displayId = -1;
            inputDisplay = -1;
        }
    }

    @Override public String launch(String component) {
        return am("-n", component);
    }

    private static Class<?> displayControl;

    /**
     * Switches the phone's own screen panel off (or back on) without putting Android to sleep, so the
     * tablet's virtual screen keeps rendering. Same technique as scrcpy's --turn-screen-off.
     */
    @Override public boolean setPanelPower(boolean on) {
        try {
            java.lang.reflect.Method spm = android.view.SurfaceControl.class.getMethod("setDisplayPowerMode", android.os.IBinder.class, int.class);
            int mode = on ? 2 /* POWER_MODE_NORMAL */ : 0 /* POWER_MODE_OFF */;
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                if (displayControl == null) {
                    Class<?> f = Class.forName("com.android.internal.os.ClassLoaderFactory");
                    java.lang.reflect.Method m = f.getDeclaredMethod("createClassLoader", String.class, String.class, String.class,
                            ClassLoader.class, int.class, boolean.class, String.class);
                    ClassLoader cl = (ClassLoader) m.invoke(null, "/system/framework/services.jar", null, null,
                            ClassLoader.getSystemClassLoader(), 0, true, null);
                    Class<?> dc = cl.loadClass("com.android.server.display.DisplayControl");
                    java.lang.reflect.Method load = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
                    load.setAccessible(true);
                    load.invoke(Runtime.getRuntime(), dc, "android_servers");
                    displayControl = dc;
                }
                long[] ids = (long[]) displayControl.getMethod("getPhysicalDisplayIds").invoke(null);
                java.lang.reflect.Method tok = displayControl.getMethod("getPhysicalDisplayToken", long.class);
                for (long id : ids) spm.invoke(null, tok.invoke(null, id), mode);
            } else {
                Object t = android.view.SurfaceControl.class.getMethod("getInternalDisplayToken").invoke(null);
                spm.invoke(null, t, mode);
            }
            Log.i(TAG, "phone panel " + (on ? "on" : "off"));
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "panel power", e);
            return false;
        }
    }

    @Override public void wakeUp() {
        try { new ProcessBuilder("input", "keyevent", "KEYCODE_WAKEUP").start().waitFor(); } catch (Exception ignored) {}
    }

    @Override public String prepareAutoStart() {
        String shizuku = ShizukuSetup.PKG;
        StringBuilder out = new StringBuilder();
        java.util.List<String[]> cmds = new java.util.ArrayList<>();
        cmds.add(new String[]{"pm", "grant", shizuku, "android.permission.WRITE_SECURE_SETTINGS"});
        cmds.add(new String[]{"cmd", "deviceidle", "whitelist", "+" + shizuku});
        cmds.add(new String[]{"cmd", "deviceidle", "whitelist", "+com.aztab.host"});
        for (String[] c : cmds) {
            try {
                Process p = new ProcessBuilder(c).redirectErrorStream(true).start();
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line).append(' ');
                }
                int code = p.waitFor();
                if (code != 0) out.append(String.join(" ", c)).append(": ").append(sb.toString().trim()).append('\n');
            } catch (Exception e) {
                out.append(String.join(" ", c)).append(": ").append(e).append('\n');
            }
        }
        Log.i(TAG, "prepareAutoStart: " + (out.length() == 0 ? "ok" : out));
        return out.toString();
    }

    @Override public boolean hasTaskOn(String pkg) {
        if (displayId < 0) return false;
        try {
            Process p = new ProcessBuilder("am", "stack", "list").redirectErrorStream(true).start();
            boolean found = false;
            int display = -1;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    int at = line.indexOf(" displayId=");
                    if (line.startsWith("RootTask ") && at >= 0) {
                        String v = line.substring(at + 11).split(" ")[0];
                        try { display = Integer.parseInt(v); } catch (NumberFormatException e) { display = -1; }
                    } else if (display == displayId && line.contains("taskId=") && line.contains(": " + pkg + "/")) {
                        found = true;
                    }
                }
            }
            p.waitFor();
            return found;
        } catch (Exception e) {
            Log.w(TAG, "hasTaskOn", e);
            return true;   // unknown: don't relaunch on a guess
        }
    }

    @Override public String launchUri(String pkg, String uri) {
        return am("-a", "android.intent.action.VIEW", "-d", uri, "-p", pkg);
    }

    private String am(String... target) {
        if (displayId < 0) return "no display";
        String component = String.join(" ", target);
        try {
            java.util.List<String> cmd = new java.util.ArrayList<>(java.util.Arrays.asList(
                    "am", "start", "--display", String.valueOf(displayId), "-f", "0x10000000"));
            cmd.addAll(java.util.Arrays.asList(target));
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
            p.waitFor();
            Log.i(TAG, "launch " + component + " on " + displayId + ": " + sb.toString().trim());
            return sb.toString();
        } catch (Exception e) {
            return "launch failed: " + e;
        }
    }

    private boolean inject(InputEvent ev) {
        try {
            if (inputManager == null) {
                Class<?> cls;
                try { cls = Class.forName("android.hardware.input.InputManagerGlobal"); }
                catch (ClassNotFoundException e) { cls = Class.forName("android.hardware.input.InputManager"); }
                inputManager = cls.getMethod("getInstance").invoke(null);
                injectMethod = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
                setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
            }
            setDisplayIdMethod.invoke(ev, inputDisplay);
            return (Boolean) injectMethod.invoke(inputManager, ev, 0 /* INJECT_INPUT_EVENT_MODE_ASYNC */);
        } catch (Throwable t) {
            Log.w(TAG, "inject failed", t);
            return false;
        }
    }

    @Override public void injectMotion(MotionEvent event) {
        if (displayId < 0) return;
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        inject(event);
        event.recycle();
    }

    @Override public void injectText(String text) {
        if (displayId < 0 || text == null || text.isEmpty()) return;
        android.view.KeyCharacterMap kcm = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD);
        KeyEvent[] events = kcm.getEvents(text.toCharArray());
        if (events != null) {
            for (KeyEvent e : events) inject(KeyEvent.changeTimeRepeat(e, SystemClock.uptimeMillis(), 0));
            return;
        }
        // Characters the virtual keymap can't produce (accents, emoji): fall back to `input text`.
        try {
            new ProcessBuilder("input", "-d", String.valueOf(displayId), "text", text.replace(" ", "%s")).start().waitFor();
        } catch (Exception ignored) {}
    }

    @Override public void injectKey(int keyCode) {
        if (displayId < 0) return;
        long now = SystemClock.uptimeMillis();
        inject(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD));
        inject(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD));
    }
}
