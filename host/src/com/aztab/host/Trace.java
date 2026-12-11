package com.aztab.host;

import android.util.Log;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Per-frame timing trace for latency debugging. Off unless enabled with
 * {@code adb shell setprop log.tag.AzTabTrace DEBUG}.
 */
final class Trace {
    static final String TAG = "AzTabTrace";
    private static final Map<byte[], long[]> meta = Collections.synchronizedMap(new IdentityHashMap<byte[], long[]>());
    private static int n;

    static boolean on() { return Log.isLoggable(TAG, Log.DEBUG); }

    /** Encoder produced a frame: captured at capUs, out of the encoder at outUs (System.nanoTime based). */
    static void encoded(byte[] msg, long capUs, long outUs) {
        if (!on()) return;
        if (meta.size() > 300) meta.clear();
        meta.put(msg, new long[]{capUs, outUs});
    }

    /** Frame handed to the socket. */
    static void sent(byte[] msg) {
        long[] t = meta.remove(msg);
        if (t == null) return;
        long now = System.nanoTime() / 1000;
        Log.d(TAG, "F " + (n++) + " sz=" + msg.length + " enc=" + (t[1] - t[0]) / 1000 + " q=" + (now - t[1]) / 1000
                + " wall=" + System.currentTimeMillis());
    }

    static void dropped(byte[] msg) {
        if (meta.remove(msg) != null) Log.d(TAG, "D sz=" + msg.length + " wall=" + System.currentTimeMillis());
    }
}
