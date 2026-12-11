package com.aztab.display;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.util.Log;

import com.aztab.proto.Proto;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Keeps an RFCOMM connection to the phone alive, reconnecting forever. */
final class LinkClient {
    private static final String TAG = "AzTabLink";

    interface Listener {
        void onState(boolean connected, String text);
        /** Called on the link thread. */
        void onMessage(byte type, DataInputStream in, int len) throws IOException;
        /** First message to send after connecting. */
        byte[] hello();
    }

    private final Listener listener;
    private volatile String address;
    private volatile boolean running;
    private volatile java.io.Closeable sock;
    private final LinkedBlockingQueue<byte[]> out = new LinkedBlockingQueue<>();
    private volatile boolean connected;
    private Thread thread;
    /** "tcp:ip:port" found reachable while on Bluetooth; used in preference until it fails. */
    private volatile String upgrade;
    private volatile boolean onUpgrade;

    boolean onWifi() { return connected && onUpgrade; }

    private volatile android.content.SharedPreferences prefs;
    void setPrefs(android.content.SharedPreferences p) { prefs = p; }

    /**
     * The tablet's Wi-Fi and Bluetooth share one radio. While Bluetooth is on, its background scans
     * (Alexa, fitness apps...) blank Wi-Fi for ~0.5 s every ~10 s, which shows up as video hiccups.
     * Once the link runs over Wi-Fi, Bluetooth isn't needed, so pause it; it comes back if Wi-Fi fails.
     */
    private void pauseBluetooth() {
        android.content.SharedPreferences p = prefs;
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        if (p == null || ad == null || !ad.isEnabled() || !p.getBoolean("btPause", true)) return;
        try {
            if (ad.disable()) {
                p.edit().putBoolean("btPausedByUs", true).apply();
                Log.i(TAG, "on Wi-Fi: Bluetooth paused to keep the radio free");
            }
        } catch (Exception e) { Log.w(TAG, "bt pause: " + e); }
    }

    /** Turns Bluetooth back on if we paused it. */
    void resumeBluetooth() {
        android.content.SharedPreferences p = prefs;
        if (p == null || !p.getBoolean("btPausedByUs", false)) return;
        p.edit().putBoolean("btPausedByUs", false).apply();
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        try { if (ad != null && !ad.isEnabled()) ad.enable(); } catch (Exception e) { Log.w(TAG, "bt resume: " + e); }
        Log.i(TAG, "Bluetooth resumed");
    }

    /** Probes the phone's local addresses; if one answers, switches the link from Bluetooth to Wi-Fi. */
    void tryWifi(java.util.List<String> ips) {
        if (ips.isEmpty() || onUpgrade || (address != null && address.startsWith("tcp:"))) return;
        new Thread(() -> {
            for (String ip : sameSubnetFirst(ips)) {
                try (java.net.Socket probe = new java.net.Socket()) {
                    probe.connect(new java.net.InetSocketAddress(ip, 47800), 1500);
                    Log.i(TAG, "phone reachable over Wi-Fi at " + ip + ", switching");
                    upgrade = "tcp:" + ip + ":47800";
                    java.io.Closeable s = sock;
                    if (s != null) try { s.close(); } catch (IOException ignored) {}
                    return;
                } catch (IOException e) {
                    Log.i(TAG, "no Wi-Fi route to " + ip);
                }
            }
        }, "aztab-wifi-probe").start();
    }

    /** Addresses on the tablet's own subnet first (a direct hop, not routed through the phone). */
    private static java.util.List<String> sameSubnetFirst(java.util.List<String> ips) {
        java.util.List<String> mine = new java.util.ArrayList<>();
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces()))
                for (java.net.InetAddress a : java.util.Collections.list(ni.getInetAddresses()))
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        String h = a.getHostAddress();
                        mine.add(h.substring(0, h.lastIndexOf('.') + 1));
                    }
        } catch (Exception ignored) {}
        java.util.List<String> first = new java.util.ArrayList<>(), rest = new java.util.ArrayList<>();
        for (String ip : ips) {
            String pre = ip.substring(0, ip.lastIndexOf('.') + 1);
            (mine.contains(pre) ? first : rest).add(ip);
        }
        first.addAll(rest);
        return first;
    }

    LinkClient(Listener l) { this.listener = l; }

    boolean isConnected() { return connected; }

    void setAddress(String a) {
        address = a;
        java.io.Closeable s = sock;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
    }

    void start() {
        if (running) return;
        resumeBluetooth();   // in case the app was killed while Bluetooth was paused
        running = true;
        thread = new Thread(this::loop, "aztab-link");
        thread.start();
    }

    void stop() {
        running = false;
        resumeBluetooth();
        java.io.Closeable s = sock;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
        if (thread != null) thread.interrupt();
    }

    void send(byte[] msg) {
        if (connected) out.offer(msg);
    }

    private void loop() {
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        while (running) {
            String addr = upgrade != null ? upgrade : address;
            onUpgrade = upgrade != null;
            if ((addr == null || !addr.startsWith("tcp:")) && (ad == null || !ad.isEnabled())) {
                listener.onState(false, "Bluetooth is off");
                sleep(2000);
                continue;
            }
            if (addr == null) {
                listener.onState(false, "Choose your phone (long-press the gear)");
                sleep(1000);
                continue;
            }
            boolean tcp = addr.startsWith("tcp:");
            String name = addr;
            java.io.Closeable s = null;
            InputStream rawIn;
            OutputStream rawOut;
            Thread writer = null;
            try {
                if (tcp) {
                    // "tcp:host:port" — Wi-Fi transport (e.g. phone hotspot) or loopback testing
                    String[] hp = addr.substring(4).split(":");
                    name = hp[0];
                    listener.onState(false, "Connecting to " + name + " over Wi-Fi…");
                    java.net.Socket ts = new java.net.Socket();
                    s = ts;
                    sock = ts;
                    ts.connect(new java.net.InetSocketAddress(hp[0], hp.length > 1 ? Integer.parseInt(hp[1]) : 47800), 5000);
                    ts.setTcpNoDelay(true);
                    ts.setSoTimeout(8000);   // phone PINGs every 2 s; silence = Wi-Fi gone, fall back
                    rawIn = ts.getInputStream();
                    rawOut = ts.getOutputStream();
                } else {
                    BluetoothDevice dev = ad.getRemoteDevice(addr);
                    if (dev.getName() != null) name = dev.getName();
                    listener.onState(false, "Connecting to " + name + "…");
                    ad.cancelDiscovery();
                    BluetoothSocket bs = dev.createRfcommSocketToServiceRecord(Proto.SERVICE_UUID);
                    s = bs;
                    sock = bs;
                    bs.connect();
                    rawIn = bs.getInputStream();
                    rawOut = bs.getOutputStream();
                }
                out.clear();
                connected = true;
                listener.onState(true, onUpgrade ? "Connected over Wi-Fi" : "Connected to " + name);
                if (onUpgrade) pauseBluetooth();
                final java.io.Closeable fs = s;
                final OutputStream fo = rawOut;
                writer = new Thread(() -> writeLoop(fs, fo), "aztab-write");
                writer.start();
                out.offer(listener.hello());
                DataInputStream in = new DataInputStream(new BufferedInputStream(rawIn, 64 * 1024));
                while (running && (addr.equals(address) || addr.equals(upgrade))) {
                    byte[] m = Proto.read(in);
                    DataInputStream p = new DataInputStream(new ByteArrayInputStream(m, 1, m.length - 1));
                    listener.onMessage(m[0], p, m.length - 1);
                }
            } catch (IOException e) {
                Log.i(TAG, "link: " + e.getMessage());
            } catch (Exception e) {
                Log.w(TAG, "link error", e);
            }
            connected = false;
            if (onUpgrade) {   // Wi-Fi link failed or dropped: back to Bluetooth right away
                Log.i(TAG, "Wi-Fi link lost, back to Bluetooth");
                resumeBluetooth();
                upgrade = null;
                onUpgrade = false;
                if (s != null) try { s.close(); } catch (IOException ignored) {}
                sock = null;
                if (writer != null) writer.interrupt();
                continue;
            }
            if (s != null) try { s.close(); } catch (IOException ignored) {}
            sock = null;
            if (writer != null) writer.interrupt();
            if (running && upgrade != null) continue;   // switching to Wi-Fi: reconnect immediately
            if (running) {
                listener.onState(false, "Phone not reachable. Is AzTab Host running on " + name + "?");
                sleep(2500);
            }
        }
    }

    private void writeLoop(java.io.Closeable s, OutputStream raw) {
        try {
            OutputStream os = new BufferedOutputStream(raw, 4096);
            while (connected && sock == s) {
                byte[] m = out.poll(1, TimeUnit.SECONDS);
                if (m == null) continue;
                os.write(m);
                if (out.isEmpty()) os.flush();
            }
        } catch (Exception e) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
