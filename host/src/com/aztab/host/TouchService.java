package com.aztab.host;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;

import com.aztab.proto.Proto;

import java.util.ArrayList;
import java.util.List;

/**
 * Replays tablet touches on the phone. Strokes are collected while the tablet finger is down and
 * dispatched as one gesture (tap, long-press, swipe, pinch) when the last finger lifts.
 * Also performs Back/Home/Recents and launches apps (an accessibility service may start activities
 * from the background).
 */
public class TouchService extends AccessibilityService {
    private static final String TAG = "AzTabTouch";
    static volatile TouchService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final SparseArray<Stroke> active = new SparseArray<>();
    private final List<Stroke> finished = new ArrayList<>();
    private int gestureStart;

    private static final class Stroke {
        final Path path = new Path();
        final int start;
        int end;
        Stroke(int start) { this.start = start; this.end = start; }
    }

    @Override protected void onServiceConnected() {
        instance = this;
        Log.i(TAG, "connected");
        // The system binds us at boot and after app updates: bring the Bluetooth host up with it.
        if (HostService.instance == null
                && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try { startForegroundService(new Intent(this, HostService.class)); }
            catch (Exception e) { Log.w(TAG, "could not start host service", e); }
        }
    }
    @Override public boolean onUnbind(Intent intent) { Log.i(TAG, "unbind"); if (instance == this) instance = null; return super.onUnbind(intent); }
    @Override public void onDestroy() { Log.i(TAG, "destroy"); if (instance == this) instance = null; super.onDestroy(); }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}

    private Point screen() {
        Display d = ((DisplayManager) getSystemService(DISPLAY_SERVICE)).getDisplay(Display.DEFAULT_DISPLAY);
        Point p = new Point();
        d.getRealSize(p);
        return p;
    }

    /** x, y are normalized 0..1 over the mirrored screen; t is the tablet's clock in ms. */
    void onTouch(int action, int id, float x, float y, int t) {
        main.post(() -> {
            Point s = screen();
            float px = Math.max(0, Math.min(s.x - 1, x * s.x));
            float py = Math.max(0, Math.min(s.y - 1, y * s.y));
            switch (action) {
                case Proto.TOUCH_DOWN: {
                    if (active.size() == 0 && finished.isEmpty()) gestureStart = t;
                    Stroke st = new Stroke(t);
                    st.path.moveTo(px, py);
                    active.put(id, st);
                    break;
                }
                case Proto.TOUCH_MOVE: {
                    Stroke st = active.get(id);
                    if (st != null) { st.path.lineTo(px, py); st.end = t; }
                    break;
                }
                case Proto.TOUCH_UP: {
                    Stroke st = active.get(id);
                    if (st != null) {
                        st.path.lineTo(px, py);
                        st.end = t;
                        active.remove(id);
                        finished.add(st);
                    }
                    if (active.size() == 0) dispatch();
                    break;
                }
                default:
                    active.clear();
                    finished.clear();
            }
        });
    }

    private void dispatch() {
        if (finished.isEmpty()) return;
        GestureDescription.Builder b = new GestureDescription.Builder();
        long maxDur = GestureDescription.getMaxGestureDuration();
        int n = 0;
        for (Stroke st : finished) {
            if (n++ >= GestureDescription.getMaxStrokeCount()) break;
            long startOff = Math.max(0, st.start - gestureStart);
            long dur = Math.max(1, st.end - st.start);
            if (startOff >= maxDur - 1) continue;
            dur = Math.min(dur, maxDur - startOff);
            b.addStroke(new GestureDescription.StrokeDescription(st.path, startOff, dur));
        }
        finished.clear();
        try {
            dispatchGesture(b.build(), null, null);
        } catch (Exception e) {
            Log.w(TAG, "gesture rejected", e);
        }
    }

    void nav(int which) {
        int a;
        switch (which) {
            case Proto.NAV_BACK: a = GLOBAL_ACTION_BACK; break;
            case Proto.NAV_HOME: a = GLOBAL_ACTION_HOME; break;
            case Proto.NAV_RECENTS: a = GLOBAL_ACTION_RECENTS; break;
            case Proto.NAV_NOTIFICATIONS: a = GLOBAL_ACTION_NOTIFICATIONS; break;
            default: return;
        }
        main.post(() -> performGlobalAction(a));
    }

    void launch(Intent i) {
        main.post(() -> {
            try { startActivity(i); } catch (Exception e) { Log.w(TAG, "launch failed", e); }
        });
    }
}
