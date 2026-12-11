package com.aztab.display;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import com.aztab.proto.Proto;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity implements LinkClient.Listener {
    private static final String ACTION_INSTALL = "com.aztab.display.INSTALL_STATUS";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private LinkClient link;
    private VideoDecoder decoder;

    private Root root;
    private DockView dock;
    private SurfaceView video;
    private TextView overlay;
    private MusicView music;

    private int quality;
    private volatile boolean sharing;
    private String linkText = "Starting…", statusText = "";
    private boolean linkUp;
    private float videoAspect = 1080f / 2410f;
    private final List<DockView.Item> apps = new ArrayList<>();

    private FileOutputStream apkOut;
    private File apkFile;
    private int apkVersion;

    private final long touchBase = SystemClock.uptimeMillis();
    private final float[] lastX = new float[16], lastY = new float[16];

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("aztab", MODE_PRIVATE);
        quality = prefs.getInt("quality", 1);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);

        root = new Root(this);
        root.setBackgroundColor(Color.BLACK);
        dock = new DockView(this);
        video = new SurfaceView(this);
        overlay = new TextView(this);
        overlay.setTextColor(0xFFD0D2D6);
        overlay.setTextSize(18);
        overlay.setGravity(Gravity.CENTER);
        overlay.setPadding(40, 40, 40, 40);
        overlay.setBackgroundColor(0xFF0B0C0E);
        overlay.setOnClickListener(v -> { if (linkUp && !sharing) link.send(new Proto.Msg(Proto.START_SHARE).build()); });
        music = new MusicView(this, (cmd, arg) -> link.send(new Proto.Msg(Proto.MEDIA_CMD).b(cmd).l(arg).build()));
        root.addView(video);
        root.addView(overlay);
        root.addView(music);
        root.addView(dock);
        setContentView(root);

        decoder = new VideoDecoder(() -> link.send(new Proto.Msg(Proto.REQ_KEYFRAME).build()));
        video.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) { decoder.setSurface(h.getSurface()); }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}
            @Override public void surfaceDestroyed(SurfaceHolder h) { decoder.setSurface(null); }
        });
        video.setOnTouchListener((v, e) -> { forwardTouch(e); return true; });

        rebuildDock();
        link = new LinkClient(this);
        String override = getIntent().getStringExtra("phone");   // e.g. adb: --es phone tcp:192.168.43.1:47800
        if (override != null) prefs.edit().putString("phone", override).apply();
        if (getIntent().hasExtra("orient")) prefs.edit().putInt("orient", getIntent().getIntExtra("orient", 0)).apply();
        applyOrientation();
        String addr = prefs.getString("phone", null);
        if (addr == null) addr = guessPhone();
        link.setAddress(addr);
        link.start();
        registerReceiver(installReceiver, new IntentFilter(ACTION_INSTALL));
        updateOverlay();
    }

    @Override protected void onResume() {
        super.onResume();
        immersive();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) immersive();
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override protected void onDestroy() {
        link.stop();
        decoder.quit();
        try { unregisterReceiver(installReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        // Back on the tablet goes to the phone; leave via the tablet's home gesture instead.
        link.send(new Proto.Msg(Proto.NAV).b(Proto.NAV_BACK).build());
    }

    // ---------- phone selection ----------

    private String guessPhone() {
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        if (ad == null) return null;
        Set<BluetoothDevice> bonded = ad.getBondedDevices();
        if (bonded == null) return null;
        for (BluetoothDevice d : bonded) {
            BluetoothClass c = d.getBluetoothClass();
            if (c != null && c.getMajorDeviceClass() == BluetoothClass.Device.Major.PHONE) return d.getAddress();
        }
        return null;
    }

    private static final String[] ORIENT_NAMES = {"Auto-rotate", "Landscape", "Portrait"};
    private static final int[] ORIENT_VALUES = {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR,
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT};

    private void applyOrientation() {
        int o = Math.max(0, Math.min(2, prefs.getInt("orient", 0)));
        setRequestedOrientation(ORIENT_VALUES[o]);
    }

    private void settings() {
        int o = prefs.getInt("orient", 0);
        String[] items = {
                "Phone…",
                "Screen: " + ORIENT_NAMES[o] + " (tap to change)",
                "Quality: " + Proto.QUALITY_NAMES[quality] + " (tap to change)",
        };
        new AlertDialog.Builder(this)
                .setTitle("AzTab settings")
                .setItems(items, (dlg, which) -> {
                    if (which == 0) choosePhone();
                    else if (which == 1) { prefs.edit().putInt("orient", (o + 1) % 3).apply(); applyOrientation(); }
                    else cycleQuality();
                })
                .show();
    }

    private void choosePhone() {
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        if (ad == null) return;
        final List<BluetoothDevice> list = new ArrayList<>(ad.getBondedDevices());
        String[] names = new String[list.size()];
        for (int i = 0; i < names.length; i++) {
            String n = list.get(i).getName();
            names[i] = (n == null ? "?" : n) + "  " + list.get(i).getAddress();
        }
        new AlertDialog.Builder(this)
                .setTitle("Which phone?")
                .setItems(names, (dlg, which) -> {
                    String a = list.get(which).getAddress();
                    prefs.edit().putString("phone", a).apply();
                    link.setAddress(a);
                })
                .show();
    }

    // ---------- dock ----------

    private void rebuildDock() {
        List<DockView.Item> top = new ArrayList<>();
        top.add(new DockView.Item(DockView.G_BACK, null, null, () -> nav(Proto.NAV_BACK), null));
        top.add(new DockView.Item(DockView.G_HOME, null, null, () -> nav(Proto.NAV_HOME), () -> nav(Proto.NAV_NOTIFICATIONS)));
        top.add(new DockView.Item(DockView.G_RECENTS, null, null, () -> nav(Proto.NAV_RECENTS), null));
        top.addAll(apps);
        List<DockView.Item> bottom = new ArrayList<>();
        if (linkUp && !sharing) {
            bottom.add(new DockView.Item(DockView.G_SHARE, null, null,
                    () -> link.send(new Proto.Msg(Proto.START_SHARE).build()), null));
        }
        bottom.add(new DockView.Item(DockView.G_TEXT, null, Proto.QUALITY_NAMES[quality].substring(0, 1) + "Q",
                this::cycleQuality, this::settings));
        dock.setItems(top, bottom);
        dock.setConnected(linkUp);
    }

    private void nav(int which) { link.send(new Proto.Msg(Proto.NAV).b(which).build()); }

    private void cycleQuality() {
        quality = (quality + 1) % Proto.QUALITY_PRESETS.length;
        prefs.edit().putInt("quality", quality).apply();
        link.send(new Proto.Msg(Proto.QUALITY).i(quality).build());
        int[] q = Proto.QUALITY_PRESETS[quality];
        Toast.makeText(this, "Quality: " + Proto.QUALITY_NAMES[quality] + " (" + q[0] + "px, "
                + q[1] / 1000 + " kbps, " + q[2] + " fps)\nLong-press for settings", Toast.LENGTH_SHORT).show();
        rebuildDock();
    }

    // ---------- touch ----------

    private void forwardTouch(MotionEvent e) {
        if (!sharing) return;
        int w = video.getWidth(), h = video.getHeight();
        if (w <= 0 || h <= 0) return;
        int t = (int) (e.getEventTime() - touchBase);
        int am = e.getActionMasked();
        switch (am) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int i = e.getActionIndex();
                boolean down = am == MotionEvent.ACTION_DOWN || am == MotionEvent.ACTION_POINTER_DOWN;
                sendTouch(down ? Proto.TOUCH_DOWN : Proto.TOUCH_UP, e.getPointerId(i), e.getX(i), e.getY(i), w, h, t);
                break;
            }
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < e.getPointerCount(); i++) {
                    int id = e.getPointerId(i) & 15;
                    float x = e.getX(i), y = e.getY(i);
                    if (Math.abs(x - lastX[id]) + Math.abs(y - lastY[id]) < 3) continue;
                    sendTouch(Proto.TOUCH_MOVE, e.getPointerId(i), x, y, w, h, t);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                sendTouch(Proto.TOUCH_CANCEL, 0, 0, 0, w, h, t);
                break;
        }
    }

    private void sendTouch(int action, int id, float x, float y, int w, int h, int t) {
        lastX[id & 15] = x;
        lastY[id & 15] = y;
        link.send(new Proto.Msg(Proto.TOUCH).b(action).b(id).f(x / w).f(y / h).i(t).build());
    }

    // ---------- link ----------

    @Override public byte[] hello() {
        int ver = 0;
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Exception ignored) {}
        return new Proto.Msg(Proto.HELLO).i(Proto.VERSION).i(ver).i(quality).build();
    }

    @Override public void onState(boolean connected, String text) {
        ui.post(() -> {
            boolean changed = linkUp != connected;
            linkUp = connected;
            linkText = text;
            if (!connected) sharing = false;
            if (changed) rebuildDock();
            updateOverlay();
        });
    }

    private void updateOverlay() {
        String msg;
        if (!linkUp) msg = linkText + "\n\n(Long-press the bottom-left button for settings / choose phone)";
        else if (!sharing) msg = statusText.isEmpty() ? "Phone screen not shared.\nTap here or ▶ on the dock, then confirm on the phone." : statusText;
        else msg = null;
        overlay.setVisibility(msg == null ? View.GONE : View.VISIBLE);
        if (msg != null) overlay.setText(msg);
    }

    @Override public void onMessage(byte type, DataInputStream in, int len) throws IOException {
        switch (type) {
            case Proto.VIDEO_CONFIG: {
                int w = in.readInt(), h = in.readInt();
                decoder.reset(w, h);
                ui.post(() -> { videoAspect = w / (float) h; root.requestLayout(); });
                break;
            }
            case Proto.VIDEO_FRAME: {
                int flags = in.readByte();
                byte[] data = new byte[len - 1];
                in.readFully(data);
                decoder.offer(flags, data);
                break;
            }
            case Proto.MEDIA_META: {
                String t = in.readUTF(), a = in.readUTF(), al = in.readUTF(), app = in.readUTF();
                long dur = in.readLong();
                ui.post(() -> music.setMeta(t, a, al, app, dur));
                break;
            }
            case Proto.MEDIA_STATE: {
                boolean playing = in.readByte() != 0;
                long pos = in.readLong();
                float sp = in.readFloat();
                ui.post(() -> music.setState(playing, pos, sp));
                break;
            }
            case Proto.MEDIA_ART: {
                Bitmap bmp = len > 0 ? BitmapFactory.decodeStream(in) : null;
                ui.post(() -> music.setArt(bmp));
                break;
            }
            case Proto.STATUS: {
                boolean sh = in.readByte() != 0;
                String m = in.readUTF();
                ui.post(() -> {
                    boolean changed = sharing != sh;
                    sharing = sh;
                    statusText = m;
                    if (changed) rebuildDock();
                    updateOverlay();
                });
                break;
            }
            case Proto.APPS: {
                int n = in.readInt();
                List<DockView.Item> items = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    final String pkg = in.readUTF();
                    in.readUTF(); // label
                    byte[] png = Proto.readBlob(in);
                    Bitmap icon = BitmapFactory.decodeByteArray(png, 0, png.length);
                    items.add(new DockView.Item(DockView.G_NONE, icon, null,
                            () -> link.send(new Proto.Msg(Proto.LAUNCH).s(pkg).build()), null));
                }
                ui.post(() -> { apps.clear(); apps.addAll(items); rebuildDock(); });
                break;
            }
            case Proto.APK_BEGIN: {
                apkVersion = in.readInt();
                in.readInt();
                apkFile = new File(getCacheDir(), "update.apk");
                apkOut = new FileOutputStream(apkFile);
                break;
            }
            case Proto.APK_DATA: {
                if (apkOut == null) break;
                byte[] buf = new byte[len];
                in.readFully(buf);
                apkOut.write(buf);
                break;
            }
            case Proto.APK_END: {
                if (apkOut == null) break;
                apkOut.close();
                apkOut = null;
                ui.post(this::installUpdate);
                break;
            }
        }
    }

    // ---------- self-update ----------

    private void installUpdate() {
        try {
            Toast.makeText(this, "Installing AzTab update (build " + apkVersion + ")…", Toast.LENGTH_LONG).show();
            PackageInstaller pi = getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(getPackageName());
            int id = pi.createSession(params);
            PackageInstaller.Session s = pi.openSession(id);
            try (InputStream in = new FileInputStream(apkFile); OutputStream out = s.openWrite("aztab", 0, apkFile.length())) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);
            }
            PendingIntent cb = PendingIntent.getBroadcast(this, id, new Intent(ACTION_INSTALL).setPackage(getPackageName()),
                    PendingIntent.FLAG_UPDATE_CURRENT);
            s.commit(cb.getIntentSender());
            s.close();
        } catch (Exception e) {
            Toast.makeText(this, "Update failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private final BroadcastReceiver installReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } else if (st != PackageInstaller.STATUS_SUCCESS) {
                Toast.makeText(c, "Update not installed: " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE), Toast.LENGTH_LONG).show();
            }
        }
    };

    // ---------- layout ----------

    /** Dock on the left; video sized to its aspect; music fills the rest (side panel or bottom bar). */
    private final class Root extends ViewGroup {
        Root(Context c) { super(c); }

        @Override protected void onMeasure(int ws, int hs) {
            setMeasuredDimension(MeasureSpec.getSize(ws), MeasureSpec.getSize(hs));
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            float dp = getResources().getDisplayMetrics().density;
            int W = r - l, H = b - t;
            int dockW = Math.round(64 * dp);
            int availW = W - dockW;
            float a = videoAspect;
            int sideMin = Math.round(230 * dp), barMin = Math.round(110 * dp);
            // option A: music as side panel
            int aw = availW - sideMin, ah = H;
            int[] va = fit(aw, ah, a);
            // option B: music as bottom bar
            int[] vb = fit(availW, H - barMin, a);
            int vx, vy, vw, vh, mx, my, mw, mh;
            if ((long) va[0] * va[1] >= (long) vb[0] * vb[1]) {
                vw = va[0]; vh = va[1]; vx = dockW; vy = (H - vh) / 2;
                mx = dockW + vw; my = 0; mw = W - mx; mh = H;
            } else {
                vw = vb[0]; vh = vb[1]; vx = dockW + (availW - vw) / 2; vy = 0;
                mx = dockW; my = vh; mw = availW; mh = H - vh;
            }
            dock.layout(0, 0, dockW, H);
            video.layout(vx, vy, vx + vw, vy + vh);
            overlay.layout(vx, vy, vx + vw, vy + vh);
            music.layout(mx, my, mx + mw, my + mh);
        }

        private int[] fit(int bw, int bh, float aspect) {
            if (bw <= 0 || bh <= 0) return new int[]{0, 0};
            int w = bw, h = Math.round(bw / aspect);
            if (h > bh) { h = bh; w = Math.round(bh * aspect); }
            return new int[]{w, h};
        }
    }
}
