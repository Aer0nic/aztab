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

    boolean isActive() { return projection != null; }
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
        h.post(() -> { if (projection != null) reconfigure(); });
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
        f.setInteger(MediaFormat.KEY_BIT_RATE, preset[1]);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, preset[2]);
        f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, preset[2]);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4);
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250_000);
        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        f.setInteger(MediaFormat.KEY_LATENCY, 1);
        MediaCodec c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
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
            g.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4);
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
        boolean wasActive = projection != null;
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
