package com.aztab.host;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;

/**
 * Installing and setting up Shizuku from AzTab: one-tap install of the bundled build, telling which
 * build is installed, and deep links for the one-time wireless-debugging pairing.
 *
 * AzTab bundles thedjchi's Shizuku fork (Apache-2.0) because it starts itself after a reboot
 * reliably. The official build tries once and gives up after 3 s, which on a Pixel 10 Pro
 * (Android 17) missed every time.
 */
final class ShizukuSetup {
    private static final String TAG = "AzTabShizukuSetup";
    static final String PKG = ShizukuHelper.PKG;
    static final String BOOT_RECEIVER = "moe.shizuku.manager.receiver.BootCompleteReceiver";
    private static final String ACTION_STATUS = "com.aztab.host.SHIZUKU_INSTALL_STATUS";

    /** SHA-256 of the signing certificates. */
    private static final String CERT_AUTOSTART = "947e81ed49d6cde4006bd64b94ab69e63f50074ce01451d1bf30acb14e591f37"; // thedjchi fork
    private static final String CERT_OFFICIAL = "268b5590e868fb08bae7e0ac413564cd1ff88f5ccff74af9dbd0dc918e30db30";  // RikkaApps GitHub

    /** ELSEWHERE: not installed here, but another profile (work profile, Island...) still has it. */
    enum Variant { NONE, AUTOSTART, OFFICIAL, OTHER, ELSEWHERE }

    /** Which Shizuku build is installed (they share a package name but not a signing key). */
    static Variant variant(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(PKG,
                    PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.MATCH_UNINSTALLED_PACKAGES);
            if ((pi.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_INSTALLED) == 0) return Variant.ELSEWHERE;
            Signature[] sigs = pi.signingInfo.getApkContentsSigners();
            String sha = sha256(sigs[0].toByteArray());
            if (CERT_AUTOSTART.equals(sha)) return Variant.AUTOSTART;
            if (CERT_OFFICIAL.equals(sha)) return Variant.OFFICIAL;
            return Variant.OTHER;
        } catch (PackageManager.NameNotFoundException e) {
            return otherProfilesWithShizuku(c).isEmpty() ? Variant.NONE : Variant.ELSEWHERE;
        } catch (Exception e) {
            return Variant.OTHER;
        }
    }

    /** True when the auto-start build will start itself after a reboot (its boot receiver is on). */
    static boolean startOnBoot(Context c) {
        try {
            return c.getPackageManager().getComponentEnabledSetting(new ComponentName(PKG, BOOT_RECEIVER))
                    == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (Exception e) {
            return false;
        }
    }

    /** Other profiles on this phone (work profile, Island...) that also have Shizuku installed. */
    static java.util.List<String> otherProfilesWithShizuku(Context c) {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            android.content.pm.LauncherApps la = c.getSystemService(android.content.pm.LauncherApps.class);
            android.os.UserHandle me = android.os.Process.myUserHandle();
            for (android.os.UserHandle h : la.getProfiles()) {
                if (h.equals(me)) continue;
                if (!la.getActivityList(PKG, h).isEmpty()) out.add(h.toString());
            }
        } catch (Throwable t) {
            Log.w(TAG, "profiles", t);
        }
        return out;
    }

    private static String sha256(byte[] b) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    // ---- install / uninstall ----

    /** Set while waiting for the user to allow installs, or to confirm removing the old Shizuku. */
    static boolean pendingInstall;
    /** The "allow installs" screen was shown once for this attempt (don't loop back to it). */
    private static boolean askedAllow;

    /**
     * Installs the bundled Shizuku. Android shows one "Install" confirmation; the first time it also
     * asks to allow AzTab to install apps (the user flips a switch, comes back, and it continues).
     */
    static void install(Activity a) {
        Log.i(TAG, "install: canRequestPackageInstalls=" + a.getPackageManager().canRequestPackageInstalls());
        if (!a.getPackageManager().canRequestPackageInstalls()) {
            pendingInstall = true;
            askedAllow = true;
            Toast.makeText(a, "Allow AzTab to install apps, then go back", Toast.LENGTH_LONG).show();
            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())));
            return;
        }
        pendingInstall = false;
        askedAllow = false;
        Context app = a.getApplicationContext();
        new Thread(() -> {
            PackageInstaller pi = app.getPackageManager().getPackageInstaller();
            try {
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                p.setAppPackageName(PKG);
                int id = pi.createSession(p);
                try (PackageInstaller.Session s = pi.openSession(id)) {
                    try (InputStream in = app.getAssets().open("shizuku.apk");
                         OutputStream out = s.openWrite("shizuku.apk", 0, -1)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        s.fsync(out);
                    }
                    Intent cb = new Intent(ACTION_STATUS).setPackage(app.getPackageName());
                    PendingIntent pend = PendingIntent.getBroadcast(app, id, cb,
                            PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                    s.commit(pend.getIntentSender());
                    Log.i(TAG, "install: session " + id + " committed");
                }
            } catch (Exception e) {
                Log.w(TAG, "install", e);
                a.runOnUiThread(() -> Toast.makeText(a, "Couldn't install Shizuku: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    /** Asks to remove the installed Shizuku (a build that can't auto-start); the bundled one follows. */
    static void replace(Activity a) {
        pendingInstall = true;
        a.startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + PKG)));
    }

    /** Called from onResume: carries on with an install that was waiting on the user. */
    static void resume(Activity a) {
        if (!pendingInstall) return;
        Variant v = variant(a);
        if (v == Variant.ELSEWHERE) {
            pendingInstall = false;
            Toast.makeText(a, "Shizuku is still installed in another profile: remove it there too (see the AzTab screen).", Toast.LENGTH_LONG).show();
            return;
        }
        if (v != Variant.NONE || (askedAllow && !a.getPackageManager().canRequestPackageInstalls())) {
            // Cancelled: the old Shizuku is still there, or installs weren't allowed.
            pendingInstall = false;
            askedAllow = false;
            return;
        }
        install(a);
    }

    /** Receives the installer's result; registered while the setup screen exists. */
    static BroadcastReceiver register(Activity a, Runnable onDone) {
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                Log.i(TAG, "install status " + status + ": " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
                    if (confirm != null) a.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    return;
                }
                if (status == PackageInstaller.STATUS_SUCCESS) {
                    Toast.makeText(a, "Shizuku installed. Next: pair it (steps below).", Toast.LENGTH_LONG).show();
                } else if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                    Toast.makeText(a, "Shizuku install failed: " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE), Toast.LENGTH_LONG).show();
                }
                onDone.run();
            }
        };
        a.registerReceiver(r, new IntentFilter(ACTION_STATUS), Context.RECEIVER_NOT_EXPORTED);
        return r;
    }

    // ---- pairing deep links ----

    static void openShizuku(Activity a) {
        Intent i = a.getPackageManager().getLaunchIntentForPackage(PKG);
        if (i != null) a.startActivity(i);
    }

    /** About phone, where "Build number" is tapped 7 times to turn on Developer options. */
    static void openAboutPhone(Activity a) {
        a.startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
    }

    /**
     * Developer options, scrolled to the highlighted Wireless debugging row. (The Quick Settings tile route
     * that opens the page directly only reaches the top of Developer options on Android 17.)
     */
    static void openWirelessDebugging(Activity a) {
        a.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .putExtra(":settings:fragment_args_key", "toggle_adb_wireless"));
    }
}
