package com.aztab.display;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import com.aztab.proto.Proto;

import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** H.264 decoder rendering straight to a Surface, fed from the link thread. */
final class VideoDecoder {
    private static final String TAG = "AzTabVideo";

    private static final class Item {
        final int flags; final byte[] data; final int w, h; final boolean reset;
        Item(int flags, byte[] data) { this.flags = flags; this.data = data; w = h = 0; reset = false; }
        Item(int w, int h) { flags = 0; data = null; this.w = w; this.h = h; reset = true; }
    }

    private final LinkedBlockingQueue<Item> queue = new LinkedBlockingQueue<>();
    private final Runnable requestKeyframe;
    private volatile Surface surface;
    private volatile boolean surfaceChanged;
    private volatile boolean running = true;
    private MediaCodec codec;
    private int w, h;
    private byte[] csd;
    private boolean waitKey = true;
    private long frames;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    VideoDecoder(Runnable requestKeyframe) {
        this.requestKeyframe = requestKeyframe;
        new Thread(this::loop, "aztab-decode").start();
    }

    long frames() { return frames; }

    void setSurface(Surface s) {
        surface = s;
        surfaceChanged = true;
        queue.offer(new Item(0, null)); // wake the thread
    }

    void reset(int w, int h) { queue.offer(new Item(w, h)); }

    void offer(int flags, byte[] data) {
        // If decoding falls behind, drop what is queued and wait for a keyframe.
        if (queue.size() > 60) { queue.clear(); waitKeyFromOtherThread = true; }
        queue.offer(new Item(flags, data));
    }

    private volatile boolean waitKeyFromOtherThread;

    void quit() { running = false; queue.offer(new Item(0, null)); }

    private void release() {
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) {}
            try { codec.release(); } catch (Exception ignored) {}
            codec = null;
        }
    }

    private boolean ensureCodec() {
        if (codec != null) return true;
        Surface s = surface;
        if (s == null || !s.isValid() || w <= 0) return false;
        try {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(256 * 1024, w * h));
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(f, s, null, 0);
            codec.start();
            waitKey = true;
            if (csd != null) feed(MediaCodec.BUFFER_FLAG_CODEC_CONFIG, csd);
            requestKeyframe.run();
            return true;
        } catch (Exception e) {
            Log.e(TAG, "decoder init", e);
            release();
            return false;
        }
    }

    private void feed(int codecFlags, byte[] data) {
        try {
            int idx = -1;
            for (int tries = 0; tries < 50 && idx < 0; tries++) {
                idx = codec.dequeueInputBuffer(10_000);
                if (idx < 0) drain();
            }
            if (idx < 0) { waitKey = true; requestKeyframe.run(); return; }
            ByteBuffer b = codec.getInputBuffer(idx);
            b.clear();
            if (data.length > b.capacity()) { codec.queueInputBuffer(idx, 0, 0, 0, 0); return; }
            b.put(data);
            codec.queueInputBuffer(idx, 0, data.length, System.nanoTime() / 1000, codecFlags);
        } catch (Exception e) {
            Log.w(TAG, "feed", e);
            release();
        }
    }

    private void drain() {
        if (codec == null) return;
        try {
            while (true) {
                int idx = codec.dequeueOutputBuffer(info, 0);
                if (idx >= 0) {
                    codec.releaseOutputBuffer(idx, true);
                    frames++;
                } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "drain", e);
            release();
        }
    }

    private void loop() {
        while (running) {
            Item it;
            try { it = queue.poll(5, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { continue; }
            if (surfaceChanged) {
                surfaceChanged = false;
                release();
            }
            if (waitKeyFromOtherThread) { waitKeyFromOtherThread = false; waitKey = true; requestKeyframe.run(); }
            if (it != null) {
                if (it.reset) {
                    release();
                    w = it.w; h = it.h; csd = null;
                } else if (it.data != null) {
                    boolean config = (it.flags & Proto.FLAG_CONFIG) != 0;
                    boolean key = (it.flags & Proto.FLAG_KEY) != 0;
                    if (config) {
                        csd = it.data;
                        if (codec != null) feed(MediaCodec.BUFFER_FLAG_CODEC_CONFIG, csd);
                        else ensureCodec();
                    } else if (ensureCodec()) {
                        if (key) waitKey = false;
                        if (!waitKey) feed(key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0, it.data);
                    }
                } else {
                    ensureCodec();
                }
            }
            drain();
        }
        release();
    }
}
