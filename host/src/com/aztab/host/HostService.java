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
            "com.ubercab.driver", "com.google.android.apps.maps", "com.waze",
            "com.google.android.apps.youtube.music", "com.spotify.music",
            "com.doordash.driverapp", "com.grubhub.driver",
    };

    static volatile HostService instance;
    static final String DEFAULT_APP = "com.google.android.apps.maps";

    private ShizukuHelper shizuku;
    private MusicLibrary library;
    private Hotspot hotspot;
    private String lastAddrs = "";
    /** Phone's physical screen panel switched off by us (Shizuku) while the tablet keeps running. */
    private volatile boolean panelOff;
    private volatile boolean virtualStarting;
    private final VirtualInput vinput = new VirtualInput();
    private volatile int viewW, viewH, viewDpi;
    private final Runnable releaseVirtual = () -> { if ((this.streamer.isVirtual() || this.streamer.isMirror()) && !this.link.isConnected()) this.streamer.stop(); };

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
        wh.postDelayed(statsTick, 2000);
        shizuku = new ShizukuHelper(this, new ShizukuHelper.Listener() {
            @Override public void onShizukuChanged() {}
            @Override public void onServiceReady(IVirtualScreen svc) {
                wh.post(() -> prepareAutoStart(svc));
                wh.post(HostService.this::maybeStartVirtual);
            }
            @Override public void onServiceLost() { if (streamer.isVirtual() || streamer.isMirror()) streamer.stop(); }
        });
        shizuku.bindIfReady();
        android.content.IntentFilter sf = new android.content.IntentFilter(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenOff, sf);
        hotspot = new Hotspot(this, wh, new Hotspot.Listener() {
            @Override public void onUp(String ssid, String pass) {
                Link.Session s = link.current();
                if (s != null && !s.name.endsWith("(Wi-Fi)")) s.send(new Proto.Msg(Proto.WIFI_JOIN).s(ssid).s(pass).build());
                wh.postDelayed(HostService.this::sendAddrsIfChanged, 1500);
            }
            @Override public void onDown(String why) {}
        });
        library = new MusicLibrary(this, wh, new MusicLibrary.Sink() {
            @Override public void onItems(String parentId, String title, java.util.List<android.media.browse.MediaBrowser.MediaItem> items) {
                Link.Session s = link.current();
                if (s == null) return;
                int n = Math.min(items.size(), 60);
                Proto.Msg m = new Proto.Msg(Proto.LIB_ITEMS, 64 * 1024).s(parentId).s(title).i(n);
                for (int i = 0; i < n; i++) {
                    android.media.browse.MediaBrowser.MediaItem it = items.get(i);
                    android.media.MediaDescription d = it.getDescription();
                    int flags = (it.isBrowsable() ? Proto.ITEM_BROWSABLE : 0) | (it.isPlayable() ? Proto.ITEM_PLAYABLE : 0);
                    m.s(it.getMediaId()).s(String.valueOf(d.getTitle() == null ? "" : d.getTitle()))
                            .s(String.valueOf(d.getSubtitle() == null ? "" : d.getSubtitle())).b(flags).blob(MusicLibrary.icon(d));
                }
                s.send(m.build());
            }
            @Override public void onError(String message) { libMessage(message); }
            @Override public void onRefused() { openYtMusicLibrary(); }
        });
    }

    ShizukuHelper.State shizukuState() { return ShizukuHelper.state(this); }

    /** Problems from the last auto-start setup (empty when it worked, null before it ran). */
    volatile String autoStartProblem;

    /** With Shizuku running, make sure it will also start itself after the next reboot. */
    private void prepareAutoStart(IVirtualScreen svc) {
        try {
            autoStartProblem = svc.prepareAutoStart();
        } catch (Exception e) {
            autoStartProblem = String.valueOf(e);
        }
    }
    void shizukuChanged() { shizuku.bindIfReady(); }
    boolean isVirtual() { return streamer.isVirtual(); }

    private boolean projectionActive() { return streamer.isActive() && !streamer.isVirtual(); }

    /** "Show on phone too": mirror the phone's own screen instead of the independent tablet screen. */
    boolean mirrorWanted() { return getSharedPreferences("host", MODE_PRIVATE).getBoolean("mirror", false); }
    boolean isMirror() { return streamer.isMirror(); }

    /** Host app toggle flipped: switch the running stream between mirror and independent screen. */
    void mirrorPrefChanged() {
        wh.post(() -> {
            if (!link.isConnected() || !streamer.isActive()) return;
            if (mirrorWanted() ? !streamer.isMirror() : !streamer.isVirtual()) maybeStartVirtual();
        });
    }

    private String lastApp() { return getSharedPreferences("host", MODE_PRIVATE).getString("lastApp", DEFAULT_APP); }

    /** Starts the tablet-shaped virtual screen when Shizuku, the tablet and its viewport are all ready. */
    private void maybeStartVirtual() {
        IVirtualScreen svc = shizuku.service();
        if (svc == null) { shizuku.bindIfReady(); return; }
        if (virtualStarting || !link.isConnected() || viewW <= 0) return;
        if (mirrorWanted()) {
            if (streamer.isMirror()) return;
            // Apps leave the tablet screen for the phone's when the virtual display goes away.
            BlackoutActivity.dismiss();
            if (panelOff) setPanel(true);
            virtualStarting = true;
            streamer.startMirror(svc, () -> wh.post(() -> {
                virtualStarting = false;
                updateWake();
                pushStatus();
            }));
            wh.postDelayed(() -> virtualStarting = false, 5000);
            return;
        }
        if (streamer.isVirtual()) return;
        if (projectionActive()) streamer.stop();   // switch from mirroring to the virtual screen
        virtualStarting = true;
        streamer.startVirtual(svc, viewW, viewH, viewDpi, () -> wh.post(() -> {
            virtualStarting = false;
            launchOnVirtual(lastApp());
        }));
        wh.postDelayed(() -> virtualStarting = false, 5000);
    }

    boolean hotspotWanted() {
        return getSharedPreferences("host", MODE_PRIVATE).getBoolean("hotspot", true)
                && checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
    String hotspotState() { return hotspot.state; }
    void hotspotPrefChanged() {
        if (hotspotWanted()) { if (link.isConnected()) hotspot.start(); } else hotspot.stop();
    }
    boolean onWifi() { Link.Session s = link.current(); return s != null && s.name.endsWith("(Wi-Fi)"); }

    /** Tells a Bluetooth-connected tablet where to reach the phone over Wi-Fi (re-sent when that changes). */
    private void sendAddrsIfChanged() {
        Link.Session s = link.current();
        if (s == null || s.name.endsWith("(Wi-Fi)")) return;
        java.util.List<String> ips = Link.localAddresses();
        String key = ips.toString();
        if (key.equals(lastAddrs)) return;
        lastAddrs = key;
        Proto.Msg m = new Proto.Msg(Proto.NET_ADDRS).i(ips.size());
        for (String ip : ips) m.s(ip);
        s.send(m.build());
    }

    private void libMessage(String message) {
        Link.Session s = link.current();
        if (s != null) s.send(new Proto.Msg(Proto.LIB_ERROR).s(message).build());
    }

    /**
     * YouTube Music only lets approved apps (Android Auto, Wear) browse its library, so show its own
     * Playlists page on the tablet screen instead; tapping a playlist there plays it as usual.
     */
    private void openYtMusicLibrary() {
        IVirtualScreen svc = shizuku.service();
        if (!streamer.isVirtual() || svc == null) {
            libMessage("Your playlists can open on the tablet once Shizuku mode is on (see the phone app).");
            return;
        }
        try {
            String r = svc.launchUri(MusicLibrary.YT_MUSIC, "https://music.youtube.com/library/playlists");
            if (r != null && r.contains("Error")) launchOnVirtual(MusicLibrary.YT_MUSIC);
            libMessage("Opened your YouTube Music playlists. Tap Maps in the dock to go back.");
        } catch (Exception e) {
            Log.w(TAG, "library", e);
        }
    }

    private void launchOnVirtual(String pkg) {
        IVirtualScreen svc = shizuku.service();
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (svc == null || i == null || i.getComponent() == null) return;
        getSharedPreferences("host", MODE_PRIVATE).edit().putString("lastApp", pkg).apply();
        try { svc.launch(i.getComponent().flattenToShortString()); } catch (Exception e) { Log.w(TAG, "launch", e); }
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
        } else if ("com.aztab.host.DEBUG_BROWSE".equals(a)) {
            library.browse(intent.getStringExtra("id"));   // adb debugging of library browsing
        } else if (ACTION_QUIT.equals(a)) {
            stopSelf();
        }
        return START_STICKY;
    }

    /**
     * Android stops every display, including the tablet's, when the phone sleeps. While the tablet is
     * connected, wake straight back up into a black minimum-brightness screen instead.
     */
    private final android.content.BroadcastReceiver screenOff = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context c, Intent i) {
            if (!link.isConnected() || !streamer.isVirtual()) return;
            // Google Maps' lock-screen navigation hands back to its full app on the phone's own screen,
            // dragging its task off the tablet (which then shows whatever was underneath). Put it back.
            wh.removeCallbacks(reclaimTablet);
            wh.postDelayed(reclaimTablet, 1500);
            wh.postDelayed(reclaimTablet, 4000);
            if (!getSharedPreferences("host", MODE_PRIVATE).getBoolean("keepAwake", true)) return;
            IVirtualScreen svc = shizuku.service();
            if (svc != null) try { svc.wakeUp(); } catch (Exception ignored) {}
            if (BlackoutActivity.instance != null) {
                // The blackout keeps the screen from timing out, so this was the power button:
                // the driver wants the phone. Show the lock screen; the tablet keeps running.
                Log.i(TAG, "power button during blackout: handing the phone back");
                BlackoutActivity.dismiss();
                return;
            }
            Log.i(TAG, "phone screen off while tablet connected: screen off, tablet kept running");
            Intent b = new Intent(HostService.this, BlackoutActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            TouchService ts = TouchService.instance;
            if (ts != null) ts.launch(b);
            else try { startActivity(b); } catch (Exception e) { Log.w(TAG, "blackout", e); }
            wh.postDelayed(() -> setPanel(false), 700);
        }
    };

    /** Relaunches the tablet's app on the tablet if something moved its task to the phone's screen. */
    private final Runnable reclaimTablet = () -> {
        IVirtualScreen svc = shizuku.service();
        if (svc == null || !streamer.isVirtual() || !link.isConnected()) return;
        String pkg = lastApp();
        try {
            if (svc.hasTaskOn(pkg)) return;
        } catch (Exception e) {
            return;
        }
        Log.i(TAG, pkg + " left the tablet screen while the phone was off: moving it back");
        launchOnVirtual(pkg);
    };

    private final Runnable tabletGone = () -> {
        if (link.isConnected()) return;
        BlackoutActivity.dismiss();
        hotspot.stop();
    };

    /** Physical phone screen off/on (Shizuku), only while the blackout screen is up. */
    void setPanel(boolean on) {
        wh.post(() -> {
            if (!on && BlackoutActivity.instance == null) return;
            if (on && !panelOff) return;
            IVirtualScreen svc = shizuku.service();
            if (svc == null) return;
            try { if (svc.setPanelPower(on)) panelOff = !on; } catch (Exception ignored) {}
        });
    }

    @Override public void onDestroy() {
        try { unregisterReceiver(screenOff); } catch (Exception ignored) {}
        setPanel(true);
        hotspot.stop();
        BlackoutActivity.dismiss();
        instance = null;
        streamer.stop();
        shizuku.close();
        library.disconnect();
        media.stop();
        link.stop();
        releaseWake();
        worker.quitSafely();
        super.onDestroy();
    }

    // ---- link stats + adaptive bitrate ----
    private long lastStatsAt, lastBytes;
    private int lastSent, lastDropped;
    private volatile int rttMs = -1;
    private volatile String tabletStats = "";
    /** Best estimate of what the link can carry, bytes/s (measured while the queue was backed up). */
    private double capacity = 0;

    private final Runnable statsTick = new Runnable() {
        @Override public void run() {
            wh.postDelayed(this, 2000);
            Link.Session s = link.current();
            long now = android.os.SystemClock.elapsedRealtime();
            if (s == null) { lastStatsAt = 0; return; }
            if (lastStatsAt == 0 || s.bytesSent < lastBytes) {
                lastStatsAt = now; lastBytes = s.bytesSent; lastSent = s.framesSent; lastDropped = s.framesDropped;
                return;
            }
            double dt = (now - lastStatsAt) / 1000.0;
            double rate = (s.bytesSent - lastBytes) / dt;
            int sent = s.framesSent - lastSent, dropped = s.framesDropped - lastDropped;
            int backlog = s.backlog();
            lastStatsAt = now; lastBytes = s.bytesSent; lastSent = s.framesSent; lastDropped = s.framesDropped;
            s.send(new Proto.Msg(Proto.PING).l(now).build());
            sendAddrsIfChanged();
            if (!streamer.isActive()) return;

            boolean congested = dropped > 0 || backlog > 8 * 1024;
            if (congested) capacity = capacity == 0 ? rate : capacity * 0.5 + rate * 0.5;
            else if (rate > capacity) capacity = rate;
            int cur = streamer.bitrate(), next = cur;
            // Stay well under the measured capacity: a full link means frames wait in a queue (= lag).
            boolean wifi = s.name.endsWith("(Wi-Fi)");
            double headroom = wifi ? 0.8 : 0.65;
            if (congested) next = (int) Math.min(cur * 0.75, capacity * 8 * headroom);
            else if (backlog < 2048 && rate * 8 > cur * 0.6 && (wifi || capacity == 0 || cur * 1.15 < capacity * 8 * headroom))
                next = (int) (cur * 1.15);
            if (wifi && dropped == 0 && backlog < 16 * 1024) next = streamer.maxBitrate();   // Wi-Fi has plenty of room
            next = Math.max(150_000, Math.min(streamer.maxBitrate(), next));
            if (Math.abs(next - cur) > cur / 20) streamer.setBitrate(next);
            // Allow roughly 120 ms of queued video at the measured link rate; older frames are dropped.
            link.backlogLimit = (int) Math.max(8 * 1024, Math.min(128 * 1024, (capacity > 0 ? capacity : 60_000) * 0.12));
            Log.i(TAG, String.format(java.util.Locale.US,
                    "link: tx %.0f kbps, %.1f fps sent, %d dropped, backlog %d KB (limit %d), rtt %d ms, bitrate %d->%d kbps, cap %.0f kbps | tablet: %s",
                    rate * 8 / 1000, sent / dt, dropped, backlog / 1024, link.backlogLimit / 1024, rttMs,
                    cur / 1000, next / 1000, capacity * 8 / 1000, tabletStats));
        }
    };

    // ---- status for the UI ----
    boolean isSharing() { return streamer.isActive(); }
    boolean tabletConnected() { return link.isConnected(); }
    String tabletName() { return link.peerName(); }
    boolean mediaAccess() { return media.hasAccess(); }
    String lastError() { return lastError; }
    String streamInfo() {
        Link.Session s = link.current();
        String r = streamer.isActive() ? streamer.videoW() + "x" + streamer.videoH() : "off";
        if (s != null) r += ", sent " + (s.bytesSent / 1024) + " KB, " + streamer.bitrate() / 1000 + " kbps, rtt " + rttMs + " ms";
        return r;
    }
    void onMediaAccessChanged() { media.refresh(); }

    private void pushStatus() {
        Link.Session s = link.current();
        if (s == null) return;
        boolean sharing = streamer.isActive();
        String msg;
        if (sharing) msg = "";
        else if (shizukuState() == ShizukuHelper.State.READY) msg = "Starting the tablet screen…";
        else msg = "Phone screen not shared. Tap ▶ on the dock, then confirm on the phone.\n\n"
                + "Tip: set up Shizuku in the AzTab Host app to run apps on their own tablet-sized screen.";
        s.send(new Proto.Msg(Proto.STATUS).b(sharing ? 1 : 0).s(msg).b(streamer.isVirtual() ? 1 : 0).build());
    }

    private void updateWake() {
        // Mirroring needs the phone screen on; the virtual screen keeps running with the phone locked.
        // (Shizuku mirroring too: apps on the phone screen only render while it is on.)
        boolean want = link.isConnected() && projectionActive();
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
    private final java.util.List<android.net.wifi.WifiManager.WifiLock> wifiLocks = new java.util.ArrayList<>();

    /** Wi-Fi power saving holds packets for up to ~0.5 s; keep the radio fully awake while a tablet is connected. */
    @SuppressWarnings("deprecation")
    private synchronized void setWifiAwake(boolean on) {
        if (on && wifiLocks.isEmpty()) {
            android.net.wifi.WifiManager wm = getSystemService(android.net.wifi.WifiManager.class);
            int[] modes = android.os.Build.VERSION.SDK_INT >= 29
                    ? new int[]{android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF}
                    : new int[]{android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF};
            for (int m : modes) {
                try {
                    android.net.wifi.WifiManager.WifiLock l = wm.createWifiLock(m, "aztab:link");
                    l.setReferenceCounted(false);
                    l.acquire();
                    wifiLocks.add(l);
                } catch (Exception e) { Log.w(TAG, "wifi lock " + m + ": " + e); }
            }
        } else if (!on) {
            for (android.net.wifi.WifiManager.WifiLock l : wifiLocks) try { l.release(); } catch (Exception ignored) {}
            wifiLocks.clear();
        }
    }

    @Override public void onConnected(Link.Session s) {
        setWifiAwake(true);
        s.keyframeRequester = streamer::requestKeyframe;
        wh.removeCallbacks(releaseVirtual);
        wh.removeCallbacks(tabletGone);
        Log.i(TAG, "tablet connected");
        wh.post(() -> { startFg(streamer.isProjection()); updateWake(); });
    }

    @Override public void onDisconnected(Link.Session s) {
        Log.i(TAG, "tablet disconnected");
        if (!link.isConnected()) setWifiAwake(false);
        // Keep the virtual screen through short Bluetooth drops; apps move back to the phone after that.
        wh.removeCallbacks(releaseVirtual);
        wh.postDelayed(releaseVirtual, 30_000);
        wh.removeCallbacks(tabletGone);
        wh.postDelayed(tabletGone, 30_000);
        wh.post(() -> { startFg(streamer.isProjection()); updateWake(); });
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
                if (!s.name.endsWith("(Wi-Fi)")) {
                    lastAddrs = "";
                    sendAddrsIfChanged();
                    if (hotspotWanted()) hotspot.start();
                }
                if (streamer.isActive() && streamer.csdMsg() != null) {
                    s.send(new Proto.Msg(Proto.VIDEO_CONFIG).i(streamer.videoW()).i(streamer.videoH()).build());
                    s.sendVideoConfig(streamer.csdMsg());
                    streamer.requestKeyframe();
                }
                maybeSendApk(s);
                wh.post(this::maybeStartVirtual);
                break;
            }
            case Proto.VIEWPORT: {
                viewW = in.readInt(); viewH = in.readInt(); viewDpi = in.readInt();
                if (streamer.isVirtual()) streamer.setViewport(viewW, viewH, viewDpi);
                else wh.post(this::maybeStartVirtual);
                break;
            }
            case Proto.TOUCH: {
                int action = in.readByte(), id = in.readByte();
                float x = in.readFloat(), y = in.readFloat();
                int t = in.readInt();
                IVirtualScreen svc = shizuku.service();
                if (streamer.isVirtual() && svc != null) {
                    android.view.MotionEvent ev = vinput.onTouch(action, id, x, y, streamer.videoW(), streamer.videoH());
                    if (ev != null) { try { svc.injectMotion(ev); } catch (Exception ignored) {} ev.recycle(); }
                    break;
                }
                if (streamer.isMirror() && svc != null) {   // real-time touches straight into the phone screen
                    android.view.MotionEvent ev = vinput.onTouch(action, id, x, y, streamer.contentW(), streamer.contentH());
                    if (ev != null) { try { svc.injectMotion(ev); } catch (Exception ignored) {} ev.recycle(); }
                    break;
                }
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
                int nav = in.readByte();
                IVirtualScreen svc = shizuku.service();
                if (streamer.isVirtual() && svc != null) {
                    if (nav == Proto.NAV_BACK) { try { svc.injectKey(android.view.KeyEvent.KEYCODE_BACK); } catch (Exception ignored) {} }
                    else if (nav == Proto.NAV_HOME) wh.post(() -> launchOnVirtual(lastApp()));
                    break;
                }
                TouchService ts = TouchService.instance;
                if (ts != null) ts.nav(nav);
                break;
            }
            case Proto.LAUNCH: {
                String pkg = in.readUTF();
                if (streamer.isVirtual()) { wh.post(() -> launchOnVirtual(pkg)); break; }
                Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
                TouchService ts = TouchService.instance;
                if (i != null && ts != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    ts.launch(i);
                }
                break;
            }
            case Proto.LIB_BROWSE: {
                String id = in.readUTF();
                if (id.isEmpty() || id.equals("queue")) media.sendQueue();
                else if (id.equals("lib")) library.browse("");
                else library.browse(id);
                break;
            }
            case Proto.LIB_PLAY: {
                String id = in.readUTF();
                if (id.startsWith("q:")) media.skipToQueueItem(Long.parseLong(id.substring(2)));
                else library.play(id);
                break;
            }
            case Proto.MUSIC_SEARCH: {
                String q = in.readUTF();
                // Prefer the live YouTube Music session; otherwise reach it through its browser service.
                if (media.hasYtMusicSession()) media.playFromSearch(q);
                else {
                    // Not running yet: the standard "play from search" intent starts it and plays the match.
                    Intent i = new Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                            .setPackage(MusicLibrary.YT_MUSIC)
                            .putExtra(android.app.SearchManager.QUERY, q)
                            .putExtra(android.provider.MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    TouchService ts = TouchService.instance;
                    if (ts != null) ts.launch(i);
                }
                if (link.current() != null)
                    link.current().send(new Proto.Msg(Proto.LIB_ERROR).s("Playing the best match for \u201c" + q + "\u201d").build());
                break;
            }
            case Proto.TYPE_TEXT: {
                String text = in.readUTF();
                IVirtualScreen svc = shizuku.service();
                if (streamer.isVirtual() && svc != null) { try { svc.injectText(text); } catch (Exception ignored) {} }
                break;
            }
            case Proto.TYPE_KEY: {
                int code = in.readInt();
                IVirtualScreen svc = shizuku.service();
                if (streamer.isVirtual() && svc != null) { try { svc.injectKey(code); } catch (Exception ignored) {} }
                break;
            }
            case Proto.MEDIA_ACTION:
                media.customAction(in.readUTF());
                break;
            case Proto.QUALITY:
                streamer.setQuality(in.readInt());
                break;
            case Proto.PONG:
                rttMs = (int) (android.os.SystemClock.elapsedRealtime() - in.readLong());
                break;
            case Proto.STATS: {
                int frames = in.readInt(), avg = in.readInt(), max = in.readInt(), rx = in.readInt(), ms = Math.max(1, in.readInt());
                tabletStats = String.format(java.util.Locale.US, "%.1f fps shown, decode delay avg %d / max %d ms, rx %d kbps",
                        frames * 1000.0 / ms, avg, max, rx * 8 / ms);
                break;
            }
            case Proto.REQ_KEYFRAME:
                streamer.requestKeyframe();
                break;
            case Proto.START_SHARE: {
                if (streamer.isActive()) { pushStatus(); break; }
                if (shizukuState() == ShizukuHelper.State.READY) { wh.post(this::maybeStartVirtual); break; }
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
        if (s != null) { s.selfHealing = streamer.selfHealing(); s.sendVideo(msg, key); }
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
