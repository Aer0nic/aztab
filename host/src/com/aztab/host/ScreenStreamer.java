package com.aztab.host;

import android.content.Context;
import android.content.Intent;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import com.aztab.proto.Proto;

import java.nio.ByteBuffer;

/** MediaProjection -> VirtualDisplay -> H.264 encoder -> Link. */
final class ScreenStreamer {
    private static final String TAG = "AzTabStream";

    interface Sink {
        void onVideoConfig(int w, int h, byte[] csdMsg);
        void onVideoFrame(byte[] msg, boolean key);
        void onStopped();
    }

    private final Context ctx;
    private final Sink sink;
    private final HandlerThread thread = new HandlerThread("aztab-encoder");
    private final Handler h;

    private MediaProjection projection;
    private VirtualDisplay vd;
    private MediaCodec enc;
    private Surface encSurface;
    private int contentW, contentH, densityDpi;
    private volatile int quality = 1;
    private volatile int videoW, videoH;
    private volatile byte[] csdMsg;

    ScreenStreamer(Context ctx, Sink sink) {
        this.ctx = ctx;
        this.sink = sink;
        thread.start();
        h = new Handler(thread.getLooper());
    }

    // Virtual-screen mode (Shizuku): the app runs on its own display that renders into our encoder.
    private IVirtualScreen remote;
    private volatile int remoteDisplayId = -1;
    private int viewW, viewH, viewDpi;

    /** Shizuku mirror: the phone's own screen, shown on the tablet too (no MediaProjection needed). */
    private volatile boolean mirror;

    boolean isActive() { return projection != null || remoteDisplayId >= 0; }
    boolean isVirtual() { return remoteDisplayId >= 0 && !mirror; }
    boolean isMirror() { return remoteDisplayId >= 0 && mirror; }
    boolean isProjection() { return projection != null; }
    /** Phone screen size in px (what tablet touches map to while mirroring). */
    int contentW() { return contentW; }
    int contentH() { return contentH; }

    private DisplayManager.DisplayListener rotationListener;

    private Point phoneSize() {
        Display d = ((DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE)).getDisplay(Display.DEFAULT_DISPLAY);
        Point p = new Point();
        d.getRealSize(p);
        return p;
    }

    /** Mirrors the phone's screen to the tablet through the Shizuku service; follows phone rotation. */
    void startMirror(IVirtualScreen svc, Runnable onReady) {
        h.post(() -> {
            try {
                stopInternal(false);
                remote = svc;
                mirror = true;
                Point p = phoneSize();
                contentW = p.x; contentH = p.y;
                densityDpi = ctx.getResources().getDisplayMetrics().densityDpi;
                createEncoder();
                remoteDisplayId = svc.createMirror("AzTab mirror", videoW, videoH, encSurface);
                DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                rotationListener = new DisplayManager.DisplayListener() {
                    @Override public void onDisplayAdded(int id) {}
                    @Override public void onDisplayRemoved(int id) {}
                    @Override public void onDisplayChanged(int id) {
                        if (id != Display.DEFAULT_DISPLAY || !isMirror()) return;
                        Point q = phoneSize();
                        if (q.x == contentW && q.y == contentH) return;
                        contentW = q.x; contentH = q.y;
                        reconfigure();
                    }
                };
                dm.registerDisplayListener(rotationListener, h);
                if (onReady != null) onReady.run();
            } catch (Exception e) {
                Log.e(TAG, "mirror start failed", e);
                remote = null;
                remoteDisplayId = -1;
                mirror = false;
                releaseEncoder();
                sink.onStopped();
            }
        });
    }

    /** Starts a tablet-shaped virtual display. viewW/viewH = tablet video area in px, viewDpi = tablet density. */
    void startVirtual(IVirtualScreen svc, int vw, int vh, int vdpi, Runnable onReady) {
        h.post(() -> {
            try {
                stopInternal(false);
                remote = svc;
                mirror = false;
                viewW = vw; viewH = vh; viewDpi = vdpi;
                contentW = vw; contentH = vh;
                createEncoder();
                remoteDisplayId = svc.create("AzTab", videoW, videoH, virtualDpi(), encSurface);
                if (onReady != null) onReady.run();
            } catch (Exception e) {
                Log.e(TAG, "virtual start failed", e);
                remote = null;
                remoteDisplayId = -1;
                releaseEncoder();
                sink.onStopped();
            }
        });
    }

    /** Tablet layout changed: reshape the virtual display. */
    void setViewport(int vw, int vh, int vdpi) {
        h.post(() -> {
            if (!isVirtual() || (vw == viewW && vh == viewH && vdpi == viewDpi)) return;
            viewW = vw; viewH = vh; viewDpi = vdpi;
            contentW = vw; contentH = vh;
            reconfigure();
        });
    }

    /**
     * Density so the app's UI appears at the tablet's native size after scaling, capped so the screen's
     * smallest side is at least 600dp. Android 16+ then treats it as a large screen and ignores portrait
     * locks (e.g. Uber Driver), so apps fill it instead of being letterboxed into a phone-shaped strip.
     */
    private int virtualDpi() {
        int d = Math.round(viewDpi * (videoW / (float) Math.max(1, viewW)));
        d = Math.min(d, Math.min(videoW, videoH) * 160 / 600);   // floor: rounding up would drop below 600dp
        return Math.max(120, Math.min(480, d));
    }
    int videoW() { return videoW; }
    int videoH() { return videoH; }
    byte[] csdMsg() { return csdMsg; }

    void start(int resultCode, Intent data) {
        h.post(() -> {
            try {
                stopInternal(false);
                MediaProjectionManager mpm = (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                projection = mpm.getMediaProjection(resultCode, data);
                if (projection == null) { sink.onStopped(); return; }
                projection.registerCallback(new MediaProjection.Callback() {
                    @Override public void onStop() {
                        h.post(() -> stopInternal(true));
                    }
                    @Override public void onCapturedContentResize(int width, int height) {
                        h.post(() -> {
                            if (width <= 0 || height <= 0) return;
                            if (width == contentW && height == contentH) return;
                            contentW = width;
                            contentH = height;
                            reconfigure();
                        });
                    }
                }, h);
                Display d = ((DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE)).getDisplay(Display.DEFAULT_DISPLAY);
                Point p = new Point();
                d.getRealSize(p);
                contentW = p.x;
                contentH = p.y;
                densityDpi = ctx.getResources().getDisplayMetrics().densityDpi;
                createEncoder();
                vd = projection.createVirtualDisplay("aztab", videoW, videoH, densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encSurface, null, h);
            } catch (Exception e) {
                Log.e(TAG, "start failed", e);
                stopInternal(true);
            }
        });
    }

    void stop() { h.post(() -> stopInternal(true)); }

    void setQuality(int q) {
        if (q < 0 || q >= Proto.QUALITY_PRESETS.length || q == quality) return;
        quality = q;
        bitrate = 0;
        h.post(() -> { if (isActive()) reconfigure(); });
    }

    private volatile int bitrate;
    private volatile boolean intraRefresh;

    /** True when lost frames heal by themselves (intra-refresh), so no keyframe is needed to recover. */
    boolean selfHealing() { return intraRefresh; }

    int maxBitrate() { return Proto.QUALITY_PRESETS[quality][1]; }
    int bitrate() { return bitrate > 0 ? Math.min(bitrate, maxBitrate()) : Math.min(500_000, maxBitrate()); }

    /** Changes the encoder bitrate on the fly (adaptive rate control). */
    void setBitrate(int bps) {
        bitrate = bps;
        h.post(() -> {
            if (enc == null) return;
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate());
            try { enc.setParameters(b); } catch (Exception ignored) {}
        });
    }

    void requestKeyframe() {
        h.post(() -> {
            if (enc == null) return;
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            try { enc.setParameters(b); } catch (Exception ignored) {}
        });
    }

    private static int align(int v) { return Math.max(16, (v + 8) / 16 * 16); }

    private void createEncoder() throws Exception {
        int[] preset = Proto.QUALITY_PRESETS[quality];
        float scale = Math.min(1f, preset[0] / (float) Math.max(contentW, contentH));
        videoW = align(Math.round(contentW * scale));
        videoH = align(Math.round(contentH * scale));
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoW, videoH);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate());
        f.setInteger(MediaFormat.KEY_FRAME_RATE, preset[2]);
        f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, preset[2]);
        // Keyframes are big and stall a slow link, so only send them on demand (new viewer / recovery).
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 60);
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250_000);
        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        f.setInteger(MediaFormat.KEY_LATENCY, 1);
        MediaCodec c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        // Big keyframes stall Bluetooth for seconds. Prefer intra-refresh (the picture is refreshed in
        // slices across ~1 s of frames) and constant bitrate (no single frame balloons).
        intraRefresh = false;
        try {
            MediaCodecInfo.CodecCapabilities caps = c.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
            intraRefresh = caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_IntraRefresh);
            boolean cbr = caps.getEncoderCapabilities().isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            if (intraRefresh) f.setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, preset[2]);
            if (cbr) f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            if (!intraRefresh) {
                // Keep keyframes small (~tens of KB): coarser I-frames, later P-frames sharpen the picture.
                f.setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 32);
                f.setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 44);
            }
            Log.i(TAG, "encoder " + c.getName() + " intraRefresh=" + intraRefresh + " cbr=" + cbr);
        } catch (Exception e) {
            Log.w(TAG, "caps", e);
        }
        try {
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception e) {
            // Some encoders reject the optional keys; retry with the essentials only.
            c.release();
            c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaFormat g = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoW, videoH);
            g.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            g.setInteger(MediaFormat.KEY_BIT_RATE, preset[1]);
            g.setInteger(MediaFormat.KEY_FRAME_RATE, preset[2]);
            g.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 60);
            g.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250_000);
            c.configure(g, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        final MediaCodec codec = c;
        codec.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec mc, int i) {}

            @Override public void onOutputBufferAvailable(MediaCodec mc, int i, MediaCodec.BufferInfo info) {
                if (mc != enc) { try { mc.releaseOutputBuffer(i, false); } catch (Exception ignored) {} return; }
                try {
                    ByteBuffer buf = mc.getOutputBuffer(i);
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        Proto.Msg m = new Proto.Msg(Proto.VIDEO_FRAME, info.size + 1);
                        m.b((config ? Proto.FLAG_CONFIG : 0) | (key ? Proto.FLAG_KEY : 0));
                        byte[] tmp = new byte[info.size];
                        buf.get(tmp);
                        m.bytes(tmp, 0, tmp.length);
                        byte[] msg = m.build();
                        if (config) {
                            csdMsg = msg;
                            sink.onVideoConfig(videoW, videoH, msg);
                        } else {
                            Trace.encoded(msg, info.presentationTimeUs, System.nanoTime() / 1000);
                            sink.onVideoFrame(msg, key);
                        }
                    }
                    mc.releaseOutputBuffer(i, false);
                } catch (Exception e) {
                    Log.w(TAG, "output", e);
                }
            }

            @Override public void onError(MediaCodec mc, MediaCodec.CodecException e) {
                Log.e(TAG, "encoder error", e);
                if (mc == enc) h.post(() -> reconfigure());
            }

            @Override public void onOutputFormatChanged(MediaCodec mc, MediaFormat format) {}
        }, h);
        encSurface = codec.createInputSurface();
        csdMsg = null;
        codec.start();
        enc = codec;
        Log.i(TAG, "encoder " + videoW + "x" + videoH + " q=" + quality);
    }

    private void releaseEncoder() {
        MediaCodec c = enc;
        enc = null;
        if (c != null) {
            try { c.stop(); } catch (Exception ignored) {}
            try { c.release(); } catch (Exception ignored) {}
        }
        if (encSurface != null) { encSurface.release(); encSurface = null; }
    }

    private void reconfigure() {
        if (remote != null && remoteDisplayId >= 0) {
            try {
                remote.setSurface(null);
                releaseEncoder();
                createEncoder();
                remote.resize(videoW, videoH, mirror ? densityDpi : virtualDpi());
                remote.setSurface(encSurface);
            } catch (Exception e) {
                Log.e(TAG, "virtual reconfigure failed", e);
                stopInternal(true);
            }
            return;
        }
        if (projection == null || vd == null) return;
        try {
            vd.setSurface(null);
            releaseEncoder();
            createEncoder();
            vd.resize(videoW, videoH, densityDpi);
            vd.setSurface(encSurface);
        } catch (Exception e) {
            Log.e(TAG, "reconfigure failed", e);
            stopInternal(true);
        }
    }

    private void stopInternal(boolean notify) {
        boolean wasActive = isActive();
        if (rotationListener != null) {
            ((DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE)).unregisterDisplayListener(rotationListener);
            rotationListener = null;
        }
        mirror = false;
        if (remote != null) {
            try { remote.release(); } catch (Exception ignored) {}
            remote = null;
            remoteDisplayId = -1;
        }
        if (vd != null) { vd.release(); vd = null; }
        releaseEncoder();
        if (projection != null) {
            MediaProjection p = projection;
            projection = null;
            try { p.stop(); } catch (Exception ignored) {}
        }
        csdMsg = null;
        videoW = videoH = 0;
        if (notify && wasActive) sink.onStopped();
    }
}
