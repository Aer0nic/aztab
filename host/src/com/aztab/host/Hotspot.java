package com.aztab.host;

import android.content.Context;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.util.Log;

/**
 * Private phone-to-tablet Wi-Fi using Android's "local-only hotspot": no internet sharing (so no mobile
 * data use), random name and password each time, which are sent to the tablet over Bluetooth.
 */
final class Hotspot {
    private static final String TAG = "AzTabHotspot";

    interface Listener {
        void onUp(String ssid, String pass);
        void onDown(String why);
    }

    private final WifiManager wm;
    private final Handler h;
    private final Listener l;
    private WifiManager.LocalOnlyHotspotReservation res;
    private boolean starting;
    private String ssid, pass;
    volatile String state = "off";

    Hotspot(Context c, Handler h, Listener l) {
        wm = c.getSystemService(WifiManager.class);
        this.h = h;
        this.l = l;
    }

    boolean isUp() { return res != null; }
    String ssid() { return ssid; }

    void start() {
        h.post(() -> {
            if (res != null) { l.onUp(ssid, pass); return; }
            if (starting) return;
            starting = true;
            state = "starting…";
            try {
                wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                    @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
                        starting = false;
                        res = r;
                        SoftApConfiguration c = r.getSoftApConfiguration();
                        String s = c.getWifiSsid() != null ? c.getWifiSsid().toString() : String.valueOf(c.getSsid());
                        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length() - 1);
                        ssid = s;
                        pass = c.getPassphrase();
                        state = "on (" + ssid + ")";
                        Log.i(TAG, "local hotspot up: " + ssid);
                        l.onUp(ssid, pass);
                    }
                    @Override public void onStopped() {
                        starting = false;
                        res = null;
                        state = "off";
                        Log.i(TAG, "local hotspot stopped");
                        l.onDown("stopped");
                    }
                    @Override public void onFailed(int reason) {
                        starting = false;
                        res = null;
                        state = reason == ERROR_INCOMPATIBLE_MODE ? "not needed: your regular hotspot is on (the tablet can use that; join it once on the tablet)"
                                : reason == ERROR_TETHERING_DISALLOWED ? "not allowed on this phone" : "couldn't start (" + reason + ")";
                        Log.w(TAG, "local hotspot failed: " + reason);
                        l.onDown(state);
                    }
                }, h);
            } catch (SecurityException e) {
                starting = false;
                state = "needs the Nearby devices permission";
                Log.w(TAG, "start", e);
                l.onDown(state);
            } catch (Exception e) {
                starting = false;
                state = "error: " + e.getMessage();
                Log.w(TAG, "start", e);
                l.onDown(state);
            }
        });
    }

    void stop() {
        h.post(() -> {
            if (res != null) { try { res.close(); } catch (Exception ignored) {} }
            res = null;
            state = "off";
        });
    }
}
