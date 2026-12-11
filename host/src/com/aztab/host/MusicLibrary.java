package com.aztab.host;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.media.MediaDescription;
import android.media.browse.MediaBrowser;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.List;

/**
 * Browses a music app's library (playlists, albums, mixes) through its MediaBrowserService — the
 * interface Android Auto uses. Results are pushed to the tablet as simple item lists.
 */
final class MusicLibrary {
    private static final String TAG = "AzTabLibrary";
    static final String YT_MUSIC = "com.google.android.apps.youtube.music";

    interface Sink {
        /** parentId "" = root. items: id, title, subtitle, flags (1 browsable, 2 playable), icon png. */
        void onItems(String parentId, String title, List<MediaBrowser.MediaItem> items);
        void onError(String message);
        /** The app doesn't allow AzTab to browse its library. */
        void onRefused();
    }

    private final Context ctx;
    private final Handler h;
    private final Sink sink;
    private MediaBrowser browser;
    private String rootId;
    private String pendingParent;

    MusicLibrary(Context ctx, Handler h, Sink sink) {
        this.ctx = ctx;
        this.h = h;
        this.sink = sink;
    }

    /** Lists children of parentId ("" or null = root), connecting first if needed. */
    void browse(String parentId) {
        h.post(() -> {
            if (browser != null && browser.isConnected()) { subscribe(parentId); return; }
            pendingParent = parentId == null ? "" : parentId;
            connect();
        });
    }

    private void connect() {
        if (browser != null) { try { browser.disconnect(); } catch (Exception ignored) {} }
        ComponentName svc = new ComponentName(YT_MUSIC, YT_MUSIC + ".mediabrowser.MusicBrowserService");
        Bundle hints = new Bundle();
        hints.putBoolean(android.service.media.MediaBrowserService.BrowserRoot.EXTRA_RECENT, false);
        browser = new MediaBrowser(ctx, svc, new MediaBrowser.ConnectionCallback() {
            @Override public void onConnected() {
                rootId = browser.getRoot();
                Log.i(TAG, "connected, root=" + rootId);
                String p = pendingParent;
                pendingParent = null;
                subscribe(p);
            }
            @Override public void onConnectionFailed() {
                Log.w(TAG, "connection refused");
                sink.onRefused();
            }
            @Override public void onConnectionSuspended() { Log.w(TAG, "suspended"); }
        }, hints);
        browser.connect();
    }

    private void subscribe(String parentId) {
        final String id = parentId == null || parentId.isEmpty() ? rootId : parentId;
        if (id == null) return;
        browser.subscribe(id, new MediaBrowser.SubscriptionCallback() {
            @Override public void onChildrenLoaded(String pid, List<MediaBrowser.MediaItem> children) {
                Log.i(TAG, "children of " + pid + ": " + children.size());
                for (MediaBrowser.MediaItem c : children)
                    Log.d(TAG, "  " + (c.isBrowsable() ? "[dir] " : "") + (c.isPlayable() ? "[play] " : "") + c.getDescription().getTitle() + " | " + c.getMediaId());
                sink.onItems(pid.equals(rootId) ? "" : pid, "", children);
                browser.unsubscribe(pid, this);
            }
            @Override public void onError(String pid) {
                Log.w(TAG, "browse error " + pid);
                sink.onError("Couldn't load that list.");
            }
        });
    }

    /** Plays the best match for a typed query (the framework MediaBrowser has no list-returning search). */
    void search(String query) {
        h.post(() -> {
            if (browser == null || !browser.isConnected()) {
                pendingParent = null;
                connect();
                h.postDelayed(() -> playFromSearch(query), 1500);
                return;
            }
            playFromSearch(query);
        });
    }

    private android.media.session.MediaController controller() {
        if (browser == null || !browser.isConnected()) return null;
        return new android.media.session.MediaController(ctx, browser.getSessionToken());
    }

    void playFromSearch(String query) {
        h.post(() -> {
            android.media.session.MediaController c = controller();
            if (c == null) { sink.onError("YouTube Music isn't reachable."); return; }
            c.getTransportControls().playFromSearch(query, new Bundle());
            sink.onError("Playing the best match for \u201c" + query + "\u201d");
        });
    }

    void play(String mediaId) {
        h.post(() -> {
            android.media.session.MediaController c = controller();
            if (c != null) c.getTransportControls().playFromMediaId(mediaId, null);
        });
    }

    void disconnect() {
        h.post(() -> { if (browser != null) browser.disconnect(); browser = null; });
    }

    /** Small PNG of an item's icon, or empty. */
    static byte[] icon(MediaDescription d) {
        try {
            Bitmap b = d.getIconBitmap();
            if (b == null) return new byte[0];
            int s = 96;
            Bitmap out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
            new Canvas(out).drawBitmap(Bitmap.createScaledBitmap(b, s, s, true), 0, 0, null);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, 80, bos);
            return bos.toByteArray();
        } catch (Exception e) {
            return new byte[0];
        }
    }
}
