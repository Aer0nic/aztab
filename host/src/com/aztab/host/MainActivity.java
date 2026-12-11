package com.aztab.host;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Setup + status screen on the phone. */
public class MainActivity extends Activity {
    private static final int REQ_SHARE = 1, REQ_PERMS = 2;
    private final Handler h = new Handler(Looper.getMainLooper());
    private TextView status;
    private Button shareBtn, touchBtn, mediaBtn, permBtn;
    private boolean autoShare;

    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); h.postDelayed(this, 1000); }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        col.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("AzTab Host");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);

        status = new TextView(this);
        status.setTextSize(15);
        status.setPadding(0, dp(12), 0, dp(12));
        status.setLineSpacing(0, 1.2f);
        col.addView(status);

        permBtn = button(col, "Allow Bluetooth + notifications", v -> requestPerms());
        touchBtn = button(col, "Enable tablet touch control (Accessibility)", v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        mediaBtn = button(col, "Enable music info (Notification access)", v ->
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                        .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                                new ComponentName(this, MediaListener.class).flattenToString())));
        shareBtn = button(col, "Share screen with tablet", v -> {
            if (HostService.instance != null && HostService.instance.isSharing()) {
                startService(new Intent(this, HostService.class).setAction(HostService.ACTION_STOP_SHARE));
            } else requestShare();
        });
        button(col, "Send tablet app via Bluetooth (first install)", v -> shareApk());
        button(col, "Quit (stop service)", v -> {
            startService(new Intent(this, HostService.class).setAction(HostService.ACTION_QUIT));
            finish();
        });

        ScrollView sv = new ScrollView(this);
        sv.setFitsSystemWindows(true);
        sv.addView(col);
        setContentView(sv);
        autoShare = getIntent().getBooleanExtra("share", false);
        if (getIntent().getBooleanExtra("sendApk", false)) h.postDelayed(this::shareApk, 500);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra("share", false)) { autoShare = true; }
        if (intent.getBooleanExtra("sendApk", false)) h.postDelayed(this::shareApk, 500);
    }

    private Button button(LinearLayout parent, String text, View.OnClickListener l) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        parent.addView(btn, lp);
        return btn;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private boolean hasBtPerm() {
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPerms() {
        requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMS);
    }

    private void ensureService() {
        if (hasBtPerm() && HostService.instance == null) {
            startForegroundService(new Intent(this, HostService.class));
        }
    }

    private void requestShare() {
        if (!hasBtPerm()) { requestPerms(); return; }
        ensureService();
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SHARE);
    }

    private void shareApk() {
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("image/jpeg")
                .putExtra(Intent.EXTRA_STREAM, ApkProvider.URI)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        // Go straight to the Bluetooth sender when we can find it; otherwise show the share sheet.
        for (android.content.pm.ResolveInfo ri : getPackageManager().queryIntentActivities(send, 0)) {
            if (ri.activityInfo.name.contains("BluetoothOppLauncherActivity")) {
                try {
                    startActivity(new Intent(send).setClassName(ri.activityInfo.packageName, ri.activityInfo.name));
                    return;
                } catch (Exception ignored) {}
            }
        }
        startActivity(Intent.createChooser(send, "Send AzTab Display to the tablet"));
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_SHARE && res == RESULT_OK && data != null) {
            startForegroundService(new Intent(this, HostService.class)
                    .setAction(HostService.ACTION_SHARE).putExtra("code", res).putExtra("data", data));
            moveTaskToBack(true);
        }
    }

    @Override public void onRequestPermissionsResult(int req, String[] p, int[] r) {
        ensureService();
        refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        if (!hasBtPerm()) requestPerms();
        ensureService();
        h.post(tick);
        if (autoShare) {
            autoShare = false;
            if (HostService.instance == null || !HostService.instance.isSharing()) h.postDelayed(this::requestShare, 300);
        }
    }

    @Override protected void onPause() {
        super.onPause();
        h.removeCallbacks(tick);
    }

    private void refresh() {
        HostService s = HostService.instance;
        boolean touch = TouchService.instance != null;
        StringBuilder sb = new StringBuilder();
        sb.append("Bluetooth permission: ").append(hasBtPerm() ? "✔" : "✘ needed").append('\n');
        sb.append("Touch control: ").append(touch ? "✔" : "✘ off").append('\n');
        sb.append("Music info: ").append(s != null && s.mediaAccess() ? "✔" : "✘ off").append('\n');
        if (s == null) {
            sb.append("Service: not running");
        } else {
            sb.append("Tablet: ").append(s.tabletConnected() ? "connected (" + s.tabletName() + ")" : "waiting…").append('\n');
            sb.append("Screen share: ").append(s.isSharing() ? "ON" : "off").append("  [").append(s.streamInfo()).append(']');
            if (s.lastError() != null) sb.append("\nError: ").append(s.lastError());
        }
        status.setText(sb);
        permBtn.setVisibility(hasBtPerm() ? View.GONE : View.VISIBLE);
        touchBtn.setVisibility(touch ? View.GONE : View.VISIBLE);
        mediaBtn.setVisibility(s != null && s.mediaAccess() ? View.GONE : View.VISIBLE);
        shareBtn.setText(s != null && s.isSharing() ? "Stop screen sharing" : "Share screen with tablet");
    }
}
