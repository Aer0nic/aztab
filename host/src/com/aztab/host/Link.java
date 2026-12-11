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
    /** If more than this many video bytes are waiting, drop frames until the next keyframe. */
    private static final int VIDEO_BACKLOG_LIMIT = 96 * 1024;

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
                    c.setTcpNoDelay(true);
                    adopt(new Session(c, c.getInputStream(), c.getOutputStream(), c.getInetAddress().getHostAddress() + " (Wi-Fi)"));
                }
            } catch (Exception e) {
                Log.w(TAG, "tcp loop: " + e);
                try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
            }
        }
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
        volatile long bytesSent;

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
            } else if (waitKey) {
                return;
            } else if (videoBytes.get() > VIDEO_BACKLOG_LIMIT) {
                // Link can't keep up: drop until a fresh keyframe so latency stays bounded.
                waitKey = true;
                Runnable r = keyframeRequester;
                if (r != null) r.run();
                return;
            }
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
                    if (queue.isEmpty()) out.flush();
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
