package com.aztab.display;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.util.List;

/**
 * Joins the phone's private AzTab hotspot using the name/password it sent over Bluetooth.
 * Fire OS 7 is Android 9; with targetSdk 28 apps may still add and select Wi-Fi networks directly.
 */
final class WifiJoin {
    private static final String TAG = "AzTabWifi";

    interface OnConnected { void run(); }

    static void join(Context c, String ssid, String pass) {
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (!wm.isWifiEnabled()) wm.setWifiEnabled(true);
            String quoted = "\"" + ssid + "\"";
            android.net.wifi.WifiInfo cur = wm.getConnectionInfo();
            if (cur != null && quoted.equals(cur.getSSID())) { Log.i(TAG, "already on " + ssid); return; }
            WifiConfiguration cfg = new WifiConfiguration();
            cfg.SSID = quoted;
            cfg.preSharedKey = "\"" + pass + "\"";
            cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            int id = -1;
            List<WifiConfiguration> saved = wm.getConfiguredNetworks();
            if (saved != null) {
                for (WifiConfiguration w : saved) {
                    if (quoted.equals(w.SSID)) { cfg.networkId = w.networkId; id = wm.updateNetwork(cfg); break; }
                }
                // Old AzTab hotspots (new random name each time): forget them.
                for (WifiConfiguration w : saved)
                    if (w.SSID != null && !quoted.equals(w.SSID) && w.SSID.startsWith("\"AndroidShare_")) wm.removeNetwork(w.networkId);
            }
            if (id < 0) id = wm.addNetwork(cfg);
            if (id < 0) { Log.w(TAG, "addNetwork failed"); return; }
            // Connect to it now. Home Wi-Fi stays saved and is used again when the hotspot is gone.
            boolean ok = wm.enableNetwork(id, true);
            wm.reconnect();
            Log.i(TAG, "joining " + ssid + " id " + id + " -> " + ok);
        } catch (Exception e) {
            Log.w(TAG, "join", e);
        }
    }

    /** Calls back whenever the tablet (re)connects to a Wi-Fi network. */
    static BroadcastReceiver watch(Context c, OnConnected cb) {
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent i) {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkInfo ni = cm.getActiveNetworkInfo();
                if (ni != null && ni.isConnected() && ni.getType() == ConnectivityManager.TYPE_WIFI) cb.run();
            }
        };
        c.registerReceiver(r, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        return r;
    }
}
