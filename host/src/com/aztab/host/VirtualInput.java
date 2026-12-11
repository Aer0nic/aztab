package com.aztab.host;

import android.os.SystemClock;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.MotionEvent;

import com.aztab.proto.Proto;

/** Turns the tablet's per-pointer touch messages into real multi-touch MotionEvents. */
final class VirtualInput {
    private final SparseArray<float[]> pointers = new SparseArray<>();
    private long downTime;

    /** Returns the event to inject, or null. x/y are normalized; w/h is the virtual display size. */
    synchronized MotionEvent onTouch(int action, int id, float x, float y, int w, int h) {
        float px = Math.max(0, Math.min(w - 1, x * w)), py = Math.max(0, Math.min(h - 1, y * h));
        long now = SystemClock.uptimeMillis();
        int a;
        switch (action) {
            case Proto.TOUCH_DOWN:
                if (pointers.size() == 0) downTime = now;
                pointers.put(id, new float[]{px, py});
                a = pointers.size() == 1 ? MotionEvent.ACTION_DOWN
                        : MotionEvent.ACTION_POINTER_DOWN | (pointers.indexOfKey(id) << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                return build(a, now);
            case Proto.TOUCH_MOVE: {
                float[] p = pointers.get(id);
                if (p == null) return null;
                p[0] = px; p[1] = py;
                return build(MotionEvent.ACTION_MOVE, now);
            }
            case Proto.TOUCH_UP: {
                float[] p = pointers.get(id);
                if (p == null) return null;
                p[0] = px; p[1] = py;
                a = pointers.size() == 1 ? MotionEvent.ACTION_UP
                        : MotionEvent.ACTION_POINTER_UP | (pointers.indexOfKey(id) << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                MotionEvent ev = build(a, now);
                pointers.remove(id);
                return ev;
            }
            default: {
                if (pointers.size() == 0) return null;
                MotionEvent ev = build(MotionEvent.ACTION_CANCEL, now);
                pointers.clear();
                return ev;
            }
        }
    }

    private MotionEvent build(int action, long now) {
        int n = pointers.size();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = pointers.keyAt(i);
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = pointers.valueAt(i)[0];
            coords[i].y = pointers.valueAt(i)[1];
            coords[i].pressure = 1f;
            coords[i].size = 1f;
        }
        return MotionEvent.obtain(downTime, now, action, n, props, coords, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
    }
}
