package com.aztab.display;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;

import com.aztab.proto.Proto;

import java.util.ArrayList;
import java.util.List;

/**
 * Slim now-playing strip: [art] title/artist ...  [👎] [⏮] [⏯] [⏭] [👍]  [☰] [🔍]
 * with a thin progress line along the top edge (tap it to seek).
 */
final class MusicView extends View {
    interface Control {
        void media(int cmd, long arg);
        void action(String customActionId);
        void openQueue();
        void openSearch();
    }

    private static final int B_DOWN = 1, B_PREV = 2, B_PLAY = 3, B_NEXT = 4, B_UP = 5, B_QUEUE = 6, B_SEARCH = 7;

    private final float d;
    private final Control control;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    private String title = "", artist = "", app = "";
    private long duration;
    private boolean playing;
    private long posAt, posClock;
    private float speed = 1f;
    private Bitmap art;
    /** Custom actions from the player: {id, name}. */
    private final List<String[]> actions = new ArrayList<>();

    private final RectF rArt = new RectF(), rBar = new RectF();
    private final List<RectF> rects = new ArrayList<>();
    private final List<Integer> ids = new ArrayList<>();
    private float textX, textW;
    private int pressed;

    MusicView(Context c, Control control) {
        super(c);
        this.control = control;
        d = c.getResources().getDisplayMetrics().density;
    }

    void setMeta(String title, String artist, String album, String app, long duration) {
        this.title = title; this.artist = artist; this.app = app; this.duration = duration;
        invalidate();
    }

    void setState(boolean playing, long pos, float speed) {
        this.playing = playing; this.posAt = pos; this.posClock = SystemClock.elapsedRealtime(); this.speed = speed;
        invalidate();
    }

    void setArt(Bitmap b) { art = b; invalidate(); }

    void setActions(List<String[]> a) {
        actions.clear();
        actions.addAll(a);
        requestLayoutParts();
    }

    /** Thumbs-up / thumbs-down action and whether it is currently "on". */
    private String[] thumb(boolean up) {
        for (String[] a : actions) {
            String n = a[1].toLowerCase();
            boolean dis = n.contains("dislike") || n.contains("thumbs down") || n.contains("thumb down");
            boolean like = !dis && (n.contains("like") || n.contains("thumbs up") || n.contains("thumb up"));
            if (up ? like : dis) return a;
        }
        return null;
    }

    private static boolean isOn(String[] a) {
        if (a == null) return false;
        String n = a[1].toLowerCase();
        return n.contains("remove") || n.contains("undo") || n.contains("liked") || n.startsWith("un");
    }

    private long position() {
        long pos = posAt;
        if (playing) pos += (long) ((SystemClock.elapsedRealtime() - posClock) * speed);
        if (duration > 0) pos = Math.min(pos, duration);
        return pos;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) { layoutParts(w, h); }

    private void requestLayoutParts() { layoutParts(getWidth(), getHeight()); invalidate(); }

    private void layoutParts(int w, int h) {
        rects.clear();
        ids.clear();
        if (w <= 0 || h <= 0) return;
        float sp = Math.min(12 * d, h * 0.12f);
        float artSize = h - 2 * sp;
        rArt.set(sp, sp, sp + artSize, sp + artSize);
        float btn = Math.min(h * 0.72f, 60 * d);
        float gap = btn * 0.22f;
        int[] order = {B_SEARCH, B_QUEUE, B_UP, B_NEXT, B_PLAY, B_PREV, B_DOWN};   // laid out right to left
        float x = w - sp;
        for (int id : order) {
            if (id == B_UP && thumb(true) == null) continue;
            if (id == B_DOWN && thumb(false) == null) continue;
            float bw = id == B_PLAY ? btn * 1.15f : btn;
            if (id == B_UP) x -= gap * 2;           // small separation between groups
            rects.add(0, new RectF(x - bw, (h - bw) / 2, x, (h + bw) / 2));
            ids.add(0, id);
            x -= bw + gap;
        }
        textX = rArt.right + sp * 1.5f;
        textW = Math.max(0, x - sp - textX);
        rBar.set(0, 0, w, 3 * d);
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        c.drawColor(0xFF16171B);
        // art
        p.setStyle(Paint.Style.FILL);
        float rad = 8 * d;
        if (art != null) {
            BitmapShader sh = new BitmapShader(art, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            float s = Math.max(rArt.width() / art.getWidth(), rArt.height() / art.getHeight());
            m.setScale(s, s);
            m.postTranslate(rArt.centerX() - art.getWidth() * s / 2, rArt.centerY() - art.getHeight() * s / 2);
            sh.setLocalMatrix(m);
            p.setShader(sh);
            c.drawRoundRect(rArt, rad, rad, p);
            p.setShader(null);
        } else {
            p.setColor(0xFF2A2C31);
            c.drawRoundRect(rArt, rad, rad, p);
            tp.setColor(0xFF55585F);
            tp.setTextSize(rArt.height() * 0.5f);
            tp.setTextAlign(Paint.Align.CENTER);
            c.drawText("♪", rArt.centerX(), rArt.centerY() + rArt.height() * 0.17f, tp);
        }
        // text
        float big = Math.min(18 * d, h * 0.24f);
        tp.setTextAlign(Paint.Align.LEFT);
        tp.setTextSize(big);
        tp.setColor(0xFFF2F2F4);
        tp.setFakeBoldText(true);
        String t = title.isEmpty() ? "Nothing playing" : title;
        c.drawText(TextUtils.ellipsize(t, tp, textW, TextUtils.TruncateAt.END).toString(), textX, h * 0.44f, tp);
        tp.setFakeBoldText(false);
        tp.setTextSize(big * 0.8f);
        tp.setColor(0xFFA9ACB3);
        String sub = artist.isEmpty() ? app : artist;
        long pos = position();
        if (duration > 0) sub = fmt(pos) + " / " + fmt(duration) + "   " + sub;
        c.drawText(TextUtils.ellipsize(sub, tp, textW, TextUtils.TruncateAt.END).toString(), textX, h * 0.44f + big * 1.3f, tp);
        // progress line
        p.setColor(0xFF2A2C31);
        c.drawRect(rBar, p);
        if (duration > 0) {
            p.setColor(0xFFFF2D55);
            c.drawRect(rBar.left, rBar.top, rBar.left + rBar.width() * Math.max(0, Math.min(1, pos / (float) duration)), rBar.bottom, p);
        }
        for (int i = 0; i < rects.size(); i++) drawBtn(c, rects.get(i), ids.get(i));
        if (playing) postInvalidateDelayed(500);
    }

    private static String fmt(long ms) {
        long s = ms / 1000;
        return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
    }

    private void drawBtn(Canvas c, RectF r, int id) {
        float cx = r.centerX(), cy = r.centerY(), s = r.width() * 0.22f;
        p.setStyle(Paint.Style.FILL);
        boolean on = (id == B_UP && isOn(thumb(true))) || (id == B_DOWN && isOn(thumb(false)));
        if (id == B_PLAY) {
            p.setColor(pressed == id ? 0xFFCCCCCC : 0xFFF2F2F4);
            c.drawCircle(cx, cy, r.width() / 2, p);
        } else if (pressed == id || on) {
            p.setColor(on ? 0xFF3A6FD8 : 0xFF2C2E33);
            c.drawCircle(cx, cy, r.width() / 2, p);
        }
        p.setColor(id == B_PLAY ? 0xFF16171B : 0xFFF2F2F4);
        path.reset();
        switch (id) {
            case B_PLAY:
                if (playing) {
                    c.drawRect(cx - s * 0.75f, cy - s, cx - s * 0.25f, cy + s, p);
                    c.drawRect(cx + s * 0.25f, cy - s, cx + s * 0.75f, cy + s, p);
                } else {
                    path.moveTo(cx - s * 0.6f, cy - s); path.lineTo(cx + s, cy); path.lineTo(cx - s * 0.6f, cy + s); path.close();
                    c.drawPath(path, p);
                }
                break;
            case B_PREV:
            case B_NEXT: {
                float dir = id == B_NEXT ? 1 : -1;
                path.moveTo(cx - dir * s, cy - s); path.lineTo(cx + dir * s * 0.5f, cy); path.lineTo(cx - dir * s, cy + s); path.close();
                c.drawPath(path, p);
                c.drawRect(Math.min(cx + dir * s * 0.5f, cx + dir * s * 0.85f), cy - s, Math.max(cx + dir * s * 0.5f, cx + dir * s * 0.85f), cy + s, p);
                break;
            }
            case B_QUEUE:
                for (int i = -1; i <= 1; i++) c.drawRect(cx - s, cy + i * s * 0.7f - s * 0.12f, cx + s, cy + i * s * 0.7f + s * 0.12f, p);
                break;
            case B_SEARCH:
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2.5f * d);
                c.drawCircle(cx - s * 0.2f, cy - s * 0.2f, s * 0.65f, p);
                c.drawLine(cx + s * 0.25f, cy + s * 0.25f, cx + s, cy + s, p);
                p.setStyle(Paint.Style.FILL);
                break;
            default: // thumbs: emoji renders on Fire OS
                tp.setTextAlign(Paint.Align.CENTER);
                tp.setTextSize(r.height() * 0.45f);
                c.drawText(id == B_UP ? "👍" : "👎", cx, cy + r.height() * 0.16f, tp);
        }
    }

    private int hit(float x, float y) {
        float slop = 8 * d;
        for (int i = 0; i < rects.size(); i++) {
            RectF r = rects.get(i);
            if (x >= r.left - slop && x <= r.right + slop && y >= r.top - slop && y <= r.bottom + slop) return ids.get(i);
        }
        return 0;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressed = hit(e.getX(), e.getY());
                invalidate();
                return true;
            case MotionEvent.ACTION_UP: {
                int id = hit(e.getX(), e.getY());
                if (id != 0 && id == pressed) click(id);
                else if (pressed == 0 && duration > 0 && e.getY() < 18 * d) {
                    long to = (long) (duration * Math.max(0, Math.min(1, e.getX() / getWidth())));
                    control.media(Proto.CMD_SEEK, to);
                    setState(playing, to, speed);
                }
                pressed = 0;
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                pressed = 0;
                invalidate();
                return true;
        }
        return true;
    }

    private void click(int id) {
        switch (id) {
            case B_PREV: control.media(Proto.CMD_PREV, 0); break;
            case B_NEXT: control.media(Proto.CMD_NEXT, 0); break;
            case B_PLAY:
                control.media(Proto.CMD_PLAYPAUSE, 0);
                posAt = position(); posClock = SystemClock.elapsedRealtime(); playing = !playing;
                break;
            case B_UP: case B_DOWN: {
                String[] a = thumb(id == B_UP);
                if (a != null) control.action(a[0]);
                break;
            }
            case B_QUEUE: control.openQueue(); break;
            case B_SEARCH: control.openSearch(); break;
        }
    }
}
