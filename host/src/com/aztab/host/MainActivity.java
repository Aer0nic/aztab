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
    private Button shareBtn, touchBtn, mediaBtn, permBtn, shizukuBtn;
    private TextView shizukuStatus, wifiStatus, autoStartStatus, devStep;
    private Button switchBtn, bootBtn;
    private LinearLayout pairBox;
    private android.content.BroadcastReceiver installReceiver;
    private android.widget.Switch wifiSwitch, awakeSwitch;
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
        // ---- Shizuku ----
        TextView sh = new TextView(this);
        sh.setText("Tablet screen mode (Shizuku)");
        sh.setTextSize(20);
        sh.setTypeface(Typeface.DEFAULT_BOLD);
        sh.setPadding(0, dp(24), 0, dp(4));
        col.addView(sh);
        TextView about = new TextView(this);
        about.setTextSize(14);
        about.setLineSpacing(0, 1.15f);
        about.setText("Shizuku is a free, open-source app that lets other apps use the same permissions you get "
                + "when a computer is connected with USB debugging, without rooting the phone.\n\n"
                + "Why AzTab needs it: a normal app can only copy what is already on your phone's screen. With "
                + "Shizuku, AzTab can run Maps or Uber Driver on its own tablet-shaped screen, like Android Auto:\n"
                + "  • the map fills the tablet instead of a narrow phone-shaped strip\n"
                + "  • taps and drags go only to that app, live, while you keep using the phone for something else\n"
                + "  • no \"share your screen\" prompt, and it keeps working with the phone locked\n\n"
                + "Without Shizuku, AzTab falls back to mirroring the phone screen.\n\n"
                + "AzTab installs Shizuku for you (a version that restarts itself after a reboot). Pairing it with "
                + "wireless debugging is a one-time, 5-minute step that Android requires a person to do; the "
                + "steps appear below when it's needed. After a reboot, Shizuku starts by itself once the phone "
                + "is on Wi-Fi.");
        col.addView(about);
        shizukuStatus = new TextView(this);
        shizukuStatus.setTextSize(15);
        shizukuStatus.setPadding(0, dp(8), 0, 0);
        col.addView(shizukuStatus);
        shizukuBtn = button(col, "Install Shizuku", v -> shizukuAction());

        // One-time pairing guide, shown while Shizuku is installed but not running.
        pairBox = new LinearLayout(this);
        pairBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(pairBox);
        TextView pt = para("First time (or Shizuku was reinstalled)? Pair it once. Wi-Fi must be on:");
        pt.setTypeface(Typeface.DEFAULT_BOLD);
        pt.setPadding(0, dp(16), 0, 0);
        pairBox.addView(pt);
        // Android hides whether Developer options are on from apps, so this step is always shown.
        devStep = para("1. If Developer options aren't on yet: open About phone and tap \"Build number\" 7 times "
                + "(enter your PIN if asked). Already on? Skip to step 2.");
        devStep.setPadding(0, dp(8), 0, 0);
        pairBox.addView(devStep);
        button(pairBox, "Open About phone", v -> ShizukuSetup.openAboutPhone(this));
        pairBox.addView(stepText("2. Open Shizuku and tap \"Pair\" under Wireless debugging. Shizuku shows a notification that waits for a code."));
        button(pairBox, "Open Shizuku", v -> ShizukuSetup.openShizuku(this));
        pairBox.addView(stepText("3. Turn on Wireless debugging (tap \"Allow\" for this network), then tap the Wireless debugging row itself, "
                + "then \"Pair device with pairing code\". "
                + "Pull down the notifications and type the 6-digit code into Shizuku's notification."));
        button(pairBox, "Open Wireless debugging", v -> ShizukuSetup.openWirelessDebugging(this));
        pairBox.addView(stepText("4. Back in Shizuku, tap \"Start\". Then return here and allow AzTab.\n"
                + "If Shizuku says \"USB debugging is not enabled\" although it is on: some Android 17 builds hide "
                + "that setting from apps, which blocks Shizuku's Start button. Start it once from a computer "
                + "instead (Shizuku › \"Start by connecting to a computer\" › View command). After that first "
                + "start it restarts itself after every reboot, no computer needed."));

        autoStartStatus = new TextView(this);
        autoStartStatus.setTextSize(15);
        autoStartStatus.setPadding(0, dp(12), 0, 0);
        col.addView(autoStartStatus);
        bootBtn = button(col, "Open Shizuku to turn on \"Start on boot\"", v -> ShizukuSetup.openShizuku(this));
        switchBtn = button(col, "Switch to the auto-start version of Shizuku", v -> confirmSwitch());
        installReceiver = ShizukuSetup.register(this, this::refresh);

        // ---- Wi-Fi ----
        col.addView(heading("Faster connection (Wi-Fi)"));
        col.addView(para("Bluetooth is slow (about 0.6 Mbit/s with ~100 ms delay), so the tablet picture is soft "
                + "and a bit laggy. When the tablet connects, AzTab can start a private Wi-Fi link between just "
                + "the phone and the tablet and switch the picture to it automatically: about 10× the speed and "
                + "a few ms of delay.\n\n"
                + "  • nothing to set up on the tablet: it receives the network name and password over Bluetooth\n"
                + "  • it is a local-only hotspot: no internet is shared, so it uses no mobile data\n"
                + "  • your phone stays on its normal Wi-Fi / mobile data, and car Bluetooth audio is unaffected\n"
                + "  • if Wi-Fi drops, the tablet falls back to Bluetooth by itself\n"
                + "  • it turns off 30 s after the tablet disconnects\n\n"
                + "Android asks for the \"Nearby devices\" permission to create the hotspot. Not used for location."));
        wifiSwitch = toggle(col, "Use Wi-Fi when the tablet connects", "hotspot", true, on -> {
            if (on && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{Manifest.permission.NEARBY_WIFI_DEVICES}, REQ_PERMS);
            if (HostService.instance != null) HostService.instance.hotspotPrefChanged();
        });
        wifiStatus = new TextView(this);
        wifiStatus.setTextSize(15);
        wifiStatus.setPadding(0, dp(4), 0, 0);
        col.addView(wifiStatus);

        // ---- Tablet screen mode ----
        col.addView(heading("What the tablet shows"));
        col.addView(para("Off (recommended for driving): apps you open from the tablet dock run on their own "
                + "tablet-sized screen, and the phone stays free for Uber Eats or anything else.\n\n"
                + "On: the tablet mirrors the phone's own screen instead. The app shows on both, so you can control it "
                + "from the phone or the tablet and both update live. The phone screen has to stay on for this "
                + "(the phone-screen-off feature below only applies when this is off). Needs Shizuku; flips live."));
        toggle(col, "Show on the phone screen too (mirror)", "mirror", false, on -> {
            if (HostService.instance != null) HostService.instance.mirrorPrefChanged();
        });

        // ---- Phone screen ----
        col.addView(heading("Phone screen while driving"));
        col.addView(para("Android stops every screen, the tablet's included, when the phone goes to sleep. So while "
                + "the tablet is connected, turning the phone screen off (power button or timeout) keeps the phone "
                + "awake with its screen switched off (with Shizuku) or pure black at minimum brightness (without). "
                + "The tablet keeps working, and taps on the dark phone screen are ignored.\n\n"
                + "To use the phone: press the power button (or double-tap the screen) and you get the normal lock screen."));
        awakeSwitch = toggle(col, "Keep the tablet running when the phone screen is off", "keepAwake", true, on -> {});

        TextView other = heading("Other");
        col.addView(other);
        if (false) {
        TextView other0 = new TextView(this);
        other0.setText("Other");
        other.setTextSize(20);
        other.setTypeface(Typeface.DEFAULT_BOLD);
        other.setPadding(0, dp(24), 0, dp(4));
        }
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
        debugBrowse(getIntent());
    }

    /** adb: am start -n com.aztab.host/.MainActivity --es debugBrowse "" (or a media id) */
    private void debugBrowse(Intent i) {
        if (i.hasExtra("debugBrowse"))
            startService(new Intent(this, HostService.class).setAction("com.aztab.host.DEBUG_BROWSE").putExtra("id", i.getStringExtra("debugBrowse")));
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra("share", false)) { autoShare = true; }
        if (intent.getBooleanExtra("sendApk", false)) h.postDelayed(this::shareApk, 500);
        debugBrowse(intent);
    }

    private TextView heading(String t) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(20);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setPadding(0, dp(24), 0, dp(4));
        return v;
    }

    private TextView stepText(String t) {
        TextView v = para(t);
        v.setPadding(0, dp(12), 0, 0);
        return v;
    }

    private void confirmSwitch() {
        if (!ShizukuSetup.otherProfilesWithShizuku(this).isEmpty()) { explainOtherProfile(); return; }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Switch Shizuku?")
                .setMessage("Your Shizuku doesn't restart itself reliably after a reboot. AzTab can replace it with "
                        + "a version that does (thedjchi's Shizuku, same features plus auto-start).\n\n"
                        + "Android removes the old one first (confirm it), then installs the new one (tap Install). "
                        + "You'll pair it with wireless debugging once more, and any other apps that use Shizuku "
                        + "need to be allowed again.")
                .setPositiveButton("Switch", (d, w) -> ShizukuSetup.replace(this))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Android keeps one signing key per package across all profiles, so the old Shizuku must go everywhere. */
    private void explainOtherProfile() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Shizuku is also in another profile")
                .setMessage("Shizuku is installed in another profile on this phone too (a work profile, Island, "
                        + "Private space...). Android won't install a different Shizuku until the old one is "
                        + "removed from every profile.\n\n"
                        + "Remove it there first: open Settings › Apps, switch to that profile's tab, pick Shizuku "
                        + "and Uninstall. Then come back here.")
                .setPositiveButton("Open Apps settings", (d, w) -> startActivity(new Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS)))
                .setNegativeButton("Close", null)
                .show();
    }

    @Override protected void onDestroy() {
        if (installReceiver != null) try { unregisterReceiver(installReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private TextView para(String t) {
        TextView v = new TextView(this);
        v.setTextSize(14);
        v.setLineSpacing(0, 1.15f);
        v.setText(t);
        return v;
    }

    interface OnToggle { void on(boolean on); }

    private android.widget.Switch toggle(LinearLayout parent, String text, String pref, boolean def, OnToggle cb) {
        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setText(text);
        sw.setTextSize(16);
        sw.setPadding(0, dp(12), 0, dp(4));
        android.content.SharedPreferences p = getSharedPreferences("host", MODE_PRIVATE);
        sw.setChecked(p.getBoolean(pref, def));
        sw.setOnCheckedChangeListener((b, on) -> { p.edit().putBoolean(pref, on).apply(); cb.on(on); });
        parent.addView(sw, new LinearLayout.LayoutParams(-1, -2));
        return sw;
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

    private void shizukuAction() {
        android.util.Log.i("AzTabShizukuSetup", "button: state=" + ShizukuHelper.state(this) + " variant=" + ShizukuSetup.variant(this));
        switch (ShizukuHelper.state(this)) {
            case NOT_INSTALLED:
                if (ShizukuSetup.variant(this) == ShizukuSetup.Variant.ELSEWHERE) explainOtherProfile();
                else ShizukuSetup.install(this);
                break;
            case NOT_RUNNING:
                ShizukuSetup.openShizuku(this);
                break;
            case NO_PERMISSION:
                ShizukuHelper.requestPermission();
                break;
            case READY:
                if (HostService.instance != null) HostService.instance.shizukuChanged();
                break;
        }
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
        ShizukuSetup.resume(this);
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
        boolean nearby = checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED;
        String w;
        if (!wifiSwitch.isChecked()) w = "Wi-Fi link: off (Bluetooth only)";
        else if (!nearby) w = "Wi-Fi link: ✘ tap the switch again to allow \"Nearby devices\"";
        else if (s == null) w = "Wi-Fi link: waiting for the service";
        else w = "Hotspot: " + s.hotspotState() + "\nTablet link: " + (!s.tabletConnected() ? "not connected" : s.onWifi() ? "✔ Wi-Fi (fast)" : "Bluetooth");
        wifiStatus.setText(w);
        ShizukuHelper.State st = ShizukuHelper.state(this);
        ShizukuSetup.Variant variant = ShizukuSetup.variant(this);
        boolean bootOn = variant == ShizukuSetup.Variant.AUTOSTART && ShizukuSetup.startOnBoot(this);
        switch (st) {
            case NOT_INSTALLED:
                if (variant == ShizukuSetup.Variant.ELSEWHERE) {
                    shizukuStatus.setText("Shizuku: ✘ not installed here, but another profile on this phone (work profile, "
                            + "Island...) still has a different Shizuku, which blocks installing this one. Remove it there first.");
                    shizukuBtn.setText("How to remove it from the other profile");
                } else {
                    shizukuStatus.setText("Shizuku: ✘ not installed");
                    shizukuBtn.setText("Install Shizuku (one tap)");
                }
                break;
            case NOT_RUNNING:
                shizukuStatus.setText(bootOn
                        ? "Shizuku: installed, ✘ not running yet. After a reboot it starts by itself within a few minutes once Wi-Fi is connected."
                        : "Shizuku: installed, ✘ not running");
                shizukuBtn.setText("Open Shizuku and tap Start");
                break;
            case NO_PERMISSION:
                shizukuStatus.setText("Shizuku: running, ✘ AzTab not allowed yet");
                shizukuBtn.setText("Allow AzTab to use Shizuku");
                break;
            default:
                shizukuStatus.setText("Shizuku: ✔ ready" + (s != null && s.isVirtual() ? " — tablet screen running" : ""));
                shizukuBtn.setText("Reconnect Shizuku");
        }
        pairBox.setVisibility(st == ShizukuHelper.State.NOT_RUNNING ? View.VISIBLE : View.GONE);
        String auto;
        switch (variant) {
            case NONE: case ELSEWHERE: auto = ""; break;
            case AUTOSTART:
                if (bootOn) auto = "Auto-start after reboot: ✔ on (Shizuku needs Wi-Fi once after each reboot)";
                else auto = "Auto-start after reboot: ✘ off. In Shizuku, tap ⚙ (top right) and turn on \"Start on boot\".";
                break;
            default:
                auto = "Auto-start after reboot: ✘ this Shizuku build doesn't restart itself reliably after a reboot";
        }
        String problem = s != null ? s.autoStartProblem : null;
        if (problem != null && !problem.isEmpty() && variant != ShizukuSetup.Variant.NONE) auto += "\n(setup problem: " + problem.trim() + ")";
        autoStartStatus.setText(auto);
        autoStartStatus.setVisibility(auto.isEmpty() ? View.GONE : View.VISIBLE);
        bootBtn.setVisibility(variant == ShizukuSetup.Variant.AUTOSTART && !bootOn ? View.VISIBLE : View.GONE);
        switchBtn.setVisibility(variant == ShizukuSetup.Variant.OFFICIAL || variant == ShizukuSetup.Variant.OTHER ? View.VISIBLE : View.GONE);
        if (s != null && st == ShizukuHelper.State.READY) s.shizukuChanged();
        permBtn.setVisibility(hasBtPerm() ? View.GONE : View.VISIBLE);
        touchBtn.setVisibility(touch ? View.GONE : View.VISIBLE);
        mediaBtn.setVisibility(s != null && s.mediaAccess() ? View.GONE : View.VISIBLE);
        shareBtn.setText(s != null && s.isSharing() ? "Stop screen sharing" : "Share screen with tablet");
    }
}
