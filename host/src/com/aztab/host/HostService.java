package com.aztab.host;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import com.aztab.proto.Proto;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Foreground service: Bluetooth server + screen streamer + media relay. */
public class HostService extends Service implements Link.Handler, ScreenStreamer.Sink, MediaWatcher.Sink {
    private static final String TAG = "AzTabHost";
    static final String ACTION_SHARE = "com.aztab.host.SHARE";
    static final String ACTION_STOP_SHARE = "com.aztab.host.STOP_SHARE";
    static final String ACTION_QUIT = "com.aztab.host.QUIT";
    private static final String CHANNEL = "aztab";

    /** Apps offered as shortcuts on the tablet dock (only installed ones are sent). */
    static final String[] SHORTCUTS = {
            "com.ubercab.driver", "com.ubercab.eats", "com.google.android.apps.maps", "com.waze",
            "com.google.android.apps.youtube.music", "com.spotify.music",
            "com.doordash.driverapp", "com.grubhub.driver",
    };

    static volatile HostService instance;

    private Link link;
    private ScreenStreamer streamer;
    private MediaWatcher media;
    private HandlerThread worker;
    private Handler wh;
    private PowerManager.WakeLock wake;
    private volatile String lastError;
    private volatile int tabletVersion = -1;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        worker = new HandlerThread("aztab-host");
        worker.start();
        wh = new Handler(worker.getLooper());
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Tablet link", NotificationManager.IMPORTANCE_LOW));
        startFg(false);
        streamer = new ScreenStreamer(this, this);
        media = new MediaWatcher(this, wh, this);
        media.refresh();
        link = new Link(this, this);
        link.start();
        wh.postDelayed(new Runnable() {
            @Override public void run() {
                if (!media.hasAccess()) media.refresh();
                wh.postDelayed(this, 10_000);
            }
        }, 10_000);
    }

    private void startFg(boolean projection) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("AzTab")
                .setContentText(projection ? "Sharing screen with tablet" : (link != null && link.isConnected() ? "Tablet connected" : "Waiting for tablet"))
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
        if (projection) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        try {
            startForeground(1, n, type);
        } catch (Exception e) {
            lastError = "startForeground: " + e.getMessage();
            Log.e(TAG, "startForeground", e);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACTION_SHARE.equals(a)) {
            startFg(true);
            int code = intent.getIntExtra("code", 0);
            Intent data = intent.getParcelableExtra("data", Intent.class);
            if (data != null) streamer.start(code, data);
            pushStatus();
        } else if (ACTION_STOP_SHARE.equals(a)) {
            streamer.stop();
        } else if (ACTION_QUIT.equals(a)) {
            stopSelf();
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        instance = null;
        streamer.stop();
        media.stop();
        link.stop();
        releaseWake();
        worker.quitSafely();
        super.onDestroy();
    }

    // ---- status for the UI ----
    boolean isSharing() { return streamer.isActive(); }
    boolean tabletConnected() { return link.isConnected(); }
    String tabletName() { return link.peerName(); }
    boolean mediaAccess() { return media.hasAccess(); }
    String lastError() { return lastError; }
    String streamInfo() {
        Link.Session s = link.current();
        String r = streamer.isActive() ? streamer.videoW() + "x" + streamer.videoH() : "off";
        if (s != null) r += ", sent " + (s.bytesSent / 1024) + " KB";
        return r;
    }
    void onMediaAccessChanged() { media.refresh(); }

    private void pushStatus() {
        Link.Session s = link.current();
        if (s == null) return;
        boolean sharing = streamer.isActive();
        String msg = sharing ? "" : "Phone screen not shared. Tap ▶ Share on the dock, then confirm on the phone.";
        s.send(new Proto.Msg(Proto.STATUS).b(sharing ? 1 : 0).s(msg).build());
    }

    private void updateWake() {
        boolean want = link.isConnected() && streamer.isActive();
        if (want && wake == null) {
            PowerManager pm = getSystemService(PowerManager.class);
            //noinspection deprecation  (keeps the phone screen on so capture keeps producing frames)
            wake = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "aztab:share");
            wake.acquire();
        } else if (!want) {
            releaseWake();
        }
    }

    private void releaseWake() {
        if (wake != null) { try { wake.release(); } catch (Exception ignored) {} wake = null; }
    }

    // ---- Link.Handler ----
    @Override public void onConnected(Link.Session s) {
        s.keyframeRequester = streamer::requestKeyframe;
        Log.i(TAG, "tablet connected");
        wh.post(() -> { startFg(streamer.isActive()); updateWake(); });
    }

    @Override public void onDisconnected(Link.Session s) {
        Log.i(TAG, "tablet disconnected");
        wh.post(() -> { startFg(streamer.isActive()); updateWake(); });
    }

    @Override public void onMessage(Link.Session s, byte type, DataInputStream in) throws IOException {
        switch (type) {
            case Proto.HELLO: {
                int proto = in.readInt();
                tabletVersion = in.readInt();
                int quality = in.readInt();
                streamer.setQuality(quality);
                pushStatus();
                sendApps(s);
                media.sendSnapshot();
                if (streamer.isActive() && streamer.csdMsg() != null) {
                    s.send(new Proto.Msg(Proto.VIDEO_CONFIG).i(streamer.videoW()).i(streamer.videoH()).build());
                    s.sendVideoConfig(streamer.csdMsg());
                    streamer.requestKeyframe();
                }
                maybeSendApk(s);
                break;
            }
            case Proto.TOUCH: {
                int action = in.readByte(), id = in.readByte();
                float x = in.readFloat(), y = in.readFloat();
                int t = in.readInt();
                TouchService ts = TouchService.instance;
                if (ts != null) ts.onTouch(action, id, x, y, t);
                break;
            }
            case Proto.MEDIA_CMD: {
                int cmd = in.readByte();
                media.command(cmd, in.readLong());
                break;
            }
            case Proto.NAV: {
                TouchService ts = TouchService.instance;
                if (ts != null) ts.nav(in.readByte());
                break;
            }
            case Proto.LAUNCH: {
                String pkg = in.readUTF();
                Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
                TouchService ts = TouchService.instance;
                if (i != null && ts != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    ts.launch(i);
                }
                break;
            }
            case Proto.QUALITY:
                streamer.setQuality(in.readInt());
                break;
            case Proto.REQ_KEYFRAME:
                streamer.requestKeyframe();
                break;
            case Proto.START_SHARE: {
                if (streamer.isActive()) { pushStatus(); break; }
                Intent i = new Intent(this, MainActivity.class).putExtra("share", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                TouchService ts = TouchService.instance;
                if (ts != null) ts.launch(i);
                else startActivity(i);
                break;
            }
        }
    }

    private void sendApps(Link.Session s) {
        PackageManager pm = getPackageManager();
        Proto.Msg m = new Proto.Msg(Proto.APPS, 16 * 1024);
        java.util.List<Object[]> found = new java.util.ArrayList<>();
        for (String pkg : SHORTCUTS) {
            if (pm.getLaunchIntentForPackage(pkg) == null) continue;
            try {
                String label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
                Drawable d = pm.getApplicationIcon(pkg);
                Bitmap b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(b);
                d.setBounds(0, 0, 96, 96);
                d.draw(c);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                b.compress(Bitmap.CompressFormat.PNG, 100, bos);
                found.add(new Object[]{pkg, label, bos.toByteArray()});
            } catch (Exception ignored) {}
        }
        m.i(found.size());
        for (Object[] o : found) m.s((String) o[0]).s((String) o[1]).blob((byte[]) o[2]);
        s.send(m.build());
    }

    private int bundledDisplayVersion() {
        try (InputStream in = getAssets().open("display.ver")) {
            byte[] b = new byte[32];
            int n = in.read(b);
            return Integer.parseInt(new String(b, 0, n).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    /** Pushes the bundled tablet APK when the tablet runs an older build. */
    private void maybeSendApk(Link.Session s) {
        int bundled = bundledDisplayVersion();
        if (bundled <= tabletVersion || bundled < 0) return;
        wh.post(() -> {
            try (InputStream in = getAssets().open("display.apk")) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                byte[] apk = bos.toByteArray();
                s.send(new Proto.Msg(Proto.APK_BEGIN).i(bundled).i(apk.length).build());
                for (int off = 0; off < apk.length; off += 16 * 1024) {
                    int len = Math.min(16 * 1024, apk.length - off);
                    s.send(new Proto.Msg(Proto.APK_DATA, len).bytes(apk, off, len).build());
                }
                s.send(new Proto.Msg(Proto.APK_END).build());
                Log.i(TAG, "sent tablet update v" + bundled + " (" + apk.length + " bytes)");
            } catch (Exception e) {
                Log.w(TAG, "apk send", e);
            }
        });
    }

    // ---- ScreenStreamer.Sink ----
    @Override public void onVideoConfig(int w, int h, byte[] csdMsg) {
        Link.Session s = link.current();
        if (s == null) return;
        s.send(new Proto.Msg(Proto.VIDEO_CONFIG).i(w).i(h).build());
        s.sendVideoConfig(csdMsg);
        wh.post(this::pushStatus);
        wh.post(this::updateWake);
    }

    @Override public void onVideoFrame(byte[] msg, boolean key) {
        Link.Session s = link.current();
        if (s != null) s.sendVideo(msg, key);
    }

    @Override public void onStopped() {
        wh.post(() -> { pushStatus(); startFg(false); updateWake(); });
    }

    // ---- MediaWatcher.Sink ----
    @Override public void sendMedia(byte[] msg) {
        Link.Session s = link.current();
        if (s != null) s.send(msg);
    }
}
