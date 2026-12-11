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

    LinkClient(Listener l) { this.listener = l; }

    boolean isConnected() { return connected; }

    void setAddress(String a) {
        address = a;
        java.io.Closeable s = sock;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
    }

    void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "aztab-link");
        thread.start();
    }

    void stop() {
        running = false;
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
            String addr = address;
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
                listener.onState(true, "Connected to " + name);
                final java.io.Closeable fs = s;
                final OutputStream fo = rawOut;
                writer = new Thread(() -> writeLoop(fs, fo), "aztab-write");
                writer.start();
                out.offer(listener.hello());
                DataInputStream in = new DataInputStream(new BufferedInputStream(rawIn, 64 * 1024));
                while (running && addr.equals(address)) {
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
            if (s != null) try { s.close(); } catch (IOException ignored) {}
            sock = null;
            if (writer != null) writer.interrupt();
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
