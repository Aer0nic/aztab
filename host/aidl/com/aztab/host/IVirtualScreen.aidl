package com.aztab.host;

import android.view.Surface;
import android.view.MotionEvent;

/** Runs inside the Shizuku user service (shell uid). */
interface IVirtualScreen {
    /** Shizuku calls this to tear the service down. */
    void destroy() = 16777114;

    /** Creates a trusted virtual display rendering into {@code surface}; returns its display id. */
    int create(String name, int width, int height, int dpi, in Surface surface) = 1;
    void resize(int width, int height, int dpi) = 2;
    void setSurface(in Surface surface) = 3;
    void release() = 4;
    /** Starts {@code component} (pkg/cls) on the virtual display; returns the am output. */
    String launch(String component) = 5;
    oneway void injectMotion(in MotionEvent event) = 6;
    oneway void injectKey(int keyCode) = 7;
    oneway void injectText(String text) = 8;
    String launchUri(String pkg, String uri) = 9;
    oneway void wakeUp() = 10;
    /** Physical phone screen panel on/off while Android stays awake. Returns false if unsupported. */
    boolean setPanelPower(boolean on) = 11;
    /** True if {@code pkg} has a task on the virtual display (apps like Maps can pull theirs to the phone). */
    boolean hasTaskOn(String pkg) = 12;
    /**
     * Helps Shizuku restart itself after a reboot: lets it toggle wireless debugging and keeps it and
     * AzTab out of battery optimisation. ("Start on boot" itself can only be switched on in Shizuku:
     * the shell may not change another app's components.) Returns problems, empty if none.
     */
    String prepareAutoStart() = 13;
    /** Creates a display mirroring the phone's own screen into {@code surface}; input then goes to the phone screen. */
    int createMirror(String name, int width, int height, in Surface surface) = 14;
}
