package com.aztab.host;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.util.Log;

import com.aztab.proto.Proto;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Bluetooth RFCOMM server. One tablet session at a time; a new connection replaces the old one. */
final class Link {
    private static final String TAG = "AzTabLink";
    /** Default cap on queued video bytes; HostService tunes it from the measured link rate. */
    volatile int backlogLimit = 24 * 1024;

    interface Handler {
        void onConnected(Session s);
        void onMessage(Session s, byte type, DataInputStream in) throws IOException;
        void onDisconnected(Session s);
    }

    private final Context ctx;
    private final Handler handler;
    private volatile boolean running;
    private volatile BluetoothServerSocket server;
    private volatile java.net.ServerSocket tcpServer;
    static final int TCP_PORT = 47800;
    private volatile Session current;
    private Thread acceptThread;

    Link(Context ctx, Handler handler) {
        this.ctx = ctx;
        this.handler = handler;
    }

    Session current() { return current; }

    boolean isConnected() { Session s = current; return s != null && !s.closed; }

    String peerName() {
        Session s = current;
        return s == null ? null : s.name;
    }

    void start() {
        if (running) return;
        running = true;
        acceptThread = new Thread(this::acceptLoop, "aztab-accept");
        acceptThread.start();
        new Thread(this::tcpLoop, "aztab-tcp").start();
    }

    void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        try { if (tcpServer != null) tcpServer.close(); } catch (IOException ignored) {}
        Session s = current;
        if (s != null) s.close();
    }

    private synchronized void adopt(Session s) {
        Session old = current;
        if (old != null) old.close();
        current = s;
        s.begin();
    }

    /** Wi-Fi / loopback transport: same protocol over TCP (e.g. tablet on the phone's hotspot). */
    private void tcpLoop() {
        while (running) {
            try (java.net.ServerSocket ss = new java.net.ServerSocket(TCP_PORT)) {
                tcpServer = ss;
                while (running) {
                    java.net.Socket c = ss.accept();
                    new Thread(() -> acceptTcp(c), "aztab-tcp-hs").start();
                }
            } catch (Exception e) {
                Log.w(TAG, "tcp loop: " + e);
                try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
            }
        }
    }

    /** Adopt a TCP client only once it sends something: bare connect-and-close probes must not replace the live link. */
    private void acceptTcp(java.net.Socket c) {
        try {
            c.setTcpNoDelay(true);
            c.setSoTimeout(5000);
            BufferedInputStream in = new BufferedInputStream(c.getInputStream(), 64 * 1024);
            in.mark(1);
            if (in.read() < 0) { c.close(); return; }
            in.reset();
            c.setSoTimeout(8000);   // the tablet answers PINGs every 2 s; silence means Wi-Fi is gone
            adopt(new Session(c, in, c.getOutputStream(), c.getInetAddress().getHostAddress() + " (Wi-Fi)"));
        } catch (IOException e) {
            try { c.close(); } catch (IOException ignored) {}
        }
    }

    /** Local IPv4 addresses on Wi-Fi / hotspot interfaces (not mobile data). */
    static java.util.List<String> localAddresses() {
        java.util.List<String> r = new java.util.ArrayList<>();
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                String n = ni.getName();
                if (!ni.isUp() || ni.isLoopback() || n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("v4-")
                        || n.startsWith("tun") || n.startsWith("ipsec") || n.startsWith("dummy") || n.startsWith("seth")) continue;
                for (java.net.InetAddress a : java.util.Collections.list(ni.getInetAddresses()))
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) r.add(a.getHostAddress());
            }
        } catch (Exception ignored) {}
        return r;
    }

    private void acceptLoop() {
        while (running) {
            try {
                BluetoothAdapter ad = ((BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE)).getAdapter();
                if (ad == null || !ad.isEnabled()) { Thread.sleep(3000); continue; }
                server = ad.listenUsingRfcommWithServiceRecord(Proto.SERVICE_NAME, Proto.SERVICE_UUID);
                while (running) {
                    BluetoothSocket sock = server.accept();
                    String name;
                    try { name = sock.getRemoteDevice().getName(); } catch (SecurityException e) { name = "tablet"; }
                    adopt(new Session(sock, sock.getInputStream(), sock.getOutputStream(), name + " (Bluetooth)"));
                }
            } catch (Exception e) {
                Log.w(TAG, "accept loop: " + e);
                try { if (server != null) server.close(); } catch (IOException ignored) {}
                server = null;
                try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
            }
        }
    }

    final class Session {
        final java.io.Closeable sock;
        final InputStream inStream;
        final OutputStream outStream;
        final String name;
        private final LinkedBlockingDeque<byte[]> queue = new LinkedBlockingDeque<>();
        private final AtomicInteger videoBytes = new AtomicInteger();
        /** Video frames are tagged by identity so the sender can account for their size. */
        private final java.util.Set<byte[]> videoSet = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<byte[], Boolean>());
        volatile boolean closed;
        /** True until a keyframe gets through (new session, or after dropping frames). */
        private volatile boolean waitKey = true;
        volatile Runnable keyframeRequester;
        volatile boolean selfHealing;
        volatile long bytesSent;
        volatile int framesSent, framesDropped, lastKeySize;
        /** Set when frames were dropped; a keyframe is requested once the queue has drained. */
        private volatile boolean keyAfterDrain;

        int backlog() { return videoBytes.get(); }

        Session(java.io.Closeable sock, InputStream in, OutputStream out, String name) {
            this.sock = sock; this.inStream = in; this.outStream = out; this.name = name;
        }

        void begin() {
            new Thread(this::readLoop, "aztab-read").start();
            new Thread(this::sendLoop, "aztab-send").start();
            handler.onConnected(this);
        }

        void send(byte[] msg) {
            if (!closed) queue.offer(msg);
        }

        /** Codec config (SPS/PPS) must precede frames; resets the keyframe wait. */
        void sendVideoConfig(byte[] msg) {
            if (closed) return;
            waitKey = true;
            queue.offer(msg);
        }

        void sendVideo(byte[] msg, boolean key) {
            if (closed) return;
            if (key) {
                waitKey = false;
                keyAfterDrain = false;
                lastKeySize = msg.length;
            } else if (waitKey) {
                framesDropped++;
                Trace.dropped(msg);
                return;
            } else if (videoBytes.get() > Math.max(backlogLimit, lastKeySize * 3 / 2)) {
                framesDropped++;
                Trace.dropped(msg);
                if (selfHealing) return;   // intra-refresh repairs the picture within ~1 s, no keyframe needed
                // Otherwise drop until a keyframe, requested only once the queue drains
                // (asking immediately just queues another big keyframe behind the backlog).
                waitKey = true;
                keyAfterDrain = true;
                return;
            }
            framesSent++;
            synchronized (videoSet) { videoSet.add(msg); }
            videoBytes.addAndGet(msg.length);
            queue.offer(msg);
        }

        private void sendLoop() {
            try {
                OutputStream out = new BufferedOutputStream(outStream, 32 * 1024);
                while (!closed) {
                    byte[] m = queue.poll(1, TimeUnit.SECONDS);
                    if (m == null) continue;
                    out.write(m);
                    bytesSent += m.length;
                    boolean wasVideo;
                    synchronized (videoSet) { wasVideo = videoSet.remove(m); }
                    if (wasVideo) videoBytes.addAndGet(-m.length);
                    if (keyAfterDrain && videoBytes.get() < backlogLimit / 4) {
                        keyAfterDrain = false;
                        Runnable r = keyframeRequester;
                        if (r != null) r.run();
                    }
                    if (queue.isEmpty()) out.flush();
                    if (wasVideo) Trace.sent(m);
                }
            } catch (Exception e) {
                Log.i(TAG, "send loop ended: " + e);
            }
            close();
        }

        private void readLoop() {
            try {
                DataInputStream in = new DataInputStream(new BufferedInputStream(inStream, 8192));
                while (!closed) {
                    byte[] m = Proto.read(in);
                    DataInputStream p = new DataInputStream(new ByteArrayInputStream(m, 1, m.length - 1));
                    try {
                        handler.onMessage(this, m[0], p);
                    } catch (Exception e) {
                        Log.w(TAG, "handler error for type " + m[0], e);
                    }
                }
            } catch (IOException e) {
                Log.i(TAG, "read loop ended: " + e);
            }
            close();
        }

        void close() {
            synchronized (this) {
                if (closed) return;
                closed = true;
            }
            try { sock.close(); } catch (IOException ignored) {}
            queue.clear();
            if (current == this) current = null;
            handler.onDisconnected(this);
        }
    }
}
