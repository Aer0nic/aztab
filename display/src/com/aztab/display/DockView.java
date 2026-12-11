package com.aztab.display;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/** Vertical strip: Back / Home / Recents, app shortcuts, then share + settings at the bottom. */
final class DockView extends View {
    static final int G_BACK = 1, G_HOME = 2, G_RECENTS = 3, G_SHARE = 4, G_TEXT = 5, G_NONE = 0;

    static final class Item {
        final int glyph; final Bitmap icon; final Runnable tap, longTap;
        String text;
        Item(int glyph, Bitmap icon, String text, Runnable tap, Runnable longTap) {
            this.glyph = glyph; this.icon = icon; this.text = text; this.tap = tap; this.longTap = longTap;
        }
    }

    private final List<Item> top = new ArrayList<>();
    private final List<Item> bottom = new ArrayList<>();
    private final List<RectF> rects = new ArrayList<>();
    private final List<Item> order = new ArrayList<>();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();
    private final float d;
    private int pressed = -1;
    private boolean connected;
    private final GestureDetector gd;

    DockView(Context c) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        gd = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { pressed = hit(e); invalidate(); return true; }
            @Override public boolean onSingleTapUp(MotionEvent e) {
                int i = hit(e);
                if (i >= 0 && order.get(i).tap != null) order.get(i).tap.run();
                return true;
            }
            @Override public void onLongPress(MotionEvent e) {
                int i = hit(e);
                if (i >= 0 && order.get(i).longTap != null) order.get(i).longTap.run();
            }
        });
    }

    void setItems(List<Item> topItems, List<Item> bottomItems) {
        top.clear(); top.addAll(topItems);
        bottom.clear(); bottom.addAll(bottomItems);
        requestLayout();
        invalidate();
    }

    void setConnected(boolean c) { if (c != connected) { connected = c; invalidate(); } }

    private int hit(MotionEvent e) {
        for (int i = 0; i < rects.size(); i++) if (rects.get(i).contains(e.getX(), e.getY())) return i;
        return -1;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        gd.onTouchEvent(e);
        if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            pressed = -1;
            invalidate();
        }
        return true;
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        c.drawColor(0xFF101114);
        int n = top.size() + bottom.size();
        float cell = Math.min(w, h / (float) Math.max(1, n));
        rects.clear();
        order.clear();
        float y = 0;
        for (Item it : top) { add(it, y, cell, w); y += cell; }
        y = h - cell * bottom.size();
        for (Item it : bottom) { add(it, y, cell, w); y += cell; }
        for (int i = 0; i < order.size(); i++) drawItem(c, order.get(i), rects.get(i), i == pressed);
        // connection indicator
        p.setStyle(Paint.Style.FILL);
        p.setColor(connected ? 0xFF34C759 : 0xFFFF453A);
        c.drawCircle(w - 6 * d, 6 * d, 3.5f * d, p);
    }

    private void add(Item it, float y, float cell, int w) {
        order.add(it);
        rects.add(new RectF(0, y, w, y + cell));
    }

    private void drawItem(Canvas c, Item it, RectF r, boolean down) {
        float cx = r.centerX(), cy = r.centerY();
        float s = Math.min(r.width(), r.height()) * 0.30f;
        if (down) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF2C2E33);
            c.drawRoundRect(new RectF(r.left + 4 * d, r.top + 2 * d, r.right - 4 * d, r.bottom - 2 * d), 10 * d, 10 * d, p);
        }
        p.setColor(0xFFE8E8EA);
        p.setStrokeWidth(2.5f * d);
        p.setStrokeJoin(Paint.Join.ROUND);
        switch (it.glyph) {
            case G_BACK:
                path.reset();
                path.moveTo(cx + s * 0.7f, cy - s);
                path.lineTo(cx - s * 0.8f, cy);
                path.lineTo(cx + s * 0.7f, cy + s);
                path.close();
                p.setStyle(Paint.Style.STROKE);
                c.drawPath(path, p);
                break;
            case G_HOME:
                p.setStyle(Paint.Style.STROKE);
                c.drawCircle(cx, cy, s * 0.9f, p);
                break;
            case G_RECENTS:
                p.setStyle(Paint.Style.STROKE);
                c.drawRoundRect(new RectF(cx - s * 0.8f, cy - s * 0.8f, cx + s * 0.8f, cy + s * 0.8f), 3 * d, 3 * d, p);
                break;
            case G_SHARE:
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFF34C759);
                path.reset();
                path.moveTo(cx - s * 0.6f, cy - s);
                path.lineTo(cx + s, cy);
                path.lineTo(cx - s * 0.6f, cy + s);
                path.close();
                c.drawPath(path, p);
                break;
            case G_TEXT:
                p.setStyle(Paint.Style.FILL);
                p.setTextAlign(Paint.Align.CENTER);
                p.setTextSize(s * 0.85f);
                p.setColor(0xFFB0B3B8);
                c.drawText(it.text, cx, cy + s * 0.3f, p);
                break;
            default:
                if (it.icon != null) {
                    float is = Math.min(r.width(), r.height()) * 0.62f;
                    c.drawBitmap(it.icon, null, new RectF(cx - is / 2, cy - is / 2, cx + is / 2, cy + is / 2), p);
                }
        }
    }
}
