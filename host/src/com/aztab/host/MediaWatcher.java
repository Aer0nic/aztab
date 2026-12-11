package com.aztab.host;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;

import com.aztab.proto.Proto;

import java.io.ByteArrayOutputStream;
import java.util.List;

/** Follows the active media session (preferring YouTube Music) and relays it to the tablet. */
final class MediaWatcher {
    private static final String TAG = "AzTabMedia";
    private static final String YT_MUSIC = "com.google.android.apps.youtube.music";

    interface Sink { void sendMedia(byte[] msg); }

    private final Context ctx;
    private final Handler h;
    private final Sink sink;
    private MediaSessionManager msm;
    private MediaController controller;
    private boolean listening;
    private byte[] metaMsg, artMsg;
    private Bitmap lastArt;

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener = this::pick;

    private final MediaController.Callback cb = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata metadata) { publishMeta(); }
        @Override public void onPlaybackStateChanged(PlaybackState state) {
            sink.sendMedia(stateMsg());
            publishActions(false);
            // A paused session may have been overtaken by one that is now playing.
            if (state == null || state.getState() != PlaybackState.STATE_PLAYING) refresh();
        }
        @Override public void onSessionDestroyed() { refresh(); }
        @Override public void onQueueChanged(java.util.List<android.media.session.MediaSession.QueueItem> queue) {
            if (queueWanted) sendQueue();
        }
    };

    MediaWatcher(Context ctx, Handler h, Sink sink) {
        this.ctx = ctx;
        this.h = h;
        this.sink = sink;
    }

    boolean hasAccess() { return listening; }

    private ComponentName comp() { return new ComponentName(ctx, MediaListener.class); }

    /** Try to attach; safe to call repeatedly (e.g. after notification access is granted). */
    void refresh() {
        h.post(() -> {
            try {
                if (msm == null) msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
                if (!listening) {
                    msm.addOnActiveSessionsChangedListener(sessionsListener, comp(), h);
                    listening = true;
                }
                pick(msm.getActiveSessions(comp()));
            } catch (SecurityException e) {
                listening = false;
            } catch (Exception e) {
                Log.w(TAG, "refresh", e);
            }
        });
    }

    void stop() {
        h.post(() -> {
            if (msm != null && listening) msm.removeOnActiveSessionsChangedListener(sessionsListener);
            listening = false;
            setController(null);
        });
    }

    private static boolean isPlaying(MediaController c) {
        PlaybackState s = c.getPlaybackState();
        return s != null && (s.getState() == PlaybackState.STATE_PLAYING || s.getState() == PlaybackState.STATE_BUFFERING);
    }

    private void pick(List<MediaController> list) {
        MediaController best = null;
        int bestScore = -1;
        if (list != null) {
            for (MediaController c : list) {
                int score = (isPlaying(c) ? 4 : 0) + (YT_MUSIC.equals(c.getPackageName()) ? 2 : 0)
                        + (controller != null && c.getSessionToken().equals(controller.getSessionToken()) ? 1 : 0);
                if (score > bestScore) { best = c; bestScore = score; }
            }
        }
        if (best != null && controller != null && best.getSessionToken().equals(controller.getSessionToken())) return;
        setController(best);
    }

    private void setController(MediaController c) {
        if (controller != null) controller.unregisterCallback(cb);
        controller = c;
        if (c != null) c.registerCallback(cb, h);
        publishMeta();
    }

    private void publishMeta() {
        MediaController c = controller;
        MediaMetadata md = c == null ? null : c.getMetadata();
        String title = "", artist = "", album = "", app = "";
        long dur = 0;
        Bitmap art = null;
        if (md != null) {
            title = first(md, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE);
            artist = first(md, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            album = first(md, MediaMetadata.METADATA_KEY_ALBUM);
            dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        }
        if (c != null) {
            try {
                PackageManager pm = ctx.getPackageManager();
                app = pm.getApplicationLabel(pm.getApplicationInfo(c.getPackageName(), 0)).toString();
            } catch (Exception e) { app = c.getPackageName(); }
        }
        metaMsg = new Proto.Msg(Proto.MEDIA_META).s(title).s(artist).s(album).s(app).l(dur).build();
        sink.sendMedia(metaMsg);
        if (art != lastArt || artMsg == null) {
            lastArt = art;
            byte[] jpg = encodeArt(art);
            artMsg = new Proto.Msg(Proto.MEDIA_ART, jpg.length + 8).bytes(jpg, 0, jpg.length).build();
            sink.sendMedia(artMsg);
        }
        sink.sendMedia(stateMsg());
        publishActions(true);
    }

    private static String first(MediaMetadata md, String... keys) {
        for (String k : keys) {
            CharSequence v = md.getText(k);
            if (v != null && v.length() > 0) return v.toString();
        }
        return "";
    }

    private static byte[] encodeArt(Bitmap b) {
        if (b == null || b.isRecycled()) return new byte[0];
        try {
            int max = 360;
            float s = Math.min(1f, max / (float) Math.max(b.getWidth(), b.getHeight()));
            Bitmap scaled = s < 1f ? Bitmap.createScaledBitmap(b, Math.round(b.getWidth() * s), Math.round(b.getHeight() * s), true) : b;
            ByteArrayOutputStream bos = new ByteArrayOutputStream(32 * 1024);
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, bos);
            return bos.toByteArray();
        } catch (Exception e) {
            return new byte[0];
        }
    }

    private String lastActionsKey = "";

    /** Custom actions of the session (YouTube Music: Like, Dislike, Shuffle, Repeat). */
    private void publishActions(boolean force) {
        MediaController c = controller;
        PlaybackState s = c == null ? null : c.getPlaybackState();
        java.util.List<PlaybackState.CustomAction> acts = s == null ? java.util.Collections.<PlaybackState.CustomAction>emptyList() : s.getCustomActions();
        StringBuilder key = new StringBuilder();
        for (PlaybackState.CustomAction a : acts) key.append(a.getAction()).append('=').append(a.getName()).append(';');
        if (!force && key.toString().equals(lastActionsKey)) return;
        lastActionsKey = key.toString();
        Proto.Msg m = new Proto.Msg(Proto.MEDIA_ACTIONS).i(acts.size());
        for (PlaybackState.CustomAction a : acts) m.s(a.getAction()).s(String.valueOf(a.getName()));
        sink.sendMedia(m.build());
    }

    private volatile boolean queueWanted;

    /** Sends the player's "Up next" queue as a list (ids are "q:<queueId>"). */
    void sendQueue() {
        h.post(() -> {
            queueWanted = true;
            MediaController c = controller;
            java.util.List<android.media.session.MediaSession.QueueItem> q = c == null ? null : c.getQueue();
            if (q == null) q = java.util.Collections.emptyList();
            long active = c == null || c.getPlaybackState() == null ? -1 : c.getPlaybackState().getActiveQueueItemId();
            int start = 0;
            for (int i = 0; i < q.size(); i++) if (q.get(i).getQueueId() == active) { start = i; break; }
            int n = Math.min(q.size() - start, 50);
            Proto.Msg m = new Proto.Msg(Proto.LIB_ITEMS, 32 * 1024).s("queue")
                    .s(q.isEmpty() ? "Up next (nothing queued)" : "Up next").i(n);
            for (int i = start; i < start + n; i++) {
                android.media.MediaDescription d = q.get(i).getDescription();
                m.s("q:" + q.get(i).getQueueId())
                        .s((q.get(i).getQueueId() == active ? "▶ " : "") + (d.getTitle() == null ? "" : d.getTitle()))
                        .s(d.getSubtitle() == null ? "" : d.getSubtitle().toString())
                        .b(Proto.ITEM_PLAYABLE).blob(MusicLibrary.icon(d));
            }
            sink.sendMedia(m.build());
        });
    }

    void skipToQueueItem(long id) {
        h.post(() -> { if (controller != null) controller.getTransportControls().skipToQueueItem(id); });
    }

    void playFromSearch(String query) {
        h.post(() -> {
            MediaController c = controller;
            if (c != null && YT_MUSIC.equals(c.getPackageName())) c.getTransportControls().playFromSearch(query, new android.os.Bundle());
        });
    }

    boolean hasYtMusicSession() { MediaController c = controller; return c != null && YT_MUSIC.equals(c.getPackageName()); }

    void customAction(String id) {
        h.post(() -> {
            MediaController c = controller;
            if (c != null) c.getTransportControls().sendCustomAction(id, null);
        });
    }

    private byte[] stateMsg() {
        MediaController c = controller;
        PlaybackState s = c == null ? null : c.getPlaybackState();
        boolean playing = false;
        long pos = 0;
        float speed = 1f;
        if (s != null) {
            playing = s.getState() == PlaybackState.STATE_PLAYING;
            speed = s.getPlaybackSpeed();
            pos = s.getPosition();
            if (playing && s.getLastPositionUpdateTime() > 0) {
                pos += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * speed);
            }
        }
        return new Proto.Msg(Proto.MEDIA_STATE).b(playing ? 1 : 0).l(Math.max(0, pos)).f(speed).build();
    }

    /** Messages a freshly connected tablet needs. Must be called on the handler thread. */
    void sendSnapshot() {
        h.post(() -> {
            if (metaMsg == null) publishMeta();
            else {
                sink.sendMedia(metaMsg);
                if (artMsg != null) sink.sendMedia(artMsg);
                sink.sendMedia(stateMsg());
                publishActions(true);
            }
        });
    }

    void command(int cmd, long arg) {
        h.post(() -> {
            MediaController c = controller;
            if (c == null) {
                // No session known: fall back to a media key so the last player resumes.
                int code = cmd == Proto.CMD_NEXT ? KeyEvent.KEYCODE_MEDIA_NEXT
                        : cmd == Proto.CMD_PREV ? KeyEvent.KEYCODE_MEDIA_PREVIOUS : KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
                am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
                return;
            }
            MediaController.TransportControls t = c.getTransportControls();
            switch (cmd) {
                case Proto.CMD_PLAYPAUSE: if (isPlaying(c)) t.pause(); else t.play(); break;
                case Proto.CMD_NEXT: t.skipToNext(); break;
                case Proto.CMD_PREV: t.skipToPrevious(); break;
                case Proto.CMD_SEEK: t.seekTo(arg); break;
            }
        });
    }
}
