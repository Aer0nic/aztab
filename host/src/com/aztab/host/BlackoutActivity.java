package com.aztab.host;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * "Screen off" while the tablet is connected: a black, minimum-brightness screen that keeps the phone
 * awake, so the tablet's virtual screen keeps running (Android stops all displays when the phone sleeps).
 * On an OLED phone black pixels are switched off, so this costs very little battery.
 * Double-tap to get back to the phone.
 */
public class BlackoutActivity extends Activity {
    static volatile BlackoutActivity instance;
    private final Handler h = new Handler(Looper.getMainLooper());
    private TextView hint;
    private long lastTap;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        instance = this;
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 0.004f;   // lowest
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        getWindow().setAttributes(lp);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hint = new TextView(this);
        hint.setBackgroundColor(Color.BLACK);
        hint.setTextColor(0xFF444444);
        hint.setTextSize(16);
        hint.setGravity(Gravity.CENTER);
        hint.setText("AzTab: phone screen dimmed so the tablet keeps working.\n\nDouble-tap to use the phone.");
        hint.setAlpha(0f);
        setContentView(hint);
    }

    @Override protected void onResume() {
        super.onResume();
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            long now = SystemClock.uptimeMillis();
            if (now - lastTap < 400) { finish(); return true; }
            lastTap = now;
            HostService hs = HostService.instance;
            if (hs != null) hs.setPanel(true);
            hint.setAlpha(1f);
            h.removeCallbacksAndMessages(null);
            h.postDelayed(() -> {
                hint.setAlpha(0f);
                HostService s2 = HostService.instance;
                if (s2 != null && !isFinishing()) s2.setPanel(false);
            }, 3000);
        }
        return true;   // swallow everything else (pocket touches)
    }

    @Override public void onBackPressed() { /* ignore pocket presses */ }

    static void dismiss() {
        BlackoutActivity a = instance;
        if (a != null) a.runOnUiThread(a::finish);
    }

    @Override protected void onPause() {
        super.onPause();
        HostService hs = HostService.instance;
        if (hs != null) hs.setPanel(true);
    }

    @Override protected void onDestroy() {
        if (instance == this) instance = null;
        h.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
