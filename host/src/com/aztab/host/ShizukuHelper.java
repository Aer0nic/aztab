package com.aztab.host;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.util.Log;

import rikka.shizuku.Shizuku;

/** Shizuku status, permission, and the bound {@link VirtualScreenService}. */
final class ShizukuHelper {
    private static final String TAG = "AzTabShizuku";
    static final String PKG = "moe.shizuku.privileged.api";
    static final int REQ = 7;

    enum State { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, READY }

    interface Listener {
        void onShizukuChanged();
        void onServiceReady(IVirtualScreen svc);
        void onServiceLost();
    }

    private final Context ctx;
    private Listener listener;
    private volatile IVirtualScreen service;
    private boolean binding;
    private final Shizuku.UserServiceArgs args;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            binding = false;
            if (binder == null || !binder.pingBinder()) return;
            service = IVirtualScreen.Stub.asInterface(binder);
            Log.i(TAG, "virtual screen service connected");
            listener.onServiceReady(service);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            binding = false;
            service = null;
            listener.onServiceLost();
        }
    };

    private final Shizuku.OnBinderReceivedListener onReceived = () -> { this.listener.onShizukuChanged(); bindIfReady(); };
    private final Shizuku.OnBinderDeadListener onDead = () -> {
        service = null;
        binding = false;
        this.listener.onServiceLost();
        this.listener.onShizukuChanged();
    };
    private final Shizuku.OnRequestPermissionResultListener onPerm = (code, result) -> {
        this.listener.onShizukuChanged();
        bindIfReady();
    };

    ShizukuHelper(Context ctx, Listener listener) {
        this.ctx = ctx;
        this.listener = listener;
        int ver = 1;
        try { ver = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionCode; } catch (Exception ignored) {}
        args = new Shizuku.UserServiceArgs(new ComponentName(ctx.getPackageName(), VirtualScreenService.class.getName()))
                .daemon(false).processNameSuffix("vscreen").debuggable(false).version(ver);
        Shizuku.addBinderReceivedListenerSticky(onReceived);
        Shizuku.addBinderDeadListener(onDead);
        Shizuku.addRequestPermissionResultListener(onPerm);
    }

    void close() {
        Shizuku.removeBinderReceivedListener(onReceived);
        Shizuku.removeBinderDeadListener(onDead);
        Shizuku.removeRequestPermissionResultListener(onPerm);
        try { if (service != null) Shizuku.unbindUserService(args, conn, true); } catch (Exception ignored) {}
    }

    static State state(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo(PKG, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return State.NOT_INSTALLED;
        }
        try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return State.NOT_RUNNING;
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED ? State.READY : State.NO_PERMISSION;
        } catch (Throwable t) {
            return State.NOT_RUNNING;
        }
    }

    IVirtualScreen service() { return service; }

    void bindIfReady() {
        if (service != null || binding || state(ctx) != State.READY) return;
        try {
            binding = true;
            Shizuku.bindUserService(args, conn);
        } catch (Throwable t) {
            binding = false;
            Log.w(TAG, "bind failed", t);
        }
    }

    static void requestPermission() {
        try { Shizuku.requestPermission(REQ); } catch (Throwable t) { Log.w(TAG, "request", t); }
    }
}
